package org.starexec.data.database;

import org.starexec.data.to.ErrorLog;
import org.starexec.logger.NonSavingStarLogger;
import org.starexec.logger.StarLevel;

import java.sql.ResultSet;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public class ErrorLogs {

	public static final int MAX_LOGS_PER_REPORT = 200;

	public static final class ErrorLogSnapshot {
		private final long totalCount;
		private final int maxId;
		private final List<ErrorLog> logs;

		public ErrorLogSnapshot(long totalCount, int maxId, List<ErrorLog> logs) {
			this.totalCount = totalCount;
			this.maxId = maxId;
			this.logs = logs;
		}

		public long getTotalCount() {
			return totalCount;
		}

		public int getMaxId() {
			return maxId;
		}

		public List<ErrorLog> getLogs() {
			return logs;
		}
	}

	// We have to use NonSavingStarLogger here to prevent us from attempting to save errors that occur in this class.
	// If we tried to save an error that occurred in this class to the error_logs table it would call us to recursively
	// call the methods in this class again potentially leading to infinite recursion.
	private static final NonSavingStarLogger log = NonSavingStarLogger.getLogger(ErrorLogs.class);

	/**
	 * Adds an error reports to the error_reports table. This method must catch all exceptions so that another method
	 * doesn't catch them and call this method.
	 *
	 * @param message the message to add to the table.
	 * @param level the level the error was logged at.
	 * @return the id of the new log.
	 */
	public static Optional<Integer> add(String message, StarLevel level) {
		Connection con = null;
		java.sql.PreparedStatement ps = null;
		java.sql.ResultSet rs = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT starexec.AddErrorLog(?, ?)");
			ps.setString(1, message);
			ps.setString(2, level.toString());
			rs = ps.executeQuery();
			if (rs.next()) {
				return Optional.of(rs.getInt(1));
			}
			return Optional.empty();
		} catch (Exception e) {
			// Must catch all exceptions since we don't want another method to catch them and indirectly call this
			// method again to add error to the database.
			log.error("Caught exception while trying to add message to database.");

			return Optional.empty();
		} finally {
			Common.safeClose(rs);
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	/**
	 * Gets an Error Log with the given id.
	 *
	 * @param id the id of the error log to get.
	 * @return the error log.
	 * @throws SQLException on database error.
	 */
	public static Optional<ErrorLog> getById(final int id) throws SQLException {
		java.sql.Connection con = null;
		java.sql.PreparedStatement ps = null;
		java.sql.ResultSet rs = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT * FROM starexec.GetErrorLogById(?)");
			ps.setInt(1, id);
			rs = ps.executeQuery();
			return ErrorLogs.getFirst(rs);
		} finally {
			Common.safeClose(rs);
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	/**
	 * Deletes the error log with the given id.
	 *
	 * @param id the id of the error log to delete.
	 * @throws SQLException on database error.
	 */
	public static void deleteWithId(final int id) throws SQLException {
		java.sql.Connection con = null;
		java.sql.PreparedStatement ps = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT starexec.DeleteErrorLogWithId(?)");
			ps.setInt(1, id);
			Common.executeAndDrain(ps);
		} finally {
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	/**
	 * Deletes logs before (not including) the given time.
	 *
	 * @param time delete logs before this time.
	 * @throws SQLException on database error.
	 */
	public static void deleteBefore(Timestamp time) throws SQLException {
		java.sql.Connection con = null;
		java.sql.PreparedStatement ps = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT starexec.DeleteErrorLogsBefore(?)");
			ps.setTimestamp(1, time);
			Common.executeAndDrain(ps);
		} finally {
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	public static boolean existBefore(Timestamp time) throws SQLException {
		java.sql.Connection con = null;
		java.sql.PreparedStatement ps = null;
		java.sql.ResultSet rs = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT 1 FROM starexec.error_logs WHERE time < ? LIMIT 1");
			ps.setTimestamp(1, time);
			rs = ps.executeQuery();
			return rs.next();
		} finally {
			Common.safeClose(rs);
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	/**
	 * Captures a bounded snapshot of error_logs for reporting: total row count, snapshot high-water mark id,
	 * and at most {@code maxLogs} most recent rows with {@code id <= maxId}.
	 *
	 * @param maxLogs maximum number of recent error logs to materialize.
	 * @return bounded snapshot of error logs.
	 * @throws SQLException on database error.
	 */
	public static ErrorLogSnapshot getReportSnapshot(final int maxLogs) throws SQLException {
		if (maxLogs < 0) {
			throw new IllegalArgumentException("maxLogs must be non-negative");
		}
		Connection con = null;
		PreparedStatement summaryPs = null;
		ResultSet summaryRs = null;
		PreparedStatement logsPs = null;
		ResultSet logsRs = null;
		try {
			con = Common.getConnection();
			summaryPs = con.prepareStatement(
				"SELECT COUNT(*), COALESCE(MAX(id), 0) FROM starexec.error_logs"
			);
			summaryRs = summaryPs.executeQuery();
			long totalCount = 0L;
			int maxId = 0;
			if (summaryRs.next()) {
				totalCount = summaryRs.getLong(1);
				maxId = summaryRs.getInt(2);
			}
			if (totalCount == 0L || maxId <= 0 || maxLogs == 0) {
				return new ErrorLogSnapshot(totalCount, maxId, new ArrayList<>());
			}
			logsPs = con.prepareStatement(
				"SELECT el.id, el.time, COALESCE(ll.name, 'ERROR') AS level, el.message "
					+ "FROM starexec.error_logs el "
					+ "LEFT JOIN starexec.log_levels ll ON el.log_level_id = ll.id "
					+ "WHERE el.id <= ? ORDER BY el.time DESC, el.id DESC LIMIT ?"
			);
			logsPs.setInt(1, maxId);
			logsPs.setInt(2, maxLogs);
			logsRs = logsPs.executeQuery();
			List<ErrorLog> logs = ErrorLogs.resultsToErrorLogs(logsRs);
			return new ErrorLogSnapshot(totalCount, maxId, logs);
		} finally {
			Common.safeClose(logsRs);
			Common.safeClose(logsPs);
			Common.safeClose(summaryRs);
			Common.safeClose(summaryPs);
			Common.safeClose(con);
		}
	}

	/**
	 * Deletes all error logs with {@code id <= maxId}, preserving any logs written after the snapshot.
	 *
	 * @param maxId inclusive upper bound on id to delete.
	 * @return number of rows deleted.
	 * @throws SQLException on database error.
	 */
	public static int deleteUpToId(final int maxId) throws SQLException {
		if (maxId <= 0) {
			return 0;
		}
		Connection con = null;
		PreparedStatement ps = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("DELETE FROM starexec.error_logs WHERE id <= ?");
			ps.setInt(1, maxId);
			return ps.executeUpdate();
		} finally {
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	/**
	 * Deletes error logs with {@code id <= maxId} and {@code time < cutoff}.
	 *
	 * @param maxId inclusive upper bound on id to consider.
	 * @param cutoff exclusive upper bound on timestamp to delete.
	 * @return number of rows deleted.
	 * @throws SQLException on database error.
	 */
	public static int deleteBeforeUpToId(final int maxId, final Timestamp cutoff) throws SQLException {
		if (maxId <= 0) {
			return 0;
		}
		Connection con = null;
		PreparedStatement ps = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("DELETE FROM starexec.error_logs WHERE id <= ? AND time < ?");
			ps.setInt(1, maxId);
			ps.setTimestamp(2, cutoff);
			return ps.executeUpdate();
		} finally {
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	public static List<ErrorLog> getAll() throws SQLException {
		java.sql.Connection con = null;
		java.sql.PreparedStatement ps = null;
		java.sql.ResultSet rs = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT * FROM starexec.GetAllErrorLogs()");
			rs = ps.executeQuery();
			return ErrorLogs.resultsToErrorLogs(rs);
		} finally {
			Common.safeClose(rs);
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	/**
	 * Deletes the given error logs, in one statement. A log added since they were read is not deleted.
	 *
	 * @param logs the logs to delete.
	 * @throws SQLException on database error.
	 */
	public static void delete(final List<ErrorLog> logs) throws SQLException {
		if (logs.isEmpty()) {
			return;
		}
		final Integer[] ids = logs.stream().map(ErrorLog::getId).toArray(Integer[]::new);
		Connection con = null;
		PreparedStatement ps = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("DELETE FROM starexec.error_logs WHERE id = ANY(?)");
			ps.setArray(1, con.createArrayOf("integer", ids));
			ps.executeUpdate();
		} finally {
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	/**
	 * Gets logs since (including) this time.
	 *
	 * @param time the time to get logs since.
	 * @return the logs since the given time as a list.
	 * @throws SQLException on database error.
	 */
	public static List<ErrorLog> getSince(Timestamp time) throws SQLException {
		java.sql.Connection con = null;
		java.sql.PreparedStatement ps = null;
		java.sql.ResultSet rs = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT * FROM starexec.GetErrorLogsSince(?)");
			ps.setTimestamp(1, time);
			rs = ps.executeQuery();
			return ErrorLogs.resultsToErrorLogs(rs);
		} finally {
			Common.safeClose(rs);
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	/**
	 * Gets the first error log in a set of error log results.
	 *
	 * @param results the result set to get the logs from.
	 * @return the first log or an empty optional if there were no logs.
	 * @throws SQLException
	 */
	private static Optional<ErrorLog> getFirst(ResultSet results) throws SQLException {
		List<ErrorLog> logs = resultsToErrorLogs(results);
		return !logs.isEmpty() ? Optional.of(logs.get(0)) : Optional.empty();
	}

	/**
	 * Converts a result set to a set of error logs.
	 *
	 * @param results the result set to get error logs from.
	 * @return the list of error logs from the result set.
	 * @throws SQLException on database error.
	 */
	private static List<ErrorLog> resultsToErrorLogs(ResultSet results) throws SQLException {
		List<ErrorLog> errorLogs = new ArrayList<>();
		while (results.next()) {
			int id = results.getInt("id");
			String levelName = results.getString("level");
			StarLevel level = levelName != null ? StarLevel.valueOf(levelName) : StarLevel.ERROR;
			Timestamp time = results.getTimestamp("time");
			String message = results.getString("message");

			errorLogs.add(new ErrorLog(id, message, level, time));
		}

		return errorLogs;
	}
}
