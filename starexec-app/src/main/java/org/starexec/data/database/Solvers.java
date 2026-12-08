package org.starexec.data.database;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.*;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.tuple.ImmutableTriple;
import org.apache.commons.lang3.tuple.Triple;
import org.postgresql.util.PSQLException;
import org.starexec.constants.PaginationQueries;
import org.starexec.constants.R;
import org.starexec.data.security.GeneralSecurity;
import org.starexec.data.to.*;
import org.starexec.data.to.Solver.ExecutableType;
import org.starexec.data.to.compare.SolverComparator;
import org.starexec.exceptions.StarExecDatabaseException;
import org.starexec.jobs.SolverArtifactTree;
import org.starexec.logger.StarLogger;
import org.starexec.util.DataTablesQuery;
import org.starexec.util.DescriptorDirectory;
import org.starexec.util.NamedParameterStatement;
import org.starexec.util.PaginationQueryBuilder;
import org.starexec.util.Util;
import org.starexec.util.Validator;

/**
 * Handles all database interaction for solvers
 */
public class Solvers {
    private static final StarLogger log = StarLogger.getLogger(Solvers.class);
    private static final String CONFIG_PREFIX = R.CONFIGURATION_PREFIX;

    /**
     * Adds a solver to the database. Solver association to a space and run configurations for the solver are also
     * added. Every insert must pass for any of them to be added.
     *
     * @param s the Solver to be added
     * @param spaceId the ID of the space we associate this solver with
     * @return The solverID of the new solver
     * @throws SQLException if any insert fails, in which case none of them is committed
     * @author Skylar Stark
     */
    public static int add(Solver s, int spaceId) throws SQLException {
        long diskUsage = FileUtils.sizeOf(new File(s.getPath()));
        s.setDiskSize(diskUsage);
        // One transaction. These statements used to commit one by one, so a failed space
        // association or configuration left the solver row, and the disk usage AddSolver
        // charged to its owner, committed without it (#275). inTransaction, unlike
        // endTransaction, reports a failed commit, and it returns the connection to the pool
        // with auto-commit restored.
        return Common.inTransaction(con -> {
            int solverId = -1;
            // Add the solver
            try (PreparedStatement procedure = con.prepareStatement("SELECT AddSolver(?, ?, ?, ?, ?, ?, ?, ?)")) {
                procedure.setInt(1, s.getUserId());
                procedure.setString(2, s.getName());
                procedure.setBoolean(3, s.isDownloadable());
                procedure.setString(4, s.getPath());
                procedure.setString(5, s.getDescription());
                procedure.setLong(6, diskUsage);
                procedure.setInt(7, s.getType().getVal());
                procedure.setInt(8, s.buildStatus().getCode().getVal());
                try (ResultSet results = procedure.executeQuery()) {
                    if (results.next()) {
                        solverId = results.getInt(1);
                    }
                }
            }

            // Associate the solver with the given space
            Solvers.associate(con, spaceId, solverId);

            // Add solver configurations
            for (Configuration c : s.getConfigurations()) {
                c.setSolverId(solverId);
                addConfiguration(con, c);
            }
            return solverId;
        });
    }

    /**
     * Creates the directory where a solver that is built on StarExec keeps its sources: the
     * solver's directory with "_src" appended, which is where the rest of StarExec looks for it.
     * It must not exist yet, for the same reason as in {@link Util#claimNewDirectory}.
     *
     * @param solverDir a directory returned by {@link Util#claimNewDirectory}
     * @return the directory created
     * @throws IOException if it exists already or cannot be created
     */
    public static File claimSourceDirectory(File solverDir) throws IOException {
        return Files.createDirectory(Path.of(solverDir.getPath() + "_src")).toFile();
    }

