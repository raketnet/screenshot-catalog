package com.screenshots.catalog.repository;

import com.screenshots.catalog.model.Screenshot;
import com.screenshots.catalog.repository.ScreenshotRepository.SearchFilters;
import com.screenshots.catalog.repository.ScreenshotRepository.PagedResult;
import javax.sql.DataSource;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import static com.screenshots.catalog.repository.ScreenshotRepository.SELECT_SCREENSHOT_JOIN;
import static com.screenshots.catalog.repository.ScreenshotRepository.mapAll;

/** JDBC filtering and pagination for the screenshot catalog. */
final class SearchRepository {
    private final DataSource dataSource;

    SearchRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public List<Screenshot> search(SearchFilters f) {
        return search(f, false);
    }

    /**
     * @param exact if true, release/component/window/fileName match exactly (case-sensitive
     *              `=`) instead of the default case-insensitive substring `LIKE '%...%'`.
     *              Exact mode is for callers that already have a full, known value (e.g. the
     *              UI's grid/timeline views, which always pass a value straight from a prior
     *              /api/releases or /api/.../windows response) - substring matching there is
     *              both unnecessary and, measured against a synthetic 180k-row/36k-window
     *              dataset, meaningfully slower (~10ms vs ~4ms) than a plain equality lookup.
     *              The public free-text search experience (e.g. "component=auth" matching
     *              "AuthService") intentionally keeps using substring matching by default.
     */
    public List<Screenshot> search(SearchFilters f, boolean exact) {
        WhereClause where = buildWhereClause(f, exact);
        String sql = SELECT_SCREENSHOT_JOIN + " LEFT JOIN screenshot_metadata sm ON sm.screenshot_id = s.id WHERE 1=1"
                + where.sql() + " ORDER BY r.name, c.name, w.name, s.file_name, s.id";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            bindParams(ps, where.params());
            try (ResultSet rs = ps.executeQuery()) {
                return mapAll(rs);
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Same filtering as search(), but returns one page plus the total match
     * count (a separate COUNT(*) query with the same WHERE clause) so a
     * client knows whether there's more to fetch.
     */
    public PagedResult<Screenshot> searchPaged(SearchFilters f, int limit, int offset) {
        return searchPaged(f, false, limit, offset);
    }

    /** See search(SearchFilters, boolean) for what `exact` does. */
    public PagedResult<Screenshot> searchPaged(SearchFilters f, boolean exact, int limit, int offset) {
        WhereClause where = buildWhereClause(f, exact);

        int total = count(where);

        String sql = SELECT_SCREENSHOT_JOIN + " LEFT JOIN screenshot_metadata sm ON sm.screenshot_id = s.id WHERE 1=1"
                + where.sql() + " ORDER BY r.name, c.name, w.name, s.file_name, s.id LIMIT ? OFFSET ?";
        List<Object> params = new ArrayList<>(where.params());
        params.add(limit);
        params.add(offset);

        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            bindParams(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                return new PagedResult<>(mapAll(rs), total, limit, offset);
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private int count(WhereClause where) {
        String sql = "SELECT COUNT(*) FROM screenshots s " +
                "JOIN windows w ON s.window_id = w.id " +
                "JOIN components c ON w.component_id = c.id " +
                "JOIN releases r ON c.release_id = r.id " +
                "LEFT JOIN screenshot_metadata sm ON sm.screenshot_id = s.id WHERE 1=1" + where.sql();
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            bindParams(ps, where.params());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    private record WhereClause(String sql, List<Object> params) {
    }

    private WhereClause buildWhereClause(SearchFilters f, boolean exact) {
        StringBuilder sql = new StringBuilder();
        List<Object> params = new ArrayList<>();

        if (notBlank(f.release())) {
            if (exact) { sql.append(" AND r.name = ?"); params.add(f.release()); }
            else { sql.append(" AND LOWER(r.name) LIKE ?"); params.add(like(f.release())); }
        }
        if (notBlank(f.component())) {
            if (exact) { sql.append(" AND c.name = ?"); params.add(f.component()); }
            else { sql.append(" AND LOWER(c.name) LIKE ?"); params.add(like(f.component())); }
        }
        if (notBlank(f.window())) {
            if (exact) { sql.append(" AND w.name = ?"); params.add(f.window()); }
            else { sql.append(" AND LOWER(w.name) LIKE ?"); params.add(like(f.window())); }
        }
        if (notBlank(f.fileName())) {
            if (exact) { sql.append(" AND s.file_name = ?"); params.add(f.fileName()); }
            else { sql.append(" AND LOWER(s.file_name) LIKE ?"); params.add(like(f.fileName())); }
        }
        if (f.dateFrom() != null) { sql.append(" AND s.captured_at >= ?"); params.add(Timestamp.valueOf(f.dateFrom())); }
        if (f.dateTo() != null) { sql.append(" AND s.captured_at <= ?"); params.add(Timestamp.valueOf(f.dateTo())); }
        if (f.minWidth() != null) { sql.append(" AND s.width >= ?"); params.add(f.minWidth()); }
        if (f.maxWidth() != null) { sql.append(" AND s.width <= ?"); params.add(f.maxWidth()); }
        if (f.minHeight() != null) { sql.append(" AND s.height >= ?"); params.add(f.minHeight()); }
        if (f.maxHeight() != null) { sql.append(" AND s.height <= ?"); params.add(f.maxHeight()); }
        if (f.minSizeBytes() != null) { sql.append(" AND s.file_size_bytes >= ?"); params.add(f.minSizeBytes()); }
        if (f.maxSizeBytes() != null) { sql.append(" AND s.file_size_bytes <= ?"); params.add(f.maxSizeBytes()); }
        if (notBlank(f.sha256())) { sql.append(" AND s.sha256 = ?"); params.add(f.sha256()); }
        if (notBlank(f.q())) {
            sql.append(" AND (LOWER(c.name) LIKE ? OR LOWER(w.name) LIKE ? OR LOWER(s.file_name) LIKE ?)");
            String needle = like(f.q());
            params.add(needle); params.add(needle); params.add(needle);
        }
        if (notBlank(f.theme())) { sql.append(" AND LOWER(sm.theme) LIKE ?"); params.add(like(f.theme())); }
        if (notBlank(f.plafVersion())) { sql.append(" AND LOWER(sm.plaf_version) LIKE ?"); params.add(like(f.plafVersion())); }
        if (notBlank(f.locale())) { sql.append(" AND LOWER(sm.locale) LIKE ?"); params.add(like(f.locale())); }
        if (notBlank(f.windowClass())) { sql.append(" AND LOWER(sm.window_class) LIKE ?"); params.add(like(f.windowClass())); }
        if (notBlank(f.swingClass())) {
            sql.append(" AND EXISTS (SELECT 1 FROM screenshot_components sc " +
                    "WHERE sc.screenshot_id = s.id AND LOWER(sc.swing_class) = ?)");
            params.add(f.swingClass().toLowerCase(java.util.Locale.ROOT));
        }

        return new WhereClause(sql.toString(), params);
    }

    private static void bindParams(PreparedStatement ps, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) ps.setObject(i + 1, params.get(i));
    }

    private static boolean notBlank(String s) { return s != null && !s.isBlank(); }
    private static String like(String s) { return "%" + s.toLowerCase(java.util.Locale.ROOT) + "%"; }
}
