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
 * <p>Search runs directly against SQLite (name-only FTS5 trigram index) so the
 * whole index never has to be loaded into RAM. Reads go through a second
 * connection: WAL lets a search keep using the last committed index while a
 * rebuild is staged in a write transaction on this same connection.
 */
public class IndexStore {

    private static final Logger LOG = LoggerFactory.getLogger(IndexStore.class);
    private static final String DB_DIR  = System.getProperty("user.home") + File.separator + ".findit";
    private static final String DB_PATH = DB_DIR + File.separator + "index.db";
    private static final String JDBC_URL = "jdbc:sqlite:" + DB_PATH;

    private static final String CREATE_TABLE = """
            CREATE TABLE file_index (
                path     TEXT PRIMARY KEY,
                name     TEXT NOT NULL,
                size     INTEGER,
                modified INTEGER,
                is_dir   INTEGER NOT NULL DEFAULT 0
            )""";

    /**
     * Only the file name is indexed. Paths are ~6x longer than names in a typical
     * index, so also indexing them made the trigram table several GB and doubled
     * the rebuild time, for matches the Java matcher already has to verify.
     */
    private static final String CREATE_FTS = """
            CREATE VIRTUAL TABLE file_index_fts USING fts5(
                name, content='file_index', content_rowid='rowid', tokenize='trigram')""";

    /** Single shared write connection — all writes synchronize on this instance. */
    private final Connection conn;

    /**
     * Dedicated read connection so a search never waits behind an index batch or
     * an FTS rebuild. WAL keeps readers on the last committed snapshot.
     */
    private final Connection readConn;
    private final Object readLock = new Object();

    /** True while a streaming full rebuild holds an open write transaction. */
    private boolean bulkMode;
    private PreparedStatement bulkStatement;
    /** Set when a rebuild replaced the legacy path+name FTS table (needs a VACUUM). */
    private boolean reclaimSpace;

    public IndexStore() {
        this(JDBC_URL);
    }

    /** Public constructor for unit testing with a temp DB. */
    public IndexStore(String jdbcUrl) {
        boolean memory = jdbcUrl != null && jdbcUrl.contains(":memory:");
        if (jdbcUrl != null && jdbcUrl.startsWith("jdbc:sqlite:") && !memory) {
            String path = jdbcUrl.substring("jdbc:sqlite:".length());
            File parent = new File(path).getParentFile();
            if (parent != null) parent.mkdirs();
        }

        this.conn = open(jdbcUrl, true);
        // An in-memory database only exists inside its connection, so share it.
        this.readConn = memory ? this.conn : open(jdbcUrl, false);
    }

    private static Connection open(String jdbcUrl, boolean schema) {
        Connection c = null;
        try {
            Class.forName("org.sqlite.JDBC");
            c = DriverManager.getConnection(jdbcUrl);
            try (Statement s = c.createStatement()) {
                s.execute("PRAGMA journal_mode=WAL");
                s.execute("PRAGMA synchronous=NORMAL");
                s.execute("PRAGMA cache_size=-65536");
                s.execute("PRAGMA temp_store=MEMORY");
                s.execute("PRAGMA mmap_size=1073741824");
                if (schema) {
                    s.execute("CREATE TABLE IF NOT EXISTS file_index ("
                            + "path TEXT PRIMARY KEY, name TEXT NOT NULL, size INTEGER,"
                            + " modified INTEGER, is_dir INTEGER NOT NULL DEFAULT 0)");
                    s.execute("CREATE VIRTUAL TABLE IF NOT EXISTS file_index_fts USING fts5("
                            + "name, content='file_index', content_rowid='rowid', tokenize='trigram')");
                    createTriggers(s);
                }
            }
        } catch (Exception e) {
            LOG.error("Failed to initialize SQLite", e);
        }
        return c;
    }

    /** Functional visitor for streaming rows; return false to stop. */
    @FunctionalInterface
    public interface EntryVisitor {
        boolean visit(String name, String path, long size, long modified, boolean isDir);
    }

    // ── Load all rows ─────────────────────────────────────────────────────────

