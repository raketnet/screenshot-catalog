package com.screenshots.catalog.repository;

import com.screenshots.catalog.model.ChangeAcknowledgment;
import com.screenshots.catalog.model.ChangeStatus;
import com.screenshots.catalog.model.Screenshot;
import com.screenshots.catalog.model.SwingComponentInfo;
import com.screenshots.catalog.model.SwingMetadata;

import javax.sql.DataSource;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Storage is normalized (releases -> components -> windows -> screenshots),
 * matching the on-disk Repository/Release_X/Component/Window/ hierarchy.
 * Reads are denormalized back into a flat Screenshot record via JOINs so API
 * consumers don't have to walk the tree themselves.
 *
 * screenshot_metadata / screenshot_components are optional 1:1 / 1:many
 * sidecars populated only when the capture tool exports Swing UI metadata
 * (see ScreenshotScanService).
 */
public class ScreenshotRepository {

    static final String SELECT_SCREENSHOT_JOIN = """
            SELECT s.id, r.name AS release, c.name AS component, w.name AS window_name,
                   s.variant, s.file_name, s.file_path, s.width, s.height, s.file_size_bytes,
                   s.sha256, s.phash, s.captured_at
            FROM screenshots s
            JOIN windows w ON s.window_id = w.id
            JOIN components c ON w.component_id = c.id
            JOIN releases r ON c.release_id = r.id
            """;

    private final DataSource dataSource;
    private final ReviewRepository reviews;
    private final MetadataRepository metadata;
    private final SearchRepository searches;

    public ScreenshotRepository(DataSource dataSource) {
        this.dataSource = dataSource;
        this.reviews = new ReviewRepository(dataSource);
        this.metadata = new MetadataRepository(dataSource);
        this.searches = new SearchRepository(dataSource);
    }

    /**
     * Opens a session backed by a single reused JDBC connection, for a whole
     * scan instead of one connection per get-or-create/upsert call. Matters
     * a lot in practice: a scan does dozens of small DB operations per file
     * (get-or-create window, upsert the screenshot, upsert metadata, replace
     * components), and opening a fresh physical connection for each one is
     * real, measurable overhead - worse the slower/more remote the
     * underlying storage for the H2 file is (a network share or VM-mounted
     * folder in particular). Every other repository method still opens its
     * own connection per call, which is fine for them - a single request
     * handler doing one query is not the hot path a scan is.
     */
    public ScanSession openScanSession() {
        try {
            return new ScanSession(dataSource.getConnection());
        } catch (SQLException e) {
            throw new RuntimeException("Failed to open a scan session", e);
        }
    }

    public final class ScanSession implements AutoCloseable {
        private final Connection connection;

        private ScanSession(Connection connection) {
            this.connection = connection;
        }

        @FunctionalInterface
        public interface ScanWork<T> {
            T execute() throws Exception;
        }

        /** One transaction per imported screenshot or cleanup batch. */
        public <T> T atomic(ScanWork<T> work) throws Exception {
            if (!connection.getAutoCommit()) throw new IllegalStateException("Nested scan transaction");
            connection.setAutoCommit(false);
            try {
                T result = work.execute();
                connection.commit();
                return result;
            } catch (Exception | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                    // Never restore auto-commit on a connection with uncertain transaction state.
                    try { connection.close(); } catch (SQLException closeFailure) {
                        failure.addSuppressed(closeFailure);
                    }
                }
                throw failure;
            } finally {
                if (!connection.isClosed()) connection.setAutoCommit(true);
            }
        }

