package dev.jolt.installer;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

public final class StreamingUnpacker {

    private final Path cacheRoot;
    private final Path wheelsDir;
    private final Path tmpDir;

    public StreamingUnpacker(Path cacheRoot) throws IOException {
        this.cacheRoot = cacheRoot.toAbsolutePath().normalize();
        this.wheelsDir = this.cacheRoot.resolve("wheels_v1");
        this.tmpDir = this.cacheRoot.resolve("tmp");
        Files.createDirectories(this.wheelsDir);
        Files.createDirectories(this.tmpDir);
    }

    public Path defaultCacheRoot() {
        return cacheRoot;
    }

    public Path tempDir() {
        return tmpDir;
    }

    public Path getCachedWheelDir(String expectedSha256) {
        if (expectedSha256 == null || expectedSha256.length() < 4) return null;
        String normHash = expectedSha256.toLowerCase();
        Path targetDir = wheelsDir.resolve(normHash.substring(0, 2)).resolve(normHash);
        if (Files.isRegularFile(targetDir.resolve(".complete"))) {
            return targetDir;
        }
        return null;
    }

    /**
     * Fast single-pass streaming unpack for small/medium wheels (< 8 MB).
     */
    public Path unpackAndVerify(InputStream rawStream, String expectedSha256) throws IOException {
        Path existing = getCachedWheelDir(expectedSha256);
        if (existing != null) {
            rawStream.close();
            return existing;
        }

        Path stagingDir = tmpDir.resolve("unpack-" + UUID.randomUUID());
        Files.createDirectories(stagingDir);

        try {
            MessageDigest sha256 = createSha256();
            BufferedInputStream buffered = new BufferedInputStream(rawStream, 262144);
            DigestInputStream digestStream = new DigestInputStream(buffered, sha256);
            byte[] transferBuf = new byte[131072];
            Set<Path> knownDirs = new HashSet<>(128);
            knownDirs.add(stagingDir);

            try (ZipInputStream zis = new ZipInputStream(new NonClosingInputStream(digestStream))) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    String entryName = entry.getName();
                    Path destPath = stagingDir.resolve(entryName).normalize();

                    if (!destPath.startsWith(stagingDir)) {
                        throw new SecurityException("Malicious wheel entry outside target dir: " + entryName);
                    }

                    if (entry.isDirectory()) {
                        ensureDirCached(destPath, knownDirs);
                    } else {
                        Path parent = destPath.getParent();
                        if (parent != null) {
                            ensureDirCached(parent, knownDirs);
                        }
                        try (OutputStream out = Files.newOutputStream(destPath,
                                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                            int n;
                            while ((n = zis.read(transferBuf)) != -1) {
                                out.write(transferBuf, 0, n);
                            }
                        }
                    }
                    zis.closeEntry();
                }
            }

            while (digestStream.read(transferBuf) != -1) {}

            String actualHash = HexFormat.of().formatHex(sha256.digest());
            verifyHash(actualHash, expectedSha256);
            return commitStagingDir(stagingDir, actualHash);
        } catch (Throwable t) {
            deleteRecursively(stagingDir);
            if (t instanceof IOException ioe) throw ioe;
            if (t instanceof RuntimeException re) throw re;
            throw new IOException("Unpack failed", t);
        } finally {
            rawStream.close();
        }
    }

    /**
     * High-throughput SHA-256 verification + multi-core parallel ZipFile extraction for large wheels (>= 8 MB).
     * Each worker opens its own ZipFile handle to eliminate synchronized lock contention during decompression.
     */
    public Path unpackWheelFileAndVerify(Path wheelFile, String expectedSha256) throws IOException {
        Path existing = getCachedWheelDir(expectedSha256);
        if (existing != null) {
            return existing;
        }

        // 1. Verify SHA-256 with a large 512 KB sequential buffer
        MessageDigest sha256 = createSha256();
        byte[] hashBuf = new byte[524288];
        try (InputStream in = Files.newInputStream(wheelFile)) {
            int n;
            while ((n = in.read(hashBuf)) != -1) {
                sha256.update(hashBuf, 0, n);
            }
        }
        String actualHash = HexFormat.of().formatHex(sha256.digest());
        verifyHash(actualHash, expectedSha256);

        Path existingAfterHash = getCachedWheelDir(actualHash);
        if (existingAfterHash != null) {
            return existingAfterHash;
        }

        Path stagingDir = tmpDir.resolve("unpack-" + UUID.randomUUID());
        Files.createDirectories(stagingDir);

        try {
            record ExtractTask(String entryName, Path destPath) {}

            List<ExtractTask> fileTasks = new ArrayList<>(1024);
            Set<Path> knownDirs = new HashSet<>(512);
            knownDirs.add(stagingDir);

            // 2. Scan central directory once, validate Zip-Slip, and pre-create all unique directories
            try (ZipFile zf = new ZipFile(wheelFile.toFile())) {
                Enumeration<? extends ZipEntry> entries = zf.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String entryName = entry.getName();
                    Path destPath = stagingDir.resolve(entryName).normalize();
                    if (!destPath.startsWith(stagingDir)) {
                        throw new SecurityException("Malicious wheel entry outside target dir: " + entryName);
                    }
                    if (entry.isDirectory()) {
                        ensureDirCached(destPath, knownDirs);
                    } else {
                        Path parent = destPath.getParent();
                        if (parent != null) {
                            ensureDirCached(parent, knownDirs);
                        }
                        fileTasks.add(new ExtractTask(entryName, destPath));
                    }
                }
            }

            // 3. Decompress and write all files in parallel across CPU cores
            int workers = Math.min(12, Math.max(4, Runtime.getRuntime().availableProcessors()));
            int total = fileTasks.size();
            int sliceCount = Math.min(workers, Math.max(1, (total + 15) / 16));
            int sliceSize = (total + sliceCount - 1) / sliceCount;

            try (ExecutorService pool = Executors.newFixedThreadPool(sliceCount)) {
                List<CompletableFuture<Void>> futures = new ArrayList<>(sliceCount);
                for (int s = 0; s < sliceCount; s++) {
                    final int start = s * sliceSize;
                    final int end = Math.min(total, start + sliceSize);
                    if (start >= end) break;

                    futures.add(CompletableFuture.runAsync(() -> {
                        byte[] buf = new byte[262144];
                        try (ZipFile localZf = new ZipFile(wheelFile.toFile())) {
                            for (int i = start; i < end; i++) {
                                ExtractTask task = fileTasks.get(i);
                                ZipEntry ze = localZf.getEntry(task.entryName());
                                if (ze == null) continue;
                                try (InputStream in = localZf.getInputStream(ze);
                                     OutputStream out = Files.newOutputStream(task.destPath(),
                                             StandardOpenOption.CREATE,
                                             StandardOpenOption.TRUNCATE_EXISTING,
                                             StandardOpenOption.WRITE)) {
                                    int r;
                                    while ((r = in.read(buf)) != -1) {
                                        out.write(buf, 0, r);
                                    }
                                }
                            }
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    }, pool));
                }

                try {
                    for (CompletableFuture<Void> f : futures) {
                        f.join();
                    }
                } catch (RuntimeException e) {
                    if (e.getCause() instanceof IOException ioe) throw ioe;
                    throw e;
                }
            }

            return commitStagingDir(stagingDir, actualHash);
        } catch (Throwable t) {
            deleteRecursively(stagingDir);
            if (t instanceof IOException ioe) throw ioe;
            if (t instanceof RuntimeException re) throw re;
            throw new IOException("Parallel wheel unpack failed", t);
        }
    }

    private static void ensureDirCached(Path dir, Set<Path> knownDirs) throws IOException {
        if (knownDirs.add(dir)) {
            Files.createDirectories(dir);
        }
    }

    private static void verifyHash(String actualHash, String expectedSha256) {
        if (expectedSha256 != null && !expectedSha256.isBlank()) {
            if (!actualHash.equalsIgnoreCase(expectedSha256)) {
                throw new SecurityException(
                        "Wheel SHA-256 integrity mismatch! Expected: " + expectedSha256 + ", Actual: " + actualHash
                );
            }
        }
    }

    private Path commitStagingDir(Path stagingDir, String actualHash) throws IOException {
        Path bucketDir = wheelsDir.resolve(actualHash.substring(0, 2));
        Files.createDirectories(bucketDir);
        Path finalDir = bucketDir.resolve(actualHash);

        Files.writeString(stagingDir.resolve(".complete"), actualHash);

        try {
            Files.move(stagingDir, finalDir, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException moveEx) {
            if (!Files.isRegularFile(finalDir.resolve(".complete"))) {
                throw moveEx;
            }
            deleteRecursively(stagingDir);
        }
        return finalDir;
    }

    public static void deleteRecursively(Path path) {
        if (path == null || !Files.exists(path)) return;
        try {
            if (Files.isDirectory(path)) {
                try (DirectoryStream<Path> entries = Files.newDirectoryStream(path)) {
                    for (Path entry : entries) {
                        deleteRecursively(entry);
                    }
                }
            }
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    private static MessageDigest createSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("SHA-256 must be supported by Java runtime", e);
        }
    }

    private static final class NonClosingInputStream extends FilterInputStream {
        NonClosingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public void close() {}
    }
}