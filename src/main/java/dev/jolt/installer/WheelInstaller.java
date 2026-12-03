package dev.jolt.installer;

import dev.jolt.env.PythonEnvironment;
import dev.jolt.installer.DownloadEngine.UnpackedPackage;
import dev.jolt.installer.EnvironmentManager.InstalledDist;
import dev.jolt.net.PyPIClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class WheelInstaller {

    private record LinkOp(Path source, Path target, boolean markExecutable) {}

    private record StagedWheel(
            Path distInfoDirInCache,
            Path targetDistInfo,
            boolean isExplicitlyRequested
    ) {}

    private WheelInstaller() {}

    public static int installAll(
            List<UnpackedPackage> packages,
            PythonEnvironment env,
            Set<String> explicitlyRequestedNames) throws IOException {

        Files.createDirectories(env.sitePackagesDir());
        Files.createDirectories(env.scriptsDir());

        List<UnpackedPackage> toInstall = new ArrayList<>(packages.size());
        for (UnpackedPackage pkg : packages) {
            if (!EnvironmentManager.isAlreadyInstalled(env, pkg.unpackedWheelDir())) {
                toInstall.add(pkg);
            }
        }

        if (toInstall.isEmpty()) {
            return 0;
        }

        // Fail fast if any wheel directory in the batch is missing before modifying existing installs
        for (UnpackedPackage pkg : toInstall) {
            if (!Files.isDirectory(pkg.unpackedWheelDir())) {
                throw new IOException("Unpacked wheel directory not found for " + pkg.resolved().name()
                        + ": " + pkg.unpackedWheelDir());
            }
        }

        // Remove older/conflicting installed versions of packages being upgraded or reinstalled
        Set<String> incomingNormNames = new HashSet<>(toInstall.size() * 2);
        for (UnpackedPackage pkg : toInstall) {
            incomingNormNames.add(PyPIClient.normalizePackageName(pkg.resolved().name()));
        }
        List<String> toReplace = new ArrayList<>();
        for (InstalledDist installed : EnvironmentManager.listInstalled(env)) {
            if (incomingNormNames.contains(installed.normalizedName())) {
                toReplace.add(installed.name());
            }
        }
        if (!toReplace.isEmpty()) {
            EnvironmentManager.uninstallPackages(env, toReplace, true);
        }

        int workerThreads = Math.min(16, Math.max(4, Runtime.getRuntime().availableProcessors() * 2));

        try (InstallTransaction tx = new InstallTransaction();
             ExecutorService filePool = Executors.newFixedThreadPool(workerThreads)) {

            // Phase A: Walk all wheels with zero extra stat calls, pre-create dirs, and flatten file ops
            List<LinkOp> allOps = new ArrayList<>(1024);
            List<StagedWheel> stagedWheels = new ArrayList<>(toInstall.size());

            for (UnpackedPackage pkg : toInstall) {
                boolean requested = explicitlyRequestedNames.contains(pkg.resolved().name());
                StagedWheel staged = collectWheelOps(pkg.unpackedWheelDir(), env, requested, tx, allOps);
                if (staged != null) {
                    stagedWheels.add(staged);
                }
            }

            // Phase B: Execute all file hardlinks/copies in parallel slices across all CPU cores
            executeLinkOpsParallel(allOps, tx, filePool, workerThreads);

            // Phase C: Write INSTALLER, REQUESTED, console_scripts, and RECORD per wheel
            for (StagedWheel sw : stagedWheels) {
                finalizeDistInfo(sw, env, tx);
            }

            tx.commit();
            return tx.installedFileCount();
        }
    }

    public static void installSingleWheel(
            Path unpackedWheelDir,
            PythonEnvironment env,
            boolean isExplicitlyRequested,
            InstallTransaction tx) throws IOException {

        List<LinkOp> ops = new ArrayList<>(256);
        StagedWheel staged = collectWheelOps(unpackedWheelDir, env, isExplicitlyRequested, tx, ops);

        for (LinkOp op : ops) {
            tx.linkOrCopyFileFast(op.source(), op.target());
            if (op.markExecutable()) {
                ScriptWriter.makeExecutablePosix(op.target());
            }
        }

        if (staged != null) {
            finalizeDistInfo(staged, env, tx);
        }
    }

    private static void executeLinkOpsParallel(
            List<LinkOp> ops,
            InstallTransaction tx,
            ExecutorService pool,
            int workerThreads) throws IOException {

        int total = ops.size();
        if (total == 0) return;

        if (total < 64 || workerThreads <= 1) {
            for (LinkOp op : ops) {
                tx.linkOrCopyFileFast(op.source(), op.target());
                if (op.markExecutable()) {
                    ScriptWriter.makeExecutablePosix(op.target());
                }
            }
            return;
        }

        int sliceCount = Math.min(workerThreads, (total + 31) / 32);
        int sliceSize = (total + sliceCount - 1) / sliceCount;
        List<CompletableFuture<Void>> futures = new ArrayList<>(sliceCount);

        for (int s = 0; s < sliceCount; s++) {
            final int start = s * sliceSize;
            final int end = Math.min(total, start + sliceSize);
            if (start >= end) break;

            futures.add(CompletableFuture.runAsync(() -> {
                try {
                    for (int i = start; i < end; i++) {
                        LinkOp op = ops.get(i);
                        tx.linkOrCopyFileFast(op.source(), op.target());
                        if (op.markExecutable()) {
                            ScriptWriter.makeExecutablePosix(op.target());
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
            if (e.getCause() instanceof IOException ioe) {
                throw ioe;
            }
            throw e;
        }
    }

    private static StagedWheel collectWheelOps(
            Path unpackedWheelDir,
            PythonEnvironment env,
            boolean isExplicitlyRequested,
            InstallTransaction tx,
            List<LinkOp> outOps) throws IOException {

        Path distInfoDirInCache = null;
        Path dataDirInCache = null;

        try (DirectoryStream<Path> topLevel = Files.newDirectoryStream(unpackedWheelDir)) {
            for (Path entry : topLevel) {
                String name = entry.getFileName().toString();
                if (".complete".equals(name) || ".lock".equals(name) || ".jolt_manifest".equals(name)) continue;

                if (name.endsWith(".dist-info") && Files.isDirectory(entry)) {
                    distInfoDirInCache = entry;
                } else if (name.endsWith(".data") && Files.isDirectory(entry)) {
                    dataDirInCache = entry;
                } else {
                    collectTreeOps(entry, env.sitePackagesDir().resolve(name), tx, false, outOps);
                }
            }
        }

        if (dataDirInCache != null) {
            collectDataDirOps(dataDirInCache, env, tx, outOps);
        }

        if (distInfoDirInCache != null) {
            String distInfoName = distInfoDirInCache.getFileName().toString();
            Path targetDistInfo = env.sitePackagesDir().resolve(distInfoName);
            tx.ensureDirectory(targetDistInfo);

            try (DirectoryStream<Path> distEntries = Files.newDirectoryStream(distInfoDirInCache)) {
                for (Path entry : distEntries) {
                    String fileName = entry.getFileName().toString();
                    if ("RECORD".equals(fileName) || "INSTALLER".equals(fileName) || "REQUESTED".equals(fileName)) {
                        continue;
                    }
                    collectTreeOps(entry, targetDistInfo.resolve(fileName), tx, false, outOps);
                }
            }
            return new StagedWheel(distInfoDirInCache, targetDistInfo, isExplicitlyRequested);
        }
        return null;
    }

    private static void finalizeDistInfo(
            StagedWheel sw,
            PythonEnvironment env,
            InstallTransaction tx) throws IOException {

        Path installerFile = sw.targetDistInfo().resolve("INSTALLER");
        byte[] installerBytes = "jolt\n".getBytes(StandardCharsets.UTF_8);
        tx.writeNewFile(installerFile, installerBytes);

        Path requestedFile = null;
        if (sw.isExplicitlyRequested()) {
            requestedFile = sw.targetDistInfo().resolve("REQUESTED");
            tx.writeNewFile(requestedFile, new byte[0]);
        }

        List<Path> generatedScripts = ScriptWriter.installEntryPoints(sw.distInfoDirInCache(), env, tx);

        writeUpdatedRecord(sw.distInfoDirInCache(), sw.targetDistInfo(), env.sitePackagesDir(),
                installerFile, installerBytes, requestedFile, generatedScripts, tx);
    }

    private static void collectDataDirOps(
            Path dataDirInCache,
            PythonEnvironment env,
            InstallTransaction tx,
            List<LinkOp> outOps) throws IOException {

        try (DirectoryStream<Path> subDirs = Files.newDirectoryStream(dataDirInCache)) {
            for (Path sub : subDirs) {
                if (!Files.isDirectory(sub)) continue;
                String scheme = sub.getFileName().toString();
                switch (scheme) {
                    case "purelib", "platlib" -> collectChildrenOps(sub, env.sitePackagesDir(), tx, false, outOps);
                    case "scripts" -> collectChildrenOps(sub, env.scriptsDir(), tx, !env.isWindows(), outOps);
                    case "data" -> collectChildrenOps(sub, env.rootDir(), tx, false, outOps);
                    case "headers" -> collectChildrenOps(sub, env.rootDir().resolve("include"), tx, false, outOps);
                    default -> collectChildrenOps(sub, env.sitePackagesDir(), tx, false, outOps);
                }
            }
        }
    }

    private static void collectChildrenOps(
            Path sourceDir,
            Path destDir,
            InstallTransaction tx,
            boolean markExecutable,
            List<LinkOp> outOps) throws IOException {

        try (DirectoryStream<Path> children = Files.newDirectoryStream(sourceDir)) {
            for (Path child : children) {
                collectTreeOps(child, destDir.resolve(child.getFileName().toString()), tx, markExecutable, outOps);
            }
        }
    }

    private static void collectTreeOps(
            Path sourceRoot,
            Path targetRoot,
            InstallTransaction tx,
            boolean markExecutable,
            List<LinkOp> outOps) throws IOException {

        if (!Files.isDirectory(sourceRoot)) {
            tx.ensureDirectory(targetRoot.getParent());
            outOps.add(new LinkOp(sourceRoot, targetRoot, markExecutable));
            return;
        }

        Files.walkFileTree(sourceRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Path rel = sourceRoot.relativize(dir);
                Path targetDir = rel.toString().isEmpty() ? targetRoot : targetRoot.resolve(rel);
                tx.ensureDirectory(targetDir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                Path rel = sourceRoot.relativize(file);
                outOps.add(new LinkOp(file, targetRoot.resolve(rel), markExecutable));
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void writeUpdatedRecord(
            Path distInfoDirInCache,
            Path targetDistInfo,
            Path sitePackagesDir,
            Path installerFile,
            byte[] installerBytes,
            Path requestedFile,
            List<Path> generatedScripts,
            InstallTransaction tx) throws IOException {

        StringBuilder sb = new StringBuilder(4096);
        Path originalRecord = distInfoDirInCache.resolve("RECORD");
        String distInfoPrefix = targetDistInfo.getFileName().toString() + "/";

        if (Files.isRegularFile(originalRecord)) {
            List<String> lines = Files.readAllLines(originalRecord, StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line.isBlank()) continue;
                if (line.startsWith(distInfoPrefix + "RECORD,")
                        || line.startsWith(distInfoPrefix + "INSTALLER,")
                        || line.startsWith(distInfoPrefix + "REQUESTED,")) {
                    continue;
                }
                sb.append(line).append('\n');
            }
        }

        sb.append(distInfoPrefix).append("INSTALLER,")
                .append(pep376Hash(installerBytes)).append(',')
                .append(installerBytes.length).append('\n');

        if (requestedFile != null) {
            sb.append(distInfoPrefix).append("REQUESTED,").append(pep376Hash(new byte[0])).append(",0\n");
        }

        for (Path script : generatedScripts) {
            byte[] scriptBytes = Files.readAllBytes(script);
            String relPath = sitePackagesDir.relativize(script).toString().replace('\\', '/');
            sb.append(relPath).append(',')
                    .append(pep376Hash(scriptBytes)).append(',')
                    .append(scriptBytes.length).append('\n');
        }

        sb.append(distInfoPrefix).append("RECORD,,\n");
        tx.writeNewFile(targetDistInfo.resolve("RECORD"), sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    public static String pep376Hash(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            return "sha256=" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}