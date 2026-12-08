package com.findit.engine;

import com.findit.persistence.IndexStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

public class DriveMonitor {

    private static final Logger LOG = LoggerFactory.getLogger(DriveMonitor.class);
    private static final int POLL_SECONDS = 5;

    private final FileIndexer fileIndexer;
    private final IndexStore indexStore;

    private final Set<String> knownRoots = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "findit-drive-monitor");
        t.setDaemon(true);
        return t;
    });

    public DriveMonitor(FileIndexer fileIndexer, IndexStore indexStore) {
        this.fileIndexer = fileIndexer;
        this.indexStore = indexStore;
    }

    public static List<String> detectAllRoots() {
        List<String> roots = new ArrayList<>();
        for (File f : File.listRoots()) {
            if (f.exists() && f.canRead()) roots.add(f.getAbsolutePath());
        }
        if (!isWindows()) {
            addChildren(roots, "/media");
            addChildren(roots, "/mnt");
            addChildren(roots, "/Volumes");
        }
        return roots;
    }

    public void start() {
        knownRoots.addAll(detectAllRoots());
        LOG.info("DriveMonitor started — tracking {} roots", knownRoots.size());
        scheduler.scheduleWithFixedDelay(this::poll, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS);
    }

    public void stop() { scheduler.shutdownNow(); }

    public void removeRoot(String rootPath) { removeRootFromIndex(rootPath); }

    private void poll() {
        List<String> current = detectAllRoots();

        for (String root : current) {
            if (knownRoots.add(root)) {
                LOG.info("New drive detected: {}", root);
                if (fileIndexer != null) fileIndexer.indexRoot(Path.of(root));
            }
        }

        Set<String> removed = new HashSet<>(knownRoots);
        removed.removeAll(current);
        for (String root : removed) {
            knownRoots.remove(root);
            LOG.info("Drive removed: {}", root);
            removeRootFromIndex(root);
        }
    }

    private void removeRootFromIndex(String rootPath) {
        // IndexStore handles prefix deletion
        if (indexStore != null) indexStore.deleteUnder(rootPath);
        LOG.info("Removed entries for drive {}", rootPath);
    }

    private static void addChildren(List<String> roots, String base) {
        File dir = new File(base);
        if (!dir.isDirectory()) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String abs = k.getAbsolutePath();
            if (k.isDirectory() && k.canRead() && !roots.contains(abs)) roots.add(abs);
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("windows");
    }
}