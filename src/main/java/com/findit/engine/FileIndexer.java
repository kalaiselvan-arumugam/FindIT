package com.findit.engine;

import com.findit.model.FileEntry;
import com.findit.persistence.IndexStore;
import com.findit.util.Settings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public class FileIndexer {

    private static final Logger LOG = LoggerFactory.getLogger(FileIndexer.class);
    private static final int PROGRESS_INTERVAL = 10_000;
    /** Entries handed to SQLite per write; bounds heap use during a full scan. */
    private static final int BATCH_SIZE = 20_000;

    private final IndexStore indexStore;
    private FileWatcher fileWatcher;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "findit-indexer");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean indexing = new AtomicBoolean(false);
    private Future<?> currentTask;

    private Consumer<Long> progressListener;
    private Consumer<String> dirListener;
    private Runnable doneListener;

    public FileIndexer(IndexStore indexStore) {
        this.indexStore = indexStore;
    }

    public void setFileWatcher(FileWatcher watcher) { this.fileWatcher = watcher; }
    public void onProgress(Consumer<Long> cb) { this.progressListener = cb; }
    public void onDirScanned(Consumer<String> cb) { this.dirListener = cb; }
    public void onDone(Runnable listener) { this.doneListener = listener; }
    public boolean isIndexing() { return indexing.get(); }

    public void reindex() {
        if (currentTask != null) currentTask.cancel(true);
        currentTask = executor.submit(this::doIndex);
    }

    private void doIndex() {
        indexing.set(true);
        long started = System.currentTimeMillis();
        LOG.info("Starting full indexing...");

        indexStore.beginRebuild();

        final List<FileEntry> batch = new ArrayList<>(BATCH_SIZE);
        final AtomicLong count = new AtomicLong();
        final long[] lastProgress = {0L};
        final List<String> excludePaths = parseExcludes();

        // Flushes the bounded batch into the open rebuild transaction.
        final Runnable flush = () -> {
            if (batch.isEmpty()) return;
            indexStore.insertBatch(batch);
            batch.clear();
            long n = count.get();
            if (n - lastProgress[0] >= PROGRESS_INTERVAL) {
                lastProgress[0] = n;
                if (progressListener != null) progressListener.accept(n);
            }
        };

        for (String rootPath : DriveMonitor.detectAllRoots()) {
            if (Thread.currentThread().isInterrupted()) break;
            Path root = Path.of(rootPath);
            try {
                final long[] lastDirUpdate = {0L};
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (Thread.currentThread().isInterrupted()) return FileVisitResult.TERMINATE;
                        String abs = dir.toAbsolutePath().toString();
                        for (String ex : excludePaths) {
                            if (abs.equals(ex) || abs.startsWith(ex + File.separator)) return FileVisitResult.SKIP_SUBTREE;
                        }
                        batch.add(new FileEntry(
                                dir.getFileName() != null ? dir.getFileName().toString() : abs,
                                abs, -1L, attrs.lastModifiedTime().toMillis(), true));
                        count.incrementAndGet();
                        if (batch.size() >= BATCH_SIZE) flush.run();
                        if (dirListener != null) {
                            long now = System.currentTimeMillis();
                            if (now - lastDirUpdate[0] > 100) {
                                dirListener.accept(abs);
                                lastDirUpdate[0] = now;
                            }
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        if (Thread.currentThread().isInterrupted()) return FileVisitResult.TERMINATE;
                        batch.add(new FileEntry(
                                file.getFileName().toString(),
                                file.toAbsolutePath().toString(),
                                attrs.size(),
                                attrs.lastModifiedTime().toMillis(),
                                false));
                        count.incrementAndGet();
                        if (batch.size() >= BATCH_SIZE) flush.run();
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (Exception e) {
                LOG.error("Error walking root {}: {}", root, e.getMessage(), e);
            }
            flush.run();
        }

        if (Thread.currentThread().isInterrupted()) {
            indexStore.abortRebuild();
            indexing.set(false);
            LOG.info("Indexing cancelled after {} entries", count.get());
            return;
        }

        flush.run();
        indexStore.finishRebuild();
        indexing.set(false);

        long total = indexStore.count();
        LOG.info("Indexing complete: {} entries in {} ms", total, System.currentTimeMillis() - started);

        if (Settings.get().watcherEnabled() && fileWatcher != null) {
            fileWatcher.reload(DriveMonitor.detectAllRoots());
        }

        if (doneListener != null) doneListener.run();
    }

    public void indexRoot(Path root) {
        executor.submit(() -> doIndexSingleRoot(root));
    }

    private void doIndexSingleRoot(Path root) {
        LOG.info("Incremental index of new root: {}", root);
        final List<String> excludePaths = parseExcludes();
        final AtomicLong count = new AtomicLong();
        final List<FileEntry> batch = new ArrayList<>(4096);
        final long[] lastDirUpdate = {System.currentTimeMillis()};

        final Runnable flush = () -> {
            if (batch.isEmpty()) return;
            indexStore.upsertBatch(batch);
            batch.clear();
        };

        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (Thread.currentThread().isInterrupted()) return FileVisitResult.TERMINATE;
                    String abs = dir.toAbsolutePath().toString();
                    for (String ex : excludePaths) {
                        if (abs.equals(ex) || abs.startsWith(ex + File.separator)) return FileVisitResult.SKIP_SUBTREE;
                    }
                    batch.add(new FileEntry(
                            dir.getFileName() != null ? dir.getFileName().toString() : abs,
                            abs, -1L, attrs.lastModifiedTime().toMillis(), true));
                    count.incrementAndGet();
                    if (batch.size() >= 4096) flush.run();
                    if (dirListener != null) {
                        long now = System.currentTimeMillis();
                        if (now - lastDirUpdate[0] > 100) {
                            dirListener.accept(abs);
                            lastDirUpdate[0] = now;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (Thread.currentThread().isInterrupted()) return FileVisitResult.TERMINATE;
                    batch.add(new FileEntry(file.getFileName().toString(),
                            file.toAbsolutePath().toString(),
                            attrs.size(), attrs.lastModifiedTime().toMillis(), false));
                    count.incrementAndGet();
                    if (batch.size() >= 4096) flush.run();
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            LOG.warn("Error walking new root {}: {}", root, e.getMessage());
        }
        flush.run();
        LOG.info("Incremental index done: {} new entries from {}", count.get(), root);
        if (fileWatcher != null && Settings.get().watcherEnabled()) {
            fileWatcher.reload(DriveMonitor.detectAllRoots());
        }
        if (doneListener != null) doneListener.run();
    }

    private List<String> parseExcludes() {
        String raw = Settings.get().excludePaths();
        List<String> list = new ArrayList<>();
        if (raw != null && !raw.isBlank()) {
            for (String p : raw.split(",")) {
                String t = p.trim();
                if (!t.isEmpty()) list.add(t);
            }
        }
        return list;
    }
}
