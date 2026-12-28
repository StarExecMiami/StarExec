package org.starexec.test.junit.database;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.starexec.data.database.Common;
import org.starexec.test.util.DatabaseTestSupport;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class BenchmarksSqlRegressionTest extends Common {
	@BeforeAll
	public static void requireDatabase() {
		DatabaseTestSupport.assumeDatabaseAvailable("BenchmarksSqlRegressionTest");
		Common.initialize();
	}

	@Test
	public void testGetBenchmarkByIdIncludesAllProcessorColumns() throws Exception {
		withFixture(fixture -> {
			try (PreparedStatement ps = fixture.con.prepareStatement("SELECT * FROM starexec.GetBenchmarkById(?)")) {
				ps.setInt(1, fixture.benchId);
				try (ResultSet rs = ps.executeQuery()) {
					assertTrue(rs.next(), "Should return a row");
					assertProcessorColumnsPresent(rs);
				}
			}
		});
	}

	@Test
	public void testGetBenchmarksByOwnerIncludesAllProcessorColumns() throws Exception {
		withFixture(fixture -> {
			try (PreparedStatement ps = fixture.con.prepareStatement("SELECT * FROM starexec.GetBenchmarksByOwner(?)")) {
				ps.setInt(1, fixture.userId);
				try (ResultSet rs = ps.executeQuery()) {
					assertBenchPresentInResult(rs, fixture.benchId, "id");
				}
			}
		});
	}

	@Test
	public void testGetSpaceBenchmarksByIdIncludesAllProcessorColumns() throws Exception {
		withFixture(fixture -> {
			try (PreparedStatement ps = fixture.con.prepareStatement("SELECT * FROM starexec.GetSpaceBenchmarksById(?)")) {
				ps.setInt(1, fixture.spaceId);
				try (ResultSet rs = ps.executeQuery()) {
					assertBenchPresentInResult(rs, fixture.benchId, "bench_id");
				}
			}
		});
	}

	@Test
	public void testGetPublicBenchmarksIncludesAllProcessorColumns() throws Exception {
		withFixture(fixture -> {
			try (PreparedStatement ps = fixture.con.prepareStatement("SELECT * FROM starexec.GetPublicBenchmarks()")) {
				try (ResultSet rs = ps.executeQuery()) {
					assertBenchPresentInResult(rs, fixture.benchId, "id");
				}
			}
		});
	}

	@Test
	public void testGetBenchmarksInSharedSpacesIncludesAllProcessorColumns() throws Exception {
		withFixture(fixture -> {
			try (PreparedStatement ps = fixture.con.prepareStatement("SELECT * FROM starexec.GetBenchmarksInSharedSpaces(?)")) {
				ps.setInt(1, fixture.userId);
				try (ResultSet rs = ps.executeQuery()) {
					assertBenchPresentInResult(rs, fixture.benchId, "id");
				}
			}
		});
	}

	@Test
	public void testGetRecycledBenchmarkIdsAndPathsExcludeDeletedTombstones() throws Exception {
		withFixture(fixture -> {
			int targetUser = insertUser(fixture.con, 0L);
			int otherUser = insertUser(fixture.con, 0L);

			String activeRecycledPath = "/tmp/bench-recycled-active-" + UUID.randomUUID();
			int activeRecycled = insertBenchmark(fixture.con, targetUser, fixture.processorId, activeRecycledPath, false, true);
			insertBenchmark(fixture.con, targetUser, fixture.processorId, "/tmp/bench-recycled-deleted-" + UUID.randomUUID(), true, true);
			insertBenchmark(fixture.con, targetUser, fixture.processorId, "/tmp/bench-normal-active-" + UUID.randomUUID(), false, false);
			insertBenchmark(fixture.con, targetUser, fixture.processorId, "/tmp/bench-normal-deleted-" + UUID.randomUUID(), true, false);
			insertBenchmark(fixture.con, otherUser, fixture.processorId, "/tmp/bench-other-recycled-" + UUID.randomUUID(), false, true);

			Set<Integer> ids = new HashSet<>();
			try (PreparedStatement ps = fixture.con.prepareStatement("SELECT id FROM starexec.GetRecycledBenchmarkIds(?)")) {
				ps.setInt(1, targetUser);
				try (ResultSet rs = ps.executeQuery()) {
					while (rs.next()) {
						ids.add(rs.getInt("id"));
					}
				}
			}
			assertEquals(Set.of(activeRecycled), ids, "GetRecycledBenchmarkIds must exclude deleted tombstones");

			Set<String> paths = new HashSet<>();
			try (PreparedStatement ps = fixture.con.prepareStatement("SELECT path FROM starexec.GetRecycledBenchmarkPaths(?)")) {
				ps.setInt(1, targetUser);
				try (ResultSet rs = ps.executeQuery()) {
					while (rs.next()) {
						paths.add(rs.getString("path"));
					}
				}
			}
			assertEquals(Set.of(activeRecycledPath), paths, "GetRecycledBenchmarkPaths must exclude deleted tombstones");
		});
	}

	@Test
	public void testGetRecycledSolverIdsExcludesDeletedTombstones() throws Exception {
		withFixture(fixture -> {
			int targetUser = insertUser(fixture.con, 0L);
			int otherUser = insertUser(fixture.con, 0L);

			int activeRecycled = insertSolver(fixture.con, targetUser, "/tmp/solver-recycled-active-" + UUID.randomUUID(), 100L, false, true);
			insertSolver(fixture.con, targetUser, "/tmp/solver-recycled-deleted-" + UUID.randomUUID(), 0L, true, true);
			insertSolver(fixture.con, targetUser, "/tmp/solver-normal-active-" + UUID.randomUUID(), 100L, false, false);
			insertSolver(fixture.con, targetUser, "/tmp/solver-normal-deleted-" + UUID.randomUUID(), 0L, true, false);
			insertSolver(fixture.con, otherUser, "/tmp/solver-other-recycled-" + UUID.randomUUID(), 100L, false, true);

			Set<Integer> ids = new HashSet<>();
			try (PreparedStatement ps = fixture.con.prepareStatement("SELECT id FROM starexec.GetRecycledSolverIds(?)")) {
				ps.setInt(1, targetUser);
				try (ResultSet rs = ps.executeQuery()) {
					while (rs.next()) {
						ids.add(rs.getInt("id"));
					}
				}
			}
			assertEquals(Set.of(activeRecycled), ids, "GetRecycledSolverIds must exclude deleted tombstones");
		});
	}

	@Test
	public void testRequestRecycledSolverDeletionsRetainsUnsettledTombstoneRetry() throws Exception {
		withFixture(fixture -> {
			int targetUser = insertUser(fixture.con, 500L);

			int activeRecycled = insertSolver(fixture.con, targetUser, "/tmp/solver-del-active-" + UUID.randomUUID(), 100L, false, true);
			int unsettledTombstone = insertSolver(fixture.con, targetUser, "/tmp/solver-del-retry-" + UUID.randomUUID(), 200L, true, true);
			insertSolver(fixture.con, targetUser, "/tmp/solver-del-settled-" + UUID.randomUUID(), 0L, true, true);

			Set<Integer> requestedIds = new HashSet<>();
			try (PreparedStatement ps = fixture.con.prepareStatement("SELECT solver_id FROM starexec.request_recycled_solver_deletions(?)")) {
				ps.setInt(1, targetUser);
				try (ResultSet rs = ps.executeQuery()) {
					while (rs.next()) {
						requestedIds.add(rs.getInt("solver_id"));
					}
				}
			}
			assertEquals(
					Set.of(activeRecycled, unsettledTombstone),
					requestedIds,
					"request_recycled_solver_deletions must preserve tombstone retry when disk_size > 0");
		});
	}

	private interface SqlFixtureConsumer {
		void accept(Fixture fixture) throws Exception;
	}

	private static final class Fixture {
		private final Connection con;
		private final int userId;
		private final int spaceId;
		private final int processorId;
		private final int benchId;

		private Fixture(Connection con, int userId, int spaceId, int processorId, int benchId) {
			this.con = con;
			this.userId = userId;
			this.spaceId = spaceId;
			this.processorId = processorId;
			this.benchId = benchId;
		}
	}

	private void withFixture(SqlFixtureConsumer consumer) throws Exception {
		try (Connection con = Common.getConnection()) {
			con.setAutoCommit(false);
			try {
				consumer.accept(createFixture(con));
			} finally {
				// The fixture is never committed. Closing does not reset the connection: the pool
				// would hand it to the next borrower with autocommit still off (see
				// Common.runTransactional), so restore it after the rollback.
				try {
					con.rollback();
				} finally {
					con.setAutoCommit(true);
				}
			}
		}
	}

	private Fixture createFixture(Connection con) throws SQLException {
		int userId = selectSingleInt(con, "SELECT id FROM users WHERE email='admin' LIMIT 1");
		int spaceId = selectSingleInt(con, "SELECT id FROM spaces WHERE name='root' LIMIT 1");
		int processorId = insertProcessor(con, spaceId);
		int benchId = insertBenchmark(con, userId, processorId);
		associateBenchmark(con, benchId, spaceId);
		return new Fixture(con, userId, spaceId, processorId, benchId);
	}

	private static int insertUser(Connection con, long diskSize) throws SQLException {
		String sql = "INSERT INTO starexec.users (email, first_name, last_name, institution, created, password, disk_quota, job_pair_quota, disk_size) " +
				"VALUES (?, 'Recycled', 'Regression', 'synthetic', now(), 'synthetic', 1000000, 100, ?) RETURNING id";
		try (PreparedStatement ps = con.prepareStatement(sql)) {
			ps.setString(1, "rec-" + UUID.randomUUID() + "@ex.invalid");
			ps.setLong(2, diskSize);
			try (ResultSet rs = ps.executeQuery()) {
				rs.next();
				return rs.getInt(1);
			}
		}
	}

	private static int insertSolver(
			Connection con, int userId, String path, long diskSize, boolean deleted, boolean recycled) throws SQLException {
		String sql = "INSERT INTO starexec.solvers (user_id, name, uploaded, path, disk_size, deleted, recycled, build_status) " +
				"VALUES (?, ?, ?, ?, ?, ?, ?, 0) RETURNING id";
		try (PreparedStatement ps = con.prepareStatement(sql)) {
			ps.setInt(1, userId);
			ps.setString(2, "solver-" + UUID.randomUUID());
			ps.setTimestamp(3, new Timestamp(System.currentTimeMillis()));
			ps.setString(4, path);
			ps.setLong(5, diskSize);
			ps.setBoolean(6, deleted);
			ps.setBoolean(7, recycled);
			try (ResultSet rs = ps.executeQuery()) {
				rs.next();
				return rs.getInt(1);
			}
		}
	}

	private static int insertProcessor(Connection con, int communityId) throws SQLException {
		String sql = "INSERT INTO processors (name, description, path, community, processor_type, disk_size, preserve_input, syntax_id, time_limit) " +
				"VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id";
		try (PreparedStatement ps = con.prepareStatement(sql)) {
			ps.setString(1, "proc-" + UUID.randomUUID());
			ps.setString(2, "regression processor");
			ps.setString(3, "/tmp/proc-" + UUID.randomUUID());
			ps.setInt(4, communityId);
			ps.setShort(5, (short) 0);
			ps.setLong(6, 1024L);
			ps.setBoolean(7, true);
			ps.setInt(8, 1);
			ps.setShort(9, (short) 15);
			try (ResultSet rs = ps.executeQuery()) {
				rs.next();
				return rs.getInt(1);
			}
		}
	}

	private static int insertBenchmark(Connection con, int userId, int processorId) throws SQLException {
		return insertBenchmark(con, userId, processorId, "/tmp/bench-" + UUID.randomUUID(), false, false);
	}

	private static int insertBenchmark(
			Connection con, int userId, int processorId, String path, boolean deleted, boolean recycled) throws SQLException {
		String sql = "INSERT INTO benchmarks (user_id, name, bench_type, uploaded, path, description, downloadable, disk_size, deleted, recycled) " +
				"VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id";
		try (PreparedStatement ps = con.prepareStatement(sql)) {
			ps.setInt(1, userId);
			ps.setString(2, "bench-" + UUID.randomUUID());
			ps.setInt(3, processorId);
			ps.setTimestamp(4, new Timestamp(System.currentTimeMillis()));
			ps.setString(5, path);
			ps.setString(6, "regression benchmark");
			ps.setBoolean(7, true);
			ps.setLong(8, 2048L);
			ps.setBoolean(9, deleted);
			ps.setBoolean(10, recycled);
			try (ResultSet rs = ps.executeQuery()) {
				rs.next();
				return rs.getInt(1);
			}
		}
	}

	private static void associateBenchmark(Connection con, int benchId, int spaceId) throws SQLException {
		try (PreparedStatement ps = con.prepareStatement("INSERT INTO bench_assoc (space_id, bench_id) VALUES (?, ?)")) {
			ps.setInt(1, spaceId);
			ps.setInt(2, benchId);
			ps.executeUpdate();
		}
	}

	private static int selectSingleInt(Connection con, String sql) throws SQLException {
		try (PreparedStatement ps = con.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
			if (!rs.next()) {
				throw new IllegalStateException("Query returned no rows: " + sql);
			}
			return rs.getInt(1);
		}
	}

	private static void assertBenchPresentInResult(ResultSet rs, int expectedBenchId, String columnLabel) throws SQLException {
		boolean found = false;
		while (rs.next()) {
			if (rs.getInt(columnLabel) == expectedBenchId) {
				assertProcessorColumnsPresent(rs);
				found = true;
				break;
			}
		}
		assertTrue(found, "Expected to find bench " + expectedBenchId + " in result set");
	}

	private static void assertProcessorColumnsPresent(ResultSet rs) throws SQLException {
		assertNotNull(rs.getObject("types_id"), "types_id missing");
		assertNotNull(rs.getObject("types_community"), "types_community missing");
		assertNotNull(rs.getObject("types_name"), "types_name missing");
		assertNotNull(rs.getObject("types_description"), "types_description missing");
		assertNotNull(rs.getObject("types_path"), "types_path missing");
		assertNotNull(rs.getObject("types_disk_size"), "types_disk_size missing");
		assertNotNull(rs.getObject("types_processor_type"), "types_processor_type missing");
		assertNotNull(rs.getObject("types_time_limit"), "types_time_limit missing");
		assertNotNull(rs.getObject("types_syntax_id"), "types_syntax_id missing");
	}
}
