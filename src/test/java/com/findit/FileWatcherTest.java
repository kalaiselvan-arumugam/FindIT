package com.findit;

import com.findit.engine.FileWatcher;
import com.findit.model.FileEntry;
import com.findit.persistence.IndexStore;
import org.junit.jupiter.api.*;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FileWatcherTest {

    private IndexStore store;
    private FileWatcher watcher;
    private Path watchDir;
    private File tempDb;

    @BeforeEach
    void setUp() throws Exception {
        tempDb = File.createTempFile("fw_test_", ".db");
        tempDb.deleteOnExit();
        store = new IndexStore("jdbc:sqlite:" + tempDb.getAbsolutePath());
        watcher = new FileWatcher(store);
        watchDir = Files.createTempDirectory("fw_watch_");
    }

    @AfterEach
    void tearDown() throws Exception {
        watcher.stopWatching();
        if (watchDir != null) {
            Files.walk(watchDir).sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        }
        if (tempDb != null) tempDb.delete();
    }

    /** Watch events are asynchronous; poll instead of assuming a fixed delay. */
    private static boolean await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(100);
        }
        return condition.getAsBoolean();
    }

    private boolean indexed(String name) {
        return store.load().stream().anyMatch(e -> e.name().equals(name));
    }

    @Test
    void createFileIsIndexed() throws Exception {
        watcher.start(List.of(watchDir.toString()));
        Thread.sleep(300);
        Path f = watchDir.resolve("hello.txt");
        Files.writeString(f, "hi");
        assertTrue(await(() -> indexed("hello.txt")), "hello.txt should be in index");
        assertTrue(store.count() >= 1, "expected at least the new file indexed");
    }

    @Test
    void deleteFileIsRemoved() throws Exception {
        watcher.start(List.of(watchDir.toString()));
        Thread.sleep(300);
        Path f = watchDir.resolve("todelete.txt");
        Files.writeString(f, "hi");
        assertTrue(await(() -> indexed("todelete.txt")), "file should be indexed after creation");
        Files.delete(f);
        assertTrue(await(() -> !indexed("todelete.txt")), "deleted file should be removed from index");
    }

    @Test
    void deleteDirectoryRemovesSubtree() throws Exception {
        watcher.start(List.of(watchDir.toString()));
        Thread.sleep(300);
        Path sub = watchDir.resolve("subdir");
        Files.createDirectories(sub);
        Files.writeString(sub.resolve("inner.txt"), "x");
        assertTrue(await(() -> store.load().stream().anyMatch(e -> e.path().contains("inner.txt"))),
                "inner.txt should be indexed first");
        Files.walk(sub).sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
            try { Files.deleteIfExists(p); } catch (Exception ignored) {}
        });
        assertTrue(await(() -> store.load().stream().noneMatch(e -> e.path().contains("inner.txt"))),
                "files under deleted dir should be removed");
    }
}
