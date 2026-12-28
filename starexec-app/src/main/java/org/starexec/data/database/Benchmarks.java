package org.starexec.data.database;

import org.apache.commons.io.FileUtils;
import org.starexec.constants.PaginationQueries;
import org.starexec.constants.DB;
import org.starexec.constants.R;
import org.starexec.data.to.*;
import org.starexec.data.to.compare.BenchmarkComparator;
import org.starexec.exceptions.StarExecException;
import org.starexec.exceptions.StarExecValidationException;
import org.starexec.exceptions.StarExecDatabaseException;
import org.starexec.logger.StarLogger;
import org.starexec.servlets.UploadBenchmark;
import org.starexec.util.*;
import org.starexec.util.Timer;

import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.postgresql.util.PSQLException;
import java.util.*;
import java.util.function.Supplier;
import java.nio.charset.StandardCharsets;

/**
 * Handles all database interaction for benchmarks.
 */
public class Benchmarks {
	private static final StarLogger log = StarLogger.getLogger(Benchmarks.class);
	private static final int MAX_ATTRIBUTE_LENGTH = 128;
	private static final String GET_BENCHMARKS_BY_IDS_SQL = "SELECT b.id AS bench_id, " +
			"b.user_id AS bench_user_id, " +
			"b.name AS bench_name, " +
			"b.bench_type AS bench_bench_type, " +
			"b.uploaded AS bench_uploaded, " +
			"b.path AS bench_path, " +
			"b.downloadable AS bench_downloadable, " +
			"b.disk_size AS bench_disk_size, " +
			"b.description AS bench_description, " +
			"b.deleted AS bench_deleted, " +
			"b.recycled AS bench_recycled, " +
			"p.id AS types_id, " +
			"p.community AS types_community, " +
			"p.name AS types_name, " +
			"p.description AS types_description, " +
			"p.path AS types_path, " +
			"p.disk_size AS types_disk_size, " +
			"p.processor_type AS types_processor_type, " +
			"p.time_limit AS types_time_limit, " +
			"p.syntax_id AS types_syntax_id " +
			"FROM starexec.benchmarks b " +
			"LEFT OUTER JOIN processors p ON b.bench_type = p.id " +
			"WHERE b.id = ANY (?) AND b.deleted = false AND b.recycled = false";
	private static final String GET_BENCHMARK_ATTRS_BY_IDS_SQL = "SELECT bench_id, attr_key, attr_value " +
			"FROM starexec.bench_attributes WHERE bench_id = ANY (?)";

	public static boolean deleteAndRemoveBenchmark(int id) {
		Benchmark b = Benchmarks.getIncludeDeletedAndRecycled(id, false);
		if (b == null) {
			return true;
		}

		boolean success = true;
		if (!b.isDeleted()) {
			try {
				success = Benchmarks.delete(id);
			} catch (StarExecDatabaseException e) {
				log.error("Failed to delete benchmark " + id, e);
				return false;
			}
		}
		if (!success) {
			log.warn("there was an error deleting benchmark with id = " + id);
			return false;
		}
		Connection con = null;
		try {
			con = Common.getConnection();
			return Benchmarks.removeBenchmarkFromDatabase(id, con);
		} catch (StarExecDatabaseException e) {
			log.error("Failed to remove benchmark from database: " + id, e);
			return false;
		} catch (Exception e) {
			log.error("deleteAndRemoveBenchmark", e);
		} finally {
			Common.safeClose(con);
		}
		return false;
	}

	/**
	 * Recycles all benchmarks that are owned by the given user in the given
	 * collection
	 *
	 * @param benchmarks The benchmarks to potentially recycle
	 * @param userId     The user who owns the benchmarks to recycle
	 * @return True on success and false on any error
	 */
	public static boolean recycleAllOwnedByUser(Collection<Benchmark> benchmarks, int userId) {
		boolean success = true;
		for (Benchmark b : benchmarks) {
			if (b.getUserId() == userId) {
				success = success && Benchmarks.recycle(b.getId());
			}
		}
		return success;
	}

	/**
	 * Adds the given attributes to the given benchmark
	 *
	 * @param attrs     The attrs to add. Old attributes sharing keys will be
	 *                  overwritten
	 * @param benchmark The benchmark to add attributes to
	 * @param statusId  The ID of a benchmark status upload object, or null if we
	 *                  aren't using one
	 */
	public static void addAttributeSetToDbIfValid(Map<String, String> attrs, Benchmark benchmark, Integer statusId) {
		Connection con = null;
		try {
			con = Common.getConnection();
			addAttributeSetToDbIfValid(con, attrs, benchmark, statusId);
		} catch (Exception e) {
			log.error("addAttributeSetToDbIfValid", e);
		} finally {
			Common.safeClose(con);
		}
	}

	/**
	 * Add the given set of benchmark attributes to the database, if isBenchValid()
	 * returns true for the attrs.
	 *
	 * @param con       the db Connection to use
	 * @param attrs     the attributes
	 * @param benchmark the Benchmark
	 * @param statusId  the id of the upload page, or null if there isn't one
	 * @return True on success and false otherwise
	 */
	private static boolean addAttributeSetToDbIfValid(
			Connection con, Map<String, String> attrs, Benchmark benchmark, Integer statusId) {
		if (!Benchmarks.isBenchValid(attrs)) {
			Uploads.setBenchmarkErrorMessage(
					statusId, ("The benchmark processor did not validate the benchmark " + benchmark.getName() + " (" +
							R.VALID_BENCHMARK_ATTRIBUTE + " was not true)."));
			return false;
		}

		// Discard the valid attribute, we don't need it
		attrs.remove(R.VALID_BENCHMARK_ATTRIBUTE);
		log.info("bench is valid.  Adding " + attrs.entrySet().size() + " attributes");
		
		// Use batch inserts to avoid N+1 problem
		try (PreparedStatement ps = con.prepareStatement("SELECT starexec.AddBenchAttr(?, ?, ?)")) {
			int count = 0;
			for (Map.Entry<String, String> entry : attrs.entrySet()) {
				String key = entry.getKey();
				String val = entry.getValue();
				
				if (Util.isNullOrEmpty(key) || Util.isNullOrEmpty(val)) {
					log.warn("addAttributeSetToDbIfValid", "Skipping empty attribute for benchmark " + benchmark.getId() +
							" (key='" + key + "', val='" + val + "')");
					continue;
				}
				
				if (key.length() > MAX_ATTRIBUTE_LENGTH || val.length() > MAX_ATTRIBUTE_LENGTH) {
					log.warn("addAttributeSetToDbIfValid", "Skipping attribute exceeding max length for benchmark " + 
							benchmark.getId() + " (key='" + key + "')");
					continue;
				}
				
				ps.setInt(1, benchmark.getId());
				ps.setString(2, key);
				ps.setString(3, val);
				ps.addBatch();
				count++;
				log.debug("Adding att number " + count + " " + key + ", " + val + " to bench " + benchmark.getId());
			}
			
			if (count > 0) {
				try {
					int[] results = ps.executeBatch();
					// Check for any failures in the batch
					for (int i = 0; i < results.length; i++) {
						if (results[i] == java.sql.Statement.EXECUTE_FAILED) {
							log.warn("addAttributeSetToDbIfValid", "Batch item " + i + " failed for benchmark " + benchmark.getId());
						}
					}
				} catch (java.sql.BatchUpdateException batchEx) {
					log.error("addAttributeSetToDbIfValid", "Batch execution failed for benchmark " + benchmark.getId(), batchEx);
					int[] updateCounts = batchEx.getUpdateCounts();
					for (int i = 0; i < updateCounts.length; i++) {
						if (updateCounts[i] == java.sql.Statement.EXECUTE_FAILED) {
							log.error("addAttributeSetToDbIfValid", "Attribute at batch index " + i + " failed for benchmark " + benchmark.getId());
						}
					}
					Uploads.setBenchmarkErrorMessage(
							statusId, "Problem adding attributes to the db for benchmark " + benchmark.getId() + 
							" (failed at batch index " + updateCounts.length + ")");
					return false;
				}
			}
			return true;
		} catch (SQLException e) {
			log.error("addAttributeSetToDbIfValid", "SQL error for benchmark " + benchmark.getId(), e);
			Uploads.setBenchmarkErrorMessage(
					statusId, "Problem adding attributes to the db for benchmark " + benchmark.getId());
			return false;
		}
	}

	/**
	 * Adds an attribute to an existing benchmark
	 *
	 * @param benchId The ID of the benchmark
	 * @param key     The attribute key. Will overwrite any other attribute with the
	 *                same key.
	 * @param val     The attribute val
	 */
	public static void addBenchAttr(int benchId, String key, String val) {
		Connection con = null;
		try {
			con = Common.getConnection();
			addBenchAttr(con, benchId, key, val);
		} catch (Exception e) {
			log.error("addBenchAttr", e);
		} finally {
			Common.safeClose(con);
		}
	}

	/**
	 * Adds a new attribute to a benchmark
	 *
	 * @param con     The connection to make the insertion on
	 * @param benchId The id of the benchmark the attribute is for
	 * @param key     The key of the attribute
	 * @param val     The value of the attribute
	 * @return True if the operation was a success, false otherwise
	 * @author Tyler Jensen
	 */
	private static boolean addBenchAttr(Connection con, int benchId, String key, String val) {
		Supplier<String> trace = () -> "\n\tbenchId :" + benchId +
				"\n\tkey:     " + key +
				"\n\tval:     " + val;
		if (Util.isNullOrEmpty(key) || Util.isNullOrEmpty(val)) {
			log.warn("addBenchAttr", "key or value was empty" + trace.get());
			return false;
		}
		if (key.length() > MAX_ATTRIBUTE_LENGTH) {
			log.warn("addBenchAttr", "key exceeds max length" + trace.get());
			return false;
		}
		if (val.length() > MAX_ATTRIBUTE_LENGTH) {
			log.warn("addBenchAttr", "val exceeds max length" + trace.get());
			return false;
		}
		try (PreparedStatement procedure = con.prepareStatement("SELECT starexec.AddBenchAttr(?, ?, ?)")) {
			procedure.setInt(1, benchId);
			procedure.setString(2, key);
			procedure.setString(3, val);
			procedure.execute();
			return true;
		} catch (SQLException e) {
			log.error("addBenchAttr", e);
			return false;
		}
	}

	/**
	 * Adds the benchmark dependency to starexec db
	 *
	 * @param primaryBenchId   the bench that is dependent on another bench
	 * @param secondaryBenchId e.g. the axiom
	 * @param includePath      the path that will be used locally at execution time
	 * @param con              db connection
	 * @return
	 * @author Benton McCune
	 */
	private static Boolean addBenchDependency(
			int primaryBenchId, Integer secondaryBenchId, String includePath, Connection con) {
		PreparedStatement procedure = null;
		try {
			// Setup normal information for the benchmark dependency
			procedure = con.prepareStatement("SELECT starexec.AddBenchDependency(?, ?, ?)");
			procedure.setInt(1, primaryBenchId);
			procedure.setInt(2, secondaryBenchId);
			procedure.setString(3, includePath);

			// Execute procedure and get back the benchmark's id
			procedure.execute();
			return true;
		} catch (Exception e) {
			log.error("addBenchDependency",
					"\tprimaryBenchId:   " + primaryBenchId
							+ "\n\tsecondaryBenchId: " + secondaryBenchId
							+ "\n\tincludePath:      " + includePath,
					e);
		} finally {
			Common.safeClose(procedure);
		}
		return false;
	}

	/**
	 * Adds the benchmark dependency to starexec db
	 *
	 * @param primaryBenchId   the bench that is dependent on another bench
	 * @param secondaryBenchId e.g. the axiom
	 * @param includePath      the path that will be used locally at execution time
	 * @return true on success and false otherwise
	 * @author Benton McCune
	 */
	public static Boolean addBenchDependency(int primaryBenchId, Integer secondaryBenchId, String includePath) {
		Connection con = null;
		try {
			con = Common.getConnection();
			return addBenchDependency(primaryBenchId, secondaryBenchId, includePath, con);
		} catch (Exception e) {
			log.error("addBenchDependency", e);
		} finally {
			Common.safeClose(con);
		}
		return false;
	}

	/**
	 * Add a benchmark.
	 *
	 * @param bench    the benchmark to be added
	 * @param statusId The ID of an upload status if one exists for this operation,
	 *                 null otherwise
	 * @return benchmark returns the benchmark added (not typically needed)
	 * @author Benton McCune
	 */
	public static Benchmark add(Benchmark bench, Integer statusId) {
		Connection con = null;
		try {
			con = Common.getConnection();
			return add(bench, statusId, con);
		} catch (Exception e) {
			log.debug("add", e);
		} finally {
			Common.safeClose(con);
		}
		return null;
	}

	/**
	 * Add a benchmark.
	 *
	 * @param benchmark the benchmark to be added
	 * @param statusId  The ID of an upload status if one exists for this operation,
	 *                  null otherwise
	 * @return benchmark returns the benchmark added (not typically needed)
	 * @throws Exception
	 * @author Benton McCune
	 */
	private static final class BenchmarkValidationAbortException extends SQLException {
		private static final long serialVersionUID = 1L;
	}

	protected static Benchmark add(Benchmark benchmark, Integer statusId, Connection con) {
		try {
			return Common.runTransactional(con, txCon -> {
				Map<String, String> attrs = benchmark.getAttributes();
				try (PreparedStatement procedure = txCon.prepareStatement("SELECT AddBenchmark(?, ?, ?, ?, ?, ?, ?)")) {
					procedure.setString(1, benchmark.getName());
					procedure.setString(2, benchmark.getPath());
					procedure.setBoolean(3, benchmark.isDownloadable());
					procedure.setInt(4, benchmark.getUserId());
					procedure.setInt(5,
							(Benchmarks.isBenchValid(attrs) && benchmark.getType() != null)
									? benchmark.getType().getId()
									: R.NO_TYPE_PROC_ID);
					procedure.setLong(6, FileUtils.sizeOf(new File(benchmark.getPath())));
					procedure.setString(7, benchmark.getDescription());
					try (ResultSet results = procedure.executeQuery()) {
						if (results.next()) {
							benchmark.setId(results.getInt(1));
						}
					}
				}

				if (!addAttributeSetToDbIfValid(txCon, attrs, benchmark, statusId)) {
					throw new BenchmarkValidationAbortException();
				}

				for (BenchmarkDependency d : benchmark.getDependencies()) {
					Benchmarks.addBenchDependency(benchmark.getId(), d.getSecondaryBench().getId(),
							d.getDependencyPath(), txCon);
				}
				return benchmark;
			});
		} catch (BenchmarkValidationAbortException e) {
			return null;
		} catch (Exception e) {
			log.error("add", e);
			return null;
		}
	}