    public List<FileEntry> load() {
        List<FileEntry> list = new ArrayList<>();
        if (readConn == null) return list;
        String sql = "SELECT name, path, size, modified, is_dir FROM file_index";
        synchronized (readLock) {
            try (PreparedStatement ps = readConn.prepareStatement(sql);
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
        }
        return list;
    }

    public long count() {
        if (readConn == null) return 0;
        synchronized (readLock) {
            try (Statement s = readConn.createStatement();
                 ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM file_index")) {
                if (rs.next()) return rs.getLong(1);
            } catch (SQLException e) {
                LOG.error("count failed", e);
            }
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

    /** Every row; used only when no indexable term exists (regex, exclusions-only). */
    public void streamAll(EntryVisitor visitor) {
        stream("SELECT name, path, size, modified, is_dir FROM file_index", null, visitor);
    }

    /**
     * Rows whose name (or path) contains {@code literal}. SQLite does the scan in
     * C and only matching rows cross the JDBC boundary — roughly 20x faster than
     * materialising the whole table and filtering in Java.
     */
    public void streamLike(String literal, boolean onPath, EntryVisitor visitor) {
        if (literal == null || literal.isEmpty()) { streamAll(visitor); return; }
        String column = onPath ? "path" : "name";
        String pattern = "%" + escapeLike(literal) + "%";
        stream("SELECT name, path, size, modified, is_dir FROM file_index WHERE "
                + column + " LIKE ? ESCAPE '\\'", pattern, visitor);
    }

    /**
     * Candidates from the trigram index. The join is written as a rowid subquery:
     * SQLite cannot resolve {@code rowid} through a table alias on an FTS5 table,
     * which previously made every call throw and fall back to a full scan.
     */
    public void streamFts(String term, EntryVisitor visitor) {
        if (term == null || term.isBlank()) {
            streamAll(visitor);
            return;
        }
        String quoted = "\"" + term.replace("\"", "\"\"") + "\"";
        try {
            stream("SELECT name, path, size, modified, is_dir FROM file_index "
                    + "WHERE rowid IN (SELECT rowid FROM file_index_fts WHERE file_index_fts MATCH ?)",
                    quoted, visitor);
        } catch (RuntimeException e) {
            LOG.warn("streamFts failed (falling back to full scan): {}", e.getMessage());
            streamAll(visitor);
        }
    }

    private void stream(String sql, String parameter, EntryVisitor visitor) {
        if (readConn == null) return;
        synchronized (readLock) {
            try (PreparedStatement ps = readConn.prepareStatement(sql)) {
                if (parameter != null) ps.setString(1, parameter);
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
                throw new RuntimeException(e.getMessage(), e);
            }
        }
    }

    private static String escapeLike(String literal) {
        StringBuilder sb = new StringBuilder(literal.length() + 8);
        for (int i = 0; i < literal.length(); i++) {
            char c = literal.charAt(i);
            if (c == '%' || c == '_' || c == '\\') sb.append('\\');
            sb.append(c);
        }
        return sb.toString();
    }

    /** Create the three FTS sync triggers (idempotent). */
    private static void createTriggers(Statement s) throws SQLException {
        for (String trig : new String[]{
                "CREATE TRIGGER IF NOT EXISTS file_index_ai AFTER INSERT ON file_index BEGIN\n  INSERT INTO file_index_fts(rowid, name) VALUES (new.rowid, new.name);\nEND",
                "CREATE TRIGGER IF NOT EXISTS file_index_ad AFTER DELETE ON file_index BEGIN\n  INSERT INTO file_index_fts(file_index_fts, rowid, name) VALUES ('delete', old.rowid, old.name);\nEND",
                "CREATE TRIGGER IF NOT EXISTS file_index_au AFTER UPDATE ON file_index BEGIN\n  INSERT INTO file_index_fts(file_index_fts, rowid, name) VALUES ('delete', old.rowid, old.name);\n  INSERT INTO file_index_fts(rowid, name) VALUES (new.rowid, new.name);\nEND"
        }) {
            s.execute(trig);
        }
    }

    // ── Streaming rebuild (bounded memory) ────────────────────────────────────

    /**
     * Starts a full index rebuild in one transaction: the old tables are dropped
     * and recreated instead of emptied row by row (2M {@code DELETE}s plus a
     * 790 MB FTS rebuild used to cost minutes before the first file was stored).
     * DDL is transactional in SQLite, so an aborted rebuild still rolls back.
     */
    public synchronized void beginRebuild() {
        if (conn == null) return;
        try {
            reclaimSpace = legacyFtsSchema();
            conn.setAutoCommit(false);
            try (Statement s = conn.createStatement()) {
                s.execute("DROP TRIGGER IF EXISTS file_index_ai");
                s.execute("DROP TRIGGER IF EXISTS file_index_ad");
                s.execute("DROP TRIGGER IF EXISTS file_index_au");
                s.execute("DROP TABLE IF EXISTS file_index_fts");
                s.execute("DROP TABLE IF EXISTS file_index");
                s.execute("DROP INDEX IF EXISTS idx_name");
                s.execute(CREATE_TABLE);
                s.execute(CREATE_FTS);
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

    /** True when the database still has the old two-column (path, name) FTS table. */
    private boolean legacyFtsSchema() {
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM pragma_table_info('file_index_fts')")) {
            return rs.next() && rs.getLong(1) > 1;
        } catch (SQLException e) {
            return false;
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
        if (committed && reclaimSpace) {
            reclaimSpace = false;
            reclaim();
        }
    }

    /** One-off VACUUM after the oversized legacy FTS table is gone. */
    private synchronized void reclaim() {
        long started = System.currentTimeMillis();
        try (Statement s = conn.createStatement()) {
            s.execute("VACUUM");
            LOG.info("Reclaimed index space in {} ms", System.currentTimeMillis() - started);
        } catch (SQLException e) {
            LOG.warn("VACUUM failed, index space stays allocated: {}", e.getMessage());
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
        if (readConn != null && readConn != conn) {
            try { if (!readConn.isClosed()) readConn.close(); }
            catch (SQLException ignored) {}
        }
    }
}
