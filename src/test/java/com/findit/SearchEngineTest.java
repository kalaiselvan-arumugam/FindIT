package com.findit;

import com.findit.engine.SearchEngine;
import com.findit.model.FileEntry;
import com.findit.persistence.IndexStore;
import org.junit.jupiter.api.*;
import java.io.File;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SearchEngineTest {

    private IndexStore store;
    private SearchEngine engine;
    private File tempDb;

    @BeforeEach
    void setUp() throws Exception {
        tempDb = File.createTempFile("se_test_", ".db");
        tempDb.deleteOnExit();
        store = new IndexStore("jdbc:sqlite:" + tempDb.getAbsolutePath());
        engine = new SearchEngine(store);
        store.save(List.of(
                new FileEntry("report.pdf",    "/docs/report.pdf",    1024, System.currentTimeMillis(), false),
                new FileEntry("budget.xlsx",   "/docs/budget.xlsx",   2048, System.currentTimeMillis(), false),
                new FileEntry("temp_file.txt", "/tmp/temp_file.txt",  512,  System.currentTimeMillis(), false),
                new FileEntry("image.jpg",     "/photos/image.jpg",   8192, System.currentTimeMillis(), false),
                new FileEntry("logo.png",      "/photos/logo.png",    4096, System.currentTimeMillis(), false),
                new FileEntry("src",           "/projects/src",       -1,   System.currentTimeMillis(), true)
        ));
    }

    @AfterEach
    void tearDown() {
        if (tempDb != null) tempDb.delete();
    }

    private List<FileEntry> searchSync(String q, boolean matchCase, boolean wholeWord, boolean matchPath, boolean regex) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<List<FileEntry>> result = new AtomicReference<>();
        engine.search(q, matchCase, wholeWord, matchPath, regex, 100_000, (found, duration) -> {
            result.set(found);
            latch.countDown();
        });
        assertTrue(latch.await(10, TimeUnit.SECONDS), "Search timed out");
        return result.get();
    }

    @Test void containsSearch() throws Exception {
        var r = searchSync("report", false, false, false, false);
        assertEquals(1, r.size());
        assertEquals("report.pdf", r.get(0).name());
    }
    @Test void andSearch() throws Exception {
        var r = searchSync("image jpg", false, false, false, false);
        assertEquals(1, r.size());
    }
    @Test void orSearch() throws Exception {
        var r = searchSync(".jpg | .png", false, false, false, false);
        assertEquals(2, r.size());
    }
    @Test void notSearch() throws Exception {
        var r = searchSync("!temp", false, false, false, false);
        assertFalse(r.stream().anyMatch(e -> e.name().contains("temp")));
    }
    @Test void wildcardSearch() throws Exception {
        var r = searchSync("*.pdf", false, false, false, false);
        assertEquals(1, r.size());
        assertEquals("report.pdf", r.get(0).name());
    }
    @Test void regexSearch() throws Exception {
        var r = searchSync("re:.*\\.xlsx$", false, false, false, false);
        assertEquals(1, r.size());
        assertEquals("budget.xlsx", r.get(0).name());
    }
    @Test void extSearch() throws Exception {
        var r1 = searchSync("ext:pdf", false, false, false, false);
        assertEquals(1, r1.size());
        assertEquals("report.pdf", r1.get(0).name());

        var r2 = searchSync("ext:.xlsx", false, false, false, false);
        assertEquals(1, r2.size());
        assertEquals("budget.xlsx", r2.get(0).name());
    }
    @Test void multiExtSearch() throws Exception {
        var r = searchSync("ext:pdf,xlsx,jpg", false, false, false, false);
        assertEquals(3, r.size());
    }
    @Test void sizeSearch() throws Exception {
        var r1 = searchSync("size:>1kb", false, false, false, false);
        assertEquals(4, r1.size());

        var r2 = searchSync("size:<2kb", false, false, false, false);
        assertEquals(3, r2.size());
    }
    @Test void pathPrefixSearch() throws Exception {
        var r = searchSync("path:docs", false, false, false, false);
        assertEquals(2, r.size());
    }
    @Test void caseInsensitiveByDefault() throws Exception {
        var r = searchSync("REPORT", false, false, false, false);
        assertEquals(1, r.size());
    }
    @Test void caseSensitiveMiss() throws Exception {
        var r = searchSync("REPORT", true, false, false, false);
        assertEquals(0, r.size());
    }
    @Test void pathSearch() throws Exception {
        var r = searchSync("tmp", false, false, true, false);
        assertEquals(1, r.size());
    }
    @Test void shortQueryStillFindsSubstrings() throws Exception {
        // Below the trigram minimum these go through the SQL LIKE prefilter.
        var r = searchSync("mp", false, false, false, false);
        assertEquals(1, r.size());
        assertEquals("temp_file.txt", r.get(0).name());

        var byPath = searchSync("ph", false, false, true, false);
        assertEquals(2, byPath.size());
    }

    @Test void emptyQueryReturnsEmpty() throws Exception {
        var r = searchSync("", false, false, false, false);
        assertTrue(r.isEmpty());
    }
    @Test void malformedSizeDoesNotCrash() throws Exception {
        var r = searchSync("size:abc", false, false, false, false);
        assertNotNull(r);
    }
    @Test void malformedSizeWithUnits() throws Exception {
        var r = searchSync("size:>5zz", false, false, false, false);
        assertNotNull(r);
    }
    @Test void pathFilterWithNoMatch() throws Exception {
        var r = searchSync("path:/no/such/dir", false, false, false, false);
        assertEquals(0, r.size());
    }
    @Test void extFilterUnknownExt() throws Exception {
        var r = searchSync("ext:zzzz", false, false, false, false);
        assertEquals(0, r.size());
    }
    @Test void excludeAllReturnsEmpty() throws Exception {
        var r = searchSync("!report !budget !temp_file !image !logo !src", false, false, false, false);
        assertTrue(r.isEmpty());
    }
    @Test void pipeOnlyReturnsEmpty() throws Exception {
        var r = searchSync("|", false, false, false, false);
        assertTrue(r.isEmpty());
    }

    @Test void performanceMillion() throws Exception {
        File db = File.createTempFile("perf_", ".db");
        db.deleteOnExit();
        IndexStore bigStore = new IndexStore("jdbc:sqlite:" + db.getAbsolutePath());
        java.util.List<FileEntry> entries = new java.util.ArrayList<>(1_000_000);
        for (int i = 0; i < 1_000_000; i++) {
            entries.add(new FileEntry("file_" + i + ".txt", "/path/to/file_" + i + ".txt", i, System.currentTimeMillis(), false));
        }
        bigStore.save(entries);
        SearchEngine bigEngine = new SearchEngine(bigStore);
        long start = System.currentTimeMillis();
        CountDownLatch latch = new CountDownLatch(1);
        bigEngine.search("file_500000", false, false, false, false, 100_000, (r, d) -> latch.countDown());
        assertTrue(latch.await(30, TimeUnit.SECONDS));
        long elapsed = System.currentTimeMillis() - start;
        System.out.println("BENCH_ELAPSED_MS=" + elapsed);
        assertTrue(elapsed < 10000, "Search over 1M entries took " + elapsed + "ms (expected <10000ms)");
        bigStore.close();
    }
}