	/**
	 * Adds a single benchmark to the database under the given spaceId
	 *
	 * @param benchmark The benchmark to add to the database
	 * @param spaceId   The id of the space the benchmark will belong to
	 * @param statusId  the id for the upload page for adding this benchmark, if
	 *                  there is an upload page for this
	 *                  action.
	 *                  Otherwise, null
	 * @return The new benchmark ID on success, -1 otherwise
	 * @throws Exception Any database error that gets thrown
	 * @author Tyler Jensen
	 */
	public static int addAndAssociate(Benchmark benchmark, Integer spaceId, Integer statusId) throws SQLException {
		Connection con = null;
		try {
			con = Common.getConnection();
			return addAndAssociate(benchmark, spaceId, statusId, con);
		} finally {
			Common.safeClose(con);
		}
	}

	/**
	 * Adds a single benchmark to the database under the given spaceId using an existing connection
	 *
	 * @param benchmark The benchmark to add to the database
	 * @param spaceId   The id of the space the benchmark will belong to
	 * @param statusId  the id for the upload page for adding this benchmark, if
	 *                  there is an upload page for this
	 *                  action.
	 *                  Otherwise, null
	 * @param con       The open database connection to use
	 * @return The new benchmark ID on success, -1 otherwise
	 * @throws SQLException Any database error that gets thrown
	 */
	public static int addAndAssociate(Benchmark benchmark, Integer spaceId, Integer statusId, Connection con)
			throws SQLException {
		if (!Benchmarks.isBenchValid(benchmark.getAttributes())) {
			log.debug("Add called on invalid benchmark, no additions will be made to the database");
			Uploads.setBenchmarkErrorMessage(
					statusId, "Benchmark validation failed for benchmark " + benchmark.getName() + ".");
			return -1;
		}

		// add() signals failure by returning null, so its result cannot be dereferenced
		// directly -- doing so turned a handled database error into a NullPointerException.
		Benchmark added = Benchmarks.add(benchmark, statusId, con);
		if (added == null || added.getId() < 0) {
			log.error("addAndAssociate", "Failed to add benchmark " + benchmark.getName() + " to the database");
			Uploads.setBenchmarkErrorMessage(
					statusId, "Benchmark " + benchmark.getName() + " could not be added to the database.");
			return -1;
		}
		int benchId = added.getId();

		// The association is not optional. Benchmarks.associate logs and returns false
		// rather than throwing, so discarding its result leaves a benchmark that exists,
		// and whose bytes were charged to the uploader's disk quota, yet is invisible in
		// the space it was uploaded to -- while the caller is told it succeeded.
		if (spaceId != null && !Benchmarks.associate(benchId, spaceId, con)) {
			String message = "Benchmark " + benchmark.getName()
					+ " was added but could not be associated with space " + spaceId;
			log.error("addAndAssociate", message);
			Uploads.setBenchmarkErrorMessage(statusId, message);
			// add() has already committed on this connection, so the row and the disk
			// charge it made are durable and the caller's rollback cannot reach them.
			// Undo them here, or a failed association leaves exactly the state this whole
			// change exists to prevent: a benchmark that belongs to no space while still
			// counting against its uploader's quota.
			compensateOrphanedBenchmark(benchId, benchmark.getName(), con);
			return -1;
		}

		log.debug("bench successfully added");
		return benchId;
	}

	/**
	 * Adds a list of benchmarks to the database and associates them with the given
	 * space ID
	 *
	 * @param benchmarks
	 * @param spaceId
	 * @param statusId
	 * @return
	 * @throws Exception
	 */
	protected static List<Integer> addAndAssociate(List<Benchmark> benchmarks, Integer spaceId, Integer statusId)
			throws SQLException, StarExecException {
		Connection con = null;
		try {
			con = Common.getConnection();
			return addAndAssociate(benchmarks, spaceId, statusId, con);
		} finally {
			Common.safeClose(con);
		}
	}

	/**
	 * Adds a list of benchmarks to the database and associates them with the given
	 * space ID using an existing connection
	 *
	 * @param benchmarks List of benchmarks
	 * @param spaceId Space ID
	 * @param statusId Upload status ID
	 * @param con Existing database connection
	 * @return List of new benchmark IDs
	 * @throws SQLException
	 * @throws StarExecException
	 */
	protected static List<Integer> addAndAssociate(List<Benchmark> benchmarks, Integer spaceId, Integer statusId,
			Connection con) throws SQLException, StarExecException {
		ArrayList<Integer> benchmarkIds = new ArrayList<>();
		log.info("in add (list) method (using existing con) - adding " + benchmarks.size() + " benchmarks to space " +
				spaceId);
		int incrementCounter = 0;
		Timer timer = new Timer();
		for (Benchmark b : benchmarks) {
			int id = Benchmarks.addAndAssociate(b, spaceId, statusId, con);
			if (id < 0) {
				String message = ("failed to add bench " + b.getName());
				Uploads.setBenchmarkErrorMessage(statusId, message);
				// Note - this does not occur when Benchmark fails validation even though those
				// benchmarks not added
				throw new StarExecValidationException(
						String.format("Failed to add benchmark [%s] to space [%d]", b.getName(), spaceId));
			}

			benchmarkIds.add(id);
			incrementCounter++;
			if (timer.getTime() > R.UPLOAD_STATUS_TIME_BETWEEN_UPDATES) {
				Uploads.incrementCompletedBenchmarks(statusId, incrementCounter);
				incrementCounter = 0;
				timer.reset();
			}
		}
		Uploads.incrementCompletedBenchmarks(statusId, incrementCounter);

		log.info(String.format("[%d] new benchmarks added to space [%d]", benchmarks.size(), spaceId));
		return benchmarkIds;
	}

	/**
	 * Runs the given benchmark processor on the list of benchmarks before adding
	 * them to the database and associates
	 * them with the given spaceId. The benchmark types are also processed based on
	 * the type of the first benchmark
	 * only. This method will also introduced dependencies if the benchmark
	 * processor produces the right attributes.
	 *
	 * @param benchmarks     The list of benchmarks to add
	 * @param spaceId        The space the benchmarks will belong to. If null, it is
	 *                       not added to a space
	 * @param depRootSpaceId the id of the space where the axiom benchmarks lie
	 * @param linked         true if the depRootSpace is the same as the first
	 *                       directory in the include statement
	 * @param statusId       statusId The ID of an upload status if one exists for
	 *                       this operation, null otherwise
	 * @return True if the operation was a success, false otherwise
	 */
	public static List<Integer> processAndAdd(
			List<Benchmark> benchmarks, Integer spaceId, Integer depRootSpaceId, Boolean linked, Integer statusId) {
		return processAndAdd(benchmarks, spaceId, depRootSpaceId, linked, statusId, true);
	}

	/**
	 * Runs the given benchmark processor on the list of benchmarks before adding
	 * them to the database and associates
	 * them with the given spaceId. The benchmark types are also processed based on
	 * the type of the first benchmark
	 * only. This method will also introduced dependencies if the benchmark
	 * processor produces the right attributes.
	 *
	 * @param benchmarks     The list of benchmarks to add
	 * @param spaceId        The space the benchmarks will belong to. If null, it is
	 *                       not added to a space
	 * @param depRootSpaceId the id of the space where the axiom benchmarks lie
	 * @param linked         true if the depRootSpace is the same as the first
	 *                       directory in the include statement
	 * @param statusId       statusId The ID of an upload status if one exists for
	 *                       this operation, null otherwise
	 * @param usesDeps       if set to true check dependencies, otherwise ignore
	 *                       dependency related messages
	 */
	public static List<Integer> processAndAdd(
			List<Benchmark> benchmarks, Integer spaceId, Integer depRootSpaceId, Boolean linked, Integer statusId,
			Boolean usesDeps) {
		try {
			if (benchmarks.isEmpty()) {
				log.info("No benches to add with this call to addWithDeps from space " + spaceId);
				return new ArrayList<>();
			}
			String unresolved = Benchmarks.validateForUpload(benchmarks, depRootSpaceId, linked, usesDeps, statusId);
			if (unresolved != null) {
				Uploads.setBenchmarkErrorMessage(statusId, "Benchmark dependencies failed to validate: " + unresolved);
				return null;
			}
			try (Connection con = Common.getConnection()) { return Benchmarks.addAndAssociate(benchmarks, spaceId, statusId, con); }
		} catch (StarExecException e) { log.debug("processAndAdd", e); return null; }
		catch (Exception e) { log.error("processAndAdd", e); return null; }
	}

	/**
	 * Runs the given benchmark processor on the list of benchmarks before adding
	 * them to the database and associates
	 * them with the given spaceId. The benchmark types are also processed based on
	 * the type of the first benchmark
	 * only. This method will also introduced dependencies if the benchmark
	 * processor produces the right attributes.
	 *
	 * @param benchmarks     The list of benchmarks to add
	 * @param spaceId        The space the benchmarks will belong to. If null, it is
	 *                       not added to a space
	 * @param depRootSpaceId the id of the space where the axiom benchmarks lie
	 * @param linked         true if the depRootSpace is the same as the first
	 *                       directory in the include statement
	 * @param statusId       statusId The ID of an upload status if one exists for
	 *                       this operation, null otherwise
	 * @param usesDeps       if set to true check dependencies, otherwise ignore
	 *                       dependency related messages
	 * @return True if the operation was a success, false otherwise
	 * @author Benton McCune
	 */
	public static List<Integer> processAndAdd(
			List<Benchmark> benchmarks, Integer spaceId, Integer depRootSpaceId, Boolean linked, Integer statusId,
			Boolean usesDeps, Connection con) throws IOException, SQLException, StarExecException {
		if (!benchmarks.isEmpty()) {
			log.info("Adding (with deps) " + benchmarks.size() + " to Space " + spaceId);

			String unresolved = Benchmarks.validateForUpload(benchmarks, depRootSpaceId, linked, usesDeps, statusId);
			if (unresolved != null) {
				Uploads.setBenchmarkErrorMessage(statusId, "Benchmark dependencies failed to validate: " + unresolved);
				return null;
			}

			// Next add them to the database (must happen AFTER they are processed and have
			// dependencies
			// validated);
			return Benchmarks.addAndAssociate(benchmarks, spaceId, statusId, con);
		} else {
			log.info("No benches to add with this call to addWithDeps from space " + spaceId);
			return new ArrayList<>();
		}
	}

	/**
	 * Reverses an insert whose space association failed.
	 *
	 * <p>{@code SetBenchmarkToDeletedById} subtracts the benchmark's bytes back out of
	 * {@code users.disk_size} and marks the row deleted, which is precisely the undo for
	 * an {@link #add} that has already committed. The benchmark's file is left alone; it
	 * belongs to the upload's extraction directory, whose lifecycle is managed elsewhere.
	 *
	 * <p>Best effort by design. This runs only when a statement has just failed on this
	 * connection, so the compensation can fail too — in which case the log says exactly
	 * what was left behind, rather than the failure disappearing.
	 */
	private static void compensateOrphanedBenchmark(int benchId, String name, Connection con) {
		try (PreparedStatement ps = con.prepareStatement("SELECT starexec.SetBenchmarkToDeletedById(?)")) {
			ps.setInt(1, benchId);
			ps.execute();
			log.warn("compensateOrphanedBenchmark", "Reversed orphaned benchmark " + benchId + " (" + name
					+ ") and returned its bytes to the uploader's quota");
		} catch (SQLException e) {
			log.error("compensateOrphanedBenchmark", "Could not reverse orphaned benchmark " + benchId + " ("
					+ name + "); it belongs to no space and still counts against its uploader's quota", e);
		}
	}

	/**
	 * Runs the benchmark processor over the given benchmarks and, when the upload
	 * declares dependencies, resolves them. This is the in-memory half of
	 * {@link #processAndAdd} with none of its inserts: afterwards each benchmark carries
	 * its processor attributes and any resolved dependencies, but nothing has been
	 * written to the database.
	 *
	 * <p>The asynchronous upload path uses this so that it applies exactly the same
	 * validation rules as the synchronous one while still persisting a whole batch in a
	 * single transaction. It cannot call {@link #processAndAdd} instead: that path adds
	 * benchmarks one at a time through {@link #add}, which opens and commits its own
	 * transaction on the connection and would therefore break the caller's batch
	 * atomicity.
	 *
	 * @param benchmarks     the benchmarks to validate; mutated in place
	 * @param depRootSpaceId the id of the space where the axiom benchmarks lie
	 * @param linked         true if depRootSpace is the same as the first directory in
	 *                       the include statement
	 * @param usesDeps       if true, resolve dependencies; ignored when null or false
	 * @param statusId       the id of an upload status if one exists, null otherwise
	 * @return null if validation succeeded, otherwise why dependency resolution failed
	 */
	public static String validateForUpload(
			List<Benchmark> benchmarks, Integer depRootSpaceId, Boolean linked, Boolean usesDeps, Integer statusId)
			throws IOException, StarExecException {
		if (benchmarks.isEmpty()) {
			return null;
		}

		// The processor of the first benchmark stands for the batch -- they all come
		// from the same upload and therefore share a type.
		Processor firstType = benchmarks.get(0).getType();
		int processorId = (firstType != null) ? firstType.getId() : R.NO_TYPE_PROC_ID;
		log.info("About to attach attributes to " + benchmarks.size());

		if (processorId == R.NO_TYPE_PROC_ID) {
			markBenchmarksValidWithoutProcessor(benchmarks);
			Uploads.incrementValidatedBenchmarks(statusId, benchmarks.size());
		} else {
			Benchmarks.attachBenchAttrs(benchmarks, Processors.get(processorId), statusId);
		}

		if (Boolean.TRUE.equals(usesDeps)) {
			return Benchmarks.validateDependencies(benchmarks, depRootSpaceId, linked, statusId);
		}
		return null;
	}