    /**
     * Deletes the directories that an upload or copy claimed for a solver it did not add, so
     * that a failed upload leaves no files behind (#275). Never throws, so it cannot replace the
     * exception that caused the cleanup.
     *
     * <p>If the owner no longer exists, a user deletion ran during the upload. It removed the
     * owner's whole solver directory, and the upload may have created the directories above its
     * own again. Those are then deleted too, while empty. For an owner who still exists they are
     * left alone, as before.
     *
     * @param ownerId the user the solver was being added for
     * @param claimed directories returned by {@link Util#claimNewDirectory}; null entries are skipped
     */
    public static void deleteDirectoriesOfUnaddedSolver(int ownerId, File... claimed) {
        try {
            boolean any = false;
            for (File dir : claimed) {
                if (dir == null) {
                    continue;
                }
                any = true;
                if (!Util.safeDeleteDirectory(dir.getAbsolutePath())) {
                    log.warn("Could not delete the directory of a solver that was not added: " + dir);
                }
            }
            if (!any || Users.get(ownerId) != null) {
                return;
            }
            Path root = new File(R.getSolverPath()).toPath().toAbsolutePath().normalize();
            for (File dir : claimed) {
                if (dir != null) {
                    Util.deleteEmptyParents(root, dir.toPath().toAbsolutePath().normalize());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Could not clean up after a solver that was not added", e);
        }
    }

    /**
     * Adds a run configuration to the database
     *
     * @param con the database connection associated with the whole process of adding the solver
     * @param c the configuration we are adding
     * @return The ID of the new configuration, or -1 on error. The ID will also be set in the configuration object
     * @author Skylar Stark
     */
    protected static int addConfiguration(Connection con, Configuration c) throws SQLException {
        final String methodName = "addConfiguration";
        PreparedStatement procedure = null;
        ResultSet results = null;
        try {
            procedure = con.prepareStatement("SELECT AddConfiguration(?, ?, ?, ?)");
            procedure.setInt(1, c.getSolverId());
            procedure.setString(2, c.getName());
            procedure.setString(3, c.getDescription());
            procedure.setTimestamp(4, new Timestamp(System.currentTimeMillis()));
            results = procedure.executeQuery();
            if (results.next()) {
                c.setId(results.getInt(1));
                return c.getId();
            }
            return -1;
        } catch (SQLException e) {
            log.error(methodName, e.getMessage(), e);
            throw e;
        } finally {
            Common.safeClose(procedure);
            Common.safeClose(results);
        }
    }

    /**
     * Adds a configuration entry in the database for a particular solver and updates that solver's disk size to
     * reflect
     * the new file
     *
     * @param s the solver to add the configuration to
     * @param c the configuration to add to said solver
     * @return either a value greater than or equal to 0, reflecting the newly added configuration's id in the
     * database,
     * or a -1 indicating an error occurred
     * @author Todd Elvers
     */
    public static int addConfiguration(Solver s, Configuration c) {
        final String methodName = "addConfiguration";
        Connection con = null;
        try {
            con = Common.getConnection();
            c.setSolverId(s.getId());

            int newConfigId = addConfiguration(con, c);

            // Update the disk size of the parent solver to include the new configuration file's size
            Solvers.updateSolverDiskSize(con, s);

            return newConfigId;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(con);
        }

        return -1;
    }

    /**
     * Adds a Space/Solver association
     *
     * @param con the database connection associated with the whole process of adding the solver
     * @param spaceId the ID of the space we are making the association to
     * @param solverId the ID of the solver we are associating to the space
     * @author Skylar Stark
     */
    protected static void associate(Connection con, int spaceId, int solverId) throws SQLException {
        final String methodName = "associate";
        PreparedStatement ps = null;
        try {
            ps = con.prepareStatement("SELECT starexec.AddSolverAssociation(?, ?)");
            ps.setInt(1, spaceId);
            ps.setInt(2, solverId);

            ps.execute();
        } catch (SQLException e) {
            log.error(methodName, e.getMessage(), e);
            throw e;
        } finally {
            Common.safeClose(ps);
        }
    }

    /**
     * Adds an association between a list of solvers and a space
     *
     * @param con the database transaction to use
     * @param solverIds the ids of the solvers to add to a space
     * @param spaceId the id of the space to add the solvers to
     * @throws Exception
     * @author Todd Elvers
     */
    protected static void associate(Connection con, List<Integer> solverIds, int spaceId) throws Exception {
        // final String methodName = "associate";
        for (int sid : solverIds) {
            // Same guard as the single-space overload. A failed copy is reported as a
            // non-positive id, and AddSolverAssociation would fail its foreign key on one:
            // inside this transaction that rolls back every association in the batch, so one
            // solver that could not be copied would undo all the ones that could.
            if (sid > 0) {
                Solvers.associate(con, spaceId, sid);
            } else {
                log.warn("Skipping association for invalid solver ID: " + sid);
            }
        }
    }

    /**
     * Adds an association between the given solver id and the given space
     *
     * @param solverId the id of the solver we are associating to the space
     * @param spaceId the ID of the space we are making the association to
     * @return True if the operation was a success, false otherwise
     * @author Eric Burns
     */
    public static boolean associate(int solverId, int spaceId) {
        // final String methodName = "associate";
        List<Integer> solverIds = new ArrayList<>();
        solverIds.add(solverId);
        return associate(solverIds, spaceId);
    }

    /**
     * Adds an association between all the given solver ids and the given space
     *
     * @param solverIds the ids of the solvers we are associating to the space
     * @param spaceId the ID of the space we are making the association to
     * @return True if the operation was a success, false otherwise
     * @author Tyler Jensen
     */
    public static boolean associate(List<Integer> solverIds, int spaceId) {
        final String methodName = "associate";
        Connection con = null;

        try {
            con = Common.getConnection();
            Common.beginTransaction(con);

            for (int sid : solverIds) {
                if (sid > 0) {
                    Solvers.associate(con, spaceId, sid);
                } else {
                    log.warn("Skipping association for invalid solver ID: " + sid);
                }
            }

            log.info("Successfully added solvers " + solverIds.toString() + " to space [" + spaceId + "]");

            Common.endTransaction(con);
            return true;
        } catch (Exception e) {
            final String message = "Failed to add solvers " + solverIds.toString() + " to space [" + spaceId + "]";
            log.error(methodName, message, e);
            Common.doRollback(con);
            return false;
        } finally {
            Common.safeClose(con);
        }
    }

    /**
     * Associates a set of solvers with a given space or space hierarchy
     *
     * @param solverIds
     * @param rootSpaceId
     * @param linkInSubspaces Whether to link solvers recursively or not
     * @param userId ID of user making the request
     * @param includeRoot If linking recursively, whether to include the space given by rootSpaceId
     * @return True on success and false otherwise
     */
    public static boolean associate(
            List<Integer> solverIds, int rootSpaceId, boolean linkInSubspaces, int userId, boolean includeRoot) {
        // final String methodName = "associate";
        // Either copy the solvers to the destination space or the destination space and all of its subspaces (that
        // the user can see)
        if (linkInSubspaces) {
            log.trace("got a request to link in subspaces");
            List<Space> subspaces = Spaces.trimSubSpaces(userId, Spaces.getSubSpaceHierarchy(rootSpaceId, userId));
            log.debug("found a total subspaces = " + subspaces.size());
            List<Integer> subspaceIds = new LinkedList<>();

            // Add the destination space to the list of spaces to associate the solvers with only
            // if we aren't copying. If we're copying, we did this already
            if (includeRoot) {
                subspaceIds.add(rootSpaceId);
            }

            // Iterate once through all subspaces of the destination space to ensure the user has addSolver
            // permissions in each
            for (Space subspace : subspaces) {
                subspaceIds.add(subspace.getId());
            }

            // Add the solvers to the destination space and its subspaces
            return Solvers.associate(solverIds, subspaceIds);
        } else {
            // Add the solvers to the destination space
            return Solvers.associate(solverIds, rootSpaceId);
        }
    }

    /**
     * Adds an association between a list of solvers and a list of spaces, in an all-or-none fashion
     *
     * @param solverIds the ids of the solvers to add to the spaces
     * @param spaceIds the ids of the spaces to add the solvers to
     * @return true iff all spaces in spaceIds successfully have all solvers in solverIds add to them, false otherwise
     * @author Todd Elvers
     */
    public static boolean associate(List<Integer> solverIds, List<Integer> spaceIds) {
        final String methodName = "associate";
        Connection con = null;

        try {
            con = Common.getConnection();
            Common.beginTransaction(con);

            // For each space id in spaceIds, add all the solvers to it
            for (int spaceId : spaceIds) {
                Solvers.associate(con, solverIds, spaceId);
            }

            log.info("Successfully added solvers " + solverIds.toString() + " to spaces " + spaceIds.toString());
            Common.endTransaction(con);
            return true;
        } catch (Exception e) {
            String message = "Failed to add solvers " + solverIds.toString() + " to spaces " + spaceIds.toString();
            log.error(methodName, message, e);
            Common.doRollback(con);
            return false;
        } finally {
            Common.safeClose(con);
        }
    }

    /**
     * Permanently removes a solver from the database
     *
     * @param solverId The ID of the solver to remove
     * @param con The open connection to make the SQL call on
     * @return True on success and false otherwise
     */
    private static boolean removeSolverFromDatabase(int solverId, Connection con) throws StarExecDatabaseException {
        final String methodName = "removeSolverFromDatabase";
        log.trace("got request permanently remove this solver from the database " + solverId);
        PreparedStatement ps = null;
        try {
            ps = con.prepareStatement("SELECT starexec.RemoveSolverFromDatabase(?)");
            ps.setInt(1, solverId);
            ps.execute();
            return true;
        } catch (PSQLException e) {
            if ("P0002".equals(e.getSQLState())) {
                throw new StarExecDatabaseException("Solver not found: " + solverId, e);
            }
            log.error(methodName, e.getMessage(), e);
            return false;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return false;
        } finally {
            Common.safeClose(ps);
        }
    }

    /**
     * Removes all solver database entries where the solver has been deleted AND has been orphaned
     *
     * @return True on success, false on error
     */
    public static boolean cleanOrphanedDeletedSolvers() {
        try {
            List<Integer> candidates = Common.withLongConnection(connection -> {
                List<Integer> ids = new ArrayList<>();
                try (PreparedStatement statement = connection.prepareStatement(
                                "SELECT s.id FROM starexec.solvers s WHERE s.deleted IS TRUE"
                                        + " AND NOT starexec.solver_storage_requires_retention(s.id,s.path)"
                                        + " AND (s.disk_size>0 OR NOT EXISTS (SELECT 1 FROM starexec.solver_assoc sa WHERE sa.solver_id=s.id))"
                                        + " ORDER BY s.id");
                        ResultSet result = statement.executeQuery()) {
                    while (result.next()) ids.add(result.getInt(1));
                }
                return ids;
            });
            boolean success = true;
            for (int id : candidates) {
                if (!delete(id)) {
                    success = false;
                    continue;
                }
                Common.inLongTransaction(connection -> {
                    try (PreparedStatement statement =
                            connection.prepareStatement("SELECT starexec.remove_deleted_solver_metadata(?)")) {
                        statement.setInt(1, id);
                        try (ResultSet result = statement.executeQuery()) {
                            return result.next() && result.getBoolean(1);
                        }
                    }
                });
            }
            return success;
        } catch (Exception e) {
            log.error("cleanOrphanedDeletedSolvers", "Deleted solver cleanup failed", e);
            return false;
        }
    }

    /**
     * Copies a list of solvers into the given space, assigning the given user as the owner of each one
     *
     * @param solvers A list of solves
     * @param userId The ID of the user who will own the new solvers
     * @param spaceId The ID of the space to put the solvers in
     * @return The IDs of the new solvers, in the same order that the solvers are in. Negative numbers indicate errors
     * associated with the corresponding solvers
     */
    public static List<Integer> copySolvers(List<Solver> solvers, int userId, int spaceId) {
        List<Integer> ids = new ArrayList<>();
        for (Solver s : solvers) {
            ids.add(copySolver(s, userId, spaceId));
        }
        return ids;
    }

    /**
     * Where a solver's files go: solverRoot/userId/name/date, with name refused unless it stays
     * directly inside the user's directory. Creates nothing.
     */
    public static File solverDirectory(File solverRoot, int userId, String name, String date) {
        File nameDir = Util.childWithin(new File(solverRoot, "" + userId), name);
        return new File(nameDir, date);
    }

    /**
     * Makes a deep copy of an existing solver, gives it a new user, and places it into a space
     *
     * @param s The existing solver to copy
     * @param userId The userID that the new solver will be given
     * @param spaceId The space ID of the space to place the new solver in to
     * @return The ID of the new solver, or -1 on failure
     * @author Eric Burns
     */
    public static int copySolver(Solver s, int userId, int spaceId) {
        final String methodName = "copySolver";
        log.debug("Copying solver " + s.getName() + " to new user id= " + String.valueOf(userId));
        Solver newSolver = new Solver();
        newSolver.setDescription(s.getDescription());
        newSolver.setName(s.getName());
        newSolver.setUserId(userId);
        newSolver.setUploadDate(s.getUploadDate());
        newSolver.setDiskSize(s.getDiskSize());
        newSolver.setDownloadable(s.isDownloadable());
        newSolver.setType(s.getType());
        newSolver.setBuildStatus(s.buildStatus());
        File uniqueDir = null;
        File newSrcDir = null;
        boolean added = false;
        try {
            File solverDirectory = new File(s.getPath());
            String date = Util.pathDate();
            uniqueDir = Util.claimNewDirectory(
                    solverDirectory(new File(R.getSolverPath()), userId, newSolver.getName(), date));
            newSolver.setPath(uniqueDir.getAbsolutePath());

            // we need to check if the solver has a src dir. If it does, we also need to
            // copy it. This fixes issue 307
            File maybeSrc = new File(s.getPath() + "_src");
            boolean hasSrc = maybeSrc.exists();
            if (hasSrc) {
                File originalSrcDir = maybeSrc;
                newSrcDir = claimSourceDirectory(uniqueDir);
                FileUtils.copyDirectory(originalSrcDir, newSrcDir);
            }

            FileUtils.copyDirectory(solverDirectory, uniqueDir);
            for (Configuration c : findConfigs(uniqueDir.getAbsolutePath())) {
                newSolver.addConfiguration(c);
            }
            int newSolverId = Solvers.add(newSolver, spaceId);
            added = true;
            return newSolverId;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return -1;
        } finally {
            if (!added) {
                deleteDirectoriesOfUnaddedSolver(userId, uniqueDir, newSrcDir);
            }
        }
    }

    /**
     * Deletes a solver and permanently removes it from the database. This is NOT the normal procedure for deleting a
     * solver. It is used for testing. Calling "delete" is typically what is desired.
     *
     * @param id
     * @return True on success and false otherwise.
     */
    public static boolean deleteAndRemoveSolver(int id) throws StarExecDatabaseException {
        final String methodName = "deleteAndRemoveSolver";
        Solver s = Solvers.getIncludeDeleted(id);
        if (s == null) {
            return true;
        }
        boolean success = true;
        if (!s.isDeleted()) {
            success = delete(id);
        }
        if (!success) {
            return false;
        }
        Connection con = null;
        try {
            con = Common.getConnection();
            return Solvers.removeSolverFromDatabase(id, con);
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return false;
        } finally {
            Common.safeClose(con);
        }
    }

    /** Logically deletes a solver before legacy cleanup; referenced storage retains its existing charge. */
    public static boolean delete(int id) {
        try {
            List<SolverDeletion> requests = Common.inTransaction(connection -> requestSolverDeletions(
                    connection, "SELECT * FROM starexec.request_solver_storage_deletion(?)", id));
            return finishSolverDeletions(requests);
        } catch (Exception e) {
            log.error("delete", "Solver deletion failed", e);
            return false;
        }
    }

    private record SolverDeletion(int id, int ownerId, String path, long chargedBytes) {}

    private static List<SolverDeletion> requestSolverDeletions(Connection connection, String sql, int id)
            throws SQLException {
        List<SolverDeletion> requests = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, id);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    long bytes = result.getLong("charged_bytes");
                    if (result.wasNull() || bytes < 0) throw new SQLException("Solver cleanup charge is unavailable");
                    requests.add(new SolverDeletion(
                            result.getInt("solver_id"),
                            result.getInt("owner_id"),
                            result.getString("legacy_path"),
                            bytes));
                }
            }
        }
        return requests;
    }

    private static boolean finishSolverDeletions(List<SolverDeletion> requests) throws SQLException, IOException {
        for (SolverDeletion request : requests) {
            if (request.path() == null) continue;
            if (!deleteLegacySolverFiles(request.id(), request.path())) return false;
            boolean settled = Common.inTransaction(connection -> {
                try (PreparedStatement statement =
                        connection.prepareStatement("SELECT starexec.settle_legacy_solver_deletion(?,?,?,?)")) {
                    statement.setInt(1, request.id());
                    statement.setInt(2, request.ownerId());
                    statement.setString(3, request.path());
                    statement.setLong(4, request.chargedBytes());
                    try (ResultSet result = statement.executeQuery()) {
                        return result.next() && result.getBoolean(1);
                    }
                }
            });
            if (!settled) return false;
        }
        return true;
    }

    private static boolean deleteLegacySolverFiles(int solverId, String path) throws IOException {
        File buildLog = getSolverBuildOutput(solverId);
        if (buildLog == null || buildLog.getParentFile() == null)
            throw new IOException("Legacy build log location is unavailable");
        Set<Path> roots = new LinkedHashSet<>();
        roots.add(Path.of(path));
        roots.add(Path.of(path.endsWith("_src") ? path : path + "_src"));
        roots.add(buildLog.getParentFile().toPath());
        for (Path root : roots) {
            if (!root.isAbsolute() || root.getParent() == null || !root.equals(root.normalize())) {
                throw new IOException("Legacy cleanup requires an absolute normalized non-root path");
            }
            try {
                if (!Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                        .isDirectory()) {
                    throw new IOException("Legacy cleanup root is not a directory");
                }
                try (DescriptorDirectory ignored = DescriptorDirectory.open(root)) {}
            } catch (NoSuchFileException absent) {
            }
        }
        for (Path root : roots) {
            if (!Util.safeDeleteDirectory(root.toString())) return false;
            try {
                Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                throw new IOException("Legacy solver files remain after cleanup");
            } catch (NoSuchFileException absent) {
            }
        }
        return true;
    }

    /**
     * Deletes a configuration from the database given that configuration's id
     *
     * @param configId the id of the configuration to remove from the database
     * @return true iff the configuration is successfully deleted from the database, false otherwise
     * @author Todd Elvers
     */
    public static boolean deleteConfiguration(int configId) throws StarExecDatabaseException {
        final String methodName = "deleteConfiguration";
        Connection con = null;
        PreparedStatement ps = null;

        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT starexec.DeleteConfigurationById(?)");
            ps.setInt(1, configId);
            ps.execute();

            log.info(String.format("Configuration %d has been successfully deleted from the database.", configId));

            return true;
        } catch (PSQLException e) {
            if ("P0002".equals(e.getSQLState())) {
                throw new StarExecDatabaseException("Configuration not found: " + configId, e);
            }
            String message = String.format("Configuration %d has failed to be deleted from the database.", configId);
            log.error(methodName, message, e);
            return false;
        } catch (Exception e) {
            String message = String.format("Configuration %d has failed to be deleted from the database.", configId);
            log.error(methodName, message, e);
            return false;
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
        }
    }

    /**
     * Deletes a given configuration object's physical file from disk, then deletes the configuration in the database
     * and updates the solver disk size in the database
     *
     * @param config the configuration whose physical file is to be deleted from disk
     * @return true iff the configuration object's corresponding physical file is successfully deleted from disk, false
     * otherwise
     * @author Todd Elvers
     */
    public static boolean deleteConfigurationFile(Configuration config) {
        final String methodName = "deleteConfigurationFile";
        try {
            Solver s = Solvers.getSolverByConfig(config.getId(), false);
            // Builds the path to the configuration object's physical file on disk, then deletes it from disk
            File configFile = new File(Util.getSolverConfigPath(s.getPath(), config.getName()));

            if (configFile.delete()) {
                log.info(String.format("Configuration %d has been successfully deleted from disk.", config.getId()));
            }

            // Attempt to remove the configuration's entry in the database
            if (!Solvers.deleteConfiguration(config.getId())) {
                return false;
            }

            // Attempt to update the disk_size of the parent solver to reflect the file deletion
            return Solvers.updateSolverDiskSize(s);
        } catch (Exception e) {
            String message = String.format("Configuration %d has failed to be deleted from disk.", config.getId());
            log.error(methodName, message, e);
            return false;
        }
    }

    /**
     * Finds solver run configurations from a specified bin directory. Run configurations must start with a certain
     * string specified in the list of constants. If no configurations are found, an empty list is returned.
     *
     * @param fromPath the base directory to find the bin directory in
     * @return a list containing run configurations found in the bin directory
     */
    public static List<Configuration> findConfigs(String fromPath) {
        File binDir = new File(fromPath, R.SOLVER_BIN_DIR);
        if (!binDir.exists()) {
            return Collections.emptyList();
        }

        List<Configuration> returnList = new ArrayList<>();

        for (File f : binDir.listFiles()) {
            if (f.isFile() && f.getName().startsWith(CONFIG_PREFIX)) {

                // This name comes from a filename inside a user-uploaded archive, so it is
                // attacker-controlled. It used to be trusted verbatim -- the only one of
                // the three configuration-creation paths that skipped validation
                // (UploadConfiguration and SaveConfiguration both call this) -- and
                // JobManager then interpolated it unescaped into the generated bash
                // jobscript inside double quotes, where a name containing a quote or a
                // semicolon became executable script text.
                //
                // R.PRIMITIVE_NAME_PATTERN admits dots, spaces, dashes and underscores, so
                // ordinary configuration names are unaffected; it excludes the quoting and
                // command-separator characters that made this exploitable. Skipped rather
                // than silently renamed, and logged, so an operator can see which entry in
                // the archive was rejected and why.
                String configName = f.getName().substring(CONFIG_PREFIX.length());
                if (!Validator.isValidConfigurationName(configName)) {
                    log.warn("findConfigs: ignoring configuration with an invalid name in " + fromPath + " (entry: "
                            + f.getName() + ")");
                    continue;
                }

                Configuration c = new Configuration();
                c.setName(configName);
                returnList.add(c);

                // Make sure the configuration has the right line endings
                Util.normalizeFile(f);
            }
            // f.setExecutable(true, false);	//previous version only got top level
        }
        setHierarchyExecutable(binDir); // should make entire hierarchy executable
        return returnList;
    }

    /**
     * @param con The connection to make the query on
     * @param solverId The id of the solver to retrieve
     * @param includeDeleted If true, also return any solvers marked as 'deleted'. Ignore such solvers otherwise
     * @return A solver object representing the solver with the given ID
     * @author Tyler Jensen
     */
    public static Solver get(Connection con, int solverId, boolean includeDeleted) {
        final String methodName = "get";
        PreparedStatement ps = null;
        ResultSet results = null;

        try {
            if (includeDeleted) {
                ps = con.prepareStatement("SELECT * FROM starexec.GetSolverByIdIncludeDeleted(?)");
            } else {
                ps = con.prepareStatement("SELECT * FROM starexec.GetSolverById(?)");
            }
            ps.setInt(1, solverId);
            results = ps.executeQuery();
            if (results.next()) {
                Solver s = resultSetToSolver(results, null);
                Common.safeClose(results);
                return s;
            }
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(results);
            Common.safeClose(ps);
        }
        return null;
    }

    /**
     * @param solverId
     * @return The solver specified by the given ID. Null if the solver could not be found or has been deleted
     */
    public static Solver get(int solverId) {
        return get(solverId, false);
    }

    /**
     * @param solverId The id of the solver to retrieve
     * @param includeDeleted True to include solvers with a true 'deleted' flag in the DB and false to exclude those
     * solvers
     * @return A solver object representing the solver with the given ID
     * @author Tyler Jensen
     */
    public static Solver get(int solverId, boolean includeDeleted) {
        final String methodName = "get";
        Connection con = null;

        try {
            con = Common.getConnection();
            return Solvers.get(con, solverId, includeDeleted);
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        } finally {
            Common.safeClose(con);
        }
    }

    /**
     * @param solverIds The ids of the solvers to retrieve
     * @return A list of solver objects representing the solvers with the given IDs
     * @author Tyler Jensen
     */
    public static List<Solver> get(List<Integer> solverIds) {
        final String methodName = "get";
        Connection con = null;

        try {
            con = Common.getConnection();
            List<Solver> solvers = new LinkedList<>();

            for (int id : solverIds) {
                solvers.add(Solvers.get(con, id, false));
            }

            return solvers;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        } finally {
            Common.safeClose(con);
        }
    }

    /**
     * Gets the IDs of every space that is associated with the given solver
     *
     * @param solverId The solver in question
     * @return A list of space IDs that are associated with this solver
     * @author Eric Burns
     */
    public static List<Integer> getAssociatedSpaceIds(int solverId) {
        final String methodName = "getAssociatedSpaceIds";
        Connection con = null;
        PreparedStatement ps = null;
        ResultSet results = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetAssociatedSpaceIdsBySolver(?)");
            ps.setInt(1, solverId);
            results = ps.executeQuery();
            List<Integer> ids = new ArrayList<>();
            while (results.next()) {
                ids.add(results.getInt("space_id"));
            }
            return ids;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        } finally {
            Common.safeClose(con);
            Common.safeClose(results);
            Common.safeClose(ps);
        }
    }

    /**
     * Returns a solver that is associated with a given configuration.
     *
     * @param configId The id of the configuration of the solver we want to return
     * @return a solver with the configuration with the given configuration id
     * @author Skylar Stark
     */
    public static Solver getByConfigId(int configId) {
        final String methodName = "getByConfigId";
        Connection con = null;
        ResultSet results = null;
        PreparedStatement ps = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetSolverIdByConfigId(?)");
            ps.setInt(1, configId);
            results = ps.executeQuery();

            if (results.next()) {
                int sid = results.getInt("id");
                Solver s = Solvers.get(sid);
                Configuration c = Solvers.getConfiguration(configId);
                // Make sure this configuration actually belongs to the solver, and add/return it if it does
                if (sid == c.getSolverId()) {
                    s.addConfiguration(c);
                    return s;
                }
            }

            return null; // The solver/config pair was invalid.
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        } finally {
            Common.safeClose(results);
            Common.safeClose(con);
            Common.safeClose(ps);
        }
    }

    /**
     * Gets every solver that shares a space with the given user
     *
     * @param userId
     * @return The list of solvers, or null on error
     */
    public static List<Solver> getSolversInSharedSpaces(int userId) {
        final String methodName = "getSolversInSharedSpaces";
        Connection con = null;
        PreparedStatement ps = null;
        ResultSet results = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetSolversInSharedSpaces(?)");
            ps.setInt(1, userId);

            results = ps.executeQuery();
            List<Solver> solvers = new ArrayList<>();
            while (results.next()) {
                solvers.add(resultSetToSolver(results));
            }
            return solvers;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
            Common.safeClose(results);
        }
    }

    /**
     * Retrieves a list of every solver the given user is allowed to use along with it's configs. Solvers a user can
     * see
     * include solvers they own, solvers in public spaces, and solvers in spaces the user is also in
     *
     * @param userId
     * @return The list of solvers
     */
    public static List<Solver> getByUserWithConfigs(int userId) {
        // final String methodName = "getByUserWithConfigs";
        List<Solver> solvers = getByUser(userId);
        for (Solver s : solvers) {
            s.getConfigurations().addAll(Solvers.getConfigsForSolver(s.getId()));
        }
        return solvers;
    }

    /**
     * Retrieves a list of every solver the given user is allowed to use. Used for quick jobs. Solvers a user can see
     * include solvers they own, solvers in public spaces, and solvers in spaces the user is also in
     *
     * @param userId
     * @return The list of solvers
     */
    public static List<Solver> getByUser(int userId) {
        final String methodName = "getByUser";
        try {
            // will stores solvers according to their IDs, used to remove duplicates
            HashMap<Integer, Solver> uniqueSolvers = new HashMap<>();

            List<Solver> ownedSolvers = getByOwner(userId);
            if (ownedSolvers != null) {
                for (Solver s : ownedSolvers) {
                    uniqueSolvers.put(s.getId(), s);
                }
            }

            List<Solver> publicSolvers = Solvers.getPublicSolvers();
            if (publicSolvers != null) {
                for (Solver s : publicSolvers) {
                    uniqueSolvers.put(s.getId(), s);
                }
            }

            List<Solver> sharedSolvers = Solvers.getSolversInSharedSpaces(userId);
            if (sharedSolvers != null) {
                for (Solver s : sharedSolvers) {
                    uniqueSolvers.put(s.getId(), s);
                }
            }

            List<Solver> solvers = new ArrayList<>();
            solvers.addAll(uniqueSolvers.values());
            return solvers;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        }
    }

    /**
     * Returns a list of solvers owned by a given user
     *
     * @param userId the id of the user who is the owner of the solvers we are to retrieve
     * @return a list of solvers owned by a given user, may be empty
     * @author Todd Elvers
     */
    public static List<Solver> getByOwner(int userId) {
        final String methodName = "getByOwner";
        Connection con = null;
        ResultSet results = null;
        PreparedStatement ps = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetSolversByOwner(?)");
            ps.setInt(1, userId);
            results = ps.executeQuery();
            List<Solver> solvers = new LinkedList<>();

            while (results.next()) {
                // Build solver object
                Solver s = resultSetToSolver(results);

                // Add solver object to list
                solvers.add(s);
            }

            log.debug(String.format("%d solvers were returned as being owned by user %d.", solvers.size(), userId));

            return solvers;
        } catch (Exception e) {
            String message = String.format("Getting the solvers owned by user %d failed.", userId);
            log.error(methodName, message, e);
            return null;
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
            Common.safeClose(results);
        }
    }

    /**
     * @param spaceId The id of the space to get solvers for
     * @return A list of all solvers belonging directly to the space
     * @author Tyler Jensen
     */
    public static List<Solver> getBySpace(int spaceId) {
        final String methodName = "getBySpace";
        Connection con = null;
        PreparedStatement ps = null;
        ResultSet results = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetSpaceSolversById(?)");
            ps.setInt(1, spaceId);
            results = ps.executeQuery();
            List<Solver> solvers = new LinkedList<>();

            while (results.next()) {
                Solver s = resultSetToSolver(results);
                solvers.add(s);
            }

            return solvers;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
            Common.safeClose(results);
        }
        return null;
    }

    /**
     * Gets a list of solvers that appear in a job. Only populates name, id, and configs.
     *
     * @param jobId the id of the job that we want to get all the solvers for.
     * @return a list of solvers in the given job.
     * @throws SQLException on database failure.
     * @author Albert Giegerich
     */
    public static List<Solver> getByJobSimpleWithConfigs(int jobId) throws SQLException {
        final String methodName = "getByJobSimpleWithConfigs";
        Connection con = null;
        PreparedStatement ps = null;
        ResultSet results = null;

        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetAllSolversInJob(?)");
            ps.setInt(1, jobId);

            results = ps.executeQuery();
            List<Solver> solvers = new ArrayList<>();
            while (results.next()) {
                Solver s = new Solver();
                s.setId(results.getInt("solver_id"));
                s.setName(results.getString("solver_name"));
                solvers.add(s);
            }

            for (Solver s : solvers) {
                s.getConfigurations().addAll(Solvers.getConfigsForSolver(s.getId()));
            }

            return solvers;
        } catch (SQLException e) {
            log.error(methodName, "Caught an SQL exception. Database failed.");
            throw e;
        } finally {
            Common.safeClose(results);
            Common.safeClose(ps);
            Common.safeClose(con);
        }
    }

    /**
     * Gets a set of all the id's of configs being used in a job.
     *
     * @param jobId the id of the job for which to get configurations.
     * @return the set of configuration ids that are being used in the job.
     * @throws SQLException if something goes wrong in the database.
     * @author Albert Giegerich
     */
    public static Set<Integer> getConfigIdSetByJob(int jobId) throws SQLException {
        final String methodName = "getConfigIdSetByJob";
        List<Configuration> configurations = getConfigsByJobSimple(jobId);
        Set<Integer> setOfConfigIds = new HashSet<>();
        for (Configuration c : configurations) {
            setOfConfigIds.add(c.getId());
        }
        log.debug(methodName, "Number of configs in job with id: " + jobId + " = " + setOfConfigIds.size());
        return setOfConfigIds;
    }

    /**
     * Gets all the configurations being used in a job.
     *
     * @param jobId the id of the job for which to get configurations.
     * @return the list of configurations being used in the job.
     * @throws SQLException if something goes wrong in the database.
     * @author Albert Giegerich
     */
    private static List<Configuration> getConfigsByJobSimple(int jobId) throws SQLException {
        final String methodName = "getConfigsByJob";
        Connection con = null;
        PreparedStatement ps = null;
        ResultSet results = null;

        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetAllConfigsInJob(?)");
            ps.setInt(1, jobId);

            results = ps.executeQuery();
            List<Configuration> configs = new ArrayList<>();
            while (results.next()) {
                Configuration c = new Configuration();
                c.setId(results.getInt("config_id"));
                c.setName(results.getString("config_name"));
                configs.add(c);
            }
            return configs;
        } catch (SQLException e) {
            log.error(methodName, "Caught an SQL exception. Database failed.");
            throw e;
        } finally {
            Common.safeClose(results);
            Common.safeClose(ps);
            Common.safeClose(con);
        }
    }

    /**
     * Gets all the solvers in a list of spaces combined with all the solvers in a job.
     *
     * @param jobId the id of the job to get solvers from.
     * @param spacesAssociatedWithJob the spaces to get solvers from.
     * @return
     * @throws SQLException
     */
    public static List<Solver> getSolversInSpacesAndJob(int jobId, Set<Integer> spacesAssociatedWithJob)
            throws SQLException {

        Comparator<Solver> compareById = Comparator.comparingInt(Identifiable::getId);

        // Get all the solvers in the list of provided spaces.
        List<Solver> solversInSpaces = spacesAssociatedWithJob.stream()
                .map(Solvers::getBySpaceDetailed)
                .flatMap(List::stream)
                .sorted(compareById)
                .collect(Collectors.toList());

        // Get all the solvers in the job.
        List<Solver> solversInJob = Solvers.getByJobSimpleWithConfigs(jobId);

        Stream<Solver> filteredSolversInJob = solversInJob.stream()
                // filter out all the solvers in the job that are in the
                // spaces.
                .filter(jobSolver ->
                        solversInSpaces.stream().noneMatch(spaceSolver -> spaceSolver.getId() == jobSolver.getId()));

        return Stream.concat(filteredSolversInJob, solversInSpaces.stream()).collect(Collectors.toList());
    }

    /**
     * @param spaceId The id of the space to get solvers for
     * @return A list of all solvers belonging directly to the space, including their configurations
     * @author Tyler Jensen
     */
    public static List<Solver> getBySpaceDetailed(int spaceId) {
        final String methodName = "getBySpaceDetailed";
        Connection con = null;

        try {
            con = Common.getConnection();
            List<Solver> solvers = Solvers.getBySpace(spaceId);

            for (Solver s : solvers) {
                s.getConfigurations().addAll(Solvers.getConfigsForSolver(s.getId()));
            }

            return solvers;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(con);
        }
        return null;
    }

    /**
     * Gets a list of all the unique solvers in the space hierarchy rooted at the given space.
     *
     * @param spaceId The root space of the hierarchy in question
     * @param userId The ID of the user making the request. Used to filter which spaces the caller can see
     * @return A list of all the solvers associated with any space in the current hierarchy. Duplicates are filtered
     * out
     * by solver id
     * @author Eric Burns
     */
    public static List<Solver> getBySpaceHierarchy(int spaceId, int userId) {
        // final String methodName = "getBySpaceHierarchy";
        List<Solver> solvers = new ArrayList<>();
        solvers.addAll(Solvers.getBySpace(spaceId));
        List<Space> spaceIds = Spaces.getSubSpaceHierarchy(spaceId, userId);
        for (Space s : spaceIds) {
            solvers.addAll(Solvers.getBySpace(s.getId()));
        }
        List<Solver> filteredSolvers = new ArrayList<>();
        HashSet<Integer> ids = new HashSet<>();
        for (Solver solve : solvers) {
            if (!ids.contains(solve.getId())) {
                ids.add(solve.getId());
                filteredSolvers.add(solve);
            }
        }
        return filteredSolvers;
    }

    /**
     * Gets all configurations for the given solver
     *
     * @param solverId The solver id to get configurations for
     * @return A list of configurations that belong to the solver
     * @author Tyler Jensen
     */
    public static List<Configuration> getConfigsForSolver(int solverId) {
        final String methodName = "getConfigsForSolver";
        Connection con = null;
        ResultSet results = null;
        PreparedStatement ps = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetConfigsForSolver(?)");
            ps.setInt(1, solverId);
            results = ps.executeQuery();
            List<Configuration> configs = new LinkedList<>();

            while (results.next()) {
                Configuration c = new Configuration();
                c.setId(results.getInt("id"));
                c.setName(results.getString("name"));
                c.setSolverId(results.getInt("solver_id"));
                c.setDescription(results.getString("description"));
                configs.add(c);
            }

            return configs;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
            Common.safeClose(results);
        }
    }

    /**
     * Gets a particular Configuration on a connection (excludes deleted configs)
     *
     * @param con The connection to query with
     * @param configId The id of the configuration to retrieve
     * @return The configuration with the given id
     * @author Tyler Jensen
     */
    protected static Configuration getConfiguration(Connection con, int configId) {
        final String methodName = "getConfiguration";
        PreparedStatement ps = null;
        ResultSet results = null;

        try {
            ps = con.prepareStatement("SELECT * FROM starexec.GetConfiguration(?)");
            ps.setInt(1, configId);
            results = ps.executeQuery();
            if (results.next()) {
                Configuration c = new Configuration();
                c.setId(results.getInt("id"));
                c.setName(results.getString("name"));
                c.setSolverId(results.getInt("solver_id"));
                c.setDescription(results.getString("description"));
                Common.safeClose(results);
                return c;
            }
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(results);
            Common.safeClose(ps);
        }
        return null;
    }

    /**
     * Gets a particular Configuration on a connection (includes deleted configs)
     *
     * @param con The connection to query with
     * @param configId The id of the configuration to retrieve
     * @return The configuration with the given id
     * @author Tyler Jensen and Alexander Brown
     */
    protected static Configuration getConfigurationIncludeDeleted(Connection con, int configId) {
        final String methodName = "getConfigurationIncludeDeleted";
        PreparedStatement ps = null;
        ResultSet results = null;

        try {
            ps = con.prepareStatement("SELECT * FROM starexec.GetConfigurationIncludeDeleted(?)");
            ps.setInt(1, configId);
            results = ps.executeQuery();
            if (results.next()) {
                Configuration c = new Configuration();
                c.setId(results.getInt("id"));
                c.setName(results.getString("name"));
                c.setSolverId(results.getInt("solver_id"));
                c.setDescription(results.getString("description"));
                c.setDeleted(results.getBoolean("deleted"));
                Common.safeClose(results);
                return c;
            }
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(results);
            Common.safeClose(ps);
        }
        return null;
    }

    /**
     * @param jobId The job id to get conflict
     * @param stageId
     * @return
     * @throws SQLException
     */
    public static List<Benchmark> getConflictingBenchmarksInJobForStage(int jobId, int configId, int stageId)
            throws SQLException {
        final String methodName = "getConflictingBenchmarksInJobForStage";
        Connection con = null;
        PreparedStatement ps = null;
        ResultSet results = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetConflictingBenchmarksForConfigInJob(?, ?, ?)");
            ps.setInt(1, jobId);
            ps.setInt(2, configId);
            ps.setInt(3, stageId);
            results = ps.executeQuery();

            List<Benchmark> benchmarks = new ArrayList<>();
            while (results.next()) {
                benchmarks.add(Benchmarks.resultToBenchmark(results));
            }
            return benchmarks;
        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            throw new SQLException(e);
        } finally {
            Common.safeClose(results);
            Common.safeClose(ps);
            Common.safeClose(con);
        }
    }

    public static Integer getConflictsForConfigInJobWithStage(int jobId, int configId, int stageId)
            throws SQLException {
        final String methodName = "getConflictsForConfigInJobWithStage";
        Connection con = null;
        PreparedStatement ps = null;
        ResultSet results = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetConflictsForConfigInJob(?, ?, ?)");
            ps.setInt(1, jobId);
            ps.setInt(2, configId);
            ps.setInt(3, stageId);
            results = ps.executeQuery();

            if (results.next()) {
                return results.getInt("conflicting_benchmarks");
            }
            throw new SQLException("The database did not return a row for procedure GetConflictsForConfigInJob");
        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            throw new SQLException(e);
        } finally {
            Common.safeClose(results);
            Common.safeClose(ps);
            Common.safeClose(con);
        }
    }

    /**
     * Gets a particular Configuration (excludes deleted configs)
     *
     * @param configId The id of the configuration to retrieve
     * @return The configuration with the given id
     * @author Tyler Jensen
     */
    public static Configuration getConfiguration(int configId) {
        final String methodName = "getConfiguration";
        Connection con = null;
        try {
            con = Common.getConnection();
            return Solvers.getConfiguration(con, configId);
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        } finally {
            Common.safeClose(con);
        }
    }

    /**
     * Gets a particular Configuration (includes deleted configs)
     *
     * @param configId The id of the configuration to retrieve
     * @return The configuration with the given id
     * @author Tyler Jensen and Alexander Brown
     */
    public static Configuration getConfigurationIncludeDeleted(int configId) {
        final String methodName = "getConfigurationIncludeDeleted";
        Connection con = null;
        try {
            con = Common.getConnection();
            return Solvers.getConfigurationIncludeDeleted(con, configId);
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        } finally {
            Common.safeClose(con);
        }
    }

    /**
     * Gets the number of Solvers in a given space
     *
     * @param spaceId the id of the space to count the Solvers in
     * @return the number of Solvers
     * @author Todd Elvers
     */
    public static int getCountInSpace(int spaceId) {
        return getCountInSpace(spaceId, "");
    }

    /**
     * Gets the number of Solvers in a given space that match a given query
     *
     * @param spaceId the id of the space to count the Solvers in
     * @param query The query to match the solvers against
     * @return the number of Solvers
     * @author Eric Burns
     */
    public static int getCountInSpace(int spaceId, String query) {
        final String methodName = "getCountInSpace";
        Connection con = null;
        ResultSet results = null;
        PreparedStatement ps = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetSolverCountInSpaceWithQuery(?, ?)");
            ps.setInt(1, spaceId);
            ps.setString(2, query);
            results = ps.executeQuery();

            if (results.next()) {
                return results.getInt("solverCount");
            }
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
            Common.safeClose(results);
        }
        return 0;
    }

    /**
     * @param solverId
     * @return The given solver, even if it has been deleted. Null if the solver could not be found
     */
    public static Solver getIncludeDeleted(int solverId) {
        return get(solverId, true);
    }

    public static Solver getIncludeDeleted(Connection con, int solverId) {
        return get(con, solverId, true);
    }

    /**
     * Given a ResultSet currently pointing at a row containing a solver, returns the solver
     *
     * @param results
     * @return
     * @throws SQLException
     */
    private static Solver resultSetToSolver(ResultSet results) throws SQLException {
        return resultSetToSolver(results, "");
    }

    /**
     * @return a list of all solvers that reside in a public space
     * @author Benton McCune
     */
    public static List<Solver> getPublicSolvers() {
        final String methodName = "getPublicSolvers";
        Connection con = null;
        PreparedStatement ps = null;
        ResultSet results = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetPublicSolvers()");
            results = ps.executeQuery();
            List<Solver> solvers = new LinkedList<>();

            while (results.next()) {
                Solver s = resultSetToSolver(results);
                solvers.add(s);
            }
            return solvers;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
            Common.safeClose(results);
        }
    }

    /**
     * @param userId
     * @return The number of recycled solvers owned by the given user
     */
    public static int getRecycledSolverCountByUser(int userId) {
        return getRecycledSolverCountByUser(userId, "");
    }

    /**
     * Gets the number of recycled solvers a user has that match the given query
     *
     * @param userId The ID of the user in question
     * @param query The string query to match on
     * @return The number of solvers, or -1 on failure
     * @author Eric Burns
     */
    public static int getRecycledSolverCountByUser(int userId, String query) {
        final String methodName = "getRecycledSolverCountByUser";
        Connection con = null;
        ResultSet results = null;
        PreparedStatement ps = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetRecycledSolverCountByUser(?, ?)");
            ps.setInt(1, userId);
            ps.setString(2, query);
            results = ps.executeQuery();
            if (results.next()) {
                return results.getInt("solverCount");
            }
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(con);
            Common.safeClose(results);
            Common.safeClose(ps);
        }
        return -1;
    }

    /**
     * @param con The connection to make the query on
     * @param configId The id of the configuration to retrieve the owning solver for
     * @return A solver object representing the solver that contains the given configuration, or null if the solver
     * does
     * not exist
     * @author Tyler Jensen
     */
    protected static Solver getSolverByConfig(Connection con, int configId, boolean includeDeleted) {
        // final String methodName = "getSolverByConfig";
        Configuration c = Solvers.getConfiguration(con, configId);
        if (c == null) {
            log.debug("getSolverByConfig called with configId = " + configId + " but config was null");
            return null;
        }
        Solver s;
        if (includeDeleted) {
            s = Solvers.getIncludeDeleted(con, c.getSolverId());
        } else {
            s = Solvers.get(con, c.getSolverId(), false);
        }
        if (s == null) {
            return null;
        }
        s.setMostRecentUpdate(Solvers.getMostRecentTimestamp(con, s.getId()));
        s.addConfiguration(c);
        return s;
    }

    /**
     * @param configId The id of the configuration to retrieve the owning solver for
     * @param includeDeleted Whether to include deleted solvers (deleted flag is true)
     * @return A solver object representing the solver that contains the given configuration
     * @author Tyler Jensen
     */
    public static Solver getSolverByConfig(int configId, boolean includeDeleted) {
        final String methodName = "getSolverByConfig";
        Connection con = null;

        try {
            con = Common.getConnection();
            return Solvers.getSolverByConfig(con, configId, includeDeleted);
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(con);
        }

        return null;
    }

    /**
     * Get the total count of the solvers belong to a specific user
     *
     * @param userId Id of the user we are looking for
     * @return The count of the solvers
     * @author Wyatt Kaiser
     */
    public static int getSolverCountByUser(int userId) {
        final String methodName = "getSolverCountByUser";
        Connection con = null;
        ResultSet results = null;
        PreparedStatement ps = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetSolverCountByUser(?)");
            ps.setInt(1, userId);
            results = ps.executeQuery();

            if (results.next()) {
                return results.getInt("solverCount");
            }
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
            Common.safeClose(results);
        }

        return 0;
    }

    /**
     * Get the total count of the solvers belong to a specific user
     *
     * @param userId Id of the user we are looking for
     * @param query The search query that solvers must match to be returned. Considers solver name and description
     * @return The count of the solvers
     * @author Wyatt Kaiser
     */
    public static int getSolverCountByUser(int userId, String query) {
        final String methodName = "getSolverCountByUser";
        Connection con = null;
        ResultSet results = null;
        PreparedStatement ps = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetSolverCountByUserWithQuery(?, ?)");
            ps.setInt(1, userId);
            ps.setString(2, query);
            results = ps.executeQuery();

            if (results.next()) {
                return results.getInt("solverCount");
            }
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
            Common.safeClose(results);
        }
        return 0;
    }

    /**
     * Get next page of the solvers belong to a specific user
     *
     * @param query A DataTablesQuery object containing the parameters for the search
     * @param userId Id of the user we are looking for
     * @param recycled Whether to include recycled solvers
     * @return a list of Solvers belong to the user
     * @author Wyatt Kaiser + Eric Burns
     */
    public static List<Solver> getSolversByUserForNextPage(DataTablesQuery query, int userId, boolean recycled) {
        final String methodName = "getSolversByUserForNextPage";
        Connection con = null;
        ResultSet results = null;
        NamedParameterStatement procedure = null;
        try {
            con = Common.getConnection();
            PaginationQueryBuilder builder = new PaginationQueryBuilder(
                    PaginationQueries.GET_SOLVERS_BY_USER_QUERY, getSolverOrderColumn(query.getSortColumn()), query);
            procedure = new NamedParameterStatement(con, builder.getSQL());

            procedure.setInt("userId", userId);
            procedure.setString("query", query.getSearchQuery());
            procedure.setBoolean("recycled", recycled);

            results = procedure.executeQuery();
            List<Solver> solvers = new LinkedList<>();

            // Only get the necessary information to display this solver
            // in a row in a DataTable object, nothing more.
            while (results.next()) {
                Solver s = new Solver();
                s.setId(results.getInt("id"));
                s.setName(results.getString("name"));
                if (results.getBoolean("deleted")) {
                    s.setName(s.getName() + " (deleted)");
                }
                s.setDeleted(results.getBoolean("deleted"));
                s.setRecycled(results.getBoolean("recycled"));
                s.setUserId(results.getInt("user_id"));
                s.setDescription(results.getString("description"));
                s.setType(ExecutableType.valueOf(results.getInt("executable_type")));
                solvers.add(s);
            }

            return solvers;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        } finally {
            Common.safeClose(con);
            Common.safeClose(procedure);
            Common.safeClose(results);
        }
    }

    private static String getSolverOrderColumn(int orderIndex) {
        switch (orderIndex) {
            case 0:
                return "name";
            case 1:
                return "description";
            case 2:
                return "type_name";
            default:
                return "name";
        }
    }

    /**
     * Returns the solvers needed to populate the DataTables page of solvers on the space explorer
     *
     * @param query A DataTablesQuery object
     * @param spaceId The ID of the space to get solvers for
     * @return A list of solvers, or null on error
     */
    public static List<Solver> getSolversForNextPage(DataTablesQuery query, int spaceId) {
        final String methodName = "getSolversForNextPage";
        Connection con = null;
        ResultSet results = null;
        NamedParameterStatement procedure = null;
        try {
            con = Common.getConnection();
            PaginationQueryBuilder builder = new PaginationQueryBuilder(
                    PaginationQueries.GET_SOLVERS_IN_SPACE_QUERY, getSolverOrderColumn(query.getSortColumn()), query);

            procedure = new NamedParameterStatement(con, builder.getSQL());

            procedure.setInt("spaceId", spaceId);
            procedure.setString("query", query.getSearchQuery());

            results = procedure.executeQuery();
            List<Solver> solvers = new LinkedList<>();

            // Only get the necessary information to display this solver
            // in a row in a DataTable object, nothing more.
            while (results.next()) {
                Solver s = new Solver();
                s.setId(results.getInt("id"));
                s.setName(results.getString("name"));
                if (results.getBoolean("deleted")) {
                    s.setName(s.getName() + " (deleted)");
                } else if (results.getBoolean("recycled")) {
                    s.setName(s.getName() + " (in trash)");
                }
                s.setDeleted(results.getBoolean("deleted"));
                s.setRecycled(results.getBoolean("recycled"));
                s.setUserId(results.getInt("user_id"));
                s.setDescription(results.getString("description"));
                s.setType(ExecutableType.valueOf(results.getInt("executable_type")));
                solvers.add(s);
            }

            return solvers;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        } finally {
            Common.safeClose(con);
            Common.safeClose(procedure);
            Common.safeClose(results);
        }
    }

    /**
     * @param solverId The id of the solver to retrieve
     * @param configId The id of the configuration to include with the solver
     * @return The solver with the given configuration
     * @author Tyler Jensen
     */
    public static Solver getWithConfig(int solverId, int configId) {
        final String methodName = "getWithConfig";
        Solver s = Solvers.get(solverId);
        Configuration c = Solvers.getConfiguration(configId);
        if (s == null) {
            log.warn(methodName, "Solver not found: " + solverId);
        } else if (c == null) {
            log.warn(methodName, "Configuration not found: " + configId);
        } else if (s.getId() != c.getSolverId()) {
            String message =
                    String.format("Configuration '%s' does not belong to Solver '%s'", c.getName(), s.getName());
            log.warn(methodName, message, new Throwable());
        } else {
            // Make sure this configuration actually belongs to the solver, and add it if it does
            s.addConfiguration(c);
        }
        return s;
    }

    /**
     * This takes in a list of configuration ids and matches them up with the solvers they go with, returning one
     * solver
     * object for each configuration.
     *
     * @param configIds A list of configurations, where each one is retrieved along with the solvers in the given
     * order.
     * @return A list of solvers, where each one ownsconfiguration as specified in the configIds list
     * @author Tyler Jensen & Skylar Stark
     */
    public static List<Solver> getWithConfig(List<Integer> configIds) {
        final String methodName = "getWithConfig";
        try {
            List<Solver> solvers = new LinkedList<>();
            for (int cid : configIds) {
                Solver s = Solvers.getByConfigId(cid);
                if (s != null) {
                    solvers.add(s);
                }
            }
            return solvers;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        }
    }

    public static boolean isPublic(Connection con, int solverId) {
        final String methodName = "isPublic";
        ResultSet results = null;
        PreparedStatement ps = null;
        try {
            ps = con.prepareStatement("SELECT * FROM starexec.IsSolverPublic(?)");
            ps.setInt(1, solverId);
            results = ps.executeQuery();

            boolean publicSpace = false;
            if (results.next()) {
                publicSpace = (results.getInt("solverPublic") > 0);
            }
            if (publicSpace) {
                return true;
            }

            Common.safeClose(results);
            Common.safeClose(ps);
            // if the solver is in no public spaces, check to see if it is the default solver for some community
            ps = con.prepareStatement("SELECT * FROM starexec.IsSolverACommunityDefault(?)");
            ps.setInt(1, solverId);
            results = ps.executeQuery();
            if (results.next()) {
                return (results.getInt("solverDefault") > 0);
            }
        } catch (Exception e) {
            log.error(methodName, "Caught Exception.", e);
        } finally {
            Common.safeClose(results);
            Common.safeClose(ps);
        }
        return false;
    }

    /**
     * A solver is public if it is in any public space or if it is the default solver for a community
     *
     * @param solverId
     * @return True on success and false otherwise
     */
    public static boolean isPublic(int solverId) {
        final String methodName = "isPublic";
        Connection con = null;
        try {
            con = Common.getConnection();
            return isPublic(con, solverId);
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return false;
        } finally {
            Common.safeClose(con);
        }
    }

    /**
     * Returns whether a solver with the given ID is present in the database and marked "deleted"
     *
     * @param con The open connection to make the query on
     * @param solverId The ID of the solver in question
     * @return True if the solver has been deleted, false otherwise (includes the possibility of an error)
     */
    protected static boolean isSolverDeleted(Connection con, int solverId) {
        final String methodName = "isSolverDeleted";
        PreparedStatement ps = null;
        ResultSet results = null;
        try {
            ps = con.prepareStatement("SELECT * FROM starexec.IsSolverDeleted(?)");
            ps.setInt(1, solverId);
            results = ps.executeQuery();
            boolean deleted = false;
            if (results.next()) {
                deleted = results.getBoolean("solverDeleted");
            }
            return deleted;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return false;
        } finally {
            Common.safeClose(ps);
            Common.safeClose(results);
        }
    }

    /**
     * Determines whether the solver with the given ID exists in the database with the column "deleted" set to true
     *
     * @param solverId The ID of the solver in question
     * @return True if the solver exists in the database and has the deleted flag set to true
     */
    public static boolean isSolverDeleted(int solverId) {
        final String methodName = "isSolverDeleted";
        Connection con = null;
        try {
            con = Common.getConnection();
            return isSolverDeleted(con, solverId);
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return false;
        } finally {
            Common.safeClose(con);
        }
    }

    /**
     * Returns whether a solver with the given ID is present in the database with the "recycled" column set to true
     *
     * @param solverId The ID of the solver to check
     * @return True if the solver exists in the database with the "recycled" column set to true, and false otherwise
     * @author Eric Burns
     */
    protected static boolean isSolverRecycled(Connection con, int solverId) {
        final String methodName = "isSolverRecycled";
        PreparedStatement ps = null;
        ResultSet results = null;

        try {
            ps = con.prepareStatement("SELECT * FROM starexec.IsSolverRecycled(?)");
            ps.setInt(1, solverId);
            results = ps.executeQuery();
            boolean deleted = false;
            if (results.next()) {
                deleted = results.getBoolean("recycled");
            }
            return deleted;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return false;
        } finally {
            Common.safeClose(ps);
            Common.safeClose(results);
        }
    }

    /**
     * Returns whether a solver with the given ID is present in the database with the "recycled" column set to true
     *
     * @param solverId The ID of the solver to check
     * @return True if the solver exists in the database with the "recycled" column set to true, and false otherwise
     * @author Eric Burns
     */
    public static boolean isSolverRecycled(int solverId) {
        final String methodName = "isSolverRecycled";
        Connection con = null;
        try {
            con = Common.getConnection();
            return isSolverRecycled(con, solverId);
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return false;
        } finally {
            Common.safeClose(con);
        }
    }

    /**
     * Sets the "recycled" flag in the database to true. Indicates the user has moved the solver to the recycle bin,
     * from which in can be deleted
     *
     * @param id the id of the solver to recycled
     * @return True if the operation was a success, false otherwise
     * @author Eric Burns
     */
    public static boolean recycle(int id) {
        return setRecycledState(id, true);
    }

    /**
     * Given a list of solvers and a user ID, recycles all of the solvers in the list that the user owns
     *
     * @param solvers
     * @param userId
     * @return True on success and false otherwise
     */
    public static boolean recycleSolversOwnedByUser(Collection<Solver> solvers, int userId) {
        boolean success = true;
        for (Solver s : solvers) {
            if (s.getUserId() == userId) {
                success = success && Solvers.recycle(s.getId());
            }
        }
        return success;
    }

    /**
     * Sets the "recycled" flag in the database to false. Indicates the user has removed the solver from the recycle
     * bin
     *
     * @param id the id of the solver to be removed from the recycle bin
     * @return True if the operation was a success, false otherwise
     * @author Eric Burns
     */
    public static boolean restore(int id) {
        return setRecycledState(id, false);
    }

    /**
     * Restores all solvers a user has that have been recycled to normal
     *
     * @param userId The userId in question
     * @return True on success, false otherwise
     * @author Eric Burns
     */
    public static boolean restoreRecycledSolvers(int userId) {
        final String methodName = "restoreRecycledSolvers";
        Connection con = null;
        PreparedStatement ps = null;
        ResultSet results = null;
        try {
            con = Common.getConnection();

            Common.safeClose(ps);
            ps = con.prepareStatement("SELECT * FROM starexec.GetRecycledSolverIds(?)");
            ps.setInt(1, userId);
            results = ps.executeQuery();
            while (results.next()) {
                Solvers.restore(results.getInt("id"));
            }
            return true;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return false;
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
            Common.safeClose(results);
        }
    }

    public static List<Triple<Solver, Configuration, String>> getSolverConfigResultsForBenchmarkInJob(
            int jobId, int benchId, int stageNum) throws SQLException {
        final String methodName = "getSolverConfigResultsForBenchmarkInJob";
        Connection con = null;
        PreparedStatement ps = null;
        ResultSet results = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetSolverConfigResultsForBenchmarkInJob(?, ?, ?)");
            ps.setInt(1, jobId);
            ps.setInt(2, benchId);
            ps.setInt(3, stageNum);
            results = ps.executeQuery();

            List<Triple<Solver, Configuration, String>> solverConfigResult = new ArrayList<>();
            while (results.next()) {
                Solver solver = resultSetToSolver(results, "s");
                Configuration configuration = resultSetToConfiguration(results, "c");
                String starexecResult = results.getString("attr_value");
                solverConfigResult.add(new ImmutableTriple<>(solver, configuration, starexecResult));
            }
            return solverConfigResult;
        } catch (SQLException e) {
            throw e;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            throw new SQLException(e);
        } finally {
            Common.safeClose(results);
            Common.safeClose(ps);
            Common.safeClose(con);
        }
    }

    private static String transformPrefix(String prefix) {
        // first format the prefix so it is either empty OR is the prefix plus a period
        if (prefix != null && !prefix.isEmpty()) {
            return prefix + ".";
        }
        return "";
    }

    /**
     * Given a ResultSet containing solver info, returns a Solver object representing  that info
     *
     * @param results The resultset pointed at the row with solver information
     * @param prefix If there is an "AS <name>" clause in the SQL query that gave this resultset, prefix should be
     * <name>
     * @return A Solver object
     * @throws SQLException
     */
    protected static Solver resultSetToSolver(ResultSet results, String prefix) throws SQLException {
        Solver s = new Solver();

        prefix = transformPrefix(prefix);

        Integer id = ResultSetUtils.getInt(results, prefix + "id", "id");
        if (id == null) {
            throw new SQLException("Solver id column is null in result set");
        }
        s.setId(id);

        Integer userId = ResultSetUtils.getInt(results, prefix + "user_id", "user_id");
        if (userId == null) {
            throw new SQLException("Solver user_id column is null in result set");
        }
        s.setUserId(userId);

        s.setName(ResultSetUtils.getString(results, prefix + "name", "name"));
        s.setUploadDate(ResultSetUtils.getTimestamp(results, prefix + "uploaded", "uploaded"));
        s.setPath(ResultSetUtils.getString(results, prefix + "path", "path"));
        s.setDescription(ResultSetUtils.getString(results, prefix + "description", "description"));

        Boolean downloadable = ResultSetUtils.getBoolean(results, prefix + "downloadable", "downloadable");
        s.setDownloadable(Boolean.TRUE.equals(downloadable));

        Long diskSize = ResultSetUtils.getLong(results, prefix + "disk_size", "disk_size");
        s.setDiskSize(diskSize == null ? 0L : diskSize);

        Integer execType = ResultSetUtils.getInt(results, "executable_type");
        s.setType(ExecutableType.valueOf(execType == null ? 0 : execType));

        Boolean recycled = ResultSetUtils.getBoolean(results, "recycled");
        s.setRecycled(Boolean.TRUE.equals(recycled));

        Boolean deleted = ResultSetUtils.getBoolean(results, "deleted");
        s.setDeleted(Boolean.TRUE.equals(deleted));

        SolverBuildStatus status = new SolverBuildStatus();
        Integer buildStatus = ResultSetUtils.getInt(results, prefix + "build_status", "build_status");
        status.setCode(buildStatus == null ? 0 : buildStatus);
        s.setBuildStatus(status);

        return s;
    }

    public static Configuration resultSetToConfiguration(ResultSet results, String prefix) throws SQLException {
        prefix = transformPrefix(prefix);
        Configuration config = new Configuration();

        Integer id = ResultSetUtils.getInt(results, prefix + "id", "id");
        if (id == null) {
            throw new SQLException("Configuration id column is null in result set");
        }
        config.setId(id);

        config.setDescription(ResultSetUtils.getString(results, prefix + "description", "description"));
        config.setName(ResultSetUtils.getString(results, prefix + "name", "name"));

        Integer solverId = ResultSetUtils.getInt(results, prefix + "solver_id", "solver_id");
        if (solverId == null) {
            throw new SQLException("Configuration solver_id column is null in result set");
        }
        config.setSolverId(solverId);

        return config;
    }

    /**
     * Sets every file in a hierarchy to be executable
     *
     * @param rootDir the directory that we wish to have executable files in
     */
    public static void setHierarchyExecutable(File rootDir) {
        for (File f : rootDir.listFiles()) {
            f.setExecutable(true, false);
            if (f.isDirectory()) {
                setHierarchyExecutable(f);
            }
        }
    }

    /** Deletes the committed recycled selection, retaining referenced storage and unsettled charges. */
    public static boolean setRecycledSolversToDeleted(int userId) {
        try {
            List<SolverDeletion> requests = Common.inTransaction(connection -> requestSolverDeletions(
                    connection, "SELECT * FROM starexec.request_recycled_solver_deletions(?)", userId));
            return finishSolverDeletions(requests);
        } catch (Exception e) {
            log.error("setRecycledSolversToDeleted", "Recycled solver deletion failed", e);
            return false;
        }
    }

    /**
     * Sets the "recycled" flag in the database to the given value.
     *
     * @param id the id of the solver to recycled or restored
     * @param state The value to assign to the recycled field
     * @return True if the operation was a success, false otherwise
     * @author Eric Burns
     */
    public static boolean setRecycledState(int id, boolean state) {
        final String methodName = "setRecycledState";
        Connection con = null;
        PreparedStatement ps = null;

        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT starexec.SetSolverRecycledValue(?, ?)");
            ps.setInt(1, id);
            ps.setBoolean(2, state);
            ps.execute();
            return true;
        } catch (SQLException e) {
            if ("P0002".equals(e.getSQLState())) {
                log.warn("Solver " + id + " not found");
            } else {
                log.error(methodName, e.getMessage(), e);
            }
            return false;
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
        }
    }

    /**
     * Updates a configuration name, description and file contents
     *
     * @param configId the id of the configuration to update
     * @param name the new name to update the configuration with (this will also affect the filename on disk)
     * @param description the new description to update the configuration with
     * @return true iff the configuration file is successfully updated, false otherwise
     * @author Todd Elvers
     */
    public static boolean updateConfigDetails(int configId, String name, String description)
            throws StarExecDatabaseException {
        final String methodName = "updateConfigDetails";
        Connection con = null;
        PreparedStatement ps = null;
        try {

            // Try and update the configuration file's name and/or contents
            if (Solvers.updateConfigFile(configId, name)) {

                // If the physical configuration file was successfully renamed, update the database too
                con = Common.getConnection();
                ps = con.prepareStatement("SELECT starexec.UpdateConfigurationDetails(?, ?, ?, ?)");
                ps.setInt(1, configId);
                ps.setString(2, name);
                ps.setString(3, description);
                ps.setTimestamp(4, new Timestamp(System.currentTimeMillis()));
                Common.executeAndDrain(ps);

                log.info(String.format("Configuration [%s] has been successfully updated.", name));
                return true;
            }
        } catch (PSQLException e) {
            if ("P0002".equals(e.getSQLState())) {
                throw new StarExecDatabaseException("Configuration not found: " + configId, e);
            }
            String message = String.format("Configuration [%s] failed to update properly.", name);
            log.error(methodName, message, e);
        } catch (Exception e) {
            String message = String.format("Configuration [%s] failed to update properly.", name);
            log.error(methodName, message, e);
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
        }
        return false;
    }

    /**
     * Updates a configuration file's contents and/or filename
     *
     * @param configId the id of the configuration whose file is to be updated
     * @param newConfigName the new configuration filename
     * @return true iff the configuration file was successfully updated, false otherwise
     * @author Todd Elvers
     */
    public static boolean updateConfigFile(int configId, String newConfigName) {
        final String methodName = "updateConfigFile";
        try {
            if (configId < 0 || Util.isNullOrEmpty(newConfigName)) {
                log.warn("The configuration file parameters to update with are invalid.");
                return false;
            }

            Solver s = Solvers.getSolverByConfig(configId, false);
            Configuration config = Solvers.getConfiguration(configId);
            boolean isConfigNameUnchanged = true;

            // Build path to old configuration file (should exist)
            File oldConfig = new File(Util.getSolverConfigPath(s.getPath(), config.getName()));

            // Build path to new configuration file (should not yet exist)
            File newConfig = new File(Util.getSolverConfigPath(s.getPath(), newConfigName));

            // If the old config and new config names are NOT the same, ensure the file pointed to by
            // the new config does not already exist on disk
            if (!oldConfig.getName().equals(newConfig.getName())) {
                isConfigNameUnchanged = false;
                if (newConfig.exists()) {
                    return false;
                }
            }

            // Rename the file if necessary
            if (!isConfigNameUnchanged) {
                FileUtils.moveFile(oldConfig, newConfig);
            }
            return true;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return false;
        }
    }

    /**
     * Updates the details of a solver
     *
     * @param id the id of the solver to update
     * @param name the new name to apply to the solver
     * @param description the new description to apply to the solver
     * @param isDownloadable boolean indicating whether or not this solver is downloadable
     * @return True if the operation was a success, false otherwise
     * @author Todd Elvers
     */
    public static boolean updateDetails(int id, String name, String description, boolean isDownloadable)
            throws StarExecDatabaseException {
        final String methodName = "updateDetails";
        Connection con = null;
        PreparedStatement ps = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT starexec.UpdateSolverDetails(?, ?, ?, ?)");
            ps.setInt(1, id);
            ps.setString(2, name);
            ps.setString(3, description);
            ps.setBoolean(4, isDownloadable);

            Common.executeAndDrain(ps);
            log.debug(String.format("Solver [id=%d] was successfully updated.", id));

            return true;
        } catch (PSQLException e) {
            if ("P0002".equals(e.getSQLState())) {
                throw new StarExecDatabaseException("Solver not found: " + id, e);
            }
            String message = String.format("Solver [id=%d] failed to be updated.", id);
            log.error(methodName, message, e);
            return false;
        } catch (Exception e) {
            String message = String.format("Solver [id=%d] failed to be updated.", id);
            log.error(methodName, message, e);
            return false;
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
        }
    }

    /**
     * Updates a solver's disk_size attribute on an existing transaction
     *
     * @param con the database transaction to use while updating the solver's disk size
     * @param s the solver object containing the new disk size to set
     * @author Todd Elvers
     */
    private static void updateSolverDiskSize(Connection con, Solver s) throws StarExecDatabaseException {
        final String methodName = "updateSolverDiskSize";
        PreparedStatement ps = null;
        try {
            // Get the size of the solver's directory
            File solverDir = new File(s.getPath());
            s.setDiskSize(FileUtils.sizeOfDirectory(solverDir));

            // Update the database to reflect the solver's directory size
            ps = con.prepareStatement("SELECT starexec.UpdateSolverDiskSize(?, ?)");
            ps.setInt(1, s.getId());
            ps.setLong(2, s.getDiskSize());

            Common.executeAndDrain(ps);
        } catch (PSQLException e) {
            if ("P0002".equals(e.getSQLState())) {
                throw new StarExecDatabaseException("Solver not found: " + s.getId(), e);
            }
            log.error(methodName, e.getMessage(), e);
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(ps);
        }
    }

    /**
     * Updates a solver's disk_size attribute
     *
     * @param solver the solver object containing the new disk size to set
     * @return true iff the solver's size was successfully updated, false otherwise
     * @author Todd Elvers
     */
    public static boolean updateSolverDiskSize(Solver solver) throws StarExecDatabaseException {
        final String methodName = "updateSolverDiskSize";
        Connection con = null;
        try {
            con = Common.getConnection();
            Solvers.updateSolverDiskSize(con, solver);
            log.info(String.format(
                    "Configuration's parent solver '%s' has had its disk size successfully updated.",
                    solver.getName()));
            return true;
        } catch (Exception e) {
            String message = String.format(
                    "Configuration's parent solver '%s' has failed to have its disk size updated.", solver.getName());
            log.error(methodName, message, e);
            return false;
        } finally {
            Common.safeClose(con);
        }
    }

    /**
     * Gets the timestamp of the configuration associated with this solver that was added or updated the most recently
     *
     * @param solverId The ID of the solver in question
     * @param con An open connection to make the call on
     * @return The timestamp as a string, or null on failure
     * @author Eric Burns
     */
    public static String getMostRecentTimestamp(Connection con, int solverId) {
        final String methodName = "getMostRecentTimestamp";
        PreparedStatement ps = null;
        ResultSet results = null;
        try {
            ps = con.prepareStatement("SELECT * FROM starexec.GetMaxConfigTimestamp(?)");
            ps.setInt(1, solverId);
            results = ps.executeQuery();
            if (results.next()) {
                Timestamp t = (results.getTimestamp("recent"));
                // timestamp doesn't like SQL's default string of zeroes, so if that is present
                // we get a null value
                if (t == null) {
                    return "0000-00-00";
                }
                return t.toString();
            }
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(ps);
            Common.safeClose(results);
        }
        return null;
    }

    /**
     * Returns the path on disk to where a new solver should be stored
     *
     * @param userId
     * @param solverName
     * @return The absolute path as a string
     */
    public static String getDefaultSolverPath(int userId, String solverName) {
        File uniqueDir = new File(R.getSolverPath(), "" + userId);
        uniqueDir = new File(uniqueDir, solverName);
        uniqueDir = new File(uniqueDir, Util.pathDate());
        return uniqueDir.getAbsolutePath();
    }

    /**
     * Gets the file where build information is stored
     *
     * @param solverId
     * @return The File object, or null if one cannot be found
     */
    public static File getSolverBuildOutput(int solverId) {
        final String methodName = "getSolverBuildOutput";
        try {
            File buildFile = new File(R.getSolverBuildOutputDir(), "" + solverId);
            buildFile = new File(buildFile, R.SOLVER_BUILD_OUTPUT);
            return buildFile;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        }
    }

    /** Reads the explicitly applied log; cleanup continues to use the legacy file locator. */
    public static Optional<String> readSolverBuildLog(int solverId, int userId) throws SQLException {
        boolean admin = GeneralSecurity.hasAdminReadPrivileges(userId);
        return Common.inTransaction(connection -> {
            String sql = "SELECT s.path,s.build_status,s.user_id,s.build_output_artifact_id,"
                    + "a.solver_id,a.origin_owner_id,a.state,a.source_path,a.storage_root,a.artifact_path,a.execution_token,"
                    + "a.manifest_payload,a.manifest_sha256,a.byte_size,"
                    + "EXISTS(SELECT 1 FROM starexec.job_pairs p JOIN starexec.job_pair_attempts t ON t.pair_id=p.id"
                    + " WHERE p.id=a.origin_pair_id AND p.status_code=21 AND t.current_attempt_no=a.attempt_no"
                    + " AND a.execution_stopped_at IS NOT NULL AND a.execution_stop_receipt_payload IS NOT NULL"
                    + " AND a.execution_stop_receipt_payload::jsonb #> '{facts,disposition}' IS NULL"
                    + " AND starexec.solver_build_stop_receipt_matches(a.execution_stop_receipt_payload,"
                    + "a.execution_stop_receipt_sha256,a.id,a.origin_pair_id,a.attempt_no,a.engine_identity)) AS cancelled_logs,"
                    + "EXISTS(SELECT 1 FROM starexec.solver_build_artifacts m"
                    + " WHERE m.origin_solver_id=s.id AND m.execution_token IS NOT NULL) AS managed"
                    + " FROM starexec.solvers s LEFT JOIN starexec.solver_build_artifacts a ON a.id=s.build_output_artifact_id"
                    + " WHERE s.id=? AND s.deleted IS NOT TRUE AND s.recycled IS NOT TRUE AND (s.user_id=? OR ?) FOR SHARE OF s";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, solverId);
                statement.setInt(2, userId);
                statement.setBoolean(3, admin);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) return Optional.empty();
                    if (result.getObject("build_output_artifact_id") == null) {
                        if (result.getBoolean("managed"))
                            throw new IOException("Managed build output has not been applied");
                        return readLegacyBuildLog(solverId);
                    }
                    String state = result.getString("state");
                    String path = result.getString("path");
                    Integer status = (Integer) result.getObject("build_status");
                    String storage = result.getString("storage_root");
                    if (result.getInt("solver_id") != solverId
                            || result.getInt("origin_owner_id") != result.getInt("user_id")) {
                        throw new IOException("Applied build output owner differs from its solver");
                    }
                    if (result.getObject("execution_token") == null) {
                        String source = result.getString("source_path");
                        if (!"REJECTED".equals(state)
                                || storage != null
                                || result.getString("manifest_payload") != null
                                || !(Integer.valueOf(3).equals(status) && path.equals(source)
                                        || Integer.valueOf(2).equals(status)
                                                && source != null
                                                && source.length() > 4
                                                && source.endsWith("_src")
                                                && path.equals(source.substring(0, source.length() - 4)))) {
                            throw new IOException("Applied legacy output identity differs from its solver");
                        }
                        return readLegacyBuildLog(solverId);
                    }
                    if (!("PUBLISHED".equals(state)
                                            && Integer.valueOf(2).equals(status)
                                            && path.equals(result.getString("artifact_path"))
                                    || "REJECTED".equals(state)
                                            && (Integer.valueOf(3).equals(status)
                                                    || Integer.valueOf(0).equals(status)
                                                            && result.getBoolean("cancelled_logs"))
                                            && path.equals(result.getString("source_path")))
                            || storage == null
                            || !Path.of(storage).resolve("solver").toString().equals(result.getString("artifact_path"))
                            || result.getObject("byte_size") == null) {
                        throw new IOException("Applied build output identity differs from its solver");
                    }
                    return SolverArtifactTree.readLog(
                            Path.of(storage),
                            result.getString("manifest_payload"),
                            result.getString("manifest_sha256"),
                            result.getLong("byte_size"));
                }
            }
        });
    }

    private static Optional<String> readLegacyBuildLog(int solverId) throws IOException {
        File legacy = getSolverBuildOutput(solverId);
        return legacy != null && legacy.exists()
                ? Optional.of(FileUtils.readFileToString(legacy, StandardCharsets.UTF_8))
                : Optional.empty();
    }

    /** Resolves original source for an already authorized snapshot, refusing a changed asset identity. */
    public static Optional<File> findSolverSource(Solver snapshot) throws SQLException {
        if (snapshot == null || snapshot.getPath() == null) return Optional.empty();
        String sql = "SELECT s.build_source_path,a.source_path AS artifact_source FROM starexec.solvers s"
                + " LEFT JOIN starexec.solver_build_artifacts a ON a.solver_id=s.id"
                + " AND a.state='PUBLISHED' AND a.artifact_path=s.path"
                + " WHERE s.id=? AND s.user_id=? AND s.path=? AND s.deleted IS NOT TRUE";
        try (Connection connection = Common.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, snapshot.getId());
            statement.setInt(2, snapshot.getUserId());
            statement.setString(3, snapshot.getPath());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                String hint = result.getString("build_source_path");
                String recorded = result.getString("artifact_source");
                if (hint != null && recorded != null && !hint.equals(recorded)) {
                    throw new SQLException("Solver source metadata disagrees with its published artifact");
                }
                String source = hint != null ? hint : recorded;
                if (source == null)
                    source = snapshot.getPath().endsWith("_src") ? snapshot.getPath() : snapshot.getPath() + "_src";
                try {
                    Path path = Path.of(source);
                    if (!path.isAbsolute() || path.getParent() == null || !path.equals(path.normalize())) {
                        throw new SQLException("Solver source must be an absolute normalized non-root directory");
                    }
                    return Optional.of(path.toFile());
                } catch (java.nio.file.InvalidPathException invalid) {
                    throw new SQLException("Invalid solver source path", invalid);
                }
            }
        }
    }

    /**
     * Gets the ID of every orphaned solver the given user owns
     *
     * @param userId
     * @return A list of IDs of solvers that are not in any spaces and are owned by the given user
     */
    public static List<Integer> getOrphanedSolvers(int userId) {
        final String methodName = "getOrphanedSolvers";
        Connection con = null;
        PreparedStatement ps = null;
        ResultSet results = null;
        List<Integer> ids = new ArrayList<>();
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("SELECT * FROM starexec.GetOrphanedSolverIds(?)");
            ps.setInt(1, userId);
            results = ps.executeQuery();
            while (results.next()) {
                ids.add(results.getInt("id"));
            }
            return ids;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return null;
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
            Common.safeClose(results);
        }
    }

    /**
     * Recycles all of the solvers a user has that are not in any spaces
     *
     * @param userId The ID of the user who will have their solvers recycled
     * @return True on success and false otherwise
     */
    public static boolean recycleOrphanedSolvers(int userId) {
        final String methodName = "recycleOrphanedSolvers";
        List<Integer> ids = getOrphanedSolvers(userId);

        // now that we have all the orphaned ids, we can recycle them
        try {
            boolean success = true;
            for (Integer id : ids) {
                success = success && Solvers.recycle(id);
            }
            return success;
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
            return false;
        }
    }

    /**
     * Filters a list of solvers using the given search query.
     *
     * @param solvers The list of solvers to filter
     * @param searchQuery Query for the solvers. Not case sensitive
     * @return A subset of the given solvers where, for every solver returned, either the name or the description
     * includes the search query.
     */
    protected static List<Solver> filterSolvers(List<Solver> solvers, String searchQuery) {
        // final String methodName = "filterSolvers";
        // no filtering is necessary if there's no query
        if (Util.isNullOrEmpty(searchQuery)) {
            return solvers;
        }
        searchQuery = searchQuery.toLowerCase();
        List<Solver> filteredSolvers = new ArrayList<>();
        for (Solver s : solvers) {
            try {
                if (s.getName().toLowerCase().contains(searchQuery)
                        || s.getDescription().toLowerCase().contains(searchQuery)) {
                    filteredSolvers.add(s);
                }
            } catch (Exception e) {
                log.warn("filtering solvers had an exception for solver id= " + s.getId());
            }
        }
        return filteredSolvers;
    }

    /**
     * Returns the Solvers needed to populate a DataTables page for a given user. Solvers include all solvers the user
     * can see
     *
     * @param query DataTablesQuery object containing data for this search
     * @param userId ID of user to get solvers for
     * @param totals Size 2 array that, on return, will contain the total number of records as the first element and
     * the
     * total number of elements after filtering as the second element
     * @return Solvers to display on the next page, in order
     */
    public static List<Solver> getSolversForNextPageByUser(DataTablesQuery query, int userId, int[] totals) {
        // final String methodName = "getSolversForNextPageByUser";
        List<Solver> solvers = Solvers.getByUser(userId);

        totals[0] = solvers.size();
        solvers = Solvers.filterSolvers(solvers, query.getSearchQuery());

        totals[1] = solvers.size();
        SolverComparator compare = new SolverComparator(query.getSortColumn(), query.isSortASC());
        return Util.handlePagination(solvers, compare, query.getStartingRecord(), query.getNumRecords());
    }

    /**
     * Rearranges configurations for all input solvers so that there default config appears first.
     *
     * @param solvers The list of solvers to rearrange configurations for.
     * @author Albert Giegerich
     */
    public static void makeDefaultConfigsFirst(List<Solver> solvers) {
        for (Solver s : solvers) {
            List<Configuration> configs = s.getConfigurations();
            for (int j = 0; j < configs.size(); j++) {
                Configuration c = configs.get(j);
                if (c.getName().equals("default")) {
                    // This modifies the list but will maintain the ordering so every configuration
                    // is visited
                    configs.remove(j);
                    configs.add(0, c);
                }
            }
        }
    }

    /**
     * Sorts configurations alphabetically for a list of solvers
     *
     * @param solvers The list of solvers to sort configs for
     * @author Andrew Lubinus
     */
    public static void sortConfigs(List<Solver> solvers) {
        for (Solver s : solvers) {
            s.getConfigurations().sort(Comparator.comparing(Configuration::getName));
        }
    }

    /**
     * Sets the solver build status
     *
     * @param s the solver id for the solver to be updated
     * @param status the integer status code to be set
     * @author Andrew Lubinus
     */
    public static void setSolverBuildStatus(Solver s, int status) {
        final String methodName = "setSolverBuildStatus";
        Connection con = null;
        PreparedStatement ps = null;
        try {
            con = Common.getConnection();
            ps = con.prepareStatement("CALL starexec.SetSolverBuildStatus(?, ?)");
            ps.setInt(1, s.getId());
            ps.setInt(2, status);
            Common.executeAndDrain(ps);
        } catch (Exception e) {
            log.error(methodName, e.getMessage(), e);
        } finally {
            Common.safeClose(con);
            Common.safeClose(ps);
        }
    }

    /**
     * The pairs of build jobs, each with its solver as {@code sd.solver_id}: a build job's pair has a single
     * stage, its primary one. Driven from the build jobs, because jobpair_stage_data has no index on
     * solver_id. Both the query that reads finished builds and the update that applies one use it, so that
     * they agree on which build job of a solver is the newest.
     */
    private static final String BUILD_JOB_PAIRS = " FROM starexec.jobs j"
            + " JOIN starexec.job_pairs jp ON jp.job_id = j.id"
            + " JOIN starexec.jobpair_stage_data sd"
            + " ON sd.jobpair_id = jp.id AND sd.stage_number = jp.primary_jobpair_data"
            + " WHERE j.buildjob";

    /**
     * Every build job whose pair has a final result that has not been applied to its solver yet, oldest job
     * first, with the solver as it is now. A build job counts as applied once its pair's helper benchmark is
     * deleted, which is how the job script marked a build it had applied. It cannot apply one in container
     * mode, where it has no database connection.
     *
     * @return the build jobs to apply, possibly none
     * @throws SQLException if the query fails
     */
    public static List<FinishedSolverBuild> getFinishedBuildsToRecord() throws SQLException {
        // "newest" counts applied jobs too: a newer build job always decides.
        final String sql = "WITH builds AS ("
                + " SELECT j.id AS job_id, jp.id AS pair_id, jp.status_code, jp.bench_id, sd.solver_id"
                + BUILD_JOB_PAIRS + ")"
                + " SELECT b.job_id, b.pair_id, b.status_code, b.bench_id, b.solver_id, s.path, s.build_status,"
                + " b.job_id = (SELECT max(o.job_id) FROM builds o WHERE o.solver_id = b.solver_id) AS newest"
                + " FROM builds b"
                + " JOIN starexec.benchmarks bm ON bm.id = b.bench_id"
                + " JOIN starexec.solvers s ON s.id = b.solver_id"
                + " WHERE starexec.IsTerminalPairStatus(b.status_code) AND bm.deleted IS NOT TRUE AND bm.name = ?"
                + " AND NOT EXISTS (SELECT 1 FROM starexec.solver_build_artifacts a"
                + " WHERE a.origin_pair_id=b.pair_id AND a.execution_token IS NOT NULL)"
                + " ORDER BY b.job_id";
        List<FinishedSolverBuild> builds = new ArrayList<>();
        try (Connection con = Common.getConnection();
                PreparedStatement ps = con.prepareStatement(sql)) {
            ps.setString(1, R.SOLVER_BUILD_SCRIPT);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    int buildStatus = rs.getInt("build_status");
                    SolverBuildStatus.SolverBuildStatusCode solverStatus = rs.wasNull()
                            ? SolverBuildStatus.SolverBuildStatusCode.STATUS_UNKNOWN
                            : SolverBuildStatus.SolverBuildStatusCode.toStatusCode(buildStatus);
                    builds.add(new FinishedSolverBuild(
                            rs.getInt("job_id"),
                            rs.getInt("pair_id"),
                            Status.StatusCode.toStatusCode(rs.getInt("status_code")),
                            rs.getInt("bench_id"),
                            rs.getInt("solver_id"),
                            rs.getString("path"),
                            solverStatus,
                            rs.getBoolean("newest")));
                }
            }
        }
        return builds;
    }

    /**
     * Applies a build's outcome to its solver, if nothing the outcome was decided on has changed since
     * {@link #getFinishedBuildsToRecord} read it: the solver's path, its build status, and this job being the
     * solver's newest build job. A failed solver waits for a build too: a rebuild leaves a failed solver failed
     * until the rebuild's outcome is applied, and adds its build job only after that.
     *
     * @param build the build job, with its solver, as read
     * @param builtPath where the build copied the built solver, or null if the build failed
     * @return true if the solver was changed, false if any of those changed in the meantime
     * @throws SQLException if the update fails
     */
    public static boolean recordBuildOutcome(FinishedSolverBuild build, String builtPath) throws SQLException {
        return finishLegacyBuild(build, builtPath, true).isPresent();
    }

    /** Claims one unbound helper for deletion, settling its accounting before returning its path. */
    public static Optional<String> claimLegacyBuildRetirement(FinishedSolverBuild build) throws SQLException {
        return finishLegacyBuild(build, null, false);
    }

    private static Optional<String> finishLegacyBuild(FinishedSolverBuild build, String builtPath, boolean apply)
            throws SQLException {
        try (Connection connection = Common.getConnection()) {
            return Common.runTransactional(connection, transaction -> {
                try (PreparedStatement statement = transaction.prepareStatement(
                        "SELECT starexec.finish_legacy_solver_build(?,?,?,?,?,?,?,?,?,?)")) {
                    statement.setInt(1, build.getJobId());
                    statement.setInt(2, build.getPairId());
                    statement.setInt(3, build.getBenchmarkId());
                    statement.setInt(4, build.getSolverId());
                    statement.setString(5, build.getSolverPath());
                    statement.setInt(6, build.getSolverBuildStatus().getVal());
                    statement.setInt(7, build.getPairStatus().getVal());
                    statement.setString(8, builtPath);
                    statement.setString(9, R.SOLVER_BUILD_SCRIPT);
                    statement.setBoolean(10, apply);
                    try (ResultSet result = statement.executeQuery()) {
                        return result.next() ? Optional.ofNullable(result.getString(1)) : Optional.empty();
                    }
                }
            });
        }
    }
}
