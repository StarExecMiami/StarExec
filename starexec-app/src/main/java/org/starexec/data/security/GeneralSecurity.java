package org.starexec.data.security;

import java.sql.Connection;
import java.sql.SQLException;
import org.owasp.encoder.Encode;
import org.starexec.constants.R;
import org.starexec.data.database.Users;
import org.starexec.logger.StarLogger;
import org.starexec.util.PasswordHasher;
import org.starexec.util.SystemTestStatus;
import org.starexec.util.Validator;

public class GeneralSecurity {

    private static final StarLogger log = StarLogger.getLogger(GeneralSecurity.class);

    /**
     * Checks to see if the given user has permission to execute tests without
     * checking to see if tests are already
     * running
     *
     * @param userId The ID of the user making the request
     * @return new ValidatorStatusCode(true) if the operation is allowed and a
     *         status code from ValidatorStatusCodes
     *         otherwise
     */
    public static ValidatorStatusCode canUserRunTestsNoRunningCheck(int userId) {
        // only the admin can run tests, and they cannot be run on production
        if (!GeneralSecurity.hasAdminWritePrivileges(userId) || !R.ALLOW_TESTING) {
            return new ValidatorStatusCode(false, "You do not have permission to perform this operation");
        }
        return new ValidatorStatusCode(true);
    }

    /**
     * Checks to see if the given user has permission to execute tests
     *
     * @param userId The ID of the user making the request
     * @param stress True if the tests in question are stress tests, false otherwise
     * @return new ValidatorStatusCode(true) if the operation is allowed and a
     *         status code from ValidatorStatusCodes
     *         otherwise
     */
    public static ValidatorStatusCode canUserRunTests(int userId, boolean stress) {

        boolean testRunning = false;

        if (stress) {
            testRunning = SystemTestStatus.isStressTestRunning();
        } else {
            testRunning = SystemTestStatus.areTestsRunning();
        }
        if (testRunning) {
            return new ValidatorStatusCode(
                    false, "Tests are already running. Please wait until the current tests are finished");
        }

        return canUserRunTestsNoRunningCheck(userId);
    }

    /**
     * Given a string, returns the same string in an HTML safe format Do NOT use
     * this for HTML attributes! Use the
     * function specifically for attributes
     *
     * @param str The string to change
     * @return The formatted string, or null when str is null
     */
    public static String getHTMLSafeString(String str) {
        // Encode.forHtml turns null into the text "null"; callers rely on null staying null.
        return str == null ? null : Encode.forHtml(str);
    }

    /**
     * Formats a string so it is safe to insert in to a quoted HTML attribute. The value
     * must be enclosed in single or double quotes: spaces and {@code >} are not encoded,
     * so an unquoted attribute is not safe.
     *
     * @param str The string to format
     * @return The formatted string, or null when str is null
     */
    public static String getHTMLAttributeSafeString(String str) {
        return str == null ? null : Encode.forHtmlAttribute(str);
    }

    /**
     * Formats a string so it is safe to insert into Javascript Do NOT use this for
     * strings that will eventually
     * inserted into HTML, even if they are going to Javascript first! It is not
     * secure for that condition.
     *
     * @param str
     * @return The formatted string, or null when str is null
     */
    public static String getJavascriptSafeString(String str) {
        return str == null ? null : Encode.forJavaScript(str);
    }

    public static ValidatorStatusCode canUserUpdatePassword(
            int userId, int userIdMakingRequest, String oldPass, String newPass, String confirmNewPass) {
        boolean userIsChangingOwnPassword = (userId == userIdMakingRequest);
        boolean userIsAdmin = GeneralSecurity.hasAdminWritePrivileges(userIdMakingRequest);
        if (!(userIsChangingOwnPassword || userIsAdmin)) {
            return new ValidatorStatusCode(false, "You do not have permission to change this user's password.");
        }
        if (Users.isPublicUser(userIdMakingRequest)) {
            return new ValidatorStatusCode(false, "Passwords for guests cannot be changed");
        }

        // Get stored password hash
        String databasePass = Users.getPassword(userId);
        if (databasePass == null || databasePass.isEmpty()) {
            log.error("No password hash found for user " + userId);
            return new ValidatorStatusCode(false, "Account configuration error. Please contact support.");
        }

        try {
            // Verify old password using BCrypt
            if (!PasswordHasher.verify(oldPass, databasePass)) {
                return new ValidatorStatusCode(false, "The supplied password is incorrect");
            }
        } catch (Exception e) {
            log.error("Password verification failed for user " + userId, e);
            return new ValidatorStatusCode(false, "Authentication error. Please try again or contact support.");
        }
        if (!newPass.equals(confirmNewPass)) {
            return new ValidatorStatusCode(false, "The passwords are not the same");
        }

        if (!Validator.isValidPassword(newPass)) {
            return new ValidatorStatusCode(false, "The supplied password is invalid");
        }

        return new ValidatorStatusCode(true);
    }

