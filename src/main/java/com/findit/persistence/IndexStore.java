package com.findit.persistence;

import com.findit.model.FileEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * SQLite-backed persistence for the file index.
 * Database location: ~/.findit/index.db
 *
 * <p>Search is performed directly against SQLite (including an FTS5 trigram
 * index) so the whole index does not need to be loaded into RAM.
 */
public class IndexStore {

    private static final Logger LOG = LoggerFactory.getLogger(IndexStore.class);
    private static final String DB_DIR  = System.getProperty("user.home") + File.separator + ".findit";
    private static final String DB_PATH = DB_DIR + File.separator + "index.db";
    private static final String JDBC_URL = "jdbc:sqlite:" + DB_PATH;

    private static final String DDL = """
            CREATE TABLE IF NOT EXISTS file_index (
                path     TEXT PRIMARY KEY,
                name     TEXT NOT NULL,
                size     INTEGER,
                modified INTEGER,
                is_dir   INTEGER NOT NULL DEFAULT 0
            );
            CREATE INDEX IF NOT EXISTS idx_name ON file_index(name COLLATE NOCASE);
            CREATE VIRTUAL TABLE IF NOT EXISTS file_index_fts USING fts5(
                path, name, content='file_index', content_rowid='rowid', tokenize='trigram');
            """;

    private static final String TRIGGERS = """
            CREATE TRIGGER IF NOT EXISTS file_index_ai AFTER INSERT ON file_index BEGIN
              INSERT INTO file_index_fts(rowid, path, name) VALUES (new.rowid, new.path, new.name);
            END;
            CREATE TRIGGER IF NOT EXISTS file_index_ad AFTER DELETE ON file_index BEGIN
              INSERT INTO file_index_fts(file_index_fts, rowid, path, name) VALUES ('delete', old.rowid, old.path, old.name);
            END;
            CREATE TRIGGER IF NOT EXISTS file_index_au AFTER UPDATE ON file_index BEGIN
              INSERT INTO file_index_fts(file_index_fts, rowid, path, name) VALUES ('delete', old.rowid, old.path, old.name);
              INSERT INTO file_index_fts(rowid, path, name) VALUES (new.rowid, new.path, new.name);
            END;
            """;

    /** Single shared connection — all methods synchronize on this. */
    private final Connection conn;

    /** True while a streaming full rebuild holds an open write transaction. */
    private boolean bulkMode;
    private PreparedStatement bulkStatement;

    public IndexStore() {
        this(JDBC_URL);
    }

    /** Public constructor for unit testing with a temp DB. */
    public IndexStore(String jdbcUrl) {
        if (jdbcUrl != null && jdbcUrl.startsWith("jdbc:sqlite:") && !jdbcUrl.contains(":memory:")) {
            String path = jdbcUrl.substring("jdbc:sqlite:".length());
            File parent = new File(path).getParentFile();
            if (parent != null) parent.mkdirs();
        }

        Connection c = null;
        try {
            Class.forName("org.sqlite.JDBC");
            c = DriverManager.getConnection(jdbcUrl);
            try (Statement s = c.createStatement()) {
                s.execute("PRAGMA journal_mode=WAL");
                s.execute("PRAGMA synchronous=NORMAL");
                s.execute("PRAGMA cache_size=-65536");
                s.execute("PRAGMA temp_store=MEMORY");
                s.execute("PRAGMA mmap_size=268435456");
                for (String stmt : DDL.split(";")) {
                    String sql = stmt.trim();
                    if (!sql.isEmpty()) s.execute(sql);
                }
                createTriggers(s);
            }
        } catch (Exception e) {
            LOG.error("Failed to initialize SQLite", e);
        }
        this.conn = c;
    }

    /** Functional visitor for streaming rows; return false to stop. */
    @FunctionalInterface
    public interface EntryVisitor {
        boolean visit(String name, String path, long size, long modified, boolean isDir);
    }

    // ── Load all rows ─────────────────────────────────────────────────────────

