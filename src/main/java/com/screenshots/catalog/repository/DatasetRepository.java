package com.screenshots.catalog.repository;

import javax.sql.DataSource;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Dataset identity, hierarchy persistence and missing-file cleanup. */
final class DatasetRepository {
    private final DataSource dataSource;

    DatasetRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Bind this database to one canonical dataset. Validate existing legacy rows before adoption. */
    public void bindDataset(Connection connection, java.nio.file.Path root) throws SQLException {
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
    public int pruneDataset(Connection connection, java.nio.file.Path root, Set<String> observed) throws SQLException {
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

    long getOrCreateRelease(Connection c, String name) throws SQLException {
        Long id = queryLong(c, "SELECT id FROM releases WHERE name = ?", name);
        if (id != null) return id;
        return insertReturningId(c, "INSERT INTO releases (name) VALUES (?)", name);
    }

    long getOrCreateComponent(Connection c, long releaseId, String name) throws SQLException {
        Long id = queryLong(c, "SELECT id FROM components WHERE release_id = ? AND name = ?", releaseId, name);
        if (id != null) return id;
        return insertReturningId(c, "INSERT INTO components (release_id, name) VALUES (?, ?)", releaseId, name);
    }

    long getOrCreateWindow(Connection c, long componentId, String name) throws SQLException {
        Long id = queryLong(c, "SELECT id FROM windows WHERE component_id = ? AND name = ?", componentId, name);
        if (id != null) return id;
        return insertReturningId(c, "INSERT INTO windows (component_id, name) VALUES (?, ?)", componentId, name);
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

}
