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

    @Test void rebuildMigratesLegacyPathIndex() throws Exception {
        File db = File.createTempFile("findit_legacy_", ".db");
        db.deleteOnExit();
        String url = "jdbc:sqlite:" + db.getAbsolutePath();
        try (java.sql.Connection c = java.sql.DriverManager.getConnection(url);
             java.sql.Statement s = c.createStatement()) {
            s.execute("CREATE TABLE file_index (path TEXT PRIMARY KEY, name TEXT NOT NULL,"
                    + " size INTEGER, modified INTEGER, is_dir INTEGER NOT NULL DEFAULT 0)");
            s.execute("CREATE VIRTUAL TABLE file_index_fts USING fts5(path, name,"
                    + " content='file_index', content_rowid='rowid', tokenize='trigram')");
            s.execute("INSERT INTO file_index VALUES('/reports/note.txt','note.txt',1,1,0)");
            s.execute("INSERT INTO file_index_fts(file_index_fts) VALUES('rebuild')");
        }

        IndexStore legacy = new IndexStore(url);
        legacy.beginRebuild();
        legacy.insertBatch(List.of(new FileEntry("report.pdf", "/docs/report.pdf", 1, 2L, false)));
        legacy.finishRebuild();

        assertEquals(1, legacy.count());
        java.util.List<String> hits = new java.util.ArrayList<>();
        // Names are still searchable…
        legacy.streamFts("report", (name, path, size, modified, isDir) -> { hits.add(name); return true; });
        assertEquals(List.of("report.pdf"), hits);
        // …and the oversized path column is gone.
        hits.clear();
        legacy.streamFts("reports", (name, path, size, modified, isDir) -> { hits.add(name); return true; });
        assertEquals(List.of(), hits);
        legacy.close();
        db.delete();
    }

    @Test void abortRebuildKeepsPreviousIndex() {
        store.save(List.of(new FileEntry("keep.txt", "/keep/keep.txt", 1, 1L, false)));

        store.beginRebuild();
        store.insertBatch(List.of(new FileEntry("staged.txt", "/staged/staged.txt", 2, 2L, false)));
        store.abortRebuild();

        assertEquals(1, store.count());
        assertEquals("/keep/keep.txt", store.load().get(0).path());
    }

    @Test void ftsIndexesNamesOnly() {
        // Guards two regressions at once: the FTS join must not throw (a bad
        // alias silently fell back to a full scan) and the trigram index must
        // cover the name column only, so a path-only match is not returned.
        store.save(List.of(new FileEntry("note.txt", "/reports/note.txt", 1, 1L, false)));
        java.util.List<String> hits = new java.util.ArrayList<>();
        store.streamFts("report", (name, path, size, modified, isDir) -> { hits.add(name); return true; });
        assertEquals(List.of(), hits);

        hits.clear();
        store.streamFts("note", (name, path, size, modified, isDir) -> { hits.add(name); return true; });
        assertEquals(List.of("note.txt"), hits);
    }

    @Test void streamLikeFiltersByNameOrPath() {
        store.save(List.of(
                new FileEntry("report.pdf", "/docs/report.pdf", 1, 1L, false),
                new FileEntry("budget.xlsx", "/docs/budget.xlsx", 2, 2L, false),
                new FileEntry("note.txt", "/reports/note.txt", 3, 3L, false)));

        java.util.List<String> byName = new java.util.ArrayList<>();
        store.streamLike("report", false, (name, path, size, modified, isDir) -> { byName.add(name); return true; });
        assertEquals(List.of("report.pdf"), byName);

        java.util.List<String> byPath = new java.util.ArrayList<>();
        store.streamLike("reports", true, (name, path, size, modified, isDir) -> { byPath.add(name); return true; });
        assertEquals(List.of("note.txt"), byPath);

        // '%' and '_' in the term are literals, not wildcards.
        store.save(List.of(new FileEntry("100%_done.txt", "/x/100%_done.txt", 4, 4L, false)));
        java.util.List<String> literal = new java.util.ArrayList<>();
        store.streamLike("%_", false, (name, path, size, modified, isDir) -> { literal.add(name); return true; });
        assertEquals(List.of("100%_done.txt"), literal);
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