	/**
	 * Persists the processor attributes and resolved dependencies of benchmarks that
	 * have already been inserted, reusing the caller's transaction.
	 *
	 * <p>Every benchmark must already carry the id assigned by its insert, and must have
	 * been through {@link #validateForUpload}. Benchmarks whose attributes did not
	 * validate are skipped rather than rejected -- the asynchronous upload path drops
	 * those files before insert and reports them through the job's error log.
	 *
	 * @param benchmarks benchmarks carrying their assigned ids
	 * @param con        the caller's open connection
	 */
	public static void persistAttributesAndDependencies(List<Benchmark> benchmarks, Connection con)
			throws SQLException {
		for (Benchmark b : benchmarks) {
			addAttributeSetToDbIfValid(con, b.getAttributes(), b, null);

			// Benchmark's constructor installs an empty list, but the field is declared
			// null and instances that bypass the constructor (Gson deserialization) can
			// still arrive with none.
			if (b.getDependencies() == null) {
				continue;
			}
			for (BenchmarkDependency d : b.getDependencies()) {
				if (d.getSecondaryBench() == null) {
					continue;
				}
				addBenchDependency(b.getId(), d.getSecondaryBench().getId(), d.getDependencyPath(), con);
			}
		}
	}

	/**
	 * Associates a single benchmark with a single space.
	 *
	 * @param benchId The ID of the benchmark to put in a space.
	 * @param spaceId The ID of the space to add the benchmark to
	 * @return True on success and false otherwise
	 * @author Albert Giegerich
	 */
	public static boolean associate(int benchId, int spaceId) {
		try {
			return Common.runInTransaction(con -> {
				if (!associate(benchId, spaceId, con)) {
					throw new SQLException(
							String.format("AssociateBench failed for benchId=%d, spaceId=%d", benchId, spaceId));
				}
				return true;
			});
		} catch (SQLException e) {
			log.error("associate", e);
			return false;
		}
	}

	/**
	 * Associates a single benchmark with a single space
	 *
	 * @param benchId The ID of the benchmark to put in a space.
	 * @param spaceId The ID of the space to add the benchmark to
	 * @param con     The open connection to make the SQL call on
	 * @return True on success and false otherwise
	 */
	public static boolean associate(int benchId, int spaceId, Connection con) {
		PreparedStatement procedure = null;

		try {
			procedure = con.prepareStatement("SELECT starexec.AssociateBench(?, ?)");
			procedure.setInt(1, benchId);
			procedure.setInt(2, spaceId);
			procedure.execute();

			return true;
		} catch (Exception e) {
			log.error("associate", e);
		} finally {
			Common.safeClose(procedure);
		}
		return false;
	}

	/**
	 * Associates the benchmarks with the given ids to the given space
	 *
	 * @param benchIds The list of benchmark ids to associate with the space
	 * @param spaceId  The id of the space the benchmarks will be associated with
	 * @return True if the operation was a success, false otherwise
	 * @author Tyler Jensen
	 */
	public static boolean associate(List<Integer> benchIds, int spaceId) {
		try {
			Common.runInTransaction(con -> {
				for (int benchId : benchIds) {
					if (!associate(benchId, spaceId, con)) {
						throw new SQLException(
								String.format("AssociateBench failed for benchId=%d, spaceId=%d", benchId, spaceId));
					}
				}
			});
			return true;
		} catch (SQLException e) {
			log.error("associate", e);
			return false;
		}
	}

	/**
	 * Given a set of benchmarks and a processor, this method runs each benchmark
	 * through the processor and adds a
	 * hashmap of attributes to the benchmark that are given from the processor.
	 * Attributes are NOT added to the
	 * database! They are just added to the benchmark objects themselves.
	 *
	 * @param benchmarks The set of benchmarks to get attributes for
	 * @param p          The processor to run each benchmark on
	 * @param statusId   The ID of an upload status if one exists for this
	 *                   operation, null otherwise
	 * @return True if the operation is successful and false otherwise
	 */
	public static Boolean attachBenchAttrs(List<Benchmark> benchmarks, Processor p, Integer statusId)
			throws IOException, StarExecException {
		// if we are using the no_type processor, we do not need to actually execute
		// anything-- just validate every
		// benchmark.
		if (p == null) {
			throw new StarExecException("Benchmark processor not found");
		}
		if (p.getId() == R.NO_TYPE_PROC_ID) {
			markBenchmarksValidWithoutProcessor(benchmarks);
			Uploads.incrementValidatedBenchmarks(statusId, benchmarks.size());
			return true;
		}

		log.info("Beginning processing for " + benchmarks.size() + " benchmarks");
		int count = benchmarks.size();
		// For each benchmark in the list to process...
		int validatedCounter = 0; // stores the number of benchmarks that have been validated since the last
									// update
		int failedCounter = 0; // stores the TOTAL number of benchmarks that failed
		Timer timer = new Timer();
		for (Benchmark b : benchmarks) {
			List<File> files = new ArrayList<>();
			files.add(new File(p.getFilePath()));
			files.add(new File(b.getPath()));
			File sandbox = Util.copyFilesToNewSandbox(files);
			String benchPath = new File(sandbox, new File(b.getPath()).getName()).getAbsolutePath();
			File working = new File(sandbox, new File(p.getFilePath()).getName());
			// Run the processor on the benchmark file
			String executablePath = p.getExecutablePath();
			log.info("executing - " + executablePath + " \"" + b.getPath() + "\"");
			String[] procCmd = new String[2];

			procCmd[0] = "./" + new File(executablePath).getName();
			procCmd[1] = benchPath;
			String propstr = null;
			try {
				propstr = Util.executeProcessorSandboxCommand(procCmd, null, working);
				checkProcessorOutput(propstr);
			} catch (Exception e) {
				FileUtils.deleteQuietly(sandbox);
				log.error("Processor failed for benchmark " + b.getName(), e);
				throw new StarExecException("Processor failed for " + b.getName() + ": " + e.getMessage(), e);
			}

			FileUtils.deleteQuietly(sandbox);
			// Load results into a properties file
			Properties prop = new Properties();

			prop.load(new StringReader(propstr));

			log.debug("read this string from the processor: " + propstr);
			log.debug("read " + prop.size() + " properties");

			// Attach the attributes to the benchmark
			Map<String, String> attrs = new HashMap<>();

			for (Object o : prop.keySet()) {
				attrs.put((String) o, (String) prop.get(o));
			}
			b.setAttributes(attrs);
			count--;
			if (Benchmarks.isBenchValid(attrs)) {
				validatedCounter++;
				if (timer.getTime() > R.UPLOAD_STATUS_TIME_BETWEEN_UPDATES) {
					Uploads.incrementValidatedBenchmarks(statusId, validatedCounter);
					validatedCounter = 0;
					timer.reset();
				}
			} else {
				failedCounter++;
				Uploads.incrementFailedBenchmarks(statusId, 1);
				if (failedCounter < R.MAX_FAILED_VALIDATIONS) {
					if (propstr.length() > DB.TEXT_FIELD_LEN) {
						propstr = propstr.substring(0, DB.TEXT_FIELD_LEN);
					}
					Uploads.addFailedBenchmark(statusId, b.getName(), propstr);
					String message = b.getName() + " failed validation";
					log.debug(message);
					Uploads.setBenchmarkErrorMessage(statusId, message);
				} else {
					String message = "Major Benchmark Validation Errors - examine your validator";
					log.warn(message + ", status id = " + statusId);
					Uploads.setBenchmarkErrorMessage(statusId, message);
				}
			}
			log.info(b.getName() + " processed. " + count + " more benchmarks to go.");
		}
		if (validatedCounter > 0) {
			Uploads.incrementValidatedBenchmarks(statusId, validatedCounter);
		}
		return true;
	}

	private static void markBenchmarksValidWithoutProcessor(List<Benchmark> benchmarks) {
		for (Benchmark b : benchmarks) {
			Map<String, String> prop = new HashMap<>();
			prop.put(R.VALID_BENCHMARK_ATTRIBUTE, "true");
			b.setAttributes(prop);
		}
	}

	/**
	 * Checks the processors output string for errors.
	 */
	private static void checkProcessorOutput(String processorOutput) throws StarExecException {
		final String method = "checkProcessorOutput";
		log.entry(method);
		if (processorOutput.contains("command not found")) {
			throw new StarExecException(
					String.format("Processor used a command that StarExec does not recognize.%nProcessor Output:%s",
							processorOutput));
		}
	}

