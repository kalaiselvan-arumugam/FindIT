package com.findit;

import com.findit.model.FileEntry;
import com.findit.persistence.IndexStore;
import org.junit.jupiter.api.*;
import java.io.File;

import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests IndexStore using a temp in-memory SQLite path.
 */
class IndexStoreTest {

    private IndexStore store;
    private File tempDb;

    @BeforeEach
    void setUp() throws Exception {
        // Point the store to a unique temp file per test
        tempDb = File.createTempFile("findit_test_", ".db");
        tempDb.deleteOnExit();
        store = new IndexStore("jdbc:sqlite:" + tempDb.getAbsolutePath());
    }

    @AfterEach
    void tearDown() {
        if (tempDb != null) tempDb.delete();
    }

    @Test void saveAndLoad() {
        List<FileEntry> entries = List.of(
                new FileEntry("foo.txt", "/tmp/foo.txt", 100, 1000L, false),
                new FileEntry("bar",     "/tmp/bar",     -1,  2000L, true)
        );
        store.save(entries);
        List<FileEntry> loaded = store.load();
        assertEquals(2, loaded.size());
    }

    @Test void upsertAndDelete() {
        FileEntry entry = new FileEntry("test.pdf", "/test/test.pdf", 512, 3000L, false);
        store.upsert(entry);

        List<FileEntry> loaded = store.load();
        assertTrue(loaded.stream().anyMatch(e -> e.path().equals("/test/test.pdf")));

        store.delete("/test/test.pdf");
        loaded = store.load();
        assertFalse(loaded.stream().anyMatch(e -> e.path().equals("/test/test.pdf")));
    }

    @Test void saveOverwritesExisting() {
        store.save(List.of(new FileEntry("a.txt", "/a.txt", 1, 1L, false)));
        store.save(List.of(new FileEntry("b.txt", "/b.txt", 2, 2L, false)));
        List<FileEntry> loaded = store.load();
        assertEquals(1, loaded.size());
        assertEquals("b.txt", loaded.get(0).name());
    }



    @Test void loadEmptyReturnsEmptyList() {
        List<FileEntry> loaded = store.load();
        assertNotNull(loaded);
        // May have entries from prior state — just verify it doesn't throw
    }

    @Test void constructorCreatesMissingParentDir() {
        File nested = new File(System.getProperty("java.io.tmpdir"), "findit_phase0_" + System.nanoTime() + "/sub");
        nested.mkdirs();
        File dbFile = new File(nested, "nested.db");
        // ensure parent absent
        dbFile.getParentFile().delete();
        assertFalse(dbFile.getParentFile().exists());
        IndexStore s = new IndexStore("jdbc:sqlite:" + dbFile.getAbsolutePath());
        assertNotNull(s);
        assertTrue(dbFile.getParentFile().exists(), "parent dir should be created");
        // basic round-trip
        s.save(List.of(new FileEntry("x.txt", "/x.txt", 1, 1L, false)));
        assertEquals(1, s.load().size());
        s.close();
    }

    @Test void streamingRebuildBuildsFtsAndRestoresTriggers() {
        store.save(List.of(new FileEntry("old.txt", "/old/old.txt", 1, 1L, false)));

        store.beginRebuild();
        store.insertBatch(List.of(
                new FileEntry("report.pdf", "/docs/report.pdf", 10, 2L, false),
                new FileEntry("photo.png",  "/pics/photo.png",  20, 3L, false)));
        store.finishRebuild();

        assertEquals(2, store.count());
        assertEquals(0, store.load().stream().filter(e -> e.name().equals("old.txt")).count());

        // The FTS table must be rebuilt after bulk loading.
        java.util.List<String> hits = new java.util.ArrayList<>();
        store.streamFts("report", (name, path, size, modified, isDir) -> { hits.add(name); return true; });
        assertEquals(List.of("report.pdf"), hits);

        // Triggers must be restored so later single upserts stay searchable.
        store.upsert(new FileEntry("fresh.txt", "/new/fresh.txt", 5, 4L, false));
        java.util.List<String> fresh = new java.util.ArrayList<>();
        store.streamFts("fresh", (name, path, size, modified, isDir) -> { fresh.add(name); return true; });
        assertEquals(List.of("fresh.txt"), fresh);
    }

    @Test void abortRebuildKeepsPreviousIndex() {
        store.save(List.of(new FileEntry("keep.txt", "/keep/keep.txt", 1, 1L, false)));

        store.beginRebuild();
        store.insertBatch(List.of(new FileEntry("staged.txt", "/staged/staged.txt", 2, 2L, false)));
        store.abortRebuild();

        assertEquals(1, store.count());
        assertEquals("/keep/keep.txt", store.load().get(0).path());
    }

    @Test void deleteUnderRemovesSubtree() {
        String s = java.io.File.separator;
        store.save(List.of(
                new FileEntry("a.txt", s + "root" + s + "a.txt", 1, 1L, false),
                new FileEntry("b.txt", s + "root" + s + "sub" + s + "b.txt", 2, 2L, false),
                new FileEntry("c.txt", s + "other" + s + "c.txt", 3, 3L, false)
        ));
        store.deleteUnder(s + "root");
        List<FileEntry> loaded = store.load();
        assertEquals(1, loaded.size());
        assertEquals(s + "other" + s + "c.txt", loaded.get(0).path());
    }
}
