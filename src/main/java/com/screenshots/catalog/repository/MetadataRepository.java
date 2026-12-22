package com.screenshots.catalog.repository;

import com.screenshots.catalog.model.SwingMetadata;
import com.screenshots.catalog.model.SwingComponentInfo;
import javax.sql.DataSource;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** JDBC persistence for optional Swing metadata and component lists. */
final class MetadataRepository {
    private final DataSource dataSource;

    MetadataRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public void upsertMetadata(long screenshotId, SwingMetadata m) {
        try (Connection c = dataSource.getConnection()) {
            upsertMetadata(c, screenshotId, m);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to upsert metadata for screenshot " + screenshotId, e);
        }
    }

    void upsertMetadata(Connection c, long screenshotId, SwingMetadata m) throws SQLException {
        String sql = """
                MERGE INTO screenshot_metadata
                    (screenshot_id, window_class, theme, plaf_version, locale, screen_width, screen_height)
                KEY (screenshot_id)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, screenshotId);
            ps.setString(2, m.windowClass());
            ps.setString(3, m.theme());
            ps.setString(4, m.plafVersion());
            ps.setString(5, m.locale());
            setNullableInt(ps, 6, m.screenWidth());
            setNullableInt(ps, 7, m.screenHeight());
            ps.executeUpdate();
        }
    }

    /** Replaces the full component list for a screenshot (delete then insert) - keeps rescans idempotent. */
    public void replaceComponents(long screenshotId, List<SwingComponentInfo> components) {
        try (Connection c = dataSource.getConnection()) {
            replaceComponents(c, screenshotId, components);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to replace components for screenshot " + screenshotId, e);
        }
    }

    void replaceComponents(Connection c, long screenshotId, List<SwingComponentInfo> components) throws SQLException {
        try (PreparedStatement del = c.prepareStatement("DELETE FROM screenshot_components WHERE screenshot_id = ?")) {
            del.setLong(1, screenshotId);
            del.executeUpdate();
        }
        if (components == null || components.isEmpty()) return;
        try (PreparedStatement ins = c.prepareStatement(
                "INSERT INTO screenshot_components (screenshot_id, component_id, swing_class) VALUES (?, ?, ?)")) {
            for (SwingComponentInfo comp : components) {
                ins.setLong(1, screenshotId);
                ins.setString(2, comp.componentId());
                ins.setString(3, comp.swingClass());
                ins.addBatch();
            }
            ins.executeBatch();
        }
    }

    public Optional<SwingMetadata> findMetadata(long screenshotId) {
        String sql = "SELECT window_class, theme, plaf_version, locale, screen_width, screen_height " +
                "FROM screenshot_metadata WHERE screenshot_id = ?";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, screenshotId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                return Optional.of(new SwingMetadata(
                        rs.getString("window_class"), rs.getString("theme"), rs.getString("plaf_version"),
                        rs.getString("locale"), getNullableInt(rs, "screen_width"), getNullableInt(rs, "screen_height")
                ));
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    public List<SwingComponentInfo> findComponents(long screenshotId) {
        String sql = "SELECT component_id, swing_class FROM screenshot_components WHERE screenshot_id = ? ORDER BY id";
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, screenshotId);
            try (ResultSet rs = ps.executeQuery()) {
                List<SwingComponentInfo> out = new ArrayList<>();
                while (rs.next()) out.add(new SwingComponentInfo(rs.getString("component_id"), rs.getString("swing_class")));
                return out;
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    public List<String> findDistinctSwingClasses() {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT DISTINCT swing_class FROM screenshot_components ORDER BY swing_class");
             ResultSet rs = ps.executeQuery()) {
            List<String> result = new ArrayList<>();
            while (rs.next()) result.add(rs.getString(1));
            return result;
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    void clearMetadata(Connection connection, long screenshotId) throws SQLException {
        replaceComponents(connection, screenshotId, List.of());
        try (PreparedStatement ps = connection.prepareStatement("DELETE FROM screenshot_metadata WHERE screenshot_id = ?")) {
            ps.setLong(1, screenshotId);
            ps.executeUpdate();
        }
    }

    private static void setNullableInt(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) ps.setNull(index, Types.INTEGER); else ps.setInt(index, value);
    }

    private static Integer getNullableInt(ResultSet rs, String column) throws SQLException {
        int v = rs.getInt(column);
        return rs.wasNull() ? null : v;
    }

}