	/**
	 * Permanently removes a benchmark from the database
	 *
	 * @param benchId The ID of the benchmark to remove
	 * @param con     The open connection to make the SQL call on
	 * @return True on success and false otherwise
	 */
	private static boolean removeBenchmarkFromDatabase(int benchId, Connection con) throws StarExecDatabaseException {
		log.debug("got request permanently remove this benchmark from the database " + benchId);
		PreparedStatement procedure = null;
		try {
			procedure = con.prepareStatement("CALL starexec.RemoveBenchmarkFromDatabase(?)");
			procedure.setInt(1, benchId);
			procedure.execute();
			return true;
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("Benchmark not found: " + benchId, e);
			}
			log.error("removeBenchmarkFromDatabase", e);
		} catch (Exception e) {
			log.error("removeBenchmarkFromDatabase", e);
		} finally {
			Common.safeClose(procedure);
		}
		return false;
	}

	/**
	 * Removes all benchmark database entries where the benchmark has been deleted
	 * AND has been orphaned
	 *
	 * @return True on success, false on error
	 */
	public static boolean cleanOrphanedDeletedBenchmarks() {
		// will contain the id of every benchmark that is associated with either a space
		// or a pair
		HashSet<Integer> parentedBenchmarks = new HashSet<>();
		try {
			return Common.withLongConnection(con -> {
				try (PreparedStatement procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchmarksAssociatedWithSpaces()");
						ResultSet results = procedure.executeQuery()) {
					while (results.next()) {
						parentedBenchmarks.add(results.getInt("id"));
					}
				}
				try (PreparedStatement procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchmarksAssociatedWithPairs()");
						ResultSet results = procedure.executeQuery()) {
					while (results.next()) {
						parentedBenchmarks.add(results.getInt("id"));
					}
				}
				try (PreparedStatement procedure = con.prepareStatement("SELECT * FROM starexec.GetDeletedBenchmarks()");
						ResultSet results = procedure.executeQuery()) {
					while (results.next()) {
						Benchmark b = resultToBenchmark(results);
						if (new File(b.getPath()).exists()) {
							log.warn("a deleted benchmark still exists on disk! id = " + b.getId());
							if (!Util.safeDeleteFileAndEmptyParents(b.getPath(), R.getBenchmarkPath())) {
								log.warn("the benchmark could not be deleted! Not removing benchmark from the database");
								continue;
							}
						}
						// the benchmark has been deleted AND it is not associated with any spaces or
						// job pairs
						if (!parentedBenchmarks.contains(b.getId())) {
							try {
								removeBenchmarkFromDatabase(b.getId(), con);
							} catch (StarExecDatabaseException e) {
								log.error("Failed to remove orphaned benchmark from database: " + b.getId(), e);
								// Continue with other benchmarks
							}
						}
					}
				}
				return true;
			});
		} catch (Exception e) {
			log.error("cleanOrphanedDeletedBenchmarks", e);
		}
		return false;
	}

	/**
	 * Copies a list of benchmarks into a new space, making the given user the new
	 * owner.
	 *
	 * @param benchmarks The benchmarks to copy
	 * @param userId     The Id of the new owner
	 * @param spaceId    The ID of the space to associate the new benchmarks with
	 * @return A list of IDs of all the new benchmarks. Ids will be returned in the
	 *         same order as their copies in the
	 *         input list of benchmarks.
	 */
	public static List<Integer> copyBenchmarks(List<Benchmark> benchmarks, int userId, int spaceId) {
		List<Integer> ids = new ArrayList<>();
		for (Benchmark b : benchmarks) {
			ids.add(copyBenchmark(b, userId, spaceId));
		}
		return ids;
	}

	/**
	 * Makes a deep copy of an existing benchmark, gives it a new user, and places
	 * it into a space
	 *
	 * @param b       The existing benchmark to copy
	 * @param userId  The userID that the new benchmark will be given
	 * @param spaceId The space ID of the space to place the new benchmark in to
	 * @return The ID of the new benchmark, or -1 on failure
	 * @author Eric Burns
	 */
	public static int copyBenchmark(Benchmark b, int userId, int spaceId) {
		File uniqueDir = null;
		int benchId = -1;
		try {
			log.debug("Copying benchmark " + b.getName() + " (id=" + b.getId()
					+ ") to new user id=" + userId + ", spaceId=" + spaceId);
			File benchmarkFile = new File(b.getPath());
			if (!benchmarkFile.exists()) {
				log.error("copyBenchmark: source file does not exist on disk: " + b.getPath()
						+ " (benchmark id=" + b.getId() + ", name=" + b.getName() + ")");
				return -1;
			}

			Benchmark newBenchmark = new Benchmark();
			newBenchmark.setAttributes(b.getAttributes());
			newBenchmark.setType(b.getType());

			newBenchmark.setDescription(b.getDescription());
			newBenchmark.setName(b.getName());
			newBenchmark.setUserId(userId);
			newBenchmark.setUploadDate(b.getUploadDate());
			newBenchmark.setDiskSize(b.getDiskSize());
			newBenchmark.setDownloadable(b.isDownloadable());

			if (newBenchmark.getAttributes() == null) {
				newBenchmark.setAttributes(new HashMap<>());
			}

			// this benchmark must be valid, since it is just a copy of
			// an old benchmark that already passed validation
			newBenchmark.getAttributes().put(R.VALID_BENCHMARK_ATTRIBUTE, "true");

			uniqueDir = UploadBenchmark.getDirectoryForBenchmarkUpload(userId, String.valueOf(b.getId()));
			newBenchmark.setPath(uniqueDir.getAbsolutePath() + File.separator + benchmarkFile.getName());

			FileUtils.copyFileToDirectory(benchmarkFile, uniqueDir);
			benchId = Benchmarks.addAndAssociate(newBenchmark, spaceId, null);
			if (benchId < 0) {
				log.error("copyBenchmark: addAndAssociate failed for benchmark '"
						+ b.getName() + "' (source id=" + b.getId() + ") into spaceId=" + spaceId);
				return benchId;
			}
			log.debug("Benchmark added successfully to the database, now adding dependency associations");
			List<BenchmarkDependency> deps = Benchmarks.getBenchDependencies(b.getId());

			for (BenchmarkDependency dep : deps) {
				Benchmarks.addBenchDependency(benchId, dep.getSecondaryBench().getId(), dep.getDependencyPath());
			}

			log.debug("Benchmark copied successfully, return new benchmark ID = " + benchId);
			return benchId;
		} catch (Exception e) {
			log.error("copyBenchmark: failed to copy benchmark '" + b.getName()
					+ "' (id=" + b.getId() + ", path=" + b.getPath() + ")", e);
			return -1;
		} finally {
			// No live benchmark row refers to the file of a copy that was not added (#275):
			// addAndAssociate either inserted nothing or marked its row deleted again.
			if (benchId < 0) {
				UploadBenchmark.deleteDirectoryForBenchmarkUpload(userId, uniqueDir);
			}
		}
	}

	/**
	 * Sets a benchmark to 'deleted' in the database and actually removes in on disk
	 * Deletes a benchmark from the
	 * database (cascading deletes handle all dependencies)
	 *
	 * @param id the id of the benchmark to delete
	 * @return True if the operation was a success, false otherwise
	 * @author Todd Elvers
	 */
	public static boolean delete(int id) throws StarExecDatabaseException {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;

		try {
			con = Common.getConnection();

			procedure = con.prepareStatement("SELECT starexec.SetBenchmarkToDeletedById(?) AS removed_path");
			procedure.setInt(1, id);
			results = procedure.executeQuery();

			if (results.next()) {
				String removed = results.getString("removed_path");
				return Util.safeDeleteFileAndEmptyParents(removed, R.getBenchmarkPath());
			}
			return false;
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("Benchmark not found: " + id, e);
			}
			log.error("delete", e);
			Common.doRollback(con);
		} catch (Exception e) {
			log.error("delete", e);
			Common.doRollback(con);
		} finally {
			Common.safeClose(con);
			Common.safeClose(results);
			Common.safeClose(procedure);
		}
		log.debug(String.format("Deletion of benchmark [id=%d] failed.", id));
		return false;
	}

	protected static Benchmark constructBenchmark(File f, int typeId, boolean downloadable, int userId) {
		Benchmark b = new Benchmark();
		Processor t = new Processor();
		t.setId(typeId);
		b.setPath(f.getAbsolutePath());
		b.setName(f.getName());
		b.setType(t);
		b.setUserId(userId);
		b.setDownloadable(downloadable);
		return b;
	}

	/**
	 * Creates a space named after the directory and finds any benchmarks within the
	 * directory. Then the process
	 * recursively adds any subspaces found (other directories) until all
	 * directories under the original one are
	 * traversed. Also extracts the description file(if there is one) and sets it as
	 * the description for the space.
	 * *New* deletes .git directory (if present) and does not add .gitignore
	 * .gitattributes .gitmodules and
	 * README.md files as benchmarks.
	 *
	 * @param directory    The directory to extract data from
	 * @param typeId       The bench type id to set for all the found benchmarks
	 * @param userId       The user is of the owner of all the benchmarks found
	 * @param downloadable Whether or now to mark any found benchmarks as
	 *                     downloadable
	 * @param perm         The default permissions to set for this space
	 * @param statusId     statusId The ID of an upload status if one exists for
	 *                     this operation, null otherwise
	 * @return A single space containing all subspaces and benchmarks based on the
	 *         file structure of the given
	 *         directory.
	 * @throws Exception Any exception with the description file, with an error
	 *                   message contained
	 * @author Wyatt Kaiser, Steve Fiolic
	 */
	public static Space extractSpacesAndBenchmarks(
			File directory, int typeId, int userId, boolean downloadable, Permission perm, Integer statusId)
			throws IOException, StarExecException {
		// Create a space for the current directory and set it's name
		log.info("Extracting Spaces and Benchmarks for " + userId + " in " + directory.getName());
		Space space = new Space();
		space.setName(directory.getName());
		space.setPermission(perm);
		String spaceDescription = "";

		// Search for description file within the directory...
		File descriptionFile = new File(directory, R.BENCHMARK_DESC_PATH);
		if (descriptionFile.exists()) {
			spaceDescription = FileUtils.readFileToString(descriptionFile, StandardCharsets.UTF_8);
		}

		space.setDescription(spaceDescription);
		int spaceCounter = 0;
		Timer spaceTimer = new Timer();
		for (File f : directory.listFiles()) {

			// If it's a sub-directory
			if (f.isDirectory()) {
				if (f.getName().equals(".git")) {
					FileUtils.deleteDirectory(f);
				} else {
					// Recursively extract spaces/benchmarks from that directory
					space.getSubspaces()
							.add(Benchmarks.extractSpacesAndBenchmarks(f, typeId, userId, downloadable, perm,
									statusId));
					spaceCounter++;
					if (spaceTimer.getTime() > R.UPLOAD_STATUS_TIME_BETWEEN_UPDATES) {
						Uploads.incrementTotalSpaces(statusId, spaceCounter);// for upload status page
						spaceCounter = 0;
						spaceTimer.reset();
					}
				}
			}

			else if (!Validator.shouldIgnoreFile(f.getName()) && !f.getName().equals(".git"))

			{ // Not a description file, readme, .gitattributes, .gitmodules, and .gitignore

				if (Validator.isValidBenchName(f.getName())) {
					space.addBenchmark(constructBenchmark(f, typeId, downloadable, userId));
				} else {
					String msg = "\"" + f.getName() + "\" is not accepted as a legal benchmark name.";
					Uploads.setBenchmarkErrorMessage(statusId, msg);
					throw new StarExecException(msg);
				}
			}
		}
		Uploads.incrementTotalSpaces(statusId, spaceCounter);// for upload status page

		return space;
	}

	/**
	 * Returns the bench id of the axiom file that is being looked for, -1 if not
	 * found or too many by that name
	 *
	 * @param spaceId     the dependent bench root space
	 * @param includePath the path that will be used to drill down and find bench
	 * @param linked      true if the depRootSpace is the same as the first
	 *                    directory in the include statement
	 * @param userId      the ID of the user that owns the benchmarks with these
	 *                    dependencies
	 * @return benchId
	 * @author Benton McCune
	 */
	private static Integer findDependentBench(Integer spaceId, String includePath, Boolean linked, Integer userId) {
		Connection con = null;
		try {
			con = Common.getConnection();
			return findDependentBench(spaceId, includePath, linked, userId, con);
		} catch (Exception e) {
			log.error("findDependentBench", e);
		} finally {
			Common.safeClose(con);
		}
		return -1;
	}

	private static Integer findDependentBench(
			Integer spaceId, String includePath, Boolean linked, Integer userId, Connection con) {
		log.debug("findDependentBench called with: spaceId=" + spaceId + ", includePath=" + includePath + ", linked="
				+ linked + ", userId=" + userId);

		if (includePath == null) {
			log.warn("includePath is null");
			return -1;
		}

		String[] spaces = includePath.split("/");
		log.debug("Split includePath: " + Arrays.toString(spaces));
		log.debug("Length of spaces string array = " + spaces.length);

		if (spaces.length == 0) {
			log.warn("No elements in includePath after split");
			return -1;
		}

		int index = (linked != null && linked) ? 1 : 0;
		log.debug("Index to start searching: " + index);

		Integer currentSpaceId = spaceId;
		log.debug("Initial currentSpaceId: " + currentSpaceId);

		if (index >= spaces.length) {
			log.warn("Index " + index + " is out of bounds for spaces array of length " + spaces.length);
			return -1;
		}

		while ((index < (spaces.length - 1)) && (currentSpaceId != null && currentSpaceId > -1)) {
			log.info("Looking for SubSpace '" + spaces[index] + "' in Space " + currentSpaceId);
			Integer nextSpaceId = Spaces.getSubSpaceIDbyName(currentSpaceId, userId, spaces[index], con);
			log.info("Returned with subspace id: " + nextSpaceId + " for name: " + spaces[index]);
			if (nextSpaceId == null || nextSpaceId <= -1) {
				log.warn("Subspace not found for name: " + spaces[index] + " in space: " + currentSpaceId);
				return -1;
			}
			currentSpaceId = nextSpaceId;
			index++;
		}

		if (currentSpaceId != null && currentSpaceId > 1 && index < spaces.length) {
			log.info("Looking for Benchmark '" + spaces[index] + "' in Space " + currentSpaceId);
			try {
				Integer benchId = getBenchIdByName(currentSpaceId, spaces[index], con);
				log.info("Returned with bench id: " + benchId + " for name: " + spaces[index]);
				return benchId;
			} catch (SQLException e) {
				log.error("findDependentBench", e);
				return -1;
			}
		}

		log.warn("Invalid currentSpaceId (" + currentSpaceId + ") or index (" + index
				+ ") out of bounds for spaces array");
		return -1;
	}

	/**
	 * @param con            The connection to query with
	 * @param benchId        The id of the benchmark to retrieve
	 * @param includeDeleted If true, deleted benchmarks may be returned. If false,
	 *                       will not return a deleted benchmark
	 * @return A benchmark object representing the benchmark with the given ID
	 * @throws Exception
	 * @author Tyler Jensen
	 */
	protected static Benchmark get(Connection con, int benchId, boolean includeDeleted) {
		PreparedStatement procedure = null;
		ResultSet results = null;

		try {
			if (includeDeleted) {
				procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchmarkByIdIncludeDeletedAndRecycled(?)");
			} else {
				procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchmarkById(?)");
			}
			procedure.setInt(1, benchId);
			results = procedure.executeQuery();

			if (results.next()) {
				Benchmark b = resultToBenchmarkWithPrefix(results, "bench");

				Processor t = Processors.resultSetToProcessor(results, "types");

				b.setType(t);
				Common.safeClose(results);
				return b;
			}
		} catch (Exception e) {
			log.error("get", e);
		} finally {
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return null;
	}

	/**
	 * @param con     The connection to query with
	 * @param benchId The id of the benchmark to retrieve
	 * @return A Benchmark containing just the path to the benchmark
	 * @author Aaron Stump
	 */
	protected static Benchmark getSkeletal(Connection con, int benchId) {
		PreparedStatement procedure = null;
		ResultSet results = null;

		try {
			procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchmarkPathById(?)");
			procedure.setInt(1, benchId);
			results = procedure.executeQuery();

			if (results.next()) {
				Benchmark b = new Benchmark();
				b.setId(benchId);
				b.setName(results.getString("name"));
				b.setPath(results.getString("path"));
				Common.safeClose(results);
				return b;
			}
		} catch (Exception e) {
			log.error("getSkeletal", e);
		} finally {
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return null;
	}

	/**
	 * Retrieves a benchmark without attributes. Will not return a "deleted"
	 * benchmark
	 *
	 * @param benchId The id of the benchmark to retrieve
	 * @return A benchmark object representing the benchmark with the given ID
	 * @author Tyler Jensen
	 */
	public static Benchmark get(int benchId) {
		return Benchmarks.get(benchId, false, false);
	}

	/**
	 * @param benchId        The id of the benchmark to retrieve
	 * @param includeAttrs   Whether or not to to get this benchmark's attributes
	 * @param includeDeleted If true, may return a deleted benchmark. If false,
	 *                       deleted benchmarks will be ignored
	 * @return A benchmark object representing the benchmark with the given ID
	 * @author Tyler Jensen
	 */
	public static Benchmark get(int benchId, boolean includeAttrs, boolean includeDeleted) {
		Connection con = null;

		try {
			con = Common.getConnection();
			return get(con, benchId, includeAttrs, includeDeleted);
		} catch (Exception e) {
			log.error("get", e);
		} finally {
			Common.safeClose(con);
		}
		return null;
	}

	protected static Benchmark get(Connection con, int benchId, boolean includeAttrs, boolean includeDeleted) {

		try {
			Benchmark b = Benchmarks.get(con, benchId, includeDeleted);
			if (b == null) {
				return null;
			}
			if (includeAttrs) {
				b.setAttributes(Benchmarks.getAttributes(con, benchId));
			}
			return b;
		} catch (Exception e) {
			log.error("get", e);
		}
		return null;
	}

	/**
	 * Gets a list of benchmarks given a list of benchmark IDs
	 *
	 * @param benchIds The IDs of the benchmarks to retrieve.
	 * @return The benchmarks on success or null on failure. Attributes are not
	 *         returned
	 */
	public static List<Benchmark> get(List<Integer> benchIds) {
		return get(benchIds, false);
	}

	/**
	 * @param benchIds     A list of ids to get benchmarks for
	 * @param includeAttrs True to include attributes for all the given benchmarks,
	 *                     false if attributes should not be
	 *                     included
	 * @return A list of benchmark object representing the benchmarks with the given
	 *         IDs
	 * @author Tyler Jensen
	 */
	public static List<Benchmark> get(List<Integer> benchIds, boolean includeAttrs) {
		if (benchIds == null || benchIds.isEmpty()) {
			return Collections.emptyList();
		}
		Connection con = null;
		try {
			con = Common.getConnection();
			Map<Integer, Benchmark> benchmarksById = fetchBenchmarksByIds(con, benchIds);
			if (benchmarksById.isEmpty()) {
				return Collections.emptyList();
			}
			if (includeAttrs) {
				Map<Integer, Map<String, String>> attrsById = fetchAttributesForBenchIds(con, benchmarksById.keySet());
				for (Map.Entry<Integer, Map<String, String>> entry : attrsById.entrySet()) {
					Benchmark benchmark = benchmarksById.get(entry.getKey());
					if (benchmark != null) {
						benchmark.setAttributes(entry.getValue());
					}
				}
			}
			List<Benchmark> ordered = new ArrayList<>(benchIds.size());
			for (Integer id : benchIds) {
				Benchmark benchmark = benchmarksById.get(id);
				if (benchmark != null) {
					ordered.add(benchmark);
				}
			}
			return ordered;
		} catch (SQLException e) {
			log.error("get", e);
			return Collections.emptyList();
		} finally {
			Common.safeClose(con);
		}
	}

	private static Map<Integer, Benchmark> fetchBenchmarksByIds(Connection con, List<Integer> benchIds)
			throws SQLException {
		if (benchIds.isEmpty()) {
			return Collections.emptyMap();
		}
		Array sqlArray = null;
		try (PreparedStatement ps = con.prepareStatement(GET_BENCHMARKS_BY_IDS_SQL)) {
			sqlArray = con.createArrayOf("integer", benchIds.toArray(new Integer[0]));
			ps.setArray(1, sqlArray);
			try (ResultSet results = ps.executeQuery()) {
				Map<Integer, Benchmark> benchmarksById = new HashMap<>();
				while (results.next()) {
					Benchmark benchmark = resultToBenchmarkWithPrefix(results, "bench");
					Processor t = Processors.resultSetToProcessor(results, "types");
					benchmark.setType(t);
					benchmarksById.put(benchmark.getId(), benchmark);
				}
				return benchmarksById;
			}
		} finally {
			if (sqlArray != null) {
				sqlArray.free();
			}
		}
	}

	private static Map<Integer, Map<String, String>> fetchAttributesForBenchIds(Connection con,
			Collection<Integer> benchIds) throws SQLException {
		if (benchIds == null || benchIds.isEmpty()) {
			return Collections.emptyMap();
		}
		Array sqlArray = null;
		try (PreparedStatement ps = con.prepareStatement(GET_BENCHMARK_ATTRS_BY_IDS_SQL)) {
			sqlArray = con.createArrayOf("integer", benchIds.toArray(new Integer[0]));
			ps.setArray(1, sqlArray);
			try (ResultSet results = ps.executeQuery()) {
				Map<Integer, Map<String, String>> attrsById = new HashMap<>();
				while (results.next()) {
					int benchId = results.getInt("bench_id");
					Map<String, String> attrs = attrsById.computeIfAbsent(benchId, ignored -> new HashMap<>());
					attrs.put(results.getString("attr_key"), results.getString("attr_value"));
				}
				return attrsById;
			}
		} finally {
			if (sqlArray != null) {
				sqlArray.free();
			}
		}
	}

	/**
	 * Returns a list of benchmarks owned by a given user
	 *
	 * @param userId the id of the user who is the owner of the benchmarks we are to
	 *               retrieve
	 * @return a list of benchmarks owned by a given user, may be empty
	 * @author Todd Elvers
	 */
	public static List<Benchmark> getByOwner(int userId) {
		Connection con = null;
		ResultSet results = null;
		PreparedStatement procedure = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchmarksByOwner(?)");
			procedure.setInt(1, userId);
			results = procedure.executeQuery();
			return resultsToBenchmarkWithType(results);
		} catch (Exception e) {
			log.error("getByOwner", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}

		log.debug(String.format("Getting the benchmarks owned by user %d failed.", userId));
		return null;
	}

	/**
	 * Gets all benchmarks in a given job.
	 *
	 * @param jobId The job to get the benchmarks from.
	 * @return The list of benchmarks in the job.
	 * @throws SQLException if something goes wrong with the database.
	 */
	public static List<Benchmark> getByJob(int jobId) throws SQLException {
		log.debug("Inside benchmarks.getByJob");
		return Common.query("SELECT * FROM starexec.GetBenchmarksByJob(?)", procedure -> {
			log.debug("Setting GetBenchmarksByJob parameter.");
			procedure.setInt(1, jobId);
		}, results -> {
			List<Benchmark> benchmarks = new ArrayList<>();
			log.debug("Compiling result for GetBenchmarksByJob");
			while (results.next()) {
				log.debug("GetBenchmarksByJob results.next() called");
				benchmarks.add(resultToBenchmark(results));
			}
			return benchmarks;
		});
	}

	/**
	 * Gets the IDs of every space that is associated with the given benchmark
	 *
	 * @param benchId The benchmark in question
	 * @return A list of space IDs that are associated with this benchmark
	 * @author Eric Burns
	 */
	public static List<Integer> getAssociatedSpaceIds(int benchId) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetAssociatedSpaceIdsByBenchmark(?)");
			procedure.setInt(1, benchId);
			results = procedure.executeQuery();
			List<Integer> ids = new ArrayList<>();
			while (results.next()) {
				ids.add(results.getInt("space_id"));
			}
			return ids;
		} catch (Exception e) {
			log.error("getAssociatedSpaceIds", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(results);
			Common.safeClose(procedure);
		}
		return null;
	}

	/**
	 * Retrieves all attributes (key/value) of the given benchmark
	 *
	 * @param con     The connection to make the query on
	 * @param benchId The id of the benchmark to get the attributes of
	 * @return The properties object which holds all the benchmark's attributes.
	 *         Null on error.
	 * @throws Exception
	 * @author Tyler Jensen
	 */
	protected static Map<String, String> getAttributes(Connection con, int benchId) {
		PreparedStatement procedure = null;
		ResultSet results = null;

		try {
			procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchAttrs(?)");
			procedure.setInt(1, benchId);
			results = procedure.executeQuery();

			Map<String, String> prop = new HashMap<>();
			while (results.next()) {
				prop.put(results.getString("attr_key"), results.getString("attr_value"));
			}
			return prop;
		} catch (Exception e) {
			log.error("getAttributes", e);
		} finally {
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return Collections.emptyMap();
	}

	/**
	 * Retrieves all attributes (key/value) of the given benchmark
	 *
	 * @param benchId The id of the benchmark to get the attributes of
	 * @return The properties object which holds all the benchmark's attributes
	 * @author Tyler Jensen
	 */
	public static Map<String, String> getAttributes(int benchId) {
		Connection con = null;
		try {
			con = Common.getConnection();
			return Benchmarks.getAttributes(con, benchId);
		} catch (Exception e) {
			log.error("getAttributes", e);
		} finally {
			Common.safeClose(con);
		}
		return Collections.emptyMap();
	}

	/**
	 * Returns a list of benchmark dependencies that have the input benchmark as the
	 * primary benchmark
	 *
	 * @param benchmarkId the id of the primary benchmark
	 * @return a list of benchmark dependencies for a given benchmark, may be empty
	 * @author Benton McCune
	 */
	public static List<BenchmarkDependency> getBenchDependencies(int benchmarkId) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;

		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetPathsForBenchmarkDependencies(?)");
			procedure.setInt(1, benchmarkId);
			results = procedure.executeQuery();
			List<BenchmarkDependency> dependencies = new LinkedList<>();

			Benchmark primary = Benchmarks.getSkeletal(con, benchmarkId);

			while (results.next()) {
				// Build benchmark dependency object
				BenchmarkDependency benchD = new BenchmarkDependency();
				benchD.setPrimaryBench(primary);
				Benchmark secondary = new Benchmark();
				secondary.setId(results.getInt("id"));
				secondary.setName(results.getString("name"));
				secondary.setPath(results.getString("path"));
				benchD.setSecondaryBench(secondary);
				benchD.setDependencyPath(results.getString("include_path"));

				// Add benchmark dependency object to list of dependencies
				dependencies.add(benchD);
			}

			log.debug(
					String.format("%d dependencies were returned as being needed by benchmark %d.", dependencies
							.size(), benchmarkId));

			return dependencies;
		} catch (Exception e) {
			log.error("getBenchDependencies", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}

		log.debug(String.format("Getting the dependencies of benchmark %d failed.", benchmarkId));
		return null;
	}

	/**
	 * returns the benchId of a benchmark with a specific name in a given space (-1
	 * if not found or more than one)
	 *
	 * @param spaceId   space that bench should be in
	 * @param benchName name of bench
	 * @return benchId
	 * @author Benton McCune
	 */
	public static Integer getBenchIdByName(Integer spaceId, String benchName) {
		log.debug("getBenchIdByName", "Looking for Benchmark " + benchName + " in Space " + spaceId);
		Connection con = null;
		try {
			con = Common.getConnection();
			return getBenchIdByName(spaceId, benchName, con);
		} catch (Exception e) {
			log.error("getBenchIdByName", e);
			return -1;
		} finally {
			Common.safeClose(con);
		}
	}

	private static Integer getBenchIdByName(Integer spaceId, String benchName, Connection con) throws SQLException {
		try (PreparedStatement procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchByName(?,?)")) {
			procedure.setInt(1, spaceId);
			procedure.setString(2, benchName);
			try (ResultSet results = procedure.executeQuery()) {
				int benchId = -1;
				int count = 0;

				while (results.next()) {
					count++;
					if (count == 1) {
						benchId = results.getInt("id");
						log.debug("Bench Id = " + benchId);
					} else {
						log.debug("Multiple benchmarks found with name: " + benchName);
						return -1;
					}
				}

				log.debug("# of Benchmarks with this name = " + count);
				return count == 1 ? benchId : -1;
			}
		}
	}

	/**
	 * Get the total count of the benchmarks belong to a specific user
	 *
	 * @param userId Id of the user we are looking for
	 * @return The count of the benchmarks
	 * @author Wyatt Kaiser
	 */
	public static int getBenchmarkCountByUser(int userId) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchmarkCountByUser(?)");
			procedure.setInt(1, userId);
			results = procedure.executeQuery();

			if (results.next()) {
				return results.getInt("benchCount");
			}
		} catch (Exception e) {
			log.error("getBenchmarkCountByUser", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return 0;
	}

	/**
	 * Get the total count of the benchmarks belonging to a specific user that match
	 * the given query
	 *
	 * @param userId Id of the user we are looking for
	 * @param query  The query to match the benchmarks on
	 * @return The count of the benchmarks
	 * @author Eric Burns
	 */
	public static int getBenchmarkCountByUser(int userId, String query) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchmarkCountByUserWithQuery(?, ?)");
			procedure.setInt(1, userId);
			procedure.setString(2, query);
			results = procedure.executeQuery();

			if (results.next()) {
				return results.getInt("benchCount");
			}
		} catch (Exception e) {
			log.error("getBenchmarkCountByUser", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return 0;
	}

	/**
	 * Get next page of the benchmarks belong to a specific user
	 *
	 * @param query    a DataTablesQuery object
	 * @param userId   Id of the user we are looking for
	 * @param recycled Whether to get recycled or non-recycled benchmarks
	 * @return a list of benchmarks belong to the user
	 * @author Wyatt Kaiser
	 */
	public static List<Benchmark> getBenchmarksByUserForNextPage(DataTablesQuery query, int userId, boolean recycled) {
		Connection con = null;
		NamedParameterStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			PaginationQueryBuilder builder = new PaginationQueryBuilder(PaginationQueries.GET_BENCHMARKS_BY_USER_QUERY,
					getBenchmarkOrderColumn(query.getSortColumn()),
					query);

			procedure = new NamedParameterStatement(con, builder.getSQL());
			procedure.setInt("userId", userId);
			procedure.setString("query", query.getSearchQuery());
			procedure.setBoolean("recycled", recycled);

			results = procedure.executeQuery();
			List<Benchmark> benchmarks = new LinkedList<>();

			while (results.next()) {
				Benchmark b = new Benchmark();
				b.setId(readRequiredInt(results, null, "id"));
				b.setUserId(readRequiredInt(results, null, "user_id"));
				String name = ResultSetUtils.getString(results, columnCandidates(null, "name"));
				b.setName(name);
				String description = ResultSetUtils.getString(results, columnCandidates(null, "description"));
				b.setDescription(description);
				Boolean deleted = ResultSetUtils.getBoolean(results, columnCandidates(null, "deleted"));
				b.setDeleted(Boolean.TRUE.equals(deleted));
				Boolean recycledFlag = ResultSetUtils.getBoolean(results, columnCandidates(null, "recycled"));
				b.setRecycled(Boolean.TRUE.equals(recycledFlag));
				if (b.isDeleted() && b.getName() != null) {
					b.setName(b.getName() + " (deleted)");
				}

				Processor t = new Processor();
				t.setDescription(ResultSetUtils.getString(results, "benchTypeDescription", "bench_type_description"));
				t.setName(ResultSetUtils.getString(results, "benchTypeName", "bench_type_name"));
				b.setType(t);
				benchmarks.add(b);
			}
			return benchmarks;
		} catch (Exception e) {
			log.error("getBenchmarksByUserForNextPage", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return null;
	}

	private static String getBenchmarkOrderColumn(int indexOfColumn) {
		switch (indexOfColumn) {
			case 0:
				return "benchmarks.name";
			case 1:
				return "processors.name";
			case 2:
				return "bench_assoc.order_id";
		}
		return "benchmarks.name";
	}

	/**
	 * Retrieves benchmarks for the next page of a table on the space explorer
	 *
	 * @param query   A DataTablesQuery object
	 * @param spaceId The ID of the space the benchmarks to retrieve are in
	 * @return A list of benchmarks on success or null on failure
	 */
	public static List<Benchmark> getBenchmarksForNextPage(DataTablesQuery query, int spaceId) {
		Connection con = null;
		NamedParameterStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();

			PaginationQueryBuilder builder = new PaginationQueryBuilder(PaginationQueries.GET_BENCHMARKS_IN_SPACE_QUERY,
					getBenchmarkOrderColumn(query.getSortColumn()),
					query);

			procedure = new NamedParameterStatement(con, builder.getSQL());
			procedure.setInt("spaceId", spaceId);
			procedure.setString("query", query.getSearchQuery());

			results = procedure.executeQuery();
			List<Benchmark> benchmarks = new LinkedList<>();

			while (results.next()) {
				Benchmark b = new Benchmark();
				b.setId(readRequiredInt(results, null, "id"));
				b.setUserId(readRequiredInt(results, null, "user_id"));
				String name = ResultSetUtils.getString(results, columnCandidates(null, "name"));
				b.setName(name);
				String description = ResultSetUtils.getString(results, columnCandidates(null, "description"));
				b.setDescription(description);
				Boolean deleted = ResultSetUtils.getBoolean(results, columnCandidates(null, "deleted"));
				b.setDeleted(Boolean.TRUE.equals(deleted));
				Boolean recycledFlag = ResultSetUtils.getBoolean(results, columnCandidates(null, "recycled"));
				b.setRecycled(Boolean.TRUE.equals(recycledFlag));
				if (b.isDeleted() && b.getName() != null) {
					b.setName(b.getName() + " (deleted)");
				} else if (b.isRecycled() && b.getName() != null) {
					b.setName(b.getName() + " (in trash)");
				}

				Processor t = new Processor();
				t.setDescription(ResultSetUtils.getString(results, "benchTypeDescription", "bench_type_description"));
				t.setName(ResultSetUtils.getString(results, "benchTypeName", "bench_type_name"));
				b.setType(t);
				benchmarks.add(b);
			}
			return benchmarks;
		} catch (Exception e) {
			log.error("getBenchmarksForNextPage", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return null;
	}

	/**
	 * @param spaceId The id of the space to get benchmarks for
	 * @return A list of all benchmarks belonging to the space
	 * @author Tyler Jensen
	 */
	public static List<Benchmark> getBySpace(int spaceId) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;

		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetSpaceBenchmarksById(?)");
			procedure.setInt(1, spaceId);
			results = procedure.executeQuery();
			List<Benchmark> benchmarks = new LinkedList<>();

			while (results.next()) {
				Benchmark b = resultToBenchmarkWithPrefix(results, "bench");
				Processor t = Processors.resultSetToProcessor(results, "types");

				b.setType(t);
				benchmarks.add(b);
			}
			return benchmarks;
		} catch (Exception e) {
			log.error("getBySpace", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return null;
	}

	/**
	 * Retrieves the contents of a benchmark file from disk as a string
	 *
	 * @param b     The benchmark to get the contents of (must have a valid path)
	 * @param limit the maximum number of lines to return, or no limit if less than
	 *              0
	 * @return The file contents as a string
	 */
	public static Optional<String> getContents(Benchmark b, int limit) throws IOException {
		File file = new File(b.getPath());
		return Util.readFileLimited(file, limit);
	}

	/**
	 * Retrieves the contents of a benchmark file from disk as a string
	 *
	 * @param benchId The id of the benchmark to get the contents of
	 * @param limit   the maximum number of lines to return
	 * @return The file contents as a string
	 */
	public static Optional<String> getContents(int benchId, int limit) throws IOException {
		return Benchmarks.getContents(Benchmarks.get(benchId), limit);
	}

	/**
	 * Gets the number of Benchmarks in a given space
	 *
	 * @param spaceId the id of the space to count the Benchmarks in
	 * @return the number of Benchmarks
	 * @author Todd Elvers
	 */
	public static int getCountInSpace(int spaceId) {
		return getCountInSpace(spaceId, "");
	}

	/**
	 * Gets the number of Benchmarks in a given space that match a given query
	 *
	 * @param spaceId the id of the space to count the Benchmarks in
	 * @param query   The query to match the spaces on
	 * @return the number of Benchmarks
	 * @author Eric Burns
	 */
	public static int getCountInSpace(int spaceId, String query) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			// function returns a result-set/table; call it as a table to match the
			// authoritative signature
			procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchmarkCountInSpaceWithQuery(?, ?)");
			procedure.setInt(1, spaceId);
			procedure.setString(2, query);
			results = procedure.executeQuery();

			if (results.next()) {
				return results.getInt("benchCount");
			}
		} catch (Exception e) {
			log.error("getCountInSpace", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return 0;
	}

	/**
	 * Retrieves a benchmark. If the benchmark is deleted, it will still be returned
	 *
	 * @param benchId      The id of the benchmark to retrieve
	 * @param includeAttrs True if attributes for the benchmark should also be
	 *                     included and false otherwise
	 * @return A benchmark object representing the benchmark with the given ID
	 * @author Tyler Jensen
	 */
	public static Benchmark getIncludeDeletedAndRecycled(int benchId, boolean includeAttrs) {
		return Benchmarks.get(benchId, includeAttrs, true);
	}

	public static Benchmark getIncludeDeletedAndRecycled(Connection con, int benchId, boolean includeAttrs) {
		return Benchmarks.get(con, benchId, includeAttrs, true);
	}

	/**
	 * Gets the number of recycled benchmarks a user owns
	 *
	 * @param userId The ID of the user to count benchmarks before
	 * @return The integer count of recycled benchmarks
	 */
	public static int getRecycledBenchmarkCountByUser(int userId) {
		return getRecycledBenchmarkCountByUser(userId, "");
	}

	/**
	 * Gets the number of recycled benchmarks a user has that match the given query
	 *
	 * @param userId The ID of the user in question
	 * @param query  The string query to match on
	 * @return The number of benchmarks, or -1 on failure
	 * @author Eric Burns
	 */
	public static int getRecycledBenchmarkCountByUser(int userId, String query) {
		Connection con = null;
		ResultSet results = null;
		PreparedStatement procedure = null;
		try {
			con = Common.getConnection();
			// function returns a result-set/table; call it as a table to match the
			// authoritative signature
			procedure = con.prepareStatement("SELECT * FROM starexec.GetRecycledBenchmarkCountByUser(?,?)");
			procedure.setInt(1, userId);
			procedure.setString(2, query);
			results = procedure.executeQuery();
			if (results.next()) {
				return results.getInt("benchCount");
			}
		} catch (Exception e) {
			log.error("getRecycledBenchmarkCountByUser", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(results);
			Common.safeClose(procedure);
		}
		return -1;
	}

	/**
	 * Retrieves all attributes (key/value) of the given benchmark in order
	 *
	 * @param con     The connection to make the query on
	 * @param benchId The id of the benchmark to get the attributes of
	 * @return The properties object which holds all the benchmark's attributes
	 * @throws Exception
	 * @author Wyatt Kaiser
	 */
	protected static TreeMap<String, String> getSortedAttributes(Connection con, int benchId) {
		PreparedStatement procedure = null;
		ResultSet results = null;

		try {
			procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchAttrs(?)");
			procedure.setInt(1, benchId);
			results = procedure.executeQuery();

			TreeMap<String, String> sortedMap = new TreeMap<>();
			while (results.next()) {
				sortedMap.put(results.getString("attr_key"), results.getString("attr_value"));
			}
			return sortedMap;
		} catch (Exception e) {
			log.error("getSortedAttributes", e);
		} finally {
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return null;
	}

	/**
	 * Retrieves all attributes (key/value of the given benchmark in alphabetic
	 * order
	 *
	 * @param benchId the id of the benchmark to get the attributes of
	 * @return The properties object which holds all the benchmark's attributes
	 * @author Wyatt Kaiser
	 */
	public static TreeMap<String, String> getSortedAttributes(int benchId) {
		Connection con = null;
		try {
			con = Common.getConnection();
			return Benchmarks.getSortedAttributes(con, benchId);
		} catch (Exception e) {
			log.error("getSortedAttributes", e);
		} finally {
			Common.safeClose(con);
		}
		return null;
	}

	/**
	 * Returns whether a benchmark with the given ID is present in the database with
	 * the "deleted" column set to true
	 *
	 * @param benchId The ID of the benchmark to check
	 * @param con     the open connection to make the SQL call on
	 * @return True if the benchmark exists in the database with the "deleted"
	 *         column set to true, and false otherwise
	 * @author Eric Burns
	 */
	protected static boolean isBenchmarkDeleted(Connection con, int benchId) {
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			procedure = con.prepareStatement("SELECT * FROM starexec.IsBenchmarkDeleted(?)");
			procedure.setInt(1, benchId);
			results = procedure.executeQuery();
			boolean deleted = false;
			if (results.next()) {
				deleted = results.getBoolean("benchDeleted");
			}
			return deleted;
		} catch (Exception e) {
			log.error("isBenchmarkDeleted", e);
		} finally {
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return false;
	}

	/**
	 * Returns whether a benchmark with the given ID is present in the database with
	 * the "deleted" column set to true
	 *
	 * @param benchId The ID of the benchmark to check
	 * @return True if the benchmark exists in the database with the "deleted"
	 *         column set to true, and false otherwise
	 * @author Eric Burns
	 */
	public static boolean isBenchmarkDeleted(int benchId) {
		Connection con = null;
		try {
			con = Common.getConnection();
			return isBenchmarkDeleted(con, benchId);
		} catch (Exception e) {
			log.error("isBenchmarkDeleted", e);
		} finally {
			Common.safeClose(con);
		}
		return false;
	}

	/**
	 * Returns whether a benchmark with the given ID is present in the database with
	 * the "recycled" column set to true
	 *
	 * @param benchId The ID of the benchmark to check
	 * @param con     the open connection to make the SQL call on
	 * @return True if the benchmark exists in the database with the "recycled"
	 *         column set to true, and false otherwise
	 * @author Eric Burns
	 */
	protected static boolean isBenchmarkRecycled(Connection con, int benchId) {
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			procedure = con.prepareStatement("SELECT * FROM starexec.IsBenchmarkRecycled(?)");
			procedure.setInt(1, benchId);
			results = procedure.executeQuery();
			boolean deleted = false;
			if (results.next()) {
				deleted = results.getBoolean("recycled");
			}
			return deleted;
		} catch (Exception e) {
			log.error("isBenchmarkRecycled", e);
		} finally {
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return false;
	}

	/**
	 * Returns whether a benchmark with the given ID is present in the database with
	 * the "recycled" column set to true
	 *
	 * @param benchId The ID of the benchmark to check
	 * @return True if the benchmark exists in the database with the "recycled"
	 *         column set to true, and false otherwise
	 * @author Eric Burns
	 */
	public static boolean isBenchmarkRecycled(int benchId) {
		Connection con = null;
		try {
			con = Common.getConnection();
			return isBenchmarkRecycled(con, benchId);
		} catch (Exception e) {
			log.error("isBenchmarkRecycled", e);
		} finally {
			Common.safeClose(con);
		}
		return false;
	}

	/**
	 * Recursively counts the number of valid benchmarks in a directory.
	 * This mirrors the traversal logic in Spaces.traverseAndAddBenchmarks to ensure consistency.
	 *
	 * @param directory The root directory to start counting from
	 * @return The total number of valid benchmarks found
	 */
	public static int countBenchmarksInDirectory(File directory) {
		final java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger(0);
		try {
			java.nio.file.Files.walkFileTree(directory.toPath(), new java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
				@Override
				public java.nio.file.FileVisitResult visitFile(java.nio.file.Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
					String fileName = file.getFileName().toString();
					if (Validator.shouldIgnoreFile(fileName)) {
						return java.nio.file.FileVisitResult.CONTINUE;
					}

					if (Validator.isValidBenchName(fileName)) {
						count.incrementAndGet();
					}
					return java.nio.file.FileVisitResult.CONTINUE;
				}

				@Override
				public java.nio.file.FileVisitResult preVisitDirectory(java.nio.file.Path dir, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
					if (dir.getFileName().toString().equals(".git")) {
						return java.nio.file.FileVisitResult.SKIP_SUBTREE;
					}
					return java.nio.file.FileVisitResult.CONTINUE;
				}
			});
		} catch (IOException e) {
			log.error("Error counting benchmarks in directory " + directory, e);
		}
		return count.get();
	}

	/**
	 * Makes sure that a benchmark with the gived id exists.
	 *
	 * @param benchmarkId The id of a benchmark.
	 * @return true if the benchmark exists, otherwise false.
	 * @author Albert Giegerich
	 */
	public static boolean benchmarkExists(int benchmarkId) {
		Benchmark benchmark = Benchmarks.get(benchmarkId);
		return (benchmark != null);
	}

	/**
	 * Internal helper method to determine if a benchmark is valid according to its
	 * attributes
	 *
	 * @param attrs The attributes of a benchmark
	 * @return True if the attributes are of a valid benchmark, false otherwise
	 */
	public static boolean isBenchValid(Map<String, String> attrs) {
		// A benchmark is valid if it has attributes and it has the special
		// R.VALID_BENCHMARK_ATTRIBUTE attribute
		return (attrs != null && Boolean.parseBoolean(attrs.getOrDefault(R.VALID_BENCHMARK_ATTRIBUTE, "false")));
	}

	/**
	 * Determines whether the benchmark with the given ID is public. It is public if
	 * it is in at least one public space
	 * or if it is the default benchmark for some community
	 *
	 * @param benchId The ID of the benchmark in question
	 * @return True if the benchmark exists and is in a public space, false
	 *         otherwise.
	 */
	public static boolean isPublic(int benchId) {
		Connection con = null;
		try {
			con = Common.getConnection();
			return Benchmarks.isPublic(con, benchId);
		} catch (Exception e) {
			log.error("isPublic", e);
		} finally {
			Common.safeClose(con);
		}
		return false;
	}

	protected static boolean isPublic(Connection con, int benchId) {
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			procedure = con.prepareStatement("SELECT * FROM starexec.IsBenchPublic(?)");
			procedure.setInt(1, benchId);
			results = procedure.executeQuery();
			boolean publicSpace = false;
			if (results.next()) {
				publicSpace = (results.getInt("benchPublic") > 0);
			}

			if (publicSpace) {
				return true;
			}

			Common.safeClose(results);
			Common.safeClose(procedure);
			// if the benchmark is in no public spaces, check to see if it is the default
			// benchmark for some community
			procedure = con.prepareStatement("SELECT * FROM starexec.IsBenchACommunityDefault(?)");
			procedure.setInt(1, benchId);
			results = procedure.executeQuery();
			if (results.next()) {
				return (results.getInt("benchDefault") > 0);
			}
		} catch (Exception e) {
			log.error("isPublic", e);
		} finally {
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return false;
	}

	/**
	 * Sets the "recycled" flag in the database to true. Indicates the user has
	 * moved the benchmark to the recycle bin,
	 * from which in can be deleted
	 *
	 * @param id the id of the benchmark to recycled
	 * @return True if the operation was a success, false otherwise
	 * @author Eric Burns
	 */
	public static boolean recycle(int id) {
		return setRecycledState(id, true);
	}

	/**
	 * Sets the "recycled" flag in the database to false. Indicates the user has
	 * removed the benchmark from the recycle
	 * bin
	 *
	 * @param id the id of the benchmark to be removed from the recycle bin
	 * @return True if the operation was a success, false otherwise
	 * @author Eric Burns
	 */
	public static boolean restore(int id) {
		return setRecycledState(id, false);
	}

	/**
	 * Restores all benchmarks a user has that have been recycled to normal
	 *
	 * @param userId The userId in question
	 * @return True on success, false otherwise
	 * @author Eric Burns
	 */
	public static boolean restoreRecycledBenchmarks(int userId) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();

			Common.safeClose(procedure);
			procedure = con.prepareStatement("SELECT * FROM starexec.GetRecycledBenchmarkIds(?)");
			procedure.setInt(1, userId);
			results = procedure.executeQuery();

			while (results.next()) {
				Benchmarks.restore(results.getInt("id"));
			}
			return true;
		} catch (Exception e) {
			log.error("restoreRecycledBenchmarks", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return false;
	}

	public static Benchmark resultToBenchmark(ResultSet results) throws SQLException {
		return resultToBenchmarkWithPrefix(results, null);
	}

	/**
	 * Creates a Benchmark object from a SQL resultset
	 *
	 * @param results The resultset pointed at the row containing benchmark data
	 * @param prefix  Optional table alias to consider when resolving column names
	 * @return A Benchmark object
	 * @throws SQLException when required columns are not present
	 */
	public static Benchmark resultToBenchmarkWithPrefix(ResultSet results, String prefix) throws SQLException {
		Benchmark b = new Benchmark();
		b.setId(readRequiredInt(results, prefix, "id"));
		b.setUserId(readRequiredInt(results, prefix, "user_id"));
		b.setName(ResultSetUtils.getString(results, columnCandidates(prefix, "name")));
		b.setUploadDate(ResultSetUtils.getTimestamp(results, columnCandidates(prefix, "uploaded")));
		b.setPath(ResultSetUtils.getString(results, columnCandidates(prefix, "path")));
		b.setDescription(ResultSetUtils.getString(results, columnCandidates(prefix, "description")));
		Boolean downloadable = ResultSetUtils.getBoolean(results, columnCandidates(prefix, "downloadable"));
		b.setDownloadable(Boolean.TRUE.equals(downloadable));
		Long diskSize = ResultSetUtils.getLong(results, columnCandidates(prefix, "disk_size"));
		b.setDiskSize(diskSize == null ? 0L : diskSize);
		Boolean recycled = ResultSetUtils.getBoolean(results, columnCandidates(prefix, "recycled"));
		b.setRecycled(Boolean.TRUE.equals(recycled));
		Boolean deleted = ResultSetUtils.getBoolean(results, columnCandidates(prefix, "deleted"));
		b.setDeleted(Boolean.TRUE.equals(deleted));
		return b;
	}

	private static int readRequiredInt(ResultSet results, String prefix, String column) throws SQLException {
		Integer value = ResultSetUtils.getInt(results, columnCandidates(prefix, column));
		if (value == null) {
			throw new SQLException("Column " + column + " is null in result set");
		}
		return value;
	}

	private static String[] columnCandidates(String prefix, String column) {
		List<String> names = new ArrayList<>();
		if (!Util.isNullOrEmpty(prefix)) {
			names.add(prefix + "." + column);
			names.add(prefix + "_" + column);
			names.add(prefix + column);
		}
		names.add(column);
		if (column.contains(".")) {
			names.add(column.replace('.', '_'));
		}
		return names.toArray(new String[0]);
	}

	/**
	 * Deletes all benchmarks that this user has in their recycle bin from both the
	 * database and from disk
	 *
	 * @param userId The userId in question
	 * @return True on success, false otherwise
	 * @author Eric Burns
	 */
	public static boolean setRecycledBenchmarksToDeleted(int userId) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetRecycledBenchmarkIds(?)");
			procedure.setInt(1, userId);
			results = procedure.executeQuery();

			List<Integer> selected = new ArrayList<>();
			while (results.next()) selected.add(results.getInt("id"));
			Common.safeClose(results);
			Common.safeClose(procedure);
			// Each deletion must pass its database guard before touching its files.
			for (int id : selected) if (!Benchmarks.delete(id)) return false;

			return true;
		} catch (Exception e) {
			log.error("setRecycledBenchmarksToDeleted", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return false;
	}

	/**
	 * Sets the "recycled" flag in the database to the given value.
	 *
	 * @param id    the id of the benchmark to recycled
	 * @param state True to set as recycled, false to remove recycled tag
	 * @return True if the operation was a success, false otherwise
	 * @author Eric Burns
	 */
	private static boolean setRecycledState(int id, boolean state) {
		Connection con = null;
		PreparedStatement procedure = null;

		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT starexec.SetBenchmarkRecycledValue(?, ?)");
			procedure.setInt(1, id);
			procedure.setBoolean(2, state);
			procedure.execute();
			return true;
		} catch (Exception e) {
			log.error("setRecycledState", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
		}
		return false;
	}

	/**
	 * Updates the details of a benchmark. This ONLY updates the database: it does
	 * not handle actually executing the
	 * given processor!
	 *
	 * @param id             the id of the benchmark to update
	 * @param name           the new name to apply to the benchmark
	 * @param description    the new description to apply to the benchmark
	 * @param isDownloadable boolean indicating whether or not this benchmark is
	 *                       downloadable
	 * @param benchTypeId    the new benchmark type to apply to the benchmark
	 * @return True if the operation was a success, false otherwise
	 * @author Todd Elvers
	 */
	public static boolean updateDetails(
			int id, String name, String description, boolean isDownloadable, int benchTypeId)
			throws StarExecDatabaseException {
		Connection con = null;
		PreparedStatement procedure = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT starexec.UpdateBenchmarkDetails(?, ?, ?, ?, ?)");
			procedure.setInt(1, id);
			procedure.setString(2, name);
			procedure.setString(3, description);
			procedure.setBoolean(4, isDownloadable);
			procedure.setInt(5, benchTypeId);
			procedure.execute();
			log.debug(String.format("Benchmark [id=%d] was successfully updated.", id));
			return true;
		} catch (PSQLException e) {
			if ("P0002".equals(e.getSQLState())) {
				throw new StarExecDatabaseException("Benchmark not found: " + id, e);
			}
			log.error("updateDetails", e);
			Common.doRollback(con);
		} catch (Exception e) {
			log.error("updateDetails", e);
			Common.doRollback(con);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
		}

		log.debug(String.format("Benchmark [id=%d] failed to be updated.", id));
		return false;
	}

	/**
	 * Validates the dependencies for a list of benchmarks (usually all benches of a
	 * single space). For each benchmark that declares dependencies via
	 * {@code starexec-dependency-N} attributes, the method resolves each dependency
	 * path against the already-in-DB space hierarchy rooted at {@code depRootSpaceId}
	 * and populates {@link Benchmark#getDependencies()} in memory so that
	 * {@link #addAndAssociate} can persist the {@code bench_dependency} rows.
	 *
	 * <p>NOTE: This method must be called <em>before</em> the benchmarks are inserted
	 * (so that we can reject the batch on failure), which means the declaring
	 * benchmarks themselves are NOT yet in the database. The SQL batch helper
	 * {@link #resolveDependenciesBatch} requires the declaring benchmark to already
	 * be in {@code bench_assoc}/{@code bench_attributes} and therefore cannot be used
	 * here. Instead, each dependency path is resolved by walking the space tree with
	 * direct DB lookups.
	 *
	 * @param benchmarks      The list of benchmarks that might have dependencies
	 * @param depRootSpaceId  the id of the space where the axiom benchmarks lie
	 * @param linked          true if the depRootSpace is the same as the first directory
	 *                        in the include statement
	 * @param statusID        upload status tracker (may be null)
	 * @return null if every dependency was resolved, otherwise which benchmark's include
	 *         failed and where it was looked for, worded for the uploader
	 * @author Eric Burns (original), fixed by refactoring
	 */
	private static String validateDependencies(List<Benchmark> benchmarks, Integer depRootSpaceId, Boolean linked,
			Integer statusID) {
		for (Benchmark benchmark : benchmarks) {
			String out = validateIndBenchDependencies(benchmark, depRootSpaceId, linked);
			if (!"true".equals(out)) {
				log.warn("validateDependencies", "Dependent benchmarks not found for " + benchmark.getName());
				Uploads.addFailedBenchmark(statusID, benchmark.getName(),
						"Dependency check failed for this benchmark. Failed search for " + out + ".");
				return unresolvedDependency(benchmark.getName(), out, depRootSpaceId);
			}
		}
		return null;
	}

	/**
	 * Says which include failed and where it was looked for.
	 *
	 * <p>The upload error used to say only that dependencies "could not be resolved",
	 * although this is the one place that knows which file, which include and which space.
	 * Without them an uploader cannot tell a missing axiom from a wrong dependency root
	 * space (Quokka, 2026-10-15: a 34-file upload was refused twice over one axiom).
	 *
	 * <p>The space is given by id, which the uploader supplied, and not by name: nothing here
	 * establishes that the uploader may see that space. The file name and include path come
	 * from the upload itself, so the pages showing this message escape it.
	 */
	private static String unresolvedDependency(String benchName, String includePath, Integer depRootSpaceId) {
		return benchName + " includes " + includePath + ", which was not found under the dependency root space"
				+ " (id " + depRootSpaceId + ")";
	}

	/**
	 * Validates the dependencies for a single benchmark by walking the space hierarchy.
	 * Populates {@link Benchmark#getDependencies()} so they can be persisted later.
	 *
	 * @param bench          The benchmark whose declared dependencies are validated
	 * @param depRootSpaceId Root space to start dependency path resolution from
	 * @param linked         Whether the first path segment equals the depRoot space name
	 * @param con            An open DB connection to reuse
	 * @return {@code "true"} on success, or the failing include-path on failure
	 * @author Benton McCune (original), fixed by refactoring
	 */
	private static String validateIndBenchDependencies(
			Benchmark bench, Integer depRootSpaceId, Boolean linked) {
		String includePath = "";
		try {
			List<String> includePaths = getDependencyIncludePaths(bench);
			log.info("validateIndBenchDependencies", "# of dependencies = " + includePaths.size());
			for (String path : includePaths) {
				includePath = path;
				log.debug("validateIndBenchDependencies", "Dependency Path is " + includePath);

				// As the uploader, so that a subspace is entered only if they belong to it. This passed
				// 0 from ba5a5b38a (2026-03) on, which takes GetSubSpaceByName's unfiltered branch.
				int axiomId = findDependentBench(depRootSpaceId, includePath, linked, bench.getUserId());
				if (axiomId < 0) {
					log.warn("validateIndBenchDependencies", "Dependent Bench not found for " + bench.getName());
					return includePath;
				}
				bench.addDependency(new BenchmarkDependency(bench.getId(), axiomId, includePath));
			}
		} catch (Exception e) {
			log.error("validateIndBenchDependencies", "validate dependency failed on bench " + bench.getName(), e);
			return includePath;
		}
		return "true";
	}

	/**
	 * Resolves all benchmark dependencies within a space hierarchy using an atomic SQL batch.
	 * This replaces the inefficient N+1 Java-layer iteration.
	 * 
	 * @param spaceId The root space ID to resolve dependencies for
	 */
	public static void resolveDependenciesBatch(int spaceId) {
		Connection con = null;
		PreparedStatement ps = null;
		ResultSet rs = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT * FROM starexec.InsertResolvedDependencies(?)");
			ps.setInt(1, spaceId);
			rs = ps.executeQuery();
			
			if (rs.next()) {
				int inserted = rs.getInt("inserted_count");
				int total = rs.getInt("total_found");
				log.info("resolveDependenciesBatch", "Successfully resolved " + inserted + "/" + total + 
						" benchmark dependencies in space hierarchy " + spaceId);
			}
		} catch (Exception e) {
			log.error("resolveDependenciesBatch", "Failed to perform batch dependency resolution for space " + spaceId, e);
		} finally {
			Common.safeClose(rs);
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	private static List<String> getDependencyIncludePaths(Benchmark bench) {
		Map<String, String> atts = bench.getAttributes();
		List<String> includePaths = new ArrayList<>();
		if (atts == null || atts.isEmpty()) {
			return includePaths;
		}
		int numberDependencies = parseDependencyCount(atts.getOrDefault("starexec-dependencies", "0"));
		for (int i = 1; i <= numberDependencies; i++) {
			String includePath = atts.getOrDefault("starexec-dependency-" + i, "");
			if (!includePath.isEmpty()) {
				includePaths.add(includePath);
			}
		}
		return includePaths;
	}

	private static int parseDependencyCount(String rawValue) {
		try {
			return Integer.parseInt(rawValue);
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	/**
	 * Gets rid of all the attributes a benchmark currently has in the database
	 *
	 * @param benchId The ID of the benchmark in question
	 * @return True on success, false on error
	 * @author Eric Burns
	 */
	public static boolean clearAttributes(int benchId) {
		Connection con = null;
		try {
			con = Common.getConnection();
			return clearAttributes(benchId, con);
		} catch (Exception e) {
			log.error("clearAttributes", e);
		} finally {
			Common.safeClose(con);
		}
		return false;
	}

	/**
	 * Gets rid of all the attributes a benchmark currently has in the database
	 *
	 * @param benchId The ID of the benchmark in question
	 * @param con     The connection to make the call on
	 * @return True on success, false on error
	 * @author Eric Burns
	 */
	private static boolean clearAttributes(int benchId, Connection con) {
		PreparedStatement procedure = null;
		try {
			procedure = con.prepareStatement("SELECT starexec.ClearBenchAttributes(?)");
			procedure.setInt(1, benchId);
			procedure.execute();
			return true;
		} catch (Exception e) {
			log.error("clearAttributes", e);
		} finally {
			Common.safeClose(procedure);
		}
		return false;
	}

	/**
	 * Re-process benchmarks in the given space. Regular users can only re-process
	 * benchmarks they own. Community
	 * leaders can reprocess any benchmarks.
	 *
	 * @param spaceId       the ID of the space in which to look for benchmarks to
	 *                      re-process
	 * @param p             the Processor to apply
	 * @param hierarchy     whether to process the hierarchy rooted at the space
	 *                      with the given ID, or just that space
	 * @param userId        the ID of the user requesting re-processing
	 * @param clearOldAttrs true iff we should drop the old attributes we had from
	 *                      any earlier processing
	 * @return The ID of an UploadStatus object for tracking progress of this
	 *         request
	 * @author Eric Burns
	 */
	public static Integer process(int spaceId, Processor p, boolean hierarchy, int userId, boolean clearOldAttrs) {
		Integer statusId = Uploads.createBenchmarkUploadStatus(spaceId, userId);
		Uploads.benchmarkFileUploadComplete(statusId);
		Uploads.fileExtractComplete(statusId);
		Uploads.processingBegun(statusId);
		final int s = spaceId;
		final Processor proc = p;
		final boolean h = hierarchy;
		final int u = userId;
		final boolean c = clearOldAttrs;
		final Integer st = statusId;
		int comm = Spaces.getCommunityOfSpace(spaceId);
		Permission perm = Permissions.get(userId, comm);

		final boolean l = perm != null && perm.isLeader();
		// It will delay the redirect until this method is finished which is why a new
		// thread is used
		Util.threadPoolExecute(() -> {
			try {
				process(s, proc, h, u, c, st, l);
				Uploads.benchmarkEverythingComplete(st);
			} catch (Exception e) {
				log.error("process", e);
			}
		});
		return statusId;
	}

	/**
	 * Runs the given benchmark processor on all benchmarks in the given space
	 * (hierarchy)
	 *
	 * @param spaceId           The ID of the relevant space
	 * @param p                 The benchmark processor to use
	 * @param hierarchy         True if we want to run on the hierarchy, false
	 *                          otherwise
	 * @param statusId          The ID of the UploadStatus object associated with
	 *                          this process, or null if one does not yet
	 *                          exist
	 * @param userId            The ID of the user making this processing request
	 * @param clearOldAttrs     If true, all existing benchmark attributes will be
	 *                          removed for every benchmark being
	 *                          processed. If false, old attributes are not cleared,
	 *                          but will be overwritten by new attributes with the
	 *                          same
	 *                          names
	 * @param isCommunityLeader True if the user is a community leader for this
	 *                          community and false otherwise
	 * @return The status ID on success, -1 otherwise
	 * @author Eric Burns
	 */
	private static boolean process(
			int spaceId, Processor p, boolean hierarchy, int userId, boolean clearOldAttrs, Integer statusId,
			boolean isCommunityLeader) {
		Connection con = null;

		log.info("Processing benchmarks in space " + spaceId);
		if (isCommunityLeader) {
			log.debug("User " + userId + " is a community leader, so they can process any benchmarks");
		}

		try {

			con = Common.getConnection();
			List<Benchmark> benchmarks = Benchmarks.getBySpace(spaceId);
			boolean success = Benchmarks.attachBenchAttrs(benchmarks, p, statusId);

			if (!success) {
				log.error("there was an error running the processor on each benchmark");
				return false;
			}
			int incrementCounter = 0;
			Timer timer = new Timer();
			for (Benchmark b : benchmarks) {
				// only work on the benchmarks the given user owns if they are not a community
				// leader
				if (!isCommunityLeader && b.getUserId() != userId) {
					log.debug("Skipping benchmark " + b.getName());
					continue;
				}
				if (clearOldAttrs) {
					Benchmarks.clearAttributes(b.getId(), con);
				}

				Map<String, String> attrs = b.getAttributes();
				if (!addAttributeSetToDbIfValid(con, attrs, b, statusId)) {
					return false;
				}
				// updates the type of the benchmark with the new processor
				try {
					Benchmarks.updateDetails(b.getId(), b.getName(), b.getDescription(), b.isDownloadable(), p.getId());
				} catch (StarExecDatabaseException e) {
					log.error("Failed to update benchmark details for benchmark " + b.getId(), e);
					return false;
				}

				incrementCounter++;
				if (timer.getTime() > R.UPLOAD_STATUS_TIME_BETWEEN_UPDATES) {
					Uploads.incrementCompletedBenchmarks(statusId, incrementCounter);
					incrementCounter = 0;
					timer.reset();
				}
			}
			if (incrementCounter > 0) {
				Uploads.incrementCompletedBenchmarks(statusId, incrementCounter);
			}
			success = true;
			if (hierarchy) {
				List<Space> spaces = Spaces.getSubSpaceHierarchy(spaceId, userId);
				for (Space s : spaces) {
					success = success &&
							Benchmarks.process(s.getId(), p, false, userId, clearOldAttrs, statusId,
									isCommunityLeader);
				}
			}
			return success;
		} catch (Exception e) {
			log.error("process", e);
		} finally {
			Common.safeClose(con);
		}
		return false;
	}

	/**
	 * Returns the ID of every benchmark a user owns that is orphaned
	 *
	 * @param userId The ID of the user who owns all the benchmarks to be returned
	 * @return A list of orphaned benchmark IDs owned by the given user, or null on
	 *         error.
	 */
	public static List<Integer> getOrphanedBenchmarks(int userId) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		List<Integer> ids = new ArrayList<>();

		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetOrphanedBenchmarkIds(?)");
			procedure.setInt(1, userId);
			results = procedure.executeQuery();
			while (results.next()) {
				ids.add(results.getInt("id"));
			}
			return ids;
		} catch (Exception e) {
			log.error("getOrphanedBenchmarks", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return null;
	}

	/**
	 * Recycles all of the benchmarks a user has that are not in any spaces
	 *
	 * @param userId The ID of the user who will have their benchmarks recycled
	 * @return True on success or false otherwise
	 */
	public static boolean recycleOrphanedBenchmarks(int userId) {
		List<Integer> ids = getOrphanedBenchmarks(userId);
		// on error
		if (ids == null) {
			return false;
		}

		try {
			boolean success = true;
			for (Integer id : ids) {
				success = success && Benchmarks.recycle(id);
			}
			return success;
		} catch (Exception e) {
			log.error("recycleOrphanedBenchmarks", e);
		}
		return false;
	}

	/**
	 * Gets every Benchmark that shares a space with the given user
	 *
	 * @param userId The ID of the user
	 * @return The list of Benchmarks, or null on error
	 */
	public static List<Benchmark> getBenchmarksInSharedSpaces(int userId) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetBenchmarksInSharedSpaces(?)");
			procedure.setInt(1, userId);

			results = procedure.executeQuery();
			return resultsToBenchmarkWithType(results);
		} catch (Exception e) {
			log.error("getBenchmarksInSharedSpaces", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return null; // error
	}

	/**
	 * @return a list of all Benchmarks that reside in a public space
	 * @author Benton McCune
	 */
	public static List<Benchmark> getPublicBenchmarks() {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetPublicBenchmarks()");
			results = procedure.executeQuery();
			return resultsToBenchmarkWithType(results);
		} catch (Exception e) {
			log.error("getPublicBenchmarks", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return null;
	}

	private static List<Benchmark> resultsToBenchmarkWithType(ResultSet results) throws SQLException {
		List<Benchmark> benchmarks = new ArrayList<>();
		while (results.next()) {
			Benchmark s = resultToBenchmark(results);
			Processor t = Processors.resultSetToProcessor(results, "types");
			s.setType(t);
			benchmarks.add(s);
		}
		return benchmarks;
	}

	/**
	 * Retrieves a list of every Benchmark the given user is allowed to use. Used
	 * for quick jobs. Benchmarks a user can
	 * see include Benchmarks they own, Benchmarks in public spaces, and Benchmarks
	 * in spaces the user is also in
	 *
	 * @param userId The user to get benchmarks for
	 * @return A list of benchmarks that the given user can see
	 */
	public static List<Benchmark> getByUser(int userId) {
		try {
			// will stores Benchmarks according to their IDs, used to remove duplicates
			HashMap<Integer, Benchmark> uniqueBenchmarks = new HashMap<>();

			List<Benchmark> ownedBenchmarks = getByOwner(userId);
			if (ownedBenchmarks != null) {
				for (Benchmark s : ownedBenchmarks) {
					uniqueBenchmarks.put(s.getId(), s);
				}
			}

			List<Benchmark> publicBenchmarks = Benchmarks.getPublicBenchmarks();
			if (publicBenchmarks != null) {
				for (Benchmark s : publicBenchmarks) {
					uniqueBenchmarks.put(s.getId(), s);
				}
			}

			List<Benchmark> sharedBenchmarks = Benchmarks.getBenchmarksInSharedSpaces(userId);
			if (sharedBenchmarks != null) {
				for (Benchmark s : sharedBenchmarks) {
					uniqueBenchmarks.put(s.getId(), s);
				}
			}
			List<Benchmark> benchmarks = new ArrayList<>();
			benchmarks.addAll(uniqueBenchmarks.values());
			return benchmarks;
		} catch (Exception e) {
			log.error("getByUser", e);
		}
		return null;
	}

	/**
	 * Filters a list of benchmarks using the given query
	 *
	 * @param searchQuery Query for the Benchmarks. Not case sensitive
	 * @return A subset of the given Benchmarks where, for every Benchmark returned,
	 *         either the name or the description
	 *         includes the search query.
	 */
	protected static List<Benchmark> filterBenchmarks(List<Benchmark> benchmarks, String searchQuery) {
		// no filtering is necessary if there's no query
		if (Util.isNullOrEmpty(searchQuery)) {
			return benchmarks;
		}

		searchQuery = searchQuery.toLowerCase();
		List<Benchmark> filteredBenchmarks = new ArrayList<>();
		for (Benchmark b : benchmarks) {
			log.debug("benchmark name " + b.getName());
			try {
				if (b.getName().toLowerCase().contains(searchQuery) ||
						b.getDescription().toLowerCase().contains(searchQuery)) {
					filteredBenchmarks.add(b);
				}
			} catch (Exception e) {
				log.error("filterBenchmarks", e);
			}
		}
		return filteredBenchmarks;
	}

	/**
	 * Returns the Benchmarks needed to populate a DataTables page for a given user.
	 * Benchmarks include all Benchmarks
	 * the user can see
	 *
	 * @param query  DataTablesQuery object containing parameters for this search
	 * @param userId ID of user to get Benchmarks for
	 * @param totals Size 2 array that, on return, will contain the total number of
	 *               records as the first element and
	 *               the
	 *               total number of elements after filtering as the second element
	 * @return The list of benchmarks to display in the table
	 */
	public static List<Benchmark> getBenchmarksForNextPageByUser(DataTablesQuery query, int userId, int[] totals) {
		List<Benchmark> benchmarks = Benchmarks.getByUser(userId);

		totals[0] = benchmarks.size();
		benchmarks = Benchmarks.filterBenchmarks(benchmarks, query.getSearchQuery());

		totals[1] = benchmarks.size();
		BenchmarkComparator compare = new BenchmarkComparator(query.getSortColumn(), query.isSortASC());
		return Util.handlePagination(benchmarks, compare, query.getStartingRecord(), query.getNumRecords());
	}

	public static List<Benchmark> getBrokenBenchDependencies(int benchId) throws SQLException {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetBrokenBenchDependencies(?)");
			procedure.setInt(1, benchId);
			results = procedure.executeQuery();
			List<Benchmark> benchmarks = new LinkedList<>();

			while (results.next()) {
				Benchmark s = get(results.getInt("id"), true, true);
				benchmarks.add(s);
			}
			return benchmarks;
		} catch (SQLException e) {
			log.error("getBrokenBenchDependencies", "rethrowing exception", e);
			throw e;
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
	}

	public static Boolean benchHasBrokenDependencies(int benchId) {
		Connection con = null;
		PreparedStatement procedure = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			procedure = con.prepareStatement("SELECT * FROM starexec.GetBrokenBenchDependencies(?)");
			procedure.setInt(1, benchId);
			results = procedure.executeQuery();
			return results.isBeforeFirst();
		} catch (Exception e) {
			log.error("benchHasBrokenDependencies", e);
		} finally {
			Common.safeClose(con);
			Common.safeClose(procedure);
			Common.safeClose(results);
		}
		return null;
	}

	/**
	 * Returns the IDs of all benchmarks strictly owned by {@code userId}, including recycled
	 * and tombstoned rows whose records cascade-delete with the user. Never includes public
	 * or shared benchmarks owned by other users.
	 *
	 * @param userId the owner's user ID
	 * @return list of owned benchmark IDs, or {@code null} if the query fails
	 */
	public static List<Integer> getAllIdsByOwner(int userId) {
		Connection con = null;
		PreparedStatement ps = null;
		ResultSet results = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT id FROM starexec.benchmarks WHERE user_id = ?");
			ps.setInt(1, userId);
			results = ps.executeQuery();
			List<Integer> ids = new ArrayList<>();
			while (results.next()) {
				ids.add(results.getInt(1));
			}
			return ids;
		} catch (Exception e) {
			log.error("getAllIdsByOwner", "Getting benchmark IDs owned by user " + userId + " failed.", e);
			return null;
		} finally {
			Common.safeClose(results);
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}
}