    public synchronized List<FileEntry> load() {
        List<FileEntry> list = new ArrayList<>();
        if (conn == null) return list;
        String sql = "SELECT path, name, size, modified, is_dir FROM file_index";
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(new FileEntry(
                        rs.getString("name"),
                        rs.getString("path"),
                        rs.getLong("size"),
                        rs.getLong("modified"),
                        rs.getInt("is_dir") != 0));
            }
        } catch (SQLException e) {
            LOG.error("Failed to load index from SQLite", e);
        }
        return list;
    }

    public synchronized long count() {
        if (conn == null) return 0;
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM file_index")) {
            if (rs.next()) return rs.getLong(1);
        } catch (SQLException e) {
            LOG.error("count failed", e);
        }
        return 0;
    }

    public synchronized void clear() {
        if (conn == null) return;
        try (Statement s = conn.createStatement()) {
            s.execute("DELETE FROM file_index");
        } catch (SQLException e) {
            LOG.error("clear failed", e);
        }
    }

    // ── Bulk save ─────────────────────────────────────────────────────────────

    public synchronized void save(List<FileEntry> entries) {
        if (conn == null) return;
        String sql = "INSERT OR REPLACE INTO file_index(path,name,size,modified,is_dir) VALUES(?,?,?,?,?)";
        try {
            conn.setAutoCommit(false);
            try (Statement st = conn.createStatement()) {
                st.execute("DELETE FROM file_index");
            }
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int batch = 0;
                for (FileEntry e : entries) {
                    ps.setString(1, e.path());
                    ps.setString(2, e.name());
                    ps.setLong(3, e.size());
                    ps.setLong(4, e.lastModified());
                    ps.setInt(5, e.isDirectory() ? 1 : 0);
                    ps.addBatch();
                    if (++batch % 10_000 == 0) ps.executeBatch();
                }
                ps.executeBatch();
                conn.commit();
                LOG.info("Saved {} entries to SQLite", entries.size());
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            LOG.error("Failed to save index to SQLite", e);
        }
    }

    // ── Incremental operations ────────────────────────────────────────────────

    public synchronized void upsert(FileEntry e) {
        if (conn == null) return;
        String sql = "INSERT OR REPLACE INTO file_index(path,name,size,modified,is_dir) VALUES(?,?,?,?,?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, e.path());
            ps.setString(2, e.name());
            ps.setLong(3, e.size());
            ps.setLong(4, e.lastModified());
            ps.setInt(5, e.isDirectory() ? 1 : 0);
            ps.executeUpdate();
        } catch (SQLException ex) {
            LOG.warn("upsert failed for {}: {}", e.path(), ex.getMessage());
        }
    }

    public synchronized void delete(String path) {
        if (conn == null) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM file_index WHERE path=?")) {
            ps.setString(1, path);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("delete failed for {}: {}", path, e.getMessage());
        }
    }

    /** Delete a path and everything beneath it (directory removal). */
    public synchronized void deleteUnder(String rootPath) {
        if (conn == null || rootPath == null) return;
        String sep = File.separator;
        String prefix = rootPath + sep + "%";
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM file_index WHERE path=? OR path LIKE ?")) {
            ps.setString(1, rootPath);
            ps.setString(2, prefix);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("deleteUnder failed for {}: {}", rootPath, e.getMessage());
        }
    }

    // ── Streaming for search ──────────────────────────────────────────────────

    public synchronized void streamAll(EntryVisitor visitor) {
        if (conn == null) return;
        String sql = "SELECT path, name, size, modified, is_dir FROM file_index";
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (!visitor.visit(
                        rs.getString("name"),
                        rs.getString("path"),
                        rs.getLong("size"),
                        rs.getLong("modified"),
                        rs.getInt("is_dir") != 0)) break;
            }
        } catch (SQLException e) {
            LOG.error("streamAll failed", e);
        }
    }

    public synchronized void streamFts(String term, EntryVisitor visitor) {
        if (conn == null || term == null || term.isBlank()) {
            streamAll(visitor);
            return;
        }
        String quoted = "\"" + term.replace("\"", "\"\"") + "\"";
        String sql = "SELECT f.path, f.name, f.size, f.modified, f.is_dir " +
                "FROM file_index_fts fts JOIN file_index f ON f.rowid = fts.rowid " +
                "WHERE file_index_fts MATCH ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, quoted);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (!visitor.visit(
                            rs.getString("name"),
                            rs.getString("path"),
                            rs.getLong("size"),
                            rs.getLong("modified"),
                            rs.getInt("is_dir") != 0)) break;
                }
            }
        } catch (SQLException e) {
            LOG.warn("streamFts failed (falling back to full scan): {}", e.getMessage());
            streamAll(visitor);
        }
    }

    /** Create the three FTS sync triggers (idempotent). */
    private static void createTriggers(Statement s) throws SQLException {
        for (String trig : new String[]{
                "CREATE TRIGGER IF NOT EXISTS file_index_ai AFTER INSERT ON file_index BEGIN\n  INSERT INTO file_index_fts(rowid, path, name) VALUES (new.rowid, new.path, new.name);\nEND",
                "CREATE TRIGGER IF NOT EXISTS file_index_ad AFTER DELETE ON file_index BEGIN\n  INSERT INTO file_index_fts(file_index_fts, rowid, path, name) VALUES ('delete', old.rowid, old.path, old.name);\nEND",
                "CREATE TRIGGER IF NOT EXISTS file_index_au AFTER UPDATE ON file_index BEGIN\n  INSERT INTO file_index_fts(file_index_fts, rowid, path, name) VALUES ('delete', old.rowid, old.path, old.name);\n  INSERT INTO file_index_fts(rowid, path, name) VALUES (new.rowid, new.path, new.name);\nEND"
        }) {
            s.execute(trig);
        }
    }

    // ── Streaming rebuild (bounded memory) ────────────────────────────────────

    /**
     * Starts a full index rebuild: opens one write transaction, removes the FTS
     * sync triggers (the FTS table is rebuilt in one pass at the end, which is
     * far cheaper than per-row trigger writes) and empties the table.
     */
    public synchronized void beginRebuild() {
        if (conn == null) return;
        try {
            conn.setAutoCommit(false);
            try (Statement s = conn.createStatement()) {
                s.execute("DROP TRIGGER IF EXISTS file_index_ai");
                s.execute("DROP TRIGGER IF EXISTS file_index_ad");
                s.execute("DROP TRIGGER IF EXISTS file_index_au");
                s.execute("DELETE FROM file_index");
                try {
                    s.execute("INSERT INTO file_index_fts(file_index_fts) VALUES('delete-all')");
                } catch (SQLException ignored) { /* rebuilt on commit anyway */ }
            }
            bulkStatement = conn.prepareStatement(
                    "INSERT OR REPLACE INTO file_index(path,name,size,modified,is_dir) VALUES(?,?,?,?,?)");
            bulkMode = true;
            LOG.info("Index rebuild started (staged in one transaction)");
        } catch (SQLException e) {
            LOG.error("beginRebuild failed", e);
            bulkMode = false;
        }
    }

    /**
     * Inserts one batch of entries inside the open rebuild transaction.
     * Memory use is bounded by the batch size, never the index size.
     */
    public synchronized int insertBatch(List<FileEntry> batch) {
        if (conn == null || batch == null || batch.isEmpty()) return 0;
        if (!bulkMode) { upsertBatch(batch); return batch.size(); }
        try {
            for (FileEntry e : batch) {
                bulkStatement.setString(1, e.path());
                bulkStatement.setString(2, e.name());
                bulkStatement.setLong(3, e.size());
                bulkStatement.setLong(4, e.lastModified());
                bulkStatement.setInt(5, e.isDirectory() ? 1 : 0);
                bulkStatement.addBatch();
            }
            bulkStatement.executeBatch();
            bulkStatement.clearBatch();
            return batch.size();
        } catch (SQLException e) {
            LOG.error("insertBatch failed", e);
            return 0;
        }
    }

    /** Builds the FTS index in a single pass, commits, and restores triggers. */
    public synchronized void finishRebuild() {
        if (conn == null || !bulkMode) return;
        long started = System.currentTimeMillis();
        boolean committed = false;
        try {
            if (bulkStatement != null) { bulkStatement.close(); bulkStatement = null; }
            LOG.info("Building full-text search index…");
            try (Statement s = conn.createStatement()) {
                s.execute("INSERT INTO file_index_fts(file_index_fts) VALUES('rebuild')");
            }
            conn.commit();
            committed = true;
            LOG.info("Index rebuild committed ({} ms)", System.currentTimeMillis() - started);
        } catch (SQLException e) {
            LOG.error("finishRebuild failed, rolling back", e);
        } finally {
            if (!committed) {
                try { conn.rollback(); } catch (SQLException ignored) {}
            }
            try { conn.setAutoCommit(true); } catch (SQLException ignored) {}
            try (Statement s = conn.createStatement()) { createTriggers(s); } catch (SQLException ignored) {}
            bulkMode = false;
        }
    }

    /** Rolls back an unfinished rebuild, leaving the previous index intact. */
    public synchronized void abortRebuild() {
        if (conn == null || !bulkMode) return;
        try {
            if (bulkStatement != null) { bulkStatement.close(); bulkStatement = null; }
        } catch (SQLException ignored) {}
        try { conn.rollback(); } catch (SQLException ignored) {}
        try { conn.setAutoCommit(true); } catch (SQLException ignored) {}
        try (Statement s = conn.createStatement()) { createTriggers(s); } catch (SQLException ignored) {}
        bulkMode = false;
        LOG.info("Index rebuild aborted; previous index kept");
    }

    /** Batched upsert for a single root, committed per batch. */
    public synchronized void upsertBatch(List<FileEntry> batch) {
        if (conn == null || batch == null || batch.isEmpty()) return;
        if (bulkMode) return; // a full rebuild owns the transaction
        String sql = "INSERT OR REPLACE INTO file_index(path,name,size,modified,is_dir) VALUES(?,?,?,?,?)";
        try {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (FileEntry e : batch) {
                    ps.setString(1, e.path());
                    ps.setString(2, e.name());
                    ps.setLong(3, e.size());
                    ps.setLong(4, e.lastModified());
                    ps.setInt(5, e.isDirectory() ? 1 : 0);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            conn.commit();
        } catch (SQLException e) {
            try { conn.rollback(); } catch (SQLException ignored) {}
            LOG.warn("upsertBatch failed: {}", e.getMessage());
        } finally {
            try { conn.setAutoCommit(true); } catch (SQLException ignored) {}
        }
    }

    /** Call on application exit to cleanly close the shared connection. */
    public synchronized void close() {
        try { if (conn != null && !conn.isClosed()) conn.close(); }
        catch (SQLException ignored) {}
    }
}