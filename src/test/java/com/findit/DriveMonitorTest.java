package com.findit;

import com.findit.engine.DriveMonitor;
import com.findit.model.FileEntry;
import com.findit.persistence.IndexStore;
import org.junit.jupiter.api.*;
import java.io.File;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DriveMonitorTest {

    private IndexStore store;

    @BeforeEach
    void setUp() throws Exception {
        File db = File.createTempFile("dm_test_", ".db");
        db.deleteOnExit();
        store = new IndexStore("jdbc:sqlite:" + db.getAbsolutePath());
    }

    @Test
    void removeRootRemovesSubtreeOnly() {
        store.save(List.of(
                new FileEntry("a.txt", "D:\\\\drive\\\\a.txt", 1, 1L, false),
                new FileEntry("b.txt", "D:\\\\drive\\\\sub\\\\b.txt", 2, 2L, false),
                new FileEntry("c.txt", "E:\\\\other\\\\c.txt", 3, 3L, false)
        ));

        DriveMonitor dm = new DriveMonitor(null, store);
        dm.removeRoot("D:\\\\drive");

        List<FileEntry> remaining = store.load();
        assertEquals(1, remaining.size());
        assertEquals("E:\\\\other\\\\c.txt", remaining.get(0).path());
        assertFalse(store.load().stream().anyMatch(e -> e.path().startsWith("D:\\\\drive")));
    }
}