        /** Bind this database to one canonical dataset. Validate existing legacy rows before adoption. */
        public void bindDataset(java.nio.file.Path root) throws SQLException {
            String canonical = root.toString();
            try (PreparedStatement ps = connection.prepareStatement("SELECT root_path FROM catalog_dataset WHERE id = 1");
                 ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    if (!java.nio.file.Path.of(rs.getString(1)).equals(root)) {
                        throw new IllegalArgumentException("Catalog belongs to another dataset; use a separate database");
                    }
                    return;
                }
            }
            try (PreparedStatement ps = connection.prepareStatement("SELECT file_path FROM screenshots");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (!java.nio.file.Path.of(rs.getString(1)).toAbsolutePath().normalize().startsWith(root)) {
                        throw new IllegalArgumentException("Existing catalog contains files outside this dataset; use a separate database");
                    }
                }
            }
            try (PreparedStatement ps = connection.prepareStatement("INSERT INTO catalog_dataset (id, root_path) VALUES (1, ?)")) {
                ps.setString(1, canonical);
                ps.executeUpdate();
            }
        }

        /** Remove entries confirmed absent from the bound dataset after a completed traversal. */
        public int pruneDataset(java.nio.file.Path root, Set<String> observed) throws SQLException {
            List<Long> missing = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement("SELECT id, file_path FROM screenshots");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String stored = rs.getString("file_path");
                    java.nio.file.Path path = java.nio.file.Path.of(stored).toAbsolutePath().normalize();
                    if (path.startsWith(root) && !observed.contains(stored)
                            && java.nio.file.Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        missing.add(rs.getLong("id"));
                    }
                }
            }
            try (PreparedStatement ps = connection.prepareStatement("DELETE FROM screenshots WHERE id = ?")) {
                for (long id : missing) { ps.setLong(1, id); ps.addBatch(); }
                ps.executeBatch();
            }
            // Keep empty hierarchy entries: an empty folder is valid metadata.
            return missing.size();
        }

        public long getOrCreateRelease(String name) {
            try {
                return ScreenshotRepository.this.getOrCreateRelease(connection, name);
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        public long getOrCreateComponent(long releaseId, String name) {
            try {
                return ScreenshotRepository.this.getOrCreateComponent(connection, releaseId, name);
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        public long getOrCreateWindow(long componentId, String name) {
            try {
                return ScreenshotRepository.this.getOrCreateWindow(connection, componentId, name);
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        public Optional<Screenshot> findByFilePath(String filePath) {
            try {
                return ScreenshotRepository.this.findByFilePath(connection, filePath);
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        public Screenshot upsert(NewScreenshot s) {
            try {
                return ScreenshotRepository.this.upsert(connection, s);
            } catch (SQLException e) {
                throw new RuntimeException("Failed to upsert screenshot: " + s.filePath(), e);
            }
        }

        public void upsertMetadata(long screenshotId, SwingMetadata m) {
            try {
                metadata.upsertMetadata(connection, screenshotId, m);
            } catch (SQLException e) {
                throw new RuntimeException("Failed to upsert metadata for screenshot " + screenshotId, e);
            }
        }

        public void replaceComponents(long screenshotId, List<SwingComponentInfo> components) {
            try {
                metadata.replaceComponents(connection, screenshotId, components);
            } catch (SQLException e) {
                throw new RuntimeException("Failed to replace components for screenshot " + screenshotId, e);
            }
        }

        public void clearMetadata(long screenshotId) {
            try {
                metadata.clearMetadata(connection, screenshotId);
            } catch (SQLException e) {
                throw new RuntimeException("Failed to clear metadata for screenshot " + screenshotId, e);
            }
        }

        public int deleteScreenshotsInWindowsNotIn(Set<Long> visitedWindowIds, Set<String> keepPaths, java.nio.file.Path root) {
            try {
                return ScreenshotRepository.this.deleteScreenshotsInWindowsNotIn(connection, visitedWindowIds, keepPaths, root);
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        public int deleteScreenshotsInWindowsNotIn(Set<Long> visitedWindowIds, Set<String> keepPaths) {
            try {
                return ScreenshotRepository.this.deleteScreenshotsInWindowsNotIn(connection, visitedWindowIds, keepPaths);
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public void close() {
            try {
                connection.close();
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }
    }

    /* ------------------------------------------------------------------ */
    /* Get-or-create hierarchy (single-writer scan assumed - no locking)   */
    /* ------------------------------------------------------------------ */

    public long getOrCreateRelease(String name) {
        try (Connection c = dataSource.getConnection()) {
            return getOrCreateRelease(c, name);
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    public long getOrCreateComponent(long releaseId, String name) {
        try (Connection c = dataSource.getConnection()) {
            return getOrCreateComponent(c, releaseId, name);
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    public long getOrCreateWindow(long componentId, String name) {
        try (Connection c = dataSource.getConnection()) {
            return getOrCreateWindow(c, componentId, name);
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private long getOrCreateRelease(Connection c, String name) throws SQLException {
        Long id = queryLong(c, "SELECT id FROM releases WHERE name = ?", name);
        if (id != null) return id;
        return insertReturningId(c, "INSERT INTO releases (name) VALUES (?)", name);
    }

    private long getOrCreateComponent(Connection c, long releaseId, String name) throws SQLException {
        Long id = queryLong(c, "SELECT id FROM components WHERE release_id = ? AND name = ?", releaseId, name);
        if (id != null) return id;
        return insertReturningId(c, "INSERT INTO components (release_id, name) VALUES (?, ?)", releaseId, name);
    }

    private long getOrCreateWindow(Connection c, long componentId, String name) throws SQLException {
        Long id = queryLong(c, "SELECT id FROM windows WHERE component_id = ? AND name = ?", componentId, name);
        if (id != null) return id;
        return insertReturningId(c, "INSERT INTO windows (component_id, name) VALUES (?, ?)", componentId, name);
    }

    /* ------------------------------------------------------------------ */
    /* Screenshot upsert                                                    */
    /* ------------------------------------------------------------------ */

    public record NewScreenshot(
            long windowId, String fileName, String filePath, String variant,
            int width, int height, long fileSizeBytes, String sha256, long pHash, LocalDateTime capturedAt
    ) {
    }

    public Screenshot upsert(NewScreenshot s) {
        try (Connection c = dataSource.getConnection()) {
            return upsert(c, s);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to upsert screenshot: " + s.filePath(), e);
        }
    }

    private Screenshot upsert(Connection c, NewScreenshot s) throws SQLException {
        String sql = """
                MERGE INTO screenshots
                    (window_id, file_name, file_path, variant, width, height, file_size_bytes, sha256, phash, captured_at)
                KEY (file_path)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, s.windowId());
            ps.setString(2, s.fileName());
            ps.setString(3, s.filePath());
            ps.setString(4, s.variant());
            ps.setInt(5, s.width());
            ps.setInt(6, s.height());
            ps.setLong(7, s.fileSizeBytes());
            ps.setString(8, s.sha256());
            ps.setLong(9, s.pHash());
            ps.setTimestamp(10, Timestamp.valueOf(s.capturedAt()));
            ps.executeUpdate();
        }
        return findByFilePath(c, s.filePath())
                .orElseThrow(() -> new IllegalStateException("Upsert succeeded but row not found: " + s.filePath()));
    }

    /**
     * Deletes any screenshot whose file_path falls under rootPrefix but wasn't
     * seen in this scan (i.e. the file no longer exists on disk). Cascades to
     * screenshot_metadata / screenshot_components via FK. Returns how many rows
     * were removed.
     *
     * Scoped by window_id rather than a file_path string prefix - a prefix match
     * against an absolute path is fragile across platforms (e.g. Windows can
     * resolve the same temp directory to short/8.3 vs long path forms
     * inconsistently between calls, silently breaking a string prefix match
     * with no exception). Scoping by "every window this scan actually visited"
     * avoids that entirely and is arguably more correct: it only touches windows
     * we know we just looked at.
     */
    public int deleteScreenshotsInWindowsNotIn(Set<Long> visitedWindowIds, Set<String> keepPaths) {
        if (visitedWindowIds.isEmpty()) return 0;
        try (Connection c = dataSource.getConnection()) {
            return deleteScreenshotsInWindowsNotIn(c, visitedWindowIds, keepPaths);
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private int deleteScreenshotsInWindowsNotIn(Connection c, Set<Long> visitedWindowIds, Set<String> keepPaths) throws SQLException {
        return deleteScreenshotsInWindowsNotIn(c, visitedWindowIds, keepPaths, null);
    }

    private int deleteScreenshotsInWindowsNotIn(Connection c, Set<Long> visitedWindowIds, Set<String> keepPaths, java.nio.file.Path root) throws SQLException {
        if (visitedWindowIds.isEmpty()) return 0;
        List<Long> idsToDelete = new ArrayList<>();
        String placeholders = String.join(",", Collections.nCopies(visitedWindowIds.size(), "?"));
        String sql = "SELECT id, file_path FROM screenshots WHERE window_id IN (" + placeholders + ")";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            for (Long windowId : visitedWindowIds) ps.setLong(i++, windowId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String storedPath = rs.getString("file_path");
                    if (root != null && !java.nio.file.Path.of(storedPath).toAbsolutePath().normalize().startsWith(root)) continue;
                    if (!keepPaths.contains(storedPath) &&
                            java.nio.file.Files.notExists(java.nio.file.Path.of(storedPath), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        idsToDelete.add(rs.getLong("id"));
                    }
                }
            }
        }
        if (idsToDelete.isEmpty()) return 0;

        try (PreparedStatement del = c.prepareStatement("DELETE FROM screenshots WHERE id = ?")) {
            for (long id : idsToDelete) {
                del.setLong(1, id);
                del.addBatch();
            }
            del.executeBatch();
        }
        return idsToDelete.size();
    }

    /* ------------------------------------------------------------------ */
    /* Optional Swing metadata (sidecar JSON)                               */
    /* ------------------------------------------------------------------ */

    public void upsertMetadata(long screenshotId, SwingMetadata m) {
        metadata.upsertMetadata(screenshotId, m);
    }

    public void replaceComponents(long screenshotId, List<SwingComponentInfo> components) {
        metadata.replaceComponents(screenshotId, components);
    }

    public Optional<SwingMetadata> findMetadata(long screenshotId) {
        return metadata.findMetadata(screenshotId);
    }

    public List<SwingComponentInfo> findComponents(long screenshotId) {
        return metadata.findComponents(screenshotId);
    }

    public List<String> findDistinctSwingClasses() {
        return metadata.findDistinctSwingClasses();
    }

    /* ------------------------------------------------------------------ */
    /* Lookups                                                              */
    /* ------------------------------------------------------------------ */

    public Optional<Screenshot> findById(long id) {
        return queryOneScreenshot(SELECT_SCREENSHOT_JOIN + " WHERE s.id = ?", id);
    }

    public Optional<Screenshot> findByFilePath(String filePath) {
        try (Connection c = dataSource.getConnection()) {
            return findByFilePath(c, filePath);
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private Optional<Screenshot> findByFilePath(Connection c, String filePath) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(SELECT_SCREENSHOT_JOIN + " WHERE s.file_path = ?")) {
            ps.setString(1, filePath);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        }
    }

    public List<String> findAllReleaseNames() {
        return queryStrings("SELECT name FROM releases ORDER BY name");
    }

    public List<String> findComponentNames(String release) {
        String sql = "SELECT c.name FROM components c JOIN releases r ON c.release_id = r.id " +
                "WHERE r.name = ? ORDER BY c.name";
        return queryStringsWithParam(sql, release);
    }

    public List<String> findWindowNames(String release, String component) {
        String sql = "SELECT w.name FROM windows w " +
                "JOIN components c ON w.component_id = c.id " +
                "JOIN releases r ON c.release_id = r.id " +
                "WHERE r.name = ? AND c.name = ? ORDER BY w.name";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, release);
            ps.setString(2, component);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> out = new ArrayList<>();
                while (rs.next()) out.add(rs.getString(1));
                return out;
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    public List<Screenshot> findByRelease(String release) {
        return queryScreenshots(SELECT_SCREENSHOT_JOIN + " WHERE r.name = ? ORDER BY c.name, w.name, s.file_name", release);
    }

    /**
     * Flexible search: every filter is optional. `q` free-texts against
     * component, window name, and file name. swingClass/theme/plafVersion/
     * locale/windowClass only match screenshots that have a sidecar with
     * that data - screenshots without a sidecar simply won't match those.
     */
    public record SearchFilters(
            String release, String component, String window, String fileName,
            LocalDateTime dateFrom, LocalDateTime dateTo,
            Integer minWidth, Integer maxWidth, Integer minHeight, Integer maxHeight,
            Long minSizeBytes, Long maxSizeBytes,
            String sha256, String q,
            String swingClass, String theme, String plafVersion, String locale, String windowClass
    ) {
        // Convenience constructor for callers that don't care about Swing metadata filters.
        public SearchFilters(
                String release, String component, String window, String fileName,
                LocalDateTime dateFrom, LocalDateTime dateTo,
                Integer minWidth, Integer maxWidth, Integer minHeight, Integer maxHeight,
                Long minSizeBytes, Long maxSizeBytes,
                String sha256, String q
        ) {
            this(release, component, window, fileName, dateFrom, dateTo, minWidth, maxWidth, minHeight, maxHeight,
                    minSizeBytes, maxSizeBytes, sha256, q, null, null, null, null, null);
        }
    }

    public List<Screenshot> search(SearchFilters f) {
        return searches.search(f);
    }

    public List<Screenshot> search(SearchFilters f, boolean exact) {
        return searches.search(f, exact);
    }

    public record PagedResult<T>(List<T> items, int total, int limit, int offset) {
    }

    public PagedResult<Screenshot> searchPaged(SearchFilters f, int limit, int offset) {
        return searches.searchPaged(f, limit, offset);
    }

    public PagedResult<Screenshot> searchPaged(SearchFilters f, boolean exact, int limit, int offset) {
        return searches.searchPaged(f, exact, limit, offset);
    }

    /** Exact duplicates: screenshots in a release sharing the same SHA-256, grouped. */
    public List<List<Screenshot>> findExactDuplicates(String release) {
        String sql = "SELECT s.sha256 FROM screenshots s " +
                "JOIN windows w ON s.window_id = w.id JOIN components c ON w.component_id = c.id " +
                "JOIN releases r ON c.release_id = r.id WHERE r.name = ? " +
                "GROUP BY s.sha256 HAVING COUNT(*) > 1";
        List<String> dupHashes = queryStringsWithParam(sql, release);
        List<List<Screenshot>> groups = new ArrayList<>();
        for (String hash : dupHashes) {
            groups.add(queryScreenshots(SELECT_SCREENSHOT_JOIN + " WHERE r.name = ? AND s.sha256 = ? ORDER BY s.file_path",
                    release, hash));
        }
        return groups;
    }

    /** Near-duplicates by perceptual hash within a Hamming distance threshold, for one screenshot. */
    public List<Screenshot> findSimilarByPHash(long screenshotId, long pHash, int maxHammingDistance) {
        // H2 has no BIT_COUNT for BIGINT XOR out of the box in all versions; do the Hamming filter in Java.
        List<Screenshot> all = queryScreenshots(SELECT_SCREENSHOT_JOIN + " WHERE s.id <> ?", screenshotId);
        List<Screenshot> out = new ArrayList<>();
        for (Screenshot s : all) {
            if (Long.bitCount(s.pHash() ^ pHash) <= maxHammingDistance) out.add(s);
        }
        return out;
    }

    /* ------------------------------------------------------------------ */
    /* Change acknowledgments (approve/reject review workflow)              */
    /* ------------------------------------------------------------------ */

    public ChangeAcknowledgment upsertAcknowledgment(Long leftId, Long rightId, ChangeStatus status, String note, String acknowledgedBy) {
        return reviews.upsertAcknowledgment(leftId, rightId, status, note, acknowledgedBy);
    }

    public Optional<ChangeAcknowledgment> findAcknowledgment(Long leftId, Long rightId) {
        return reviews.findAcknowledgment(leftId, rightId);
    }

    public Map<String, ChangeAcknowledgment> findAllAcknowledgmentsByPairKey() {
        return reviews.findAllAcknowledgmentsByPairKey();
    }

    public static String pairKey(Long leftId, Long rightId) {
        return ReviewRepository.pairKey(leftId, rightId);
    }

    /* ------------------------------------------------------------------ */
    /* Helpers                                                              */
    /* ------------------------------------------------------------------ */


    private Long queryLong(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private long insertReturningId(Connection c, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    private List<String> queryStrings(String sql) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            List<String> out = new ArrayList<>();
            while (rs.next()) out.add(rs.getString(1));
            return out;
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private List<String> queryStringsWithParam(String sql, Object param) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> out = new ArrayList<>();
                while (rs.next()) out.add(rs.getString(1));
                return out;
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private Optional<Screenshot> queryOneScreenshot(String sql, Object param) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setObject(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private List<Screenshot> queryScreenshots(String sql, Object... params) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
            try (ResultSet rs = ps.executeQuery()) {
                return mapAll(rs);
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    static List<Screenshot> mapAll(ResultSet rs) throws SQLException {
        List<Screenshot> out = new ArrayList<>();
        while (rs.next()) out.add(mapRow(rs));
        return out;
    }

    private static Screenshot mapRow(ResultSet rs) throws SQLException {
        return new Screenshot(
                rs.getLong("id"),
                rs.getString("release"),
                rs.getString("component"),
                rs.getString("window_name"),
                rs.getString("variant"),
                rs.getString("file_name"),
                rs.getString("file_path"),
                rs.getInt("width"),
                rs.getInt("height"),
                rs.getLong("file_size_bytes"),
                rs.getString("sha256"),
                rs.getLong("phash"),
                rs.getTimestamp("captured_at").toLocalDateTime()
        );
    }
}
