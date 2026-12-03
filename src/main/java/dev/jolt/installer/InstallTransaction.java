package dev.jolt.installer;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;

public final class InstallTransaction implements AutoCloseable {

    private final ConcurrentLinkedDeque<Path> createdFiles = new ConcurrentLinkedDeque<>();
    private final ConcurrentLinkedDeque<Path> createdDirs = new ConcurrentLinkedDeque<>();
    private final AtomicInteger fileCount = new AtomicInteger(0);
    private final Set<Path> knownDirs = ConcurrentHashMap.newKeySet(512);
    private volatile boolean committed = false;
    private volatile boolean hardlinkSupported = true;
    private volatile Boolean cachedSameRoot = null;

    public void ensureDirectory(Path dir) throws IOException {
        if (dir == null || knownDirs.contains(dir)) {
            return; // Already verified or created in this transaction: 0 syscalls!
        }
        if (Files.isDirectory(dir)) {
            knownDirs.add(dir);
            return;
        }

        Path parent = dir.getParent();
        if (parent != null) {
            ensureDirectory(parent);
        }
        try {
            Files.createDirectory(dir);
            createdDirs.addLast(dir);
        } catch (FileAlreadyExistsException ignored) {
        } catch (IOException e) {
            if (!Files.isDirectory(dir)) throw e;
        }
        knownDirs.add(dir);
    }

    public void linkOrCopyFile(Path sourceInCache, Path targetInVenv) throws IOException {
        ensureDirectory(targetInVenv.getParent());
        linkOrCopyFileFast(sourceInCache, targetInVenv);
    }

    /**
     * Fast path used when the parent directory was already created during the tree walk.
     */
    public void linkOrCopyFileFast(Path sourceInCache, Path targetInVenv) throws IOException {
        if (hardlinkSupported && checkSameRoot(sourceInCache, targetInVenv)) {
            try {
                Files.createLink(targetInVenv, sourceInCache);
                createdFiles.addLast(targetInVenv);
                fileCount.incrementAndGet();
                return;
            } catch (FileAlreadyExistsException existsEx) {
                Files.deleteIfExists(targetInVenv);
                try {
                    Files.createLink(targetInVenv, sourceInCache);
                    createdFiles.addLast(targetInVenv);
                    fileCount.incrementAndGet();
                    return;
                } catch (IOException retryEx) {
                    hardlinkSupported = false;
                }
            } catch (UnsupportedOperationException | IOException ex) {
                hardlinkSupported = false;
            }
        }

        Files.copy(sourceInCache, targetInVenv, StandardCopyOption.REPLACE_EXISTING);
        createdFiles.addLast(targetInVenv);
        fileCount.incrementAndGet();
    }

    private boolean checkSameRoot(Path a, Path b) {
        Boolean same = this.cachedSameRoot;
        if (same != null) return same;
        Path rootA = a.toAbsolutePath().getRoot();
        Path rootB = b.toAbsolutePath().getRoot();
        boolean res = (rootA != null && rootA.equals(rootB));
        this.cachedSameRoot = res;
        return res;
    }

    public void writeNewFile(Path targetInVenv, byte[] content) throws IOException {
        ensureDirectory(targetInVenv.getParent());
        Files.write(targetInVenv, content,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        createdFiles.addLast(targetInVenv);
        fileCount.incrementAndGet();
    }

    public void commit() {
        this.committed = true;
    }

    public void rollback() {
        if (committed) return;
        for (Iterator<Path> it = createdFiles.descendingIterator(); it.hasNext(); ) {
            try { Files.deleteIfExists(it.next()); } catch (IOException ignored) {}
        }
        for (Iterator<Path> it = createdDirs.descendingIterator(); it.hasNext(); ) {
            try { Files.deleteIfExists(it.next()); } catch (IOException ignored) {}
        }
    }

    public int installedFileCount() {
        return fileCount.get();
    }

    @Override
    public void close() {
        if (!committed) rollback();
    }
}