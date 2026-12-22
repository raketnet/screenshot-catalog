package com.screenshots.catalog.repository;

import com.screenshots.catalog.model.ChangeAcknowledgment;
import com.screenshots.catalog.model.ChangeStatus;
import javax.sql.DataSource;
import java.sql.*;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** JDBC persistence for content-bound screenshot review decisions. */
final class ReviewRepository {
    private final DataSource dataSource;

    ReviewRepository(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** Atomically records a decision against the currently indexed content hashes. */
    public ChangeAcknowledgment upsertAcknowledgment(Long leftId, Long rightId, ChangeStatus status, String note, String acknowledgedBy) {
        if (leftId == null && rightId == null) throw new IllegalArgumentException("At least one screenshot is required");
        String sql = """
                MERGE INTO change_acknowledgments
                    (pair_key, left_id, right_id, left_sha256, right_sha256, status, note, acknowledged_by, acknowledged_at)
                KEY (pair_key)
                VALUES (?, ?, ?, (SELECT sha256 FROM screenshots WHERE id = ?),
                    (SELECT sha256 FROM screenshots WHERE id = ?), ?, ?, ?, CURRENT_TIMESTAMP)
                """;
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, pairKey(leftId, rightId));
            setNullableLong(ps, 2, leftId);
            setNullableLong(ps, 3, rightId);
            setNullableLong(ps, 4, leftId);
            setNullableLong(ps, 5, rightId);
            ps.setString(6, status.name());
            ps.setString(7, note);
            ps.setString(8, acknowledgedBy);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to upsert acknowledgment for (" + leftId + "," + rightId + ")", e);
        }
        return findAcknowledgment(leftId, rightId).orElse(ChangeAcknowledgment.pending(leftId, rightId));
    }

    private static final String CURRENT_REVIEW = """
            (left_id IS NULL OR left_sha256 = (SELECT sha256 FROM screenshots WHERE id = left_id))
            AND (right_id IS NULL OR right_sha256 = (SELECT sha256 FROM screenshots WHERE id = right_id))
            """;

    public Optional<ChangeAcknowledgment> findAcknowledgment(Long leftId, Long rightId) {
        String sql = "SELECT left_id, right_id, status, note, acknowledged_by, acknowledged_at FROM change_acknowledgments WHERE pair_key = ? AND " + CURRENT_REVIEW;

        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, pairKey(leftId, rightId));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapAcknowledgment(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Every stored acknowledgment, as a map keyed by "leftId:rightId" (using
     * the literal string "null" for a null side) - built once and reused
     * across a whole compareReleases() call so attaching status to N changes
     * doesn't mean N extra queries.
     */
    public Map<String, ChangeAcknowledgment> findAllAcknowledgmentsByPairKey() {
        Map<String, ChangeAcknowledgment> out = new HashMap<>();
        String sql = "SELECT left_id, right_id, status, note, acknowledged_by, acknowledged_at FROM change_acknowledgments WHERE " + CURRENT_REVIEW;
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                ChangeAcknowledgment ack = mapAcknowledgment(rs);
                out.put(pairKey(ack.leftId(), ack.rightId()), ack);
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        return out;
    }

    public static String pairKey(Long leftId, Long rightId) {
        return (leftId == null ? "null" : leftId) + ":" + (rightId == null ? "null" : rightId);
    }

    private ChangeAcknowledgment mapAcknowledgment(ResultSet rs) throws SQLException {
        long left = rs.getLong("left_id");
        Long leftId = rs.wasNull() ? null : left;
        long right = rs.getLong("right_id");
        Long rightId = rs.wasNull() ? null : right;
        Timestamp ackAt = rs.getTimestamp("acknowledged_at");
        return new ChangeAcknowledgment(
                leftId, rightId,
                ChangeStatus.valueOf(rs.getString("status")),
                rs.getString("note"),
                rs.getString("acknowledged_by"),
                ackAt == null ? null : ackAt.toLocalDateTime()
        );
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) ps.setNull(index, Types.BIGINT); else ps.setLong(index, value);
    }

}
