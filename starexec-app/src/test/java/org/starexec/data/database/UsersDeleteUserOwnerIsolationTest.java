package org.starexec.data.database;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.constants.R;
import org.starexec.data.to.Benchmark;
import org.starexec.data.to.Job;
import org.starexec.data.to.Solver;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that {@link Users#deleteUser(int)} cleans up picture artifacts strictly for solvers
 * and benchmarks owned by the deleted user (including recycled primitives) and never deletes
 * public or shared solver/benchmark pictures owned by other users.
 */
public class UsersDeleteUserOwnerIsolationTest {

	private static Solver solver(int id, int ownerId) {
		Solver s = new Solver();
		s.setId(id);
		s.setUserId(ownerId);
		return s;
	}

	private static Benchmark benchmark(int id, int ownerId) {
		Benchmark b = new Benchmark();
		b.setId(id);
		b.setUserId(ownerId);
		return b;
	}

	private static ResultSet idResultSet(int... ids) throws SQLException {
		ResultSet rs = mock(ResultSet.class);
		int[] idx = {-1};
		when(rs.next()).thenAnswer(inv -> {
			idx[0]++;
			return idx[0] < ids.length;
		});
		when(rs.getInt(1)).thenAnswer(inv -> ids[idx[0]]);
		when(rs.getInt("id")).thenAnswer(inv -> ids[idx[0]]);
		return rs;
	}

	@Test
	public void deleteUserPreservesOtherUsersPublicAndSharedPrimitivePictures(@TempDir Path tempDir) throws Exception {
		Path solversRoot = Files.createDirectories(tempDir.resolve("solvers"));
		Path benchmarksRoot = Files.createDirectories(tempDir.resolve("benchmarks"));
		Path picturesRoot = Files.createDirectories(tempDir.resolve("pictures"));
		Path userPics = Files.createDirectories(picturesRoot.resolve("users"));
		Path solverPics = Files.createDirectories(picturesRoot.resolve("solvers"));
		Path benchPics = Files.createDirectories(picturesRoot.resolve("benchmarks"));

		// Victim user 44's own files and pictures (active + recycled)
		Files.createDirectories(solversRoot.resolve("44"));
		Files.createDirectories(benchmarksRoot.resolve("44"));
		Path victimUserPic = Files.writeString(userPics.resolve("Pic44_org.jpg"), "victim-user");
		Path victimActiveSolverPic = Files.writeString(solverPics.resolve("Pic101_org.jpg"), "victim-solver-active");
		Path victimRecycledSolverPic = Files.writeString(solverPics.resolve("Pic102_thn.jpg"), "victim-solver-recycled");
		Path victimActiveBenchPic = Files.writeString(benchPics.resolve("Pic301_org.jpg"), "victim-bench-active");
		Path victimRecycledBenchPic = Files.writeString(benchPics.resolve("Pic302_thn.jpg"), "victim-bench-recycled");

		// Another user 99's public/shared solver and benchmark pictures (MUST NEVER be deleted)
		Path otherPublicSolverOrg = Files.writeString(solverPics.resolve("Pic201_org.jpg"), "other-solver-public");
		Path otherPublicSolverThn = Files.writeString(solverPics.resolve("Pic201_thn.jpg"), "other-solver-public-thn");
		Path otherSharedBenchOrg = Files.writeString(benchPics.resolve("Pic401_org.jpg"), "other-bench-shared");
		Path otherSharedBenchThn = Files.writeString(benchPics.resolve("Pic401_thn.jpg"), "other-bench-shared-thn");

		AtomicBoolean autoCommit = new AtomicBoolean(true);
		Connection con = mock(Connection.class);
		doAnswer(inv -> {
			autoCommit.set(inv.getArgument(0));
			return null;
		}).when(con).setAutoCommit(anyBoolean());
		when(con.getAutoCommit()).thenAnswer(inv -> autoCommit.get());
		when(con.getNetworkTimeout()).thenReturn(30_000);
		when(con.createArrayOf(eq("TEXT"), any())).thenReturn(mock(Array.class));

		PreparedStatement timeoutPs = mock(PreparedStatement.class);
		PreparedStatement idleTimeoutPs = mock(PreparedStatement.class);
		PreparedStatement lockLifecyclePs = mock(PreparedStatement.class);
		ResultSet lockLifecycleRs = mock(ResultSet.class);
		when(lockLifecyclePs.executeQuery()).thenReturn(lockLifecycleRs);
		when(lockLifecycleRs.next()).thenReturn(false);

		PreparedStatement userExistsPs = mock(PreparedStatement.class);
		ResultSet userExistsRs = mock(ResultSet.class);
		when(userExistsPs.executeQuery()).thenReturn(userExistsRs);
		when(userExistsRs.next()).thenReturn(true);

		PreparedStatement lockStoragePs = mock(PreparedStatement.class);
		PreparedStatement assertStoragePs = mock(PreparedStatement.class);
		PreparedStatement deleteUserPs = mock(PreparedStatement.class);

		PreparedStatement ownedSolversPs = mock(PreparedStatement.class);
		ResultSet ownedSolversRs = idResultSet(101, 102);
		when(ownedSolversPs.executeQuery()).thenReturn(ownedSolversRs);
		PreparedStatement ownedBenchesPs = mock(PreparedStatement.class);
		ResultSet ownedBenchesRs = idResultSet(301, 302);
		when(ownedBenchesPs.executeQuery()).thenReturn(ownedBenchesRs);

		when(con.prepareStatement("SELECT set_config('statement_timeout', ?, true)")).thenReturn(timeoutPs);
		when(con.prepareStatement("SELECT set_config('idle_in_transaction_session_timeout', ?, true)"))
				.thenReturn(idleTimeoutPs);
		when(con.prepareStatement("SELECT starexec.LockUserJobLifecycle(?)")).thenReturn(lockLifecyclePs);
		when(con.prepareStatement("SELECT id FROM starexec.users WHERE id = ?")).thenReturn(userExistsPs);
		when(con.prepareStatement("SELECT starexec.lock_user_solver_storage_for_deletion(?)")).thenReturn(lockStoragePs);
		when(con.prepareStatement("SELECT starexec.assert_user_solver_storage_deletable(?,?)")).thenReturn(assertStoragePs);
		when(con.prepareStatement("SELECT starexec.DeleteUser(?)")).thenReturn(deleteUserPs);
		when(con.prepareStatement("SELECT id FROM starexec.solvers WHERE user_id = ?")).thenReturn(ownedSolversPs);
		when(con.prepareStatement("SELECT id FROM starexec.benchmarks WHERE user_id = ?")).thenReturn(ownedBenchesPs);

		try (MockedStatic<Common> common = Mockito.mockStatic(Common.class, Mockito.CALLS_REAL_METHODS);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class);
			 MockedStatic<Jobs> jobs = Mockito.mockStatic(Jobs.class);
			 MockedStatic<Solvers> solvers = Mockito.mockStatic(Solvers.class, Mockito.CALLS_REAL_METHODS);
			 MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class, Mockito.CALLS_REAL_METHODS);
			 MockedStatic<R> constants = Mockito.mockStatic(R.class)) {

			common.when(Common::getConnection).thenReturn(con);
			spaces.when(() -> Spaces.getPersonalSpace(44)).thenReturn(null);
			jobs.when(() -> Jobs.getByUserId(44)).thenReturn(Collections.<Job>emptyList());
			// Simulate real getByUser behavior: returns owned + another user's public/shared primitives
			solvers.when(() -> Solvers.getByUser(44)).thenReturn(List.of(solver(101, 44), solver(201, 99)));
			benchmarks.when(() -> Benchmarks.getByUser(44)).thenReturn(List.of(benchmark(301, 44), benchmark(401, 99)));
			constants.when(R::getSolverPath).thenReturn(solversRoot.toString());
			constants.when(R::getBenchmarkPath).thenReturn(benchmarksRoot.toString());
			constants.when(R::getPicturePath).thenReturn(picturesRoot.toString());

			assertTrue(Users.deleteUser(44));
		}

		// Other user's public/shared solver and benchmark pictures MUST survive untouched
		assertTrue(Files.exists(otherPublicSolverOrg), "other user's public solver _org picture must not be deleted");
		assertTrue(Files.exists(otherPublicSolverThn), "other user's public solver _thn picture must not be deleted");
		assertTrue(Files.exists(otherSharedBenchOrg), "other user's shared benchmark _org picture must not be deleted");
		assertTrue(Files.exists(otherSharedBenchThn), "other user's shared benchmark _thn picture must not be deleted");

		// Victim user's own active AND recycled primitive pictures MUST be cleaned up
		assertFalse(Files.exists(victimUserPic), "deleted user's own profile picture must be removed");
		assertFalse(Files.exists(victimActiveSolverPic), "deleted user's active solver picture must be removed");
		assertFalse(Files.exists(victimRecycledSolverPic), "deleted user's recycled solver picture must be removed");
		assertFalse(Files.exists(victimActiveBenchPic), "deleted user's active benchmark picture must be removed");
		assertFalse(Files.exists(victimRecycledBenchPic), "deleted user's recycled benchmark picture must be removed");
	}
}
