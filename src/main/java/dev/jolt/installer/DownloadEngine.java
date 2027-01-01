package dev.jolt.installer;

import dev.jolt.net.PyPIClient.ArtifactFile;
import dev.jolt.resolver.PubGrubSolver.ResolvedPackage;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

public final class DownloadEngine implements AutoCloseable {

    public record UnpackedPackage(
            ResolvedPackage resolved,
            Path unpackedWheelDir,
            boolean cacheHit
    ) {}

    private static final long PARALLEL_THRESHOLD_BYTES = 8L * 1024L * 1024L; // 8 MB
    private static final int RANGE_CONNECTIONS = 6;

    private final HttpClient httpClient;
    private final HttpClient rangeHttpClient;
    private final ExecutorService virtualPool;
    private final Semaphore concurrencyLimiter;
    private final StreamingUnpacker unpacker;
    private final Map<String, CompletableFuture<Path>> inFlightByKey = new ConcurrentHashMap<>();

    public DownloadEngine(StreamingUnpacker unpacker, int maxConcurrency) {
        this.unpacker = unpacker;
        this.virtualPool = Executors.newVirtualThreadPerTaskExecutor();
        this.concurrencyLimiter = new Semaphore(Math.max(1, maxConcurrency));
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .executor(this.virtualPool)
                .build();
        this.rangeHttpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .executor(this.virtualPool)
                .build();
    }

    public List<UnpackedPackage> downloadAndUnpackAll(List<ResolvedPackage> packages) {
        List<CompletableFuture<UnpackedPackage>> futures = new ArrayList<>(packages.size());
        for (ResolvedPackage pkg : packages) {
            futures.add(downloadAndUnpackAsync(pkg));
        }

        List<UnpackedPackage> results = new ArrayList<>(packages.size());
        for (CompletableFuture<UnpackedPackage> f : futures) {
            results.add(f.join());
        }
        return results;
    }

    public CompletableFuture<UnpackedPackage> downloadAndUnpackAsync(ResolvedPackage pkg) {
        ArtifactFile artifact = pkg.wheelArtifact();
        String sha = artifact.sha256();

        Path cached = unpacker.getCachedWheelDir(sha);
        if (cached != null) {
            return CompletableFuture.completedFuture(new UnpackedPackage(pkg, cached, true));
        }

        String dedupKey = (sha != null && !sha.isBlank()) ? sha.toLowerCase() : artifact.url();
        CompletableFuture<Path> sharedFuture = inFlightByKey.computeIfAbsent(
                dedupKey,
                k -> CompletableFuture.supplyAsync(() -> fetchWithRetryAndUnpack(artifact), virtualPool)
        );

        return sharedFuture.thenApply(dir -> new UnpackedPackage(pkg, dir, false));
    }

    private Path fetchWithRetryAndUnpack(ArtifactFile artifact) {
        try {
            concurrencyLimiter.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Download interrupted for " + artifact.filename(), e);
        }

        try {
            int maxAttempts = 3;
            long backoffMs = 150;
            Throwable lastError = null;

            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                try {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(artifact.url()))
                            .header("User-Agent", "jolt/1.0.4 (GraalVM-Native; ParallelUnpacker)")
                            .timeout(Duration.ofMinutes(5))
                            .GET()
                            .build();

                    HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                    int status = resp.statusCode();
                    if (status == 200) {
                        long contentLength = resp.headers().firstValueAsLong("content-length").orElse(-1L);
                        String acceptRanges = resp.headers().firstValue("accept-ranges").orElse("");

                        if (contentLength >= PARALLEL_THRESHOLD_BYTES && "bytes".equalsIgnoreCase(acceptRanges)) {
                            // Close single HTTP/2 stream and saturate bandwidth with parallel HTTP/1.1 Range chunks
                            try {
                                resp.body().close();
                            } catch (IOException ignored) {}
                            return downloadParallelRangesAndUnpack(resp.uri(), contentLength, artifact);
                        }

                        return unpacker.unpackAndVerify(resp.body(), artifact.sha256());
                    }
                    resp.body().close();

                    if (status == 429 || status >= 500) {
                        lastError = new IOException("HTTP " + status + " from " + artifact.url());
                    } else {
                        throw new IllegalStateException("Fatal HTTP " + status + " downloading " + artifact.filename());
                    }
                } catch (IOException | InterruptedException e) {
                    if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                    lastError = e;
                }

                if (attempt < maxAttempts) {
                    try {
                        Thread.sleep(backoffMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    backoffMs *= 2;
                }
            }
            throw new RuntimeException("Failed to download " + artifact.filename() + " after " + maxAttempts + " attempts", lastError);
        } finally {
            concurrencyLimiter.release();
        }
    }

    private Path downloadParallelRangesAndUnpack(URI resolvedUri, long totalBytes, ArtifactFile artifact) throws IOException {
        Path tempWheel = unpacker.tempDir().resolve("dl-" + UUID.randomUUID() + ".whl");
        try {
            int chunks = (totalBytes >= 64L * 1024L * 1024L) ? RANGE_CONNECTIONS : 4;
            long chunkSize = (totalBytes + chunks - 1) / chunks;

            try (FileChannel channel = FileChannel.open(tempWheel,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE)) {

                List<CompletableFuture<Void>> futures = new ArrayList<>(chunks);
                for (int i = 0; i < chunks; i++) {
                    final long start = i * chunkSize;
                    final long end = Math.min(totalBytes - 1, start + chunkSize - 1);
                    if (start > end) break;

                    futures.add(CompletableFuture.runAsync(() -> {
                        try {
                            downloadRangeChunkWithRetry(resolvedUri, start, end, channel);
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    }, virtualPool));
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

            return unpacker.unpackWheelFileAndVerify(tempWheel, artifact.sha256());
        } finally {
            try {
                Files.deleteIfExists(tempWheel);
            } catch (IOException ignored) {}
        }
    }

    private void downloadRangeChunkWithRetry(URI uri, long start, long end, FileChannel channel) throws IOException {
        int maxAttempts = 3;
        long backoffMs = 150;
        IOException lastEx = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(uri)
                        .header("User-Agent", "jolt/1.0.4 (GraalVM-Native; ParallelRange)")
                        .header("Range", "bytes=" + start + "-" + end)
                        .timeout(Duration.ofMinutes(3))
                        .GET()
                        .build();

                HttpResponse<InputStream> resp = rangeHttpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
                int status = resp.statusCode();
                if (status != 206) {
                    resp.body().close();
                    throw new IOException("Expected HTTP 206 for Range " + start + "-" + end + ", got " + status);
                }

                byte[] buf = new byte[262144];
                long pos = start;
                long expectedLen = (end - start) + 1;
                long received = 0;

                try (InputStream in = resp.body()) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                        while (bb.hasRemaining()) {
                            pos += channel.write(bb, pos);
                        }
                        received += n;
                    }
                }

                if (received != expectedLen) {
                    throw new IOException("Short range read: expected " + expectedLen + " bytes, got " + received);
                }
                return;
            } catch (IOException e) {
                lastEx = e;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Range chunk interrupted", ie);
            }

            if (attempt < maxAttempts) {
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Range retry interrupted", ie);
                }
                backoffMs *= 2;
            }
        }
        throw lastEx != null ? lastEx : new IOException("Range download failed for " + start + "-" + end);
    }

    @Override
    public void close() {
        virtualPool.close();
    }
}