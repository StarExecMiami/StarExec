package org.starexec.data.database;

import org.apache.commons.io.FileUtils;
import org.starexec.constants.PaginationQueries;
import org.starexec.constants.R;
import org.starexec.data.to.DefaultSettings;
import org.starexec.data.to.DefaultSettings.SettingType;
import org.starexec.data.to.Job;
import org.starexec.data.to.Space;
import org.starexec.data.to.AuthenticatedUserState;
import org.starexec.data.to.TrashSummary;
import org.starexec.data.to.User;
import org.starexec.data.to.Solver;
import org.starexec.data.to.Benchmark;
import org.starexec.exceptions.StarExecDatabaseException;
import org.starexec.exceptions.StarExecSecurityException;
import org.starexec.exceptions.UserDeletionBlockedException;
import org.starexec.logger.StarLogger;
import org.starexec.util.*;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.postgresql.util.PSQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Handles all database interaction for users
 */
public class Users {
	private static final StarLogger log = StarLogger.getLogger(Users.class);

	// Cache for isAdmin results to reduce database calls
	private static final ConcurrentHashMap<Integer, CacheEntry<Boolean>> isAdminCache = new ConcurrentHashMap<>();
	private static final long CACHE_DURATION_MS = TimeUnit.MINUTES.toMillis(5); // Cache for 5 minutes
	private static final int DELETE_USER_SOCKET_TIMEOUT_MS = 180_000;
	private static final String DELETE_USER_STATEMENT_TIMEOUT_EXTENDED = "150s";
	private static final String DELETE_USER_STATEMENT_TIMEOUT_DEFAULT = "25s";
	private static final int USER_CLEANUP_THREADS = 2;
	private static final int USER_CLEANUP_QUEUE_CAPACITY = 128;
	private static final long USER_CLEANUP_SHUTDOWN_TIMEOUT_SECONDS = 30L;
	private static final Object USER_CLEANUP_EXECUTOR_LOCK = new Object();
	private static final AtomicInteger USER_CLEANUP_THREAD_COUNTER = new AtomicInteger(0);
	private static volatile ThreadPoolExecutor userCleanupExecutor;

	/**
	 * Immutable, pre-resolved filesystem paths to remove after a user deletion
	 * transaction commits. Capturing every path before {@code con.commit()} ensures
	 * background cleanup never queries {@link R} or the database after the HTTP
	 * request thread returns.
	 */
	static final class UserFilesystemCleanupPlan {
		final int userId;
		final List<String> processorFiles;
		final Path processorRoot;
		final String solverDirectory;
		final String benchmarkDirectory;
		final List<String> jobDirectories;
		final List<String> userPictureFiles;
		final List<String> solverPictureFiles;
		final List<String> benchmarkPictureFiles;

		UserFilesystemCleanupPlan(
				int userId,
				List<String> processorFiles,
				Path processorRoot,
				String solverDirectory,
				String benchmarkDirectory,
				List<String> jobDirectories,
				List<String> userPictureFiles,
				List<String> solverPictureFiles,
				List<String> benchmarkPictureFiles
		) {
			this.userId = userId;
			this.processorFiles = Collections.unmodifiableList(new ArrayList<>(processorFiles));
			this.processorRoot = processorRoot;
			this.solverDirectory = solverDirectory;
			this.benchmarkDirectory = benchmarkDirectory;
			this.jobDirectories = Collections.unmodifiableList(new ArrayList<>(jobDirectories));
			this.userPictureFiles = Collections.unmodifiableList(new ArrayList<>(userPictureFiles));
			this.solverPictureFiles = Collections.unmodifiableList(new ArrayList<>(solverPictureFiles));
			this.benchmarkPictureFiles = Collections.unmodifiableList(new ArrayList<>(benchmarkPictureFiles));
		}

		List<String> allCleanupPaths() {
			List<String> paths = new ArrayList<>(
					processorFiles.size() + 2 + jobDirectories.size()
							+ userPictureFiles.size() + solverPictureFiles.size() + benchmarkPictureFiles.size());
			paths.addAll(processorFiles);
			if (solverDirectory != null) {
				paths.add(solverDirectory);
			}
			if (benchmarkDirectory != null) {
				paths.add(benchmarkDirectory);
			}
			paths.addAll(jobDirectories);
			paths.addAll(userPictureFiles);
			paths.addAll(solverPictureFiles);
			paths.addAll(benchmarkPictureFiles);
			return paths;
		}
	}

	static ThreadPoolExecutor getOrCreateUserCleanupExecutor() {
		ThreadPoolExecutor existing = userCleanupExecutor;
		if (existing != null && !existing.isShutdown()) {
			return existing;
		}
		synchronized (USER_CLEANUP_EXECUTOR_LOCK) {
			if (userCleanupExecutor == null || userCleanupExecutor.isShutdown()) {
				ThreadFactory factory = r -> {
					Thread t = new Thread(r, "starexec-user-cleanup-" + USER_CLEANUP_THREAD_COUNTER.incrementAndGet());
					t.setDaemon(false);
					return t;
				};
				ThreadPoolExecutor executor = new ThreadPoolExecutor(
						USER_CLEANUP_THREADS,
						USER_CLEANUP_THREADS,
						60L,
						TimeUnit.SECONDS,
						new LinkedBlockingQueue<>(USER_CLEANUP_QUEUE_CAPACITY),
						factory,
						new ThreadPoolExecutor.CallerRunsPolicy()
				);
				executor.allowCoreThreadTimeOut(true);
				userCleanupExecutor = executor;
			}
			return userCleanupExecutor;
		}
	}

