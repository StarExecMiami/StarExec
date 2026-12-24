package org.starexec.test.junit.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.starexec.data.database.Common;
import org.starexec.data.database.ErrorLogs;
import org.starexec.data.to.ErrorLog;
import org.starexec.logger.StarLevel;
import org.starexec.test.util.DatabaseTestSupport;

/**
 * Verifies {@link ErrorLogs} snapshot and SQL purge queries against the real PostgreSQL schema
 * ({@code starexec.error_logs} joined to {@code starexec.log_levels}), including nullable
 * {@code log_level_id} rows.
 *
 * <p>Skips unless a PostgreSQL instance is configured.
 */
public class ErrorLogsSnapshotSqlTest extends Common {

    private final List<Integer> insertedIds = new ArrayList<>();

    @BeforeAll
    public static void requireDatabase() {
        DatabaseTestSupport.assumeDatabaseAvailable("ErrorLogsSnapshotSqlTest");
        Common.initialize();
    }

    @AfterEach
    public void cleanup() throws SQLException {
        if (insertedIds.isEmpty()) {
            return;
        }
        try (Connection con = Common.getConnection();
             PreparedStatement ps = con.prepareStatement(
                 "DELETE FROM starexec.error_logs WHERE id = ANY(?)")) {
            ps.setArray(1, con.createArrayOf("integer", insertedIds.toArray(new Integer[0])));
            ps.executeUpdate();
        }
        insertedIds.clear();
    }

    private int insertRow(String message, String levelName, Timestamp time) throws SQLException {
        String sql = levelName == null
            ? "INSERT INTO starexec.error_logs (message, time, log_level_id) VALUES (?, ?, NULL) RETURNING id"
            : "INSERT INTO starexec.error_logs (message, time, log_level_id) "
                + "VALUES (?, ?, (SELECT id FROM starexec.log_levels WHERE name = ?)) RETURNING id";
        try (Connection con = Common.getConnection();
             PreparedStatement ps = con.prepareStatement(sql)) {
            ps.setString(1, message);
            ps.setTimestamp(2, time);
            if (levelName != null) {
                ps.setString(3, levelName);
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                int id = rs.getInt(1);
                insertedIds.add(id);
                return id;
            }
        }
    }

    @Test
    public void getReportSnapshotJoinsLogLevelsHandlesNullLevelAndPurgesByIdAndCutoff() throws SQLException {
        Timestamp sixDaysAgo = Timestamp.from(Instant.now().minus(6, ChronoUnit.DAYS));
        Timestamp twoDaysAgo = Timestamp.from(Instant.now().minus(2, ChronoUnit.DAYS));
        Timestamp oneHourAgo = Timestamp.from(Instant.now().minus(1, ChronoUnit.HOURS));

        int oldId = insertRow("sql-test-old-info", "INFO", sixDaysAgo);
        int nullLevelId = insertRow("sql-test-null-level", null, twoDaysAgo);
        int newestId = insertRow("sql-test-newest-warn", "WARN", oneHourAgo);

        assertTrue(ErrorLogs.existBefore(Timestamp.from(Instant.now().minus(5, ChronoUnit.DAYS))));

        ErrorLogs.ErrorLogSnapshot snapshot = ErrorLogs.getReportSnapshot(2);
        assertTrue(snapshot.getTotalCount() >= 3);
        assertTrue(snapshot.getMaxId() >= newestId);
        assertEquals(2, snapshot.getLogs().size());

        ErrorLog first = snapshot.getLogs().get(0);
        ErrorLog second = snapshot.getLogs().get(1);
        assertEquals(newestId, first.getId());
        assertEquals(StarLevel.WARN, first.getLevel());
        assertEquals("sql-test-newest-warn", first.getMessage());

        assertEquals(nullLevelId, second.getId());
        assertEquals(StarLevel.ERROR, second.getLevel());
        assertEquals("sql-test-null-level", second.getMessage());

        int deletedExpired = ErrorLogs.deleteBeforeUpToId(
            snapshot.getMaxId(),
            Timestamp.from(Instant.now().minus(5, ChronoUnit.DAYS))
        );
        assertTrue(deletedExpired >= 1);
        assertFalse(rowExists(oldId));
        assertTrue(rowExists(nullLevelId));
        assertTrue(ErrorLogs.getById(newestId).isPresent());

        int deletedAll = ErrorLogs.deleteUpToId(snapshot.getMaxId());
        assertTrue(deletedAll >= 2);
        assertFalse(rowExists(nullLevelId));
        assertFalse(rowExists(newestId));
    }

    private boolean rowExists(int id) throws SQLException {
        try (Connection con = Common.getConnection();
             PreparedStatement ps = con.prepareStatement("SELECT 1 FROM starexec.error_logs WHERE id = ?")) {
            ps.setInt(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}