    /**
     * Checks to see if a user can view admin only pages.
     *
     * @param userId
     * @return True if the user is either an admin or developer and false otherwise
     * @author Albert Giegerich
     */
    public static boolean hasAdminReadPrivileges(int userId) {
        return Users.isAdmin(userId) || Users.isDeveloper(userId);
    }

    public static boolean hasAdminReadPrivileges(Connection con, int userId) {
        return Users.isAdmin(con, userId) || Users.isDeveloper(con, userId);
    }

    /** Reads download privileges without converting a failed role lookup into a denial. */
    public static boolean hasAdminReadPrivilegesChecked(Connection con, int userId) throws SQLException {
        try (var statement = con.prepareStatement(
                "SELECT ur.role FROM starexec.users u JOIN starexec.user_roles ur ON ur.email = u.email WHERE u.id = ?")) {
            statement.setInt(1, userId);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return false;
                String role = rows.getString(1);
                if (role == null || rows.next())
                    throw new SQLException("Indeterminate account role for download access");
                return R.ADMIN_ROLE_NAME.equals(role) || R.DEVELOPER_ROLE_NAME.equals(role);
            }
        }
    }

    /**
     * Checks to see whether a user can make admin-only changes to the
     * website/backend.
     *
     * @param userId
     * @return True if the user is an admin and false otherwise
     * @author Albert Giegerich
     */
    public static boolean hasAdminWritePrivileges(int userId) {
        return Users.isAdmin(userId);
    }

    public static ValidatorStatusCode canUserSuspendOrReinstateUser(int userIdBeingUpdated, int userIdMakingCall) {
        if (Users.get(userIdBeingUpdated) == null) {
            return new ValidatorStatusCode(false, "The given user could not be found");
        }
        if (!GeneralSecurity.hasAdminWritePrivileges(userIdMakingCall)) {
            return new ValidatorStatusCode(false, "You do not have permission to suspend or reinstate users");
        }

        return new ValidatorStatusCode(true);
    }

    /**
     * Checks if a user can generate a public anonymous link for a given primitive.
     *
     * @param userId        The id of the user making the request for the link.
     * @param primitiveType The type of the primitive. (Benchmark, Solver, etc.)
     * @param primitiveId   The id of the primitive.
     * @author Albert Giegerich
     */
    public static ValidatorStatusCode canUserGetAnonymousLinkForPrimitive(
            int userId, String primitiveType, int primitiveId) {
        final String methodName = "canUserGetAnonymousLinkForPrimitive";
        log.entry(methodName);
        log.debug("Checking if user can get anonymous link for primitive of type " + primitiveType);
        switch (primitiveType) {
            case R.BENCHMARK:
                log.debug(
                        methodName,
                        "Found that primitive was of type " + R.BENCHMARK
                                + " while checking if an anonymous link could be generated for it.");
                return BenchmarkSecurity.canUserGetAnonymousLink(primitiveId, userId);
            case R.SOLVER:
                log.debug(
                        methodName,
                        "Found that primitive was of type " + R.SOLVER
                                + " while checking if an anonymous link could be generated for it.");
                return SolverSecurity.canUserGetAnonymousLink(primitiveId, userId);
            case R.JOB:
                log.debug(
                        methodName,
                        "Found that primitive was of type " + R.JOB
                                + " while checking if an anonymous link could be generated for it.");
                return JobSecurity.canUserGetAnonymousLink(primitiveId, userId);
            default:
                return new ValidatorStatusCode(
                        false, "You do not have permission to get an anonymous link for this primitive.");
        }
    }
}