	/**
	 * Gracefully drains pending post-commit user filesystem cleanup tasks during
	 * application shutdown so Tomcat exits without leaking worker threads.
	 */
	public static void shutdownUserCleanupExecutor() {
		shutdownUserCleanupExecutor(USER_CLEANUP_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
	}

	static boolean shutdownUserCleanupExecutor(long timeout, TimeUnit unit) {
		ThreadPoolExecutor executor;
		synchronized (USER_CLEANUP_EXECUTOR_LOCK) {
			executor = userCleanupExecutor;
			userCleanupExecutor = null;
		}
		if (executor == null) {
			return true;
		}
		executor.shutdown();
		try {
			if (!executor.awaitTermination(timeout, unit)) {
				int pending = executor.getQueue().size();
				List<Runnable> dropped = executor.shutdownNow();
				log.warn("shutdownUserCleanupExecutor: timed out after " + timeout + " " + unit
						+ " with " + pending + " queued task(s); forced shutdown dropped " + dropped.size() + " task(s)");
				return false;
			}
			return true;
		} catch (InterruptedException ie) {
			List<Runnable> dropped = executor.shutdownNow();
			log.warn("shutdownUserCleanupExecutor: interrupted while draining user cleanup tasks; dropped "
					+ dropped.size() + " task(s)", ie);
			Thread.currentThread().interrupt();
			return false;
		}
	}

	/**
	 * Deduplicates cleanup paths and drops paths strictly nested under a directory
	 * root already present in the list while preserving independent leaf files
	 * (such as pictures under shared directories).
	 */
	static List<String> pruneRedundantCleanupPaths(List<String> paths) {
		if (paths == null || paths.isEmpty()) {
			return Collections.emptyList();
		}
		Set<String> unique = new LinkedHashSet<>(paths.size());
		for (String path : paths) {
			if (path != null) {
				unique.add(path);
			}
		}
		List<String> pruned = new ArrayList<>(unique.size());
		for (String path : unique) {
			if (!hasStrictAncestorInSet(path, unique)) {
				pruned.add(path);
			}
		}
		return pruned;
	}

	private static boolean hasStrictAncestorInSet(String path, Set<String> candidates) {
		int slash = path.lastIndexOf('/');
		while (slash > 0) {
			String parent = path.substring(0, slash);
			if (candidates.contains(parent)) {
				return true;
			}
			slash = path.lastIndexOf('/', slash - 1);
		}
		return false;
	}

	private static class CacheEntry<T> {
		final T value;
		final long timestamp;

		CacheEntry(T value) {
			this.value = value;
			this.timestamp = System.currentTimeMillis();
		}

		boolean isExpired(long duration) {
			return (System.currentTimeMillis() - timestamp) > duration;
		}
	}

	/**
	 * Associates a user with a space (i.e. adds the user to the space)
	 *
	 * @param con     The connection to perform the database operation on
	 * @param userId  The id of the user to add to the space
	 * @param spaceId The space to add the user to
	 * @author Tyler Jensen
	 */
	private static void associate(Connection con, int userId, int spaceId) {
		java.sql.PreparedStatement ps = null;
		try {
			ps = con.prepareStatement("SELECT starexec.AddUserToSpace(?, ?)");
			ps.setInt(1, userId);
			ps.setInt(2, spaceId);
			// Function returns VOID; execute and ignore any result
			ps.execute();

			log.info("User [" + userId + "] added to space [" + spaceId + "]");
		} catch (Exception e) {
			log.error("associate", e);
		} finally {
			Common.safeClose(ps);
		}
	}

	/**
	 * Adds a new DefaultSettings object to the database. The type of the
	 * DefaultSettings object will be a USER
	 * settings
	 * object
	 *
	 * @param d The object to store in the database
	 * @return The new ID of the setting
	 */
	public static int createNewDefaultSettings(DefaultSettings d) {
		d.setType(SettingType.USER);
		return Settings.addNewSettingsProfile(d);
	}

	/**
	 * Gets the user preference for a default dataTables page size
	 *
	 * @param userId  The ID of the user having the setting changed
	 * @param newSize the number of elements in a default table page
	 * @return True on success and false otherwise
	 */
	public static boolean setDefaultPageSize(int userId, int newSize) throws StarExecDatabaseException {
		Connection con = null;
		java.sql.PreparedStatement procedure = null;

		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT starexec.SetDefaultPageSize(?,?)");
			procedure.setInt(1, userId);
			procedure.setInt(2, newSize);
			procedure.execute();
			return true;
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("User not found: " + userId, e);
			}
			log.error(e.getMessage(), e);
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
		}
		return false;
	}

	/**
	 * Gets the user preference for a default dataTables page size
	 *
	 * @param userId
	 * @return The integer default page size for the given user, or 10 (the system
	 *         default) if none could be found.
	 */
	public static int getDefaultPageSize(int userId) {
		Connection con = null;
		java.sql.PreparedStatement procedure = null;
		ResultSet results = null;

		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetDefaultPageSize(?)");
			procedure.setInt(1, userId);
			results = procedure.executeQuery();
			if (results.next()) {
				return results.getInt("pageSize");
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);

			Common.safeClose(results);
		}
		return 10;
	}

	/**
	 * Adds an association between a list of users and a space
	 *
	 * @param con     the database transaction to use
	 * @param userIds the ids of the users to add to a space
	 * @param spaceId the id of the space to add the users to
	 * @throws Exception
	 * @author Todd Elvers
	 */
	private static void associate(Connection con, List<Integer> userIds, int spaceId) {
		for (int uid : userIds) {
			Users.associate(con, uid, spaceId);
		}
	}

	/**
	 * Associates a user with a space (i.e. adds the user to the space)
	 *
	 * @param userId  The id of the user to add to the space
	 * @param spaceId The space to add the user to
	 * @return True if the operation was a success, false otherwise
	 * @author Tyler Jensen
	 */
	public static boolean associate(int userId, int spaceId) {
		Connection con = null;

		try {
			con = Common.getConnection();
			Users.associate(con, userId, spaceId);

			return true;
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
		}

		return false;
	}

	/**
	 * Associates the given users with the given space
	 *
	 * @param userIds       The users to add to the space. Nothing will happen if
	 *                      they are already present
	 * @param spaceId       The ID of the space to add users to
	 * @param hierarchy     True to add users to every space in the hierarchy rooted
	 *                      at spaceId, and false to only do the
	 *                      single space
	 * @param requestUserId The ID of the user making the request. If hierarchy is
	 *                      true, this is used to determine
	 *                      which
	 *                      subspaces to impact
	 * @return True on success and false otherwise
	 */
	public static boolean associate(List<Integer> userIds, int spaceId, boolean hierarchy, int requestUserId) {
		if (!hierarchy) {
			return associate(userIds, spaceId);
		} else {
			List<Space> subspaces = Spaces.trimSubSpaces(requestUserId,
					Spaces.getSubSpaceHierarchy(spaceId, requestUserId));
			List<Integer> subspaceIds = new LinkedList<>();

			// Add the destination space to the list of spaces to associate the user(s) with
			subspaceIds.add(spaceId);

			// Iterate once through all subspaces of the destination space to ensure the
			// user has addUser permissions
			// in each
			for (Space subspace : subspaces) {
				subspaceIds.add(subspace.getId());
			}
			return associate(userIds, subspaceIds);
		}
	}

	/**
	 * Associates a group of users user with a space (i.e. adds the user to the
	 * space)
	 *
	 * @param userIds The id's of the users to add to the space
	 * @param spaceId The space to add the users to
	 * @return True if the operation was a success, false otherwise
	 * @author Tyler Jensen
	 */
	public static boolean associate(List<Integer> userIds, int spaceId) {
		List<Integer> space = new ArrayList<>();
		space.add(spaceId);
		return associate(userIds, space);
	}

	/**
	 * Adds an association between a list of users and a list of spaces, in an
	 * all-or-none fashion
	 *
	 * @param userIds  the ids of the users to add to the spaces
	 * @param spaceIds the ids of the spaces to add the users to
	 * @return true iff all spaces in spaceIds successfully have all users in
	 *         userIds add to them, false otherwise
	 * @author Todd Elvers
	 */
	public static boolean associate(List<Integer> userIds, List<Integer> spaceIds) {
		Connection con = null;

		try {
			con = Common.getConnection();
			Common.beginTransaction(con);

			// For each space id in spaceIds, add all the users to it
			for (int spaceId : spaceIds) {
				Users.associate(con, userIds, spaceId);
			}

			log.info("Successfully added users " + userIds.toString() + " to spaces " + spaceIds.toString());
			Common.endTransaction(con);
			return true;
		} catch (Exception e) {
			log.error(e.getMessage(), e);
			Common.doRollback(con);
		} finally {
			Common.safeClose(con);
		}
		log.error("Failed to add users " + userIds.toString() + " to spaces " + spaceIds.toString());
		return false;
	}

	/**
	 * Given a ResultSet currently pointing at a row with a user in it, returns that
	 * user.
	 *
	 * @param results
	 * @return
	 * @throws SQLException
	 */
	private static List<User> resultsToUsers(ResultSet results) throws SQLException {
		List<User> users = new ArrayList<>();
		while (results.next()) {
			User u = new User();
			Integer id = ResultSetUtils.getInt(results, "id");
			if (id == null) {
				throw new SQLException("User id column is null in result set");
			}
			u.setId(id);
			u.setEmail(ResultSetUtils.getString(results, "email"));
			u.setFirstName(ResultSetUtils.getString(results, "first_name"));
			u.setLastName(ResultSetUtils.getString(results, "last_name"));
			u.setInstitution(ResultSetUtils.getString(results, "institution"));
			u.setCreateDate(ResultSetUtils.getTimestamp(results, "created"));
			Long diskQuota = ResultSetUtils.getLong(results, "disk_quota");
			u.setDiskQuota(diskQuota == null ? 0L : diskQuota);
			Boolean subscribedToReports = ResultSetUtils.getBoolean(results, "subscribed_to_reports");
			u.setSubscribedToReports(Boolean.TRUE.equals(subscribedToReports));
			u.setRole(ResultSetUtils.getString(results, "role"));
			Integer pairQuota = ResultSetUtils.getInt(results, "job_pair_quota");
			u.setPairQuota(pairQuota == null ? 0 : pairQuota);
			Long diskUsage = ResultSetUtils.getLong(results, "disk_size");
			u.setDiskUsage(diskUsage == null ? 0L : diskUsage);
			Boolean subscribedToErrorLogs = ResultSetUtils.getBoolean(results, "subscribed_to_error_logs");
			u.setSubscribedToErrorLogs(Boolean.TRUE.equals(subscribedToErrorLogs));
			users.add(u);
		}
		return users;
	}

	/**
	 * Whether a user with this id exists, that is, has not been deleted.
	 *
	 * <p>Unlike {@link #get(int)}, a failed lookup is not an answer: the error is thrown, so that a
	 * caller deciding whether to delete a user's files cannot mistake a lost connection for a
	 * deleted user. Nor does it require a role, as get does.
	 *
	 * @param userId the id of the user
	 * @return true if the user's row exists
	 * @throws SQLException if the database could not be asked
	 */
	public static boolean exists(int userId) throws SQLException {
		return Common.query(
				"SELECT 1 FROM starexec.users WHERE id = ?", procedure -> procedure.setInt(1, userId), ResultSet::next);
	}

	/**
	 * Retrieves a user from the database given the user's id
	 *
	 * @param id the id of the user to get
	 * @return The user object associated with the user
	 * @author Tyler Jensen
	 */
	public static User get(int id) {
		Connection con = null;
		try {
			con = Common.getConnection();
			return Users.get(con, id);
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
		}

		return null;
	}

	public static User get(Connection con, int id) {
		java.sql.PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			procedure = con.prepareStatement("SELECT * FROM starexec.GetUserById(?)");
			procedure.setInt(1, id);
			results = procedure.executeQuery();

			List<User> users = resultsToUsers(results);
			if (!users.isEmpty()) {
				return users.get(0);
			}
			if (id != R.PUBLIC_USER_ID) {
				log.debug("Could not find user with id = " + id);
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return null;
	}

	/**
	 * Reads the authoritative account state for an already-authenticated user,
	 * from the database, on every call.
	 *
	 * <p>This exists because the servlet session caches a {@link User} object at
	 * login and never revalidates it. Deleting, suspending or demoting an account
	 * therefore had no effect on a session that was already open.</p>
	 *
	 * <p>Three reads are required and none of them is redundant:</p>
	 * <ol>
	 *   <li>existence of the {@code users} row, which is the only read that may
	 *       conclude {@code ABSENT};</li>
	 *   <li>the complete role set, because {@code user_roles} is keyed by
	 *       {@code (email, role)} and cardinality must be measured rather than
	 *       assumed by a join that silently returns whichever row it likes;</li>
	 *   <li>construction of the {@link User} the session will carry.</li>
	 * </ol>
	 *
	 * @param con an open connection; the caller owns it
	 * @param userId the id held by the session being revalidated
	 * @return the account state, never null
	 */
	public static AuthenticatedUserState loadAuthenticatedUserState(Connection con, int userId) {
		final String method = "loadAuthenticatedUserState";

		// Read 1. The only read entitled to conclude that the account is gone.
		String email;
		try (PreparedStatement ps = con.prepareStatement("SELECT email FROM starexec.users WHERE id = ?")) {
			ps.setInt(1, userId);
			try (ResultSet results = ps.executeQuery()) {
				if (!results.next()) {
					return AuthenticatedUserState.absent();
				}
				email = results.getString("email");
			}
		} catch (SQLException e) {
			// Deliberately log.info: StarLogger routes error and warn through
			// ErrorLogs.add, which writes to the database that just failed.
			log.info(method, "user lookup failed for id=" + userId, e);
			return AuthenticatedUserState.error("user lookup failed");
		}

		if (email == null) {
			return AuthenticatedUserState.malformed("user row has no email");
		}

		// Read 2. The whole role set, ordered so the outcome cannot depend on
		// physical row order.
		List<String> roles = new ArrayList<>();
		try (PreparedStatement ps = con.prepareStatement(
				"SELECT role FROM starexec.user_roles WHERE email = ? ORDER BY role")) {
			ps.setString(1, email);
			try (ResultSet results = ps.executeQuery()) {
				while (results.next()) {
					roles.add(results.getString("role"));
				}
			}
		} catch (SQLException e) {
			log.info(method, "role lookup failed for id=" + userId, e);
			return AuthenticatedUserState.error("role lookup failed");
		}

		if (roles.size() != 1) {
			log.info(method, "user id=" + userId + " has " + roles.size()
					+ " role rows; the application models exactly one");
			return AuthenticatedUserState.malformed(roles.size() + " role rows");
		}
		final String role = roles.get(0);
		if (role == null) {
			return AuthenticatedUserState.malformed("role row has no role");
		}

		// Read 3. Users.get catches Exception and returns null, so null here is
		// ambiguous by construction: absent, failed, or malformed, with no way to
		// tell which from the return value. It must never be read as deletion.
		final User fresh = Users.get(con, userId);
		if (fresh == null) {
			log.info(method, "user construction returned null for id=" + userId
					+ " after existence and role were established; state is indeterminate");
			return AuthenticatedUserState.error("user construction indeterminate");
		}

		// The session carries `fresh`, and every downstream check reads
		// fresh.getRole(). If that disagrees with the role just validated, the
		// account changed between reads and neither value is authoritative.
		if (!role.equals(fresh.getRole())) {
			log.info(method, "role changed during refresh for id=" + userId
					+ ": validated=" + role + " constructed=" + fresh.getRole());
			return AuthenticatedUserState.error("role changed during refresh");
		}

		if (R.SUSPENDED_ROLE_NAME.equals(role) || R.UNAUTHORIZED_ROLE_NAME.equals(role)) {
			return AuthenticatedUserState.denied(fresh, role);
		}
		return AuthenticatedUserState.active(fresh, role);
	}

	/**
	 * Convenience overload that borrows a pooled connection.
	 *
	 * @param userId the id held by the session being revalidated
	 * @return the account state, never null; ERROR if no connection was available
	 */
	public static AuthenticatedUserState loadAuthenticatedUserState(int userId) {
		Connection con = null;
		try {
			con = Common.getConnection();
			return loadAuthenticatedUserState(con, userId);
		} catch (Exception e) {
			log.info("loadAuthenticatedUserState", "no connection for id=" + userId, e);
			return AuthenticatedUserState.error("no database connection");
		} finally {
			Common.safeClose(con);
		}
	}

	/**
	 * Retrieves a user from the database given the email address
	 *
	 * @param email The email of the user to retrieve
	 * @return The user object associated with the user
	 * @author Tyler Jensen
	 */
	public static User get(String email) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			// qualify the function with the schema to avoid depending on the search_path
			procedure = con.prepareStatement("SELECT * FROM starexec.GetUserByEmail(?)");
			procedure.setString(1, email);
			results = procedure.executeQuery();

			List<User> users = resultsToUsers(results);
			if (!users.isEmpty()) {
				return users.get(0);
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}

		return null;
	}

	/**
	 * @return A list of all users that will receive the Starexec report email
	 */
	public static List<User> getAllUsersSubscribedToReports() {
		return getUserListFromQuery("{SELECT * FROM starexec.GetAllUsersSubscribedToReports()}");
	}

	/**
	 * @return A list of all the admins in the system
	 */
	public static List<User> getAdmins() {
		return getUserListFromQuery("{SELECT * FROM starexec.GetAdmins()}");
	}

	/**
	 * NOTE: Make sure your your queries result-set has all the columns that
	 * resultsToUser checks for or it will throw
	 * an exception. Returns a list of users based on the sql database stored
	 * procedure that is input.
	 *
	 * @param sql An sql statement used for calling a database stored procedure.
	 * @return A List of users based on the sql procedure that was input.
	 * @author Albert Giegerich
	 */
	private static List<User> getUserListFromQuery(String sql) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			// strip surrounding braces if present (some callers pass strings like "{SELECT
			// ...}")
			String cleaned = sql;
			if (cleaned.startsWith("{") && cleaned.endsWith("}")) {
				cleaned = cleaned.substring(1, cleaned.length() - 1);
			}
			procedure = con.prepareStatement(cleaned);
			results = procedure.executeQuery();

			return resultsToUsers(results);
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return null;
	}

	/**
	 * Gets the number of Users in the whole system
	 *
	 * @return The integer number of users in the system
	 * @author Wyatt Kaiser
	 */

	public static int getCount() {
		Connection con = null;
		java.sql.PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetUserCount()");
			results = procedure.executeQuery();

			if (results.next()) {
				return results.getInt("userCount");
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(results);
			Common.safeClose(procedure);
		}
		return 0;
	}

	/**
	 * Gets the number of Users in a given space
	 *
	 * @param spaceId the id of the space to count the Users in
	 * @return the number of Users
	 * @author Todd Elvers
	 */
	public static int getCountInSpace(int spaceId) {
		return getCountInSpace(spaceId, "");
	}

	/**
	 * Gets the number of Users in a given space that match a given query
	 *
	 * @param spaceId the id of the space to count the Users in
	 * @param query   The query to match the users against
	 * @return the number of Users
	 * @author Eric Burns
	 */
	public static int getCountInSpace(int spaceId, String query) {
		Connection con = null;
		java.sql.PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetUserCountInSpaceWithQuery(?, ?)");
			procedure.setInt(1, spaceId);
			procedure.setString(2, query);
			results = procedure.executeQuery();

			if (results.next()) {
				return results.getInt("userCount");
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(results);
			Common.safeClose(procedure);
		}

		return 0;
	}

	public static boolean isDiskQuotaExceeded(int userId) {
		User user = Users.get(userId);
		if (user == null) {
			return false;
		}
		return user.getDiskQuota() <= Users.getDiskUsage(userId);
	}

	/**
	 * Iterates through every user in the DB, updating their disk_size fields in the
	 * DB.
	 *
	 * @return
	 */
	public static boolean updateAllUserDiskSizes() {
		Connection con = null;

		try {
			con = Common.getConnection();
			for (User u : Users.getUsersForNextPageAdmin(new DataTablesQuery(0, Integer.MAX_VALUE, 0, false, ""))) {
				java.sql.PreparedStatement ps = null;
				ResultSet rs = null;
				try {
					ps = con.prepareStatement("SELECT starexec.UpdateUserDiskUsage(?)");
					ps.setInt(1, u.getId());
					rs = ps.executeQuery();
					long difference = 0;
					if (rs.next()) {
						difference = rs.getLong(1);
					}

					if (difference != 0) {
						log.info(
								"Disk usage did not match between users table " + "and other tables for user "
										+ u.getId()
										+ ". Difference was " + difference);
					}
				} finally {
					Common.safeClose(rs);
					Common.safeClose(ps);
				}
			}
			return true;
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
		}
		return false;
	}

	/**
	 * Gets the number of bytes a user is consuming on disk by returning the
	 * disk_usage column from the users table.
	 *
	 * @param userId the id of the user to get the disk usage of
	 * @return the disk usage of the given user, or 0 if not found or on error
	 */
	public static long getDiskUsage(int userId) {
		try (Connection con = Common.getConnection();
		     PreparedStatement procedure = con.prepareStatement(
		         "SELECT * FROM starexec.GetUserDiskUsage(?)")) {
			procedure.setInt(1, userId);

			try (ResultSet results = procedure.executeQuery()) {
				if (results.next()) {
					return results.getLong("disk_size");
				}
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		}

		return 0;
	}

	/**
	 * Gets the count and total disk size (bytes) of active (non-deleted) recycled
	 * solvers and benchmarks for the given user.
	 *
	 * @param userId the id of the user
	 * @return a {@link TrashSummary}, or {@code null} on lookup error so callers fail open
	 */
	public static TrashSummary getTrashSummary(int userId) {
		try (Connection con = Common.getConnection();
		     PreparedStatement procedure = con.prepareStatement(
		         "SELECT * FROM starexec.GetUserTrashSummary(?)")) {
			procedure.setInt(1, userId);

			try (ResultSet results = procedure.executeQuery()) {
				if (results.next()) {
					long solverCount = results.getLong("solver_count");
					long benchmarkCount = results.getLong("benchmark_count");
					long totalBytes = results.getLong("total_bytes");
					return new TrashSummary(solverCount, benchmarkCount, totalBytes);
				}
			}
			return TrashSummary.EMPTY;
		} catch (Exception e) {
			log.warn("getTrashSummary", "Failed to load trash summary for user " + userId, e);
			return null;
		}
	}

	/**
	 * Returns the (hashed) password of the given user.
	 *
	 * @param userId the user ID of the user to get the password of
	 * @return The (hashed) password for the user
	 * @author Skylar Stark
	 */
	public static String getPassword(int userId) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetPasswordById(?)");
			procedure.setInt(1, userId);
			results = procedure.executeQuery();

			if (results.next()) {
				return results.getString("password");
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}

		return null;
	}

	/**
	 * Retrieves an unregistered user from the database given their user_id. This is
	 * a helper method for user
	 * registration and shouldn't be used anywhere else.
	 *
	 * @param id The id of the unregistered user to retrieve
	 * @return the unregistered User object if one exists, null otherwise
	 * @author Todd Elvers
	 */
	public static User getUnregistered(int id) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetUnregisteredUserById(?)");
			procedure.setInt(1, id);
			results = procedure.executeQuery();

			List<User> users = resultsToUsers(results);
			if (!users.isEmpty()) {
				return users.get(0);
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(results);
			Common.safeClose(procedure);
		}

		return null;
	}

	/**
	 * Subscribes a user to error log reports.
	 *
	 * @param userId the user to subscribe.
	 * @throws SQLException on database error.
	 */
	public static void subscribeToErrorLogs(int userId) throws SQLException, StarExecDatabaseException {
		Connection con = null;
		java.sql.PreparedStatement ps = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT starexec.SubscribeUserToErrorLogs(?)");
			ps.setInt(1, userId);
			ps.execute();
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("User not found: " + userId, e);
			}
			throw e;
		} finally {
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	/**
	 * Unsubscribes a user from error log reports.
	 *
	 * @param userId the user to unsubscribe.
	 * @throws SQLException on database error.
	 */
	public static void unsubscribeUserFromErrorLogs(int userId) throws SQLException, StarExecDatabaseException {
		Connection con = null;
		java.sql.PreparedStatement ps = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT starexec.UnsubscribeUserFromErrorLogs(?)");
			ps.setInt(1, userId);
			ps.execute();
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("User not found: " + userId, e);
			}
			throw e;
		} finally {
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	public static List<User> getUsersSubscribedToErrorLogs() throws SQLException {
		Connection con = null;
		java.sql.PreparedStatement ps = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT * FROM starexec.GetAllUsersSubscribedToErrorLogs()");
			results = ps.executeQuery();
			return resultsToUsers(results);
		} finally {
			Common.safeClose(results);
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	/**
	 * Returns true if a user is already registered with a given e-mail
	 *
	 * @param email - the email of the user to search for
	 * @return true if user exists; false if no user with that e-mail
	 * @author Wyatt Kaiser
	 */

	public static boolean getUserByEmail(String email) {
		Connection con = null;
		java.sql.PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetUserByEmail(?)");
			procedure.setString(1, email);
			results = procedure.executeQuery();

			return results.next();
		} catch (Exception e) {
			// Database errors can echo the bound address; omit exception details.
			log.error("Failed to check whether an email address is registered");
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return false;
	}

	private static String getUserOrderColumn(int columnIndex) {
		switch (columnIndex) {
			case 0:
				return "full_name";
			case 1:
				return "institution";
			case 2:
				return "email";
		}

		return "full_name";
	}

	/**
	 * Gets the minimal number of Users necessary in order to service the client's
	 * request for the next page of
	 * Users in
	 * their DataTables object
	 *
	 * @param query   a DataTablesQuery object
	 * @param spaceId the id of the space to get the Users from
	 * @return a list of 10, 25, 50, or 100 Users containing the minimal amount of
	 *         data necessary
	 * @author Todd Elvers
	 */
	public static List<User> getUsersForNextPage(DataTablesQuery query, int spaceId) {
		Connection con = null;
		NamedParameterStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			PaginationQueryBuilder builder = new PaginationQueryBuilder(PaginationQueries.GET_USERS_IN_SPACE_QUERY,
					getUserOrderColumn(query.getSortColumn()),
					query);

			procedure = new NamedParameterStatement(con, builder.getSQL());
			procedure.setInt("spaceId", spaceId);
			procedure.setString("query", query.getSearchQuery());
			results = procedure.executeQuery();
			List<User> users = new LinkedList<>();

			while (results.next()) {
				User u = new User();
				u.setId(results.getInt("id"));
				u.setInstitution(results.getString("institution"));
				u.setFirstName(results.getString("first_name"));
				u.setLastName(results.getString("last_name"));
				u.setEmail(results.getString("email"));

				// Prevents public user from appearing in table.
				users.add(u);
			}

			return users;
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(results);
			Common.safeClose(procedure);
		}

		return null;
	}

	/**
	 * Gets the minimal number of Users necessary in order to service the client's
	 * request for the next page of
	 * Users in
	 * their DataTables object
	 *
	 * @param query A DataTablesQuery object
	 * @return a list of 10, 25, 50, or 100 Users containing the minimal amount of
	 *         data necessary
	 * @author Wyatt Kaiser
	 **/
	public static List<User> getUsersForNextPageAdmin(DataTablesQuery query) {
		Connection con = null;
		NamedParameterStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			PaginationQueryBuilder builder = new PaginationQueryBuilder(PaginationQueries.GET_USERS_ADMIN_QUERY,
					getUserOrderColumn(query.getSortColumn()),
					query);

			procedure = new NamedParameterStatement(con, builder.getSQL());
			procedure.setString("query", query.getSearchQuery());
			results = procedure.executeQuery();
			List<User> users = new LinkedList<>();

			while (results.next()) {
				User u = new User();
				u.setId(results.getInt("id"));
				u.setInstitution(results.getString("institution"));
				u.setFirstName(results.getString("first_name"));
				u.setLastName(results.getString("last_name"));
				u.setEmail(results.getString("email"));
				u.setRole(results.getString("role"));
				u.setSubscribedToReports(results.getBoolean("subscribed_to_reports"));
				users.add(u);
			}

			return users;
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(results);
			Common.safeClose(procedure);
		}

		return null;
	}

	/**
	 * Checks to see whether the given user is in the given community
	 *
	 * @param userId      The ID of the user in question
	 * @param communityId The ID of the community in question
	 * @return True if the user is in the community, false if not or on error
	 * @author Eric Burns
	 */

	public static boolean isMemberOfCommunity(int userId, int communityId) {
		Connection con = null;
		try {
			con = Common.getConnection();
			return isMemberOfCommunity(con, userId, communityId);
		} catch (Exception e) {
			log.error("isMemberOfCommunity", e);
		} finally {
			Common.safeClose(con);
		}
		return false;
	}

	protected static boolean isMemberOfCommunity(Connection con, int userId, int communityId) {
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			procedure = con.prepareStatement("SELECT * FROM starexec.IsMemberOfCommunity(?,?)");
			procedure.setInt(1, userId);
			procedure.setInt(2, communityId);
			results = procedure.executeQuery();
			if (results.next()) {
				return results.getInt("spaceCount") > 0;
			}
		} catch (Exception e) {
			log.error("isMemberOfCommunity", e);
		} finally {
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return false;
	}

	/**
	 * Checks if a given user is a member of a particular space
	 *
	 * @param userId  the id of the user to check for membership in a particular
	 *                space
	 * @param spaceId the id of the space to check for a given user's membership
	 * @return true iff the given user is a member of the given space, false
	 *         otherwise
	 * @author Todd Elvers
	 */
	public static boolean isMemberOfSpace(int userId, int spaceId) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.IsMemberOfSpace(?, ?)");
			procedure.setInt(1, userId);
			procedure.setInt(2, spaceId);
			results = procedure.executeQuery();
			if (results.next()) {
				return results.getInt("isMember") > 0;
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}

		return false;
	}

	/**
	 * Adds the specified user to the database. This method will hash the user's
	 * password for them, so it must be
	 * supplied in plaintext.
	 *
	 * @param user        The user to add
	 * @param communityId the id of the community to add this user wants to join
	 * @param message     the message from the user to the leaders of a community
	 * @param code        the unique code to add to the database for this user
	 * @return True if the operation was a success, false otherwise
	 * @author Todd Elvers
	 */
	public static boolean register(User user, int communityId, String code, String message) {
		log.debug("begin register..");
		Connection con = null;
		PreparedStatement stmt = null;
		ResultSet rs = null;
		try {
			con = Common.getConnection();
			Common.beginTransaction(con);

			String hashedPass = PasswordHasher.hash(user.getPassword());

			stmt = con.prepareStatement("SELECT AddUser(?, ?, ?, ?, ?, ?)");
			stmt.setString(1, user.getFirstName());
			stmt.setString(2, user.getLastName());
			stmt.setString(3, user.getEmail());
			stmt.setString(4, user.getInstitution());
			stmt.setString(5, hashedPass);
			stmt.setLong(6, R.DEFAULT_DISK_QUOTA);

			// Execute query and get the returned user ID
			rs = stmt.executeQuery();
			rs.next();
			user.setId(rs.getInt(1));

			boolean successfulRegistration = false;

			// Add unique activation code to VERIFY table under new user's id
			if (Requests.addActivationCode(con, user, code)) {
				// Add user's request to join a community to COMMUNITY_REQUESTS
				successfulRegistration = Requests.addCommunityRequest(con, user, communityId, code, message);
			}

			if (successfulRegistration) {
				Common.endTransaction(con);
				log.info("New user [" + user + "] successfully registered");
				return true;
			} else {
				Common.doRollback(con);
				log.info("New user [" + user + "] failed to register");
				return false;
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
			Common.doRollback(con);
		} finally {
			Common.safeClose(con);
			Common.safeClose(rs);
			Common.safeClose(stmt);
		}

		return false;
	}

	/**
	 * Sets a new pair quota for a given user
	 *
	 * @param userId       the user to set the new pair quota for
	 * @param newPairQuota The new number of job pairs
	 * @return true iff the new pair quota is successfully set, false otherwise
	 */
	public static boolean setPairQuota(int userId, int newPairQuota) {
		log.debug("in set pairquotas");
		Connection con = null;
		PreparedStatement procedure = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT starexec.UpdateUserPairQuota(?, ?)");
			procedure.setInt(1, userId);
			procedure.setInt(2, newPairQuota);

			procedure.execute();

			return true;
		} catch (SQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				log.warn("User " + userId + " not found");
			} else {
				log.error("setPairQuota", e.getMessage(), e);
			}
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
		}
		return false;
	}

	/**
	 * Sets a new disk quota for a given user (input should always be bytes)
	 *
	 * @param userId       the user to set the new disk quota for
	 * @param newDiskQuota the new disk quota, in bytes, to set for the given user
	 * @return true iff the new disk quota is successfully set, false otherwise
	 * @author Todd Elvers
	 */
	public static boolean setDiskQuota(int userId, long newDiskQuota) {
		Connection con = null;
		PreparedStatement procedure = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT starexec.UpdateUserDiskQuota(?, ?)");
			procedure.setInt(1, userId);
			procedure.setLong(2, newDiskQuota);

			procedure.execute();

			log.info("Disk quota changed to [" +
					FileUtils.byteCountToDisplaySize(newDiskQuota) +
					"] for user [" + userId + "]");

			return true;
		} catch (SQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				log.warn("User " + userId + " not found");
			} else {
				log.error("setDiskQuota", e);
			}
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
		}

		log.warn("Failed to change disk quota to [" +
				FileUtils.byteCountToDisplaySize(newDiskQuota) +
				"] for user [" + userId + "]");
		return false;
	}

	// We should not be using this right now, since our login setup can't handle
	// changing email

	/**
	 * Updates the email address of a user in the database with the given user ID
	 *
	 * @param userId   the user ID of the user we want to update
	 * @param newValue what the email address will be updated to
	 * @author Skylar Stark
	 */
	public static void updateEmail(int userId, String newValue) throws StarExecDatabaseException {
		Connection con = null;
		PreparedStatement procedure = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT starexec.UpdateEmail(?, ?)");
			procedure.setInt(1, userId);
			procedure.setString(2, newValue);

			procedure.execute();
			log.info("User [" + userId + "] updated e-mail address");
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("User not found: " + userId);
			}
			// Database errors can echo the bound address; omit exception details.
			log.error("Failed to update e-mail address for user [" + userId + "]");
		} catch (Exception e) {
			// Database errors can echo the bound address; omit exception details.
			log.error("Failed to update e-mail address for user [" + userId + "]");
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
		}
	}

	/**
	 * Updates the first name of a user in the database with the given user ID
	 *
	 * @param userId   the user ID of the user we want to update
	 * @param newValue what the first name will be updated to
	 * @return True if the operation was a success, false otherwise
	 * @author Skylar Stark
	 */
	public static boolean updateFirstName(int userId, String newValue) throws StarExecDatabaseException {
		Connection con = null;
		PreparedStatement procedure = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT starexec.UpdateFirstName(?, ?)");
			procedure.setInt(1, userId);
			procedure.setString(2, newValue);

			procedure.execute();
			log.info("User [" + userId + "] updated first name to [" + newValue + "]");
			return true;
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("User not found: " + userId, e);
			}
			log.error(e.getMessage(), e);
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
		}

		return false;
	}

	/**
	 * Updates the institution of a user in the database with the given user ID
	 *
	 * @param userId   the user ID of the user we want to update
	 * @param newValue what the institution will be updated to
	 * @return True if the operation was a success, false otherwise
	 * @author Skylar Stark
	 */
	public static boolean updateInstitution(int userId, String newValue) throws StarExecDatabaseException {
		Connection con = null;
		PreparedStatement procedure = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT starexec.UpdateInstitution(?, ?)");
			procedure.setInt(1, userId);
			procedure.setString(2, newValue);

			procedure.execute();
			log.info("User [" + userId + "] updated institution to [" + newValue + "]");
			return true;
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("User not found: " + userId, e);
			}
			log.error(e.getMessage(), e);
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
		}

		return false;
	}

	/**
	 * Updates the last name of a user in the database with the given user ID
	 *
	 * @param userId   the user ID of the user we want to update
	 * @param newValue what the last name will be updated to
	 * @return true iff the update succeeds on exactly one entry
	 * @author Skylar Stark
	 */
	public static boolean updateLastName(int userId, String newValue) throws StarExecDatabaseException {
		Connection con = null;
		PreparedStatement procedure = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT starexec.UpdateLastName(?, ?)");
			procedure.setInt(1, userId);
			procedure.setString(2, newValue);

			procedure.execute();
			log.info("User [" + userId + "] updated last name to [" + newValue + "]");
			return true;
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("User not found: " + userId, e);
			}
			log.error(e.getMessage(), e);
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
		}

		return false;
	}

	/**
	 * Updates the password of a user in the database with the given user ID. Hashes
	 * the password before updating, so
	 * the password should be supplied in plain-text.
	 *
	 * @param userId   the user ID of the user we want to update
	 * @param newValue what the password will be updated to
	 * @return True if the operation was a success, false otherwise
	 * @author Skylar Stark
	 */
	public static boolean updatePassword(int userId, String newValue) throws StarExecDatabaseException {
		Connection con = null;
		PreparedStatement procedure = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT starexec.UpdatePassword(?, ?)");
			procedure.setInt(1, userId);
			String hashedPassword = PasswordHasher.hash(newValue);
			procedure.setString(2, hashedPassword);

			procedure.execute();
			log.info("User [" + userId + "] updated password");
			return true;
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("User not found: " + userId, e);
			}
			log.error(e.getMessage(), e);
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
		}

		return false;
	}

	/**
	 * Completely deletes a user from the database.
	 *
	 * @param userToDeleteId The ID of the user to delete
	 * @return True on success, false on error
	 * @throws StarExecSecurityException if user making request cannot delete user.
	 */
	public static boolean deleteUser(int userToDeleteId) throws StarExecDatabaseException {
		return deleteUser(userToDeleteId, false);
	}

	/**
	 * Permanently deletes a user in a synchronous database transaction and, once
	 * committed, dispatches recursive filesystem cleanup to the bounded background
	 * cleanup executor so HTTP requests do not stall on multi-minute disk deletes.
	 *
	 * @param userToDeleteId The ID of the user to delete
	 * @return True on success, false on error
	 * @throws StarExecDatabaseException if database deletion fails or is blocked
	 */
	public static boolean deleteUserAsyncCleanup(int userToDeleteId) throws StarExecDatabaseException {
		return deleteUser(userToDeleteId, true);
	}

	private static boolean deleteUser(int userToDeleteId, boolean asyncFilesystemCleanup) throws StarExecDatabaseException {
		log.debug("User with id=" + userToDeleteId + " is about to be deleted");
		Connection con = null;
		PreparedStatement procedure = null;
		Integer previousNetworkTimeoutMs = null;
		boolean discardConnection = false;
		try {
			// Serialize deletion against new jobs owned by this user. AddJob and this
			// transaction acquire the same advisory lock; unlike a users-row lock, it
			// does not conflict with foreign-key checks while stopping running jobs.
			con = Common.getConnection();
			previousNetworkTimeoutMs = Common.extendNetworkTimeout(con, DELETE_USER_SOCKET_TIMEOUT_MS);
			String statementTimeout = (previousNetworkTimeoutMs != null)
					? DELETE_USER_STATEMENT_TIMEOUT_EXTENDED
					: DELETE_USER_STATEMENT_TIMEOUT_DEFAULT;
			Common.beginTransaction(con);
			// LockUserJobLifecycle intentionally wraps Jobs.killUsersJobs so AddJob cannot slip
			// in after active jobs are stopped; idle_in_transaction_session_timeout bounds the lock
			// if an external backend kill stalls.
			Common.applyTransactionTimeouts(con, statementTimeout, Common.LONG_OPERATION_IDLE_TX_TIMEOUT);
			lockUserJobLifecycleForDeletion(con, userToDeleteId);

			// First, get information needed for cleanup
			Space personalSpace = Spaces.getPersonalSpace(userToDeleteId);

			// Stop and retire active executions before their database rows can be
			// cascaded. A backend that cannot establish this must leave the user and
			// job rows in place so the administrator can retry after resolving it.
			Jobs.killUsersJobs(userToDeleteId);

			// Hold the captured identities through the cascade, after backend callbacks finish.
			try (PreparedStatement lock = con.prepareStatement(
					"SELECT starexec.lock_user_solver_storage_for_deletion(?)")) {
				lock.setInt(1, userToDeleteId);
				lock.execute();
			}

			// Gather filesystem targets BEFORE the DB cascade so we can clean
			// up job directories, solver pictures, and benchmark pictures that
			// would become unreachable through DB queries after the cascade.
			// Use owner-only ID queries (including recycled rows) rather than
			// Solvers.getByUser/Benchmarks.getByUser, which include public and
			// shared primitives owned by other users.
			List<Job> userJobs = Jobs.getByUserId(userToDeleteId);
			List<Integer> ownedSolverIds = Solvers.getAllIdsByOwner(userToDeleteId);
			List<Integer> ownedBenchmarkIds = Benchmarks.getAllIdsByOwner(userToDeleteId);
			if (userJobs == null || ownedSolverIds == null || ownedBenchmarkIds == null) {
				throw new StarExecDatabaseException(
						"Could not collect all filesystem targets before deleting user " + userToDeleteId);
			}

			List<String> preGatheredJobDirectories = new ArrayList<>();
			for (Job j : userJobs) {
				preGatheredJobDirectories.add(Jobs.getDirectory(j.getId()));
			}
			List<Integer> preGatheredSolverIds = new ArrayList<>(ownedSolverIds);
			List<Integer> preGatheredBenchmarkIds = new ArrayList<>(ownedBenchmarkIds);

			// Owned solver and benchmark IDs above cover active, recycled, and tombstoned
			// rows that will cascade-delete with this user, while excluding other tenants.

			// Processor file paths must be collected before the cascade removes the
			// rows that point at them.
			List<Integer> subtreePermissionIds = new ArrayList<>();
			List<String> processorFiles = new ArrayList<>();
			if (personalSpace != null) {
				try {
					Spaces.gatherProcessorFiles(personalSpace.getId(), processorFiles);
				} catch (Exception e) {
					log.warn("deleteUser: could not gather processor files under space "
							+ personalSpace.getId() + "; skipping their cleanup", e);
				}
			}

			String solverDirectory = R.getSolverPath() + "/" + userToDeleteId;
			String benchmarkDirectory = R.getBenchmarkPath() + "/" + userToDeleteId;
			String pictureRoot = R.getPicturePath();
			List<String> userPictureFiles = new ArrayList<>(2);
			userPictureFiles.add(pictureRoot + "/users/Pic" + userToDeleteId + "_org.jpg");
			userPictureFiles.add(pictureRoot + "/users/Pic" + userToDeleteId + "_thn.jpg");
			List<String> solverPictureFiles = new ArrayList<>(preGatheredSolverIds.size() * 2);
			for (int id : preGatheredSolverIds) {
				solverPictureFiles.add(pictureRoot + "/solvers/Pic" + id + "_org.jpg");
				solverPictureFiles.add(pictureRoot + "/solvers/Pic" + id + "_thn.jpg");
			}
			List<String> benchmarkPictureFiles = new ArrayList<>(preGatheredBenchmarkIds.size() * 2);
			for (int id : preGatheredBenchmarkIds) {
				benchmarkPictureFiles.add(pictureRoot + "/benchmarks/Pic" + id + "_org.jpg");
				benchmarkPictureFiles.add(pictureRoot + "/benchmarks/Pic" + id + "_thn.jpg");
			}
			Path processorRoot = processorFiles.isEmpty() ? null : Paths.get(R.getProcessorDir());
			UserFilesystemCleanupPlan cleanupPlan = new UserFilesystemCleanupPlan(
					userToDeleteId,
					processorFiles,
					processorRoot,
					solverDirectory,
					benchmarkDirectory,
					preGatheredJobDirectories,
					userPictureFiles,
					solverPictureFiles,
					benchmarkPictureFiles
			);
			List<String> cleanupPaths = cleanupPlan.allCleanupPaths();
			for (String path : cleanupPaths) verifyUserCleanupAncestors(path);
			List<String> guardPaths = pruneRedundantCleanupPaths(cleanupPaths);
			try (PreparedStatement guard = con.prepareStatement(
					"SELECT starexec.assert_user_solver_storage_deletable(?,?)")) {
				guard.setInt(1, userToDeleteId);
				guard.setArray(2, con.createArrayOf("TEXT", guardPaths.toArray(new String[0])));
				guard.execute();
			}

			// One connection, one transaction. It has held the lifecycle advisory lock
			// since before the job sweep. The personal-space removal and user deletion
			// must succeed or fail together. Previously the space
			// removal ran through Spaces.removeSubspace, which opened its own
			// connection and committed; when the user deletion then failed (any user
			// with analytics_users rows failed with SQLSTATE 23503) the user survived
			// with their entire space subtree already destroyed.

			if (personalSpace != null) {
				log.info("Deleting personal space for user " + userToDeleteId + " with space id "
						+ personalSpace.getId());
				// Capture the permission rows owned by memberships that will disappear
				// with this subtree, BEFORE the cascade removes the user_assoc rows that
				// name them. AddUserToSpace creates a per-association copy via
				// CopyPermissions, so these rows are owned by those memberships and
				// nothing else can reap them once the associations are gone. Scoped to
				// the subtree actually being deleted, not to every permission the user
				// holds, so ordinary space deletion keeps its existing semantics.
				subtreePermissionIds = gatherSubtreePermissionIds(personalSpace.getId(), con);
				Spaces.removeSubspaceWithinTransaction(personalSpace.getId(), con);
			} else {
				log.debug("No personal space found for user " + userToDeleteId);
			}

			// Cascading deletes remove the user's benchmarks, solvers and jobs.
			procedure = con.prepareStatement("SELECT starexec.DeleteUser(?)");
			procedure.setInt(1, userToDeleteId);
			procedure.execute();

			// Commit explicitly instead of via Common.endTransaction, which catches a
			// failed commit, rolls back and returns void. That silence is exactly how
			// filesystem cleanup could run for a user who was still in the database -
			// the "files deleted but the user is still listed" report. A throw here
			// keeps every irreversible step below unreachable.
			// The subtree and the user row are both gone on this connection now, so
			// any captured permission still referenced belongs to somebody else.
			reapUnreferencedPermissions(subtreePermissionIds, con);

			con.commit();
			Common.enableAutoCommit(con);

			log.debug("Database deletion successful for user with id=" + userToDeleteId);

			// Invalidate admin cache for the deleted user to prevent stale
			// authorization decisions.
			isAdminCache.remove(userToDeleteId);

			// Everything past this point is irreversible and runs ONLY because the
			// commit above returned. A failure here leaves files behind for a user
			// who is genuinely gone - the safe direction - and is logged loudly so
			// the paths remain discoverable.
			if (asyncFilesystemCleanup) {
				dispatchUserFilesystemCleanup(cleanupPlan);
			} else {
				executeUserFilesystemCleanup(cleanupPlan);
			}

			log.debug("Successfully deleted user with id=" + userToDeleteId + " and all associated data");
			return true;
		} catch (PSQLException e) {
			if (Common.hasSocketTimeoutCause(e)) {
				discardConnection = true;
				Common.cancelQuietly(procedure);
			}
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("User not found: " + userToDeleteId, e);
			}
			if ("55006".equals(e.getSQLState()) || "55P03".equals(e.getSQLState())) {
				throw new UserDeletionBlockedException(UserDeletionBlockedException.SOLVER_STORAGE_IN_USE,
						"User deletion requires retained solver storage to be resolved", null, null, e);
			}
			log.error("deleteUser", e);
		} catch (StarExecDatabaseException e) {
			// Covers UserDeletionBlockedException too, which is a subtype: a
			// deliberate, administrator-actionable refusal propagates untouched so
			// REST can render it from its structured fields. Nothing was committed
			// on this path.
			// Propagate rather than degrade to a bare false. The important case is a
			// personal space that cannot be resolved unambiguously: that is a
			// deliberate refusal to act, and the message names the candidate spaces
			// so an admin can resolve it. Swallowing it here made that refusal
			// indistinguishable from any other internal error.
			if (Common.hasSocketTimeoutCause(e)) {
				discardConnection = true;
				Common.cancelQuietly(procedure);
			}
			throw e;
		} catch (Exception e) {
			if (Common.hasSocketTimeoutCause(e)) {
				discardConnection = true;
				Common.cancelQuietly(procedure);
			}
			log.error("deleteUser", e);
		} finally {
			// No-op once the commit above re-enabled autoCommit; on every failure
			// path this rolls the transaction back and restores autoCommit before
			// the connection returns to the pool. Timed-out or unrestorable connections
			// are discarded and aborted so LockUserJobLifecycle never remains held on
			// a pooled socket.
			SQLException cleanupFailure = null;
			if (con != null) {
				if (!discardConnection) {
					try {
						if (!con.getAutoCommit()) {
							con.rollback();
							con.setAutoCommit(true);
							log.warn("doRollback", "Database transaction rollback.");
						}
					} catch (SQLException rollbackEx) {
						discardConnection = true;
						cleanupFailure = rollbackEx;
					}
				}
				if (!discardConnection && !Common.restoreNetworkTimeout(con, previousNetworkTimeoutMs, null)) {
					discardConnection = true;
					cleanupFailure = new SQLException("could not restore connection network timeout");
				}
				if (discardConnection) {
					Common.discardConnection(con,
							cleanupFailure != null ? cleanupFailure : new SQLException("discarding unrestorable deleteUser connection"));
				}
			}
			Common.safeClose(procedure);
			Common.safeClose(con);
		}
		log.debug("internal error trying to delete user with id = " + userToDeleteId);
		return false;
	}

	/** Refuses symbolic or inaccessible ancestors before committing recursive cleanup. */
	private static void verifyUserCleanupAncestors(String value) throws java.io.IOException {
		java.nio.file.Path path = java.nio.file.Path.of(value);
		if (!path.isAbsolute() || path.getParent() == null || !path.equals(path.normalize())) {
			throw new java.io.IOException("User cleanup requires an absolute normalized non-root path");
		}
		java.nio.file.Path ancestor = path;
		while (ancestor != null) {
			try {
				var attributes = java.nio.file.Files.readAttributes(ancestor,
						java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
				if (attributes.isSymbolicLink()) throw new java.io.IOException("User cleanup cannot follow a symbolic ancestor");
				if (!attributes.isDirectory()) ancestor = ancestor.getParent();
				try (DescriptorDirectory ignored = DescriptorDirectory.open(ancestor)) { }
				return;
			} catch (java.nio.file.NoSuchFileException absent) {
				ancestor = ancestor.getParent();
			}
		}
		throw new java.io.IOException("User cleanup ancestors are unavailable");
	}

	/** Locks the user's job lifecycle and verifies the user exists before deletion. */
	private static void lockUserJobLifecycleForDeletion(Connection con, int userId)
			throws SQLException, StarExecDatabaseException {
		try (PreparedStatement ps = con.prepareStatement("SELECT starexec.LockUserJobLifecycle(?)")) {
			ps.setInt(1, userId);
			try (ResultSet ignored = ps.executeQuery()) {
				// Exhaust and close the function result before running the existence query.
				while (ignored.next()) {
					// The function returns void; only its transaction-scoped lock matters.
				}
			}
		}
		try (PreparedStatement ps = con.prepareStatement(
				"SELECT id FROM starexec.users WHERE id = ?")) {
			ps.setInt(1, userId);
			try (ResultSet rs = ps.executeQuery()) {
				if (!rs.next()) {
					throw new StarExecDatabaseException("User not found: " + userId,
							new SQLException("User not found", "P0002"));
				}
			}
		}
	}

	/**
	 * Collects the permission ids owned by memberships anywhere in the given
	 * space subtree. Uses the caller's connection so the read sits inside the
	 * deletion transaction.
	 */
	private static List<Integer> gatherSubtreePermissionIds(int rootSpaceId, Connection con) throws SQLException {
		List<Integer> ids = new ArrayList<>();
		final String sql =
				"WITH RECURSIVE sub(id) AS ("
				+ "  SELECT CAST(? AS INT)"
				+ "  UNION"
				+ "  SELECT sa.child_id FROM starexec.set_assoc sa JOIN sub ON sa.space_id = sub.id"
				+ ") SELECT DISTINCT ua.permission FROM starexec.user_assoc ua"
				+ " JOIN sub ON ua.space_id = sub.id WHERE ua.permission IS NOT NULL";
		try (PreparedStatement ps = con.prepareStatement(sql)) {
			ps.setInt(1, rootSpaceId);
			try (ResultSet rs = ps.executeQuery()) {
				while (rs.next()) {
					ids.add(rs.getInt(1));
				}
			}
		}
		return ids;
	}

	/**
	 * Deletes the given permission rows, but only those no longer referenced by
	 * any surviving membership or used as a space default. Runs on the caller's
	 * connection, inside the deletion transaction.
	 */
	private static void reapUnreferencedPermissions(List<Integer> permissionIds, Connection con) throws SQLException {
		if (permissionIds == null || permissionIds.isEmpty()) {
			return;
		}
		final String sql =
				"DELETE FROM starexec.permissions p WHERE p.id = ANY(?)"
				+ " AND NOT EXISTS (SELECT 1 FROM starexec.user_assoc ua WHERE ua.permission = p.id)"
				+ " AND NOT EXISTS (SELECT 1 FROM starexec.spaces s WHERE s.default_permission = p.id)";
		try (PreparedStatement ps = con.prepareStatement(sql)) {
			ps.setArray(1, con.createArrayOf("INTEGER", permissionIds.toArray(new Integer[0])));
			ps.executeUpdate();
		}
	}

	static void dispatchUserFilesystemCleanup(UserFilesystemCleanupPlan plan) {
		Runnable task = () -> executeUserFilesystemCleanup(plan);
		try {
			getOrCreateUserCleanupExecutor().execute(task);
			log.info("dispatchUserFilesystemCleanup: Queued background filesystem cleanup for deleted user " + plan.userId);
		} catch (RejectedExecutionException e) {
			log.warn("dispatchUserFilesystemCleanup: Cleanup executor rejected task for deleted user "
					+ plan.userId + "; running cleanup inline to avoid leaking paths", e);
			executeUserFilesystemCleanup(plan);
		}
	}

	static void executeUserFilesystemCleanup(UserFilesystemCleanupPlan plan) {
		final String method = "executeUserFilesystemCleanup";
		log.info(method + ": Deleting ALL data for user with id=" + plan.userId);

		if (!plan.processorFiles.isEmpty()) {
			try {
				if (plan.processorRoot != null) {
					Spaces.cleanProcessorFiles(plan.processorFiles, plan.processorRoot);
				} else {
					Spaces.cleanProcessorFiles(plan.processorFiles);
				}
			} catch (Throwable t) {
				log.error(method + ": Failed cleaning processor files for user " + plan.userId
						+ " (" + plan.processorFiles + ")", t);
			}
		}

		safeDeleteDirectoryLogged(method, plan.userId, "solver directory", plan.solverDirectory);
		safeDeleteDirectoryLogged(method, plan.userId, "benchmark directory", plan.benchmarkDirectory);

		if (plan.jobDirectories.isEmpty()) {
			log.debug(method + ": No pre-gathered job directories for user " + plan.userId);
		} else {
			for (String jobDirectory : plan.jobDirectories) {
				safeDeleteDirectoryLogged(method, plan.userId, "job directory", jobDirectory);
			}
		}

		deletePreResolvedPictures(method, plan.userId, "user", plan.userPictureFiles);
		deletePreResolvedPictures(method, plan.userId, "solver", plan.solverPictureFiles);
		deletePreResolvedPictures(method, plan.userId, "benchmark", plan.benchmarkPictureFiles);

		log.info(method + ": Completed deletion of all data for user with id=" + plan.userId);
	}

	private static void safeDeleteDirectoryLogged(String method, int userId, String label, String directoryPath) {
		if (directoryPath == null || directoryPath.isEmpty()) {
			return;
		}
		try {
			log.debug(method + ": Deleting " + label + ": " + directoryPath);
			Util.safeDeleteDirectory(directoryPath);
		} catch (Throwable t) {
			log.error(method + ": Failed deleting " + label + " for user " + userId + ": " + directoryPath, t);
		}
	}

	private static void deletePreResolvedPictures(String method, int userId, String kind, List<String> picturePaths) {
		if (picturePaths == null || picturePaths.isEmpty()) {
			log.debug(method + ": No pre-gathered " + kind + " picture paths for user " + userId);
			return;
		}
		long totalFreed = 0;
		for (String picturePath : picturePaths) {
			if (picturePath == null || picturePath.isEmpty()) {
				continue;
			}
			try {
				File pictureFile = new File(picturePath);
				if (pictureFile.exists()) {
					long size = pictureFile.length();
					if (pictureFile.delete()) {
						totalFreed += size;
						log.debug(method + ": Deleted " + kind + " picture: " + picturePath);
					} else {
						log.warn(method + ": Failed to delete " + kind + " picture for user " + userId + ": " + picturePath);
					}
				} else {
					log.debug(method + ": No " + kind + " picture found at: " + picturePath);
				}
			} catch (Throwable t) {
				log.error(method + ": Error deleting " + kind + " picture for user " + userId + ": " + picturePath, t);
			}
		}
		if (totalFreed > 0) {
			log.info(method + ": Freed " + FileUtils.byteCountToDisplaySize(totalFreed)
					+ " from " + kind + " pictures for user " + userId);
		}
	}

	/**
	 * Checks to see whether the given user is an admin
	 *
	 * @param userId the id of the user to check
	 * @return True if the user is an admin and false otherwise (including if there
	 *         was an error)
	 */
	public static boolean isAdmin(int userId) {
		// Check cache first
		CacheEntry<Boolean> entry = isAdminCache.get(userId);
		if (entry != null && !entry.isExpired(CACHE_DURATION_MS)) {
			return entry.value;
		}

		try (Connection con = Common.getConnection()) {
			boolean isAdmin = isAdmin(con, userId);
			// Update cache after DB check
			isAdminCache.put(userId, new CacheEntry<>(isAdmin));
			return isAdmin;
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		}
		return false;
	}

	public static boolean isAdmin(Connection con, int userId) {
		// Check cache first, even with a connection
		CacheEntry<Boolean> entry = isAdminCache.get(userId);
		if (entry != null && !entry.isExpired(CACHE_DURATION_MS)) {
			return entry.value;
		}

		User u = Users.get(con, userId);
		boolean isAdmin = u != null && u.getRole().equals(R.ADMIN_ROLE_NAME);
		// Only log once when value changes or cache expires
		if (entry == null || entry.value != isAdmin) {
			log.info("Checking isAdmin for userId=" + userId + ", result=" + isAdmin);
		}
		// Update cache after DB check
		isAdminCache.put(userId, new CacheEntry<>(isAdmin));
		return isAdmin;
	}

	/**
	 * Invalidates the isAdmin cache for a specific user. Call this when a user's
	 * role changes.
	 * 
	 * @param userId The ID of the user to invalidate.
	 */
	public static void invalidateIsAdminCache(int userId) {
		isAdminCache.remove(userId);
		log.debug("Invalidated isAdmin cache for userId=" + userId);
	}

	/**
	 * Checks to see whether the given user is a developer
	 *
	 * @param userId
	 * @return True if the user is a developer and false otherwise (including if
	 *         there was an error)
	 */

	public static boolean isDeveloper(int userId) {
		User u = Users.get(userId);
		return u != null && u.getRole().equals(R.DEVELOPER_ROLE_NAME);
	}

	public static boolean isDeveloper(Connection con, int userId) {
		User u = Users.get(con, userId);
		return u != null && u.getRole().equals(R.DEVELOPER_ROLE_NAME);
	}

	/**
	 * Checks to see whether the given user is the public user
	 *
	 * @param userId
	 * @return True if the given user is the public (guest) user
	 */

	public static boolean isPublicUser(int userId) {
		return userId == R.PUBLIC_USER_ID;
	}

	/**
	 * Checks to see whether the given user is unauthorized
	 *
	 * @param userId
	 * @return True if the user has yet to be accepted by a community and false
	 *         otherwise
	 */
	public static boolean isUnauthorized(int userId) {
		User u = Users.get(userId);
		return u != null && u.getRole().equals(R.UNAUTHORIZED_ROLE_NAME);
	}

	/**
	 * Checks to see whether the given user is suspended
	 *
	 * @param userId
	 * @return True if the user has been suspended by an admin and false otherwise
	 */
	public static boolean isSuspended(int userId) {
		User u = Users.get(userId);
		return u != null && u.getRole().equals(R.SUSPENDED_ROLE_NAME);
	}

	/**
	 * Checks to see whether the given user is a normal user
	 *
	 * @param userId
	 * @return True if the use has the 'user' role and false for any other role
	 */
	public static boolean isNormalUser(int userId) {
		User u = Users.get(userId);
		return u != null && u.getRole().equals(R.DEFAULT_USER_ROLE_NAME);
	}

	/**
	 * Adds the given user to the database
	 *
	 * @param user The user to add. The user's password should be in plaintext and
	 *             will be hashed before being added
	 * @return The ID of the new user
	 */
	public static int add(User user) {
		log.debug("beginning to add user...");
		Connection con = null;
		PreparedStatement stmt = null;
		ResultSet rs = null;
		try {
			con = Common.getConnection();

			String hashedPass = PasswordHasher.hash(user.getPassword());
			stmt = con.prepareStatement("SELECT AddUserAuthorized(?, ?, ?, ?, ?, ?, ?, ?)");
			stmt.setString(1, user.getFirstName());
			stmt.setString(2, user.getLastName());
			stmt.setString(3, user.getEmail());
			stmt.setString(4, user.getInstitution());
			stmt.setString(5, hashedPass);
			stmt.setLong(6, user.getDiskQuota());
			stmt.setString(7, user.getRole());
			stmt.setInt(8, user.getPairQuota());

			// Add user to the users table and check to be sure 1 row was modified
			rs = stmt.executeQuery();
			rs.next();
			int newId = rs.getInt(1);
			// Extract id from result
			user.setId(newId);
			log.debug("newid = " + user.getId());
			return user.getId();
		} catch (Exception e) {
			String sqlState = e instanceof SQLException ? ((SQLException) e).getSQLState() : null;
			if (sqlState == null || !sqlState.matches("[A-Z0-9]{5}")) {
				sqlState = "unknown";
			}
			log.error("add", "Failed to add user (exception: " + e.getClass().getSimpleName()
					+ ", SQLState: " + sqlState + ")");
			Common.doRollback(con);
		} finally {
			Common.safeClose(con);
			Common.safeClose(rs);
			Common.safeClose(stmt);
		}

		return -1;
	}

	/**
	 * Sets the role of the given user to the given role
	 *
	 * @param userId The ID of the user to affect
	 * @param role   The role to give the user
	 * @return True on success and false otherwise
	 */
	public static boolean changeUserRole(int userId, String role) throws StarExecDatabaseException {
		Connection con = null;
		PreparedStatement stmt = null;
		try {
			con = Common.getConnection();

			stmt = con.prepareStatement("SELECT starexec.ChangeUserRole(?,?)");
			stmt.setInt(1, userId);
			stmt.setString(2, role);
			stmt.execute();

			// Invalidate cache after role change
			invalidateIsAdminCache(userId);

			return true;
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("User not found: " + userId, e);
			}
			log.error(e.getMessage(), e);
			Common.doRollback(con);
		} catch (Exception e) {
			log.error(e.getMessage(), e);
			Common.doRollback(con);
		} finally {
			Common.safeClose(con);
			Common.safeClose(stmt);
		}
		return false;
	}

	/**
	 * Updates a user's preferences regarding whether to receive weekly emails
	 * containing Starexec reports
	 *
	 * @param userId
	 * @param willBeSubscribed True to subscribe and false to unsubscribe
	 * @return True on success and false otherwise
	 */
	private static boolean setUserReportSubscription(int userId, Boolean willBeSubscribed)
			throws StarExecDatabaseException {
		Connection con = null;
		PreparedStatement stmt = null;
		try {
			con = Common.getConnection();

			stmt = con.prepareStatement("SELECT starexec.SetUserReportSubscription(?,?)");
			stmt.setInt(1, userId);
			stmt.setBoolean(2, willBeSubscribed);
			stmt.execute();
			return true;
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("User not found: " + userId, e);
			}
			log.error(e.getMessage(), e);
			Common.doRollback(con);
		} catch (Exception e) {
			log.error(e.getMessage(), e);
			Common.doRollback(con);
		} finally {
			Common.safeClose(con);
			Common.safeClose(stmt);
		}
		return false;
	}

	/**
	 * Sets the role of the given user to 'suspended' NOTE: The old role of the user
	 * is not stored, so if they are
	 * later
	 * reinstated, they will always be set to 'user,' regardless of their old role!
	 *
	 * @param userId
	 * @return True on success or false otherwise
	 */
	public static boolean suspend(int userId) {
		try {
			return changeUserRole(userId, R.SUSPENDED_ROLE_NAME);
		} catch (StarExecDatabaseException e) {
			log.error("Failed to suspend user: " + userId, e);
			return false;
		}
	}

	/**
	 * Sets the role of the given user to 'unauthorized' NOTE: The old role of the
	 * user is not stored, so if they are
	 * later
	 * reinstated, they will always be set to 'user,' regardless of their old role!
	 *
	 * @param userId
	 * @return True on success or false otherwise
	 */
	public static boolean markUnauthorized(int userId) {
		try {
			return changeUserRole(userId, R.UNAUTHORIZED_ROLE_NAME);
		} catch (StarExecDatabaseException e) {
			log.error("Failed to mark user unauthorized: " + userId, e);
			return false;
		}
	}

	/**
	 * Sets the role of the given user to 'user'
	 *
	 * @param userId
	 * @return True on success or false otherwise
	 */
	public static boolean reinstate(int userId) {
		try {
			return changeUserRole(userId, R.DEFAULT_USER_ROLE_NAME);
		} catch (StarExecDatabaseException e) {
			log.error("Failed to reinstate user: " + userId, e);
			return false;
		}
	}

	/**
	 * Sign up the given user to receive weekly email Starexec reports
	 *
	 * @param userId
	 * @return True on success and false otherwise
	 */
	public static boolean subscribeToReports(int userId) {
		try {
			return setUserReportSubscription(userId, true);
		} catch (StarExecDatabaseException e) {
			log.error("Failed to subscribe user to reports: " + userId, e);
			return false;
		}
	}

	/**
	 * Unsubscribe the given user from receiving weekly email Starexec reports
	 *
	 * @param userId
	 * @return True on success and false otherwise
	 */
	public static boolean unsubscribeFromReports(int userId) {
		try {
			return setUserReportSubscription(userId, false);
		} catch (StarExecDatabaseException e) {
			log.error("Failed to unsubscribe user from reports: " + userId, e);
			return false;
		}
	}

	/**
	 * Returns the list of community IDs for every community this user is a part of
	 *
	 * @param userId The ID of the user in question
	 * @return A list of community IDs for every community this user is a member of
	 */
	public static List<Integer> getCommunities(int userId) {

		try {
			List<Integer> comms = new ArrayList<>();
			for (Space s : Communities.getAll()) {
				if (Users.isMemberOfCommunity(userId, s.getId())) {
					comms.add(s.getId());
				}
			}

			return comms;
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		}
		return null;
	}
}
