package com.findit.engine;

import com.findit.model.FileEntry;
import com.findit.persistence.IndexStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;

import static java.nio.file.StandardWatchEventKinds.*;

public class FileWatcher {

    private static final Logger LOG = LoggerFactory.getLogger(FileWatcher.class);
    private static final long BATCH_MS = 200;

    private final IndexStore indexStore;
    private FileIndexer fileIndexer;

    private WatchService watchService;
    private final Map<WatchKey, Path> watchedKeys = new ConcurrentHashMap<>();
    private Thread watchThread;
    private final List<Runnable> eventListeners = new CopyOnWriteArrayList<>();

    public FileWatcher(IndexStore indexStore) {
        this.indexStore = indexStore;
    }

    public void setIndexer(FileIndexer indexer) { this.fileIndexer = indexer; }
    public void addListener(Runnable listener) { eventListeners.add(listener); }

    private ScheduledExecutorService macLinuxScheduler;

    public void start(List<String> dirPaths) {
        stopInternal();
        try {
            watchService = FileSystems.getDefault().newWatchService();
        } catch (IOException e) {
            LOG.error("Cannot create WatchService", e);
            return;
        }
        watchedKeys.clear();

        List<String> rootsOnly = resolveWatchRoots(dirPaths);

        watchThread = new Thread(() -> {
            for (String root : rootsOnly) {
                String trimmed = root.trim();
                if (!trimmed.isEmpty()) registerPath(Path.of(trimmed));
            }
            LOG.info("FileWatcher: registered {} root paths", watchedKeys.size());
            watchLoop();
        }, "findit-watcher");
        watchThread.setDaemon(true);
        watchThread.start();

        boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");
        if (!isWindows) {
            LOG.info("FileWatcher: Non-Windows OS detected. Starting scheduled background re-indexing every 5 minutes.");
            macLinuxScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "findit-maclinux-scheduler");
                t.setDaemon(true);
                return t;
            });
            macLinuxScheduler.scheduleWithFixedDelay(() -> {
                LOG.info("Scheduled indexing trigger for Mac/Linux.");
                if (fileIndexer != null) fileIndexer.reindex();
            }, 5, 5, TimeUnit.MINUTES);
        }
    }

    public void reload(List<String> dirPaths) { start(dirPaths); }

    public void stopWatching() { stopInternal(); }

    private List<String> resolveWatchRoots(List<String> allDirPaths) {
        String configured = com.findit.util.Settings.get().indexRoots();
        if (configured != null && !configured.isBlank()) {
            List<String> roots = new ArrayList<>();
            for (String r : configured.split(",")) {
                String trimmed = r.trim();
                if (!trimmed.isEmpty()) roots.add(trimmed);
            }
            if (!roots.isEmpty()) {
                LOG.info("FileWatcher: using {} configured index roots", roots.size());
                return roots;
            }
        }
        List<String> driveRoots = com.findit.engine.DriveMonitor.detectAllRoots();
        if (!driveRoots.isEmpty()) {
            LOG.info("FileWatcher: using {} auto-detected drive roots", driveRoots.size());
            return driveRoots;
        }
        List<String> sorted = new ArrayList<>(allDirPaths);
        java.util.Collections.sort(sorted);
        List<String> roots = new ArrayList<>();
        for (String candidate : sorted) {
            boolean hasParent = roots.stream().anyMatch(r -> candidate.startsWith(r));
            if (!hasParent) roots.add(candidate);
        }
        LOG.info("FileWatcher: reduced {} dirs to {} top-level roots", allDirPaths.size(), roots.size());
        return roots;
    }

    private void stopInternal() {
        if (watchThread != null) watchThread.interrupt();
        if (watchService != null) {
            try { watchService.close(); } catch (IOException ignored) {}
        }
        if (macLinuxScheduler != null) {
            macLinuxScheduler.shutdownNow();
            macLinuxScheduler = null;
        }
    }

    private void registerPath(Path dir) {
        if (!Files.isDirectory(dir)) return;
        try {
            WatchKey key;
            if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
                key = dir.register(watchService,
                        new WatchEvent.Kind[]{ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY},
                        com.sun.nio.file.ExtendedWatchEventModifier.FILE_TREE);
            } else {
                key = dir.register(watchService, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY);
            }
            watchedKeys.put(key, dir);
        } catch (IOException e) {
            LOG.debug("Cannot watch {}: {}", dir, e.getMessage());
        } catch (UnsupportedOperationException e) {
            try {
                WatchKey key = dir.register(watchService, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY);
                watchedKeys.put(key, dir);
            } catch (IOException ex) {
                LOG.debug("Cannot watch (fallback) {}: {}", dir, ex.getMessage());
            }
        }
    }

    private void watchLoop() {
        LOG.info("FileWatcher loop started");
        while (!Thread.currentThread().isInterrupted()) {
            List<Runnable> batch = new ArrayList<>();
            boolean overflow = false;
            long deadline = System.currentTimeMillis() + BATCH_MS;

            while (System.currentTimeMillis() < deadline) {
                WatchKey key;
                try {
                    long remaining = deadline - System.currentTimeMillis();
                    key = watchService.poll(Math.max(1, remaining), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (ClosedWatchServiceException e) {
                    return;
                }
                if (key == null) break;

                Path dir = watchedKeys.get(key);
                if (dir == null) { key.reset(); continue; }

                for (WatchEvent<?> event : key.pollEvents()) {
                    WatchEvent.Kind<?> kind = event.kind();

                    if (kind == OVERFLOW) {
                        LOG.warn("WatchService overflow — triggering full re-index");
                        if (fileIndexer != null) fileIndexer.reindex();
                        key.reset();
                        overflow = true;
                        break;
                    }

                    @SuppressWarnings("unchecked")
                    WatchEvent<Path> ev = (WatchEvent<Path>) event;
                    Path child = dir.resolve(ev.context());

                    if (kind == ENTRY_CREATE)      batch.add(() -> handleCreate(child));
                    else if (kind == ENTRY_DELETE) batch.add(() -> handleDelete(child));
                    else if (kind == ENTRY_MODIFY) batch.add(() -> handleModify(child));
                }
                key.reset();
            }

            if (!overflow && !batch.isEmpty()) {
                batch.forEach(Runnable::run);
                eventListeners.forEach(Runnable::run);
            }
        }
    }

    private void handleCreate(Path path) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
            FileEntry entry = new FileEntry(
                    path.getFileName().toString(),
                    path.toAbsolutePath().toString(),
                    attrs.isDirectory() ? -1L : attrs.size(),
                    attrs.lastModifiedTime().toMillis(),
                    attrs.isDirectory());
            indexStore.upsert(entry);

            if (attrs.isDirectory()) {
                registerPath(path);
                try {
                    Files.walkFileTree(path, new SimpleFileVisitor<>() {
                        @Override public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                            registerPath(d);
                            FileEntry de = new FileEntry(d.getFileName() != null ? d.getFileName().toString() : d.toString(),
                                    d.toAbsolutePath().toString(), -1L, a.lastModifiedTime().toMillis(), true);
                            indexStore.upsert(de);
                            return FileVisitResult.CONTINUE;
                        }
                        @Override public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                            FileEntry fe = new FileEntry(f.getFileName().toString(),
                                    f.toAbsolutePath().toString(), a.size(), a.lastModifiedTime().toMillis(), false);
                            indexStore.upsert(fe);
                            return FileVisitResult.CONTINUE;
                        }
                        @Override public FileVisitResult visitFileFailed(Path f, IOException e) { return FileVisitResult.CONTINUE; }
                    });
                } catch (IOException e) { LOG.debug("Cannot walk new dir {}: {}", path, e.getMessage()); }
            }
        } catch (IOException e) {
            LOG.debug("handleCreate error for {}: {}", path, e.getMessage());
        }
    }

    private void handleDelete(Path path) {
        String absPath = path.toAbsolutePath().toString();
        indexStore.deleteUnder(absPath);
    }

    private void handleModify(Path path) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
            FileEntry entry = new FileEntry(
                    path.getFileName().toString(),
                    path.toAbsolutePath().toString(),
                    attrs.isDirectory() ? -1L : attrs.size(),
                    attrs.lastModifiedTime().toMillis(),
                    attrs.isDirectory());
            indexStore.upsert(entry);
        } catch (IOException e) {
            LOG.debug("handleModify error for {}: {}", path, e.getMessage());
        }
    }
}