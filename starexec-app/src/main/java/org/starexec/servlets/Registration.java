package org.starexec.servlets;

import java.io.IOException;
import java.util.UUID;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.starexec.constants.R;
import org.starexec.data.database.Communities;
import org.starexec.data.database.Users;
import org.starexec.data.security.GeneralSecurity;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.User;
import org.starexec.logger.StarLogger;
import org.starexec.util.Mail;
import org.starexec.util.SessionUtil;
import org.starexec.util.Util;
import org.starexec.util.Validator;

/**
 * Servlet which handles requests for registration
 *
 * @author Todd Elvers & Tyler Jensen
 */
public class Registration extends HttpServlet {
    private static final StarLogger log = StarLogger.getLogger(Registration.class);

    /** The floor this servlet wants for an admin's session after they create a user. */
    static final int ADMIN_MINIMUM_SESSION_SECONDS = 30 * 60;

    /**
     * The interval to set when a caller wants a session to last AT LEAST {@code minimumSeconds}:
     * the current interval when it is already longer, the minimum otherwise.
     *
     * <p>Named for what it guarantees because the obvious spelling is wrong. This used to be
     * {@code setMaxInactiveInterval(30 * 60)}, described in its own comment as extending the
     * session, and the deployment configures 60 minutes (web.xml session-timeout), so creating a
     * user HALVED the administrator's own session. An admin who then spent half an hour on an
     * upload or a job form was logged out and lost it. Anyone needing to extend a session should
     * call this rather than setting an interval directly.
     *
     * <p>A current interval of zero or less is left alone: the servlet contract gives that the
     * meaning "never times out", so raising it to the minimum would impose an expiry on a session
     * that had none -- the same defect this method exists to prevent, in its worst form.
     *
     * @param currentSeconds the session's current maximum inactive interval, in seconds
     * @param minimumSeconds the floor the caller wants, in seconds
     * @return the current interval when it never expires or is already longer, else the minimum
     */
    static int atLeastWithoutShortening(int currentSeconds, int minimumSeconds) {
        if (currentSeconds <= 0) {
            return currentSeconds;
        }
        return Math.max(currentSeconds, minimumSeconds);
    }

    // Param strings for processing
    public static final String USER_COMMUNITY = "cm";
    public static final String USER_PASSWORD = "pwd";
    public static final String USER_INSTITUTION = "inst";
    public static final String USER_EMAIL = "em";
    public static final String USER_FIRSTNAME = "fn";
    public static final String USER_LASTNAME = "ln";
    public static final String USER_MESSAGE = "msg";

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        response.sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        try {
            final String method = "doPost";
            log.entry(method);
            log.debug("Starting registration process");

            // Check if admin user is making the request BEFORE processing
            int userIdOfRequest = -1;
            HttpSession session = request.getSession(false);
            try {
                userIdOfRequest = SessionUtil.getUserId(request);
                log.debug("Found user session with ID: " + userIdOfRequest);
            } catch (Exception e) {
                log.debug("No user session found - assuming normal registration");
            }

            boolean isAdmin = GeneralSecurity.hasAdminWritePrivileges(userIdOfRequest);
            log.debug("Is admin request: " + isAdmin);

            ValidatorStatusCode result;
            try {
                // Begin registration for a new user
                result = register(request);
            } catch (IOException e) {
                log.error("Caught IOException in Registration.doPost while calling register", e);
                result = new ValidatorStatusCode(false, "Internal error during registration.");
            }

            String redirectUrl;
            if (result.isSuccess()) {
                if (isAdmin) {
                    redirectUrl = "secure/admin/user.jsp";
                } else {
                    redirectUrl = "public/registrationConfirmation.jsp";
                }
            } else {
                if (isAdmin) {
                    redirectUrl = "secure/admin/addUser.jsp";
                } else {
                    redirectUrl = "public/registration.jsp";
                }
            }

            if (result.isSuccess()) {
                log.debug("Registration successful, redirecting with status: "
                        + (result.getMessage() != null ? result.getMessage() : "success"));

                // Preserve session for admin users
                if (isAdmin && session != null) {
                    session.setMaxInactiveInterval(
                            atLeastWithoutShortening(session.getMaxInactiveInterval(), ADMIN_MINIMUM_SESSION_SECONDS));
                    log.debug("Ensured admin session is at least " + ADMIN_MINIMUM_SESSION_SECONDS
                            + "s after user creation");
                }

                String url = Util.docRoot(redirectUrl);
                if ("email_failed".equals(result.getMessage())) {
                    url += "?result=email_failed";
                } else {
                    url += "";
                    request.getSession().setAttribute("regSuccess", true);
                }

                try {
                    response.sendRedirect(url);
                } catch (Exception e) {
                    log.error("Failed to redirect after successful registration", e);
                    response.setStatus(HttpServletResponse.SC_OK);
                    response.setContentType("text/html; charset=UTF-8");
                    // Escape URL to prevent XSS
                    String escapedUrl =
                            url.replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
                    response.getWriter()
                            .write("<html><body>Registration successful. <a href=\"" + escapedUrl
                                    + "\">Click here to continue</a></body></html>");
                }
            } else {
                log.debug("Registration failed with message: " + result.getMessage());
                // attach the message as a cookie so we don't need to be parsing HTML in StarexecCommand
                try {
                    // Sanitize cookie value to prevent injection attacks
                    String cookieValue = result.getMessage();
                    if (cookieValue != null) {
                        // Remove control characters and limit length to prevent cookie injection
                        cookieValue = cookieValue.replaceAll("[\\r\\n\\x00]", "");
                        if (cookieValue.length() > 4000) { // HTTP cookie size limit
                            cookieValue = cookieValue.substring(0, 4000);
                        }
                    }
                    response.addCookie(Util.createEncodedCookie(R.STATUS_MESSAGE_COOKIE, cookieValue));
                    response.sendRedirect(Util.docRoot(redirectUrl + "?result=regFail"));
                } catch (Exception e) {
                    log.error("Failed to redirect after failed registration", e);
                    response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                    response.setContentType("text/html; charset=UTF-8");
                    // Escape error message and URL to prevent XSS
                    String message = result.getMessage();
                    if (message == null) {
                        message = "An unknown error occurred.";
                    }
                    String escapedMessage = message.replace("&", "&amp;")
                            .replace("<", "&lt;")
                            .replace(">", "&gt;")
                            .replace("\"", "&quot;")
                            .replace("'", "&#x27;");
                    String escapedUrl = Util.docRoot(redirectUrl)
                            .replace("\"", "&quot;")
                            .replace("<", "&lt;")
                            .replace(">", "&gt;");
                    response.getWriter()
                            .write("<html><body>Registration failed: " + escapedMessage + ". <a href=\"" + escapedUrl
                                    + "\">Click here to try again</a></body></html>");
                }
            }
            log.exit(method);
        } catch (Exception e) {
            log.error("Caught Exception in Registration.doPost", e);
            // Don't rethrow exception to avoid 500 error, write a basic HTML response
            try {
                // Determine appropriate redirect URL based on user privileges
                int userIdOfRequest = -1;
                try {
                    userIdOfRequest = SessionUtil.getUserId(request);
                } catch (Exception ex) {
                    // No session, assume normal registration
                }

                String fallbackUrl;
                if (GeneralSecurity.hasAdminWritePrivileges(userIdOfRequest)) {
                    fallbackUrl = Util.docRoot("secure/admin/addUser.jsp");
                } else {
                    fallbackUrl = Util.docRoot("public/registration.jsp");
                }

                response.setStatus(HttpServletResponse.SC_OK);
                response.setContentType("text/html; charset=UTF-8");
                // Escape URL to prevent XSS
                String escapedUrl =
                        fallbackUrl.replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
                response.getWriter()
                        .write("<html><body>An error occurred during registration. " + "<a href=\"" + escapedUrl
                                + "\">Click here to try again</a></body></html>");
            } catch (Exception ex) {
                log.error("Failed even to write error page", ex);
            }
        }
    }

    /**
     * Begins the registration process for a new user by adding them to the database as not-activated & not-approved,
     * and sends them an activation email
     *
     * @param request the servlet containing the incoming POST
     * @return 0 if registration was successful, and 1 if the user already exists, and 2 if parameter validation fails
     * @author Todd Elvers
     */
    public static ValidatorStatusCode register(HttpServletRequest request) throws IOException {

        // Validate parameters of the new user request
        ValidatorStatusCode status = validateRequest(request);
        if (!status.isSuccess()) {
            return status;
        }

        // Create the user to add to the database
        User user = new User();
        user.setFirstName(request.getParameter(Registration.USER_FIRSTNAME));
        user.setLastName(request.getParameter(Registration.USER_LASTNAME));
        user.setEmail(request.getParameter(Registration.USER_EMAIL));
        user.setPassword(request.getParameter(Registration.USER_PASSWORD));
        user.setInstitution(request.getParameter(Registration.USER_INSTITUTION));
        user.setPairQuota(R.DEFAULT_PAIR_QUOTA);
        user.setDiskQuota(R.DEFAULT_DISK_QUOTA);
        user.setRole("user");
        int communityId = Integer.parseInt(request.getParameter(Registration.USER_COMMUNITY));

        int userIdOfRequest = -1;
        try {
            userIdOfRequest = SessionUtil.getUserId(request);
        } catch (Exception e) {
            // this occurs when someone tries to register, as they have no user ID
            userIdOfRequest = -1;
        }

        boolean adminCreated = GeneralSecurity.hasAdminWritePrivileges(userIdOfRequest);

        if (adminCreated) {
            int id = Users.add(user);
            boolean success = Users.associate(id, communityId);
            if (success) {
                // Create a personal subspace for the user like normal registration does
                user.setId(id); // Set the ID so createPersonalSubspace can use it
                try {
                    Communities.createPersonalSubspace(communityId, user);
                    // Sanitize user name for logging to prevent log injection
                    String sanitizedName = user.getFullName().replaceAll("[\\r\\n]", "_");
                    log.info("Created personal subspace for admin-created user: " + sanitizedName);
                } catch (Exception e) {
                    log.warn("Failed to create personal subspace for user " + user.getEmail(), e);
                    // Don't fail the registration if personal space creation fails
                }
                try {
                    if (!Mail.sendPassword(user, request.getParameter(Registration.USER_PASSWORD))) {
                        return new ValidatorStatusCode(true, "email_failed");
                    }
                } catch (Exception e) {
                    log.warn("Failed to send password email to user " + user.getEmail(), e);
                    // Fix: keep success=true because account creation succeeded and only follow-up email delivery
                    // failed — see GitHub issue #85 audit
                    return new ValidatorStatusCode(true, "email_failed");
                }
                return new ValidatorStatusCode(true);
            } else {
                return new ValidatorStatusCode(false, "Internal database error registering user");
            }
        } else {
            // Generate unique code to safely reference this user's entry in verification hyperlinks
            String code = UUID.randomUUID().toString();

            // Add user to the database and get the UUID that was created
            boolean added = Users.register(user, communityId, code, request.getParameter(Registration.USER_MESSAGE));
            // If the user was successfully added to the database, send an activation email
            if (added) {
                // Sanitize user name for logging to prevent log injection
                String sanitizedName = user.getFullName().replaceAll("[\\r\\n]", "_");
                log.info(String.format("Registration was successfully started for user [%s].", sanitizedName));

                try {
                    if (!Mail.sendActivationCode(user, code)) {
                        return new ValidatorStatusCode(true, "email_failed");
                    }
                } catch (Exception e) {
                    log.warn("Failed to send activation email to user " + user.getEmail(), e);
                    // Fix: keep success=true because registration succeeded and only follow-up email delivery failed —
                    // see GitHub issue #85 audit
                    return new ValidatorStatusCode(true, "email_failed");
                }
                return new ValidatorStatusCode(true);
            } else {
                // Sanitize user name for logging to prevent log injection
                String sanitizedName = user.getFullName().replaceAll("[\\r\\n]", "_");
                log.info(String.format("Registration was unsuccessfully started for user [%s].", sanitizedName));
                return new ValidatorStatusCode(false, "Internal database error registering user");
            }
        }
    }

    /**
     * Validates the parameters of a servlet request for user registration
     *
     * @param request the servlet containing the parameters to validate
     * @return true if the request is valid, false otherwise
     * @author Todd Elvers
     */
    public static ValidatorStatusCode validateRequest(HttpServletRequest request) {
        try {

            // Ensure the necessary parameters exist
            if (!Util.paramExists(Registration.USER_PASSWORD, request)) {
                return new ValidatorStatusCode(false, "You need to supply a password");
            }
            if (!Validator.isValidPassword(request.getParameter(Registration.USER_PASSWORD))) {
                return new ValidatorStatusCode(
                        false,
                        "The given password is not valid-- please refer to the help files to see the proper format");
            }

            if (!Validator.isValidPosInteger(request.getParameter(Registration.USER_COMMUNITY))) {
                return new ValidatorStatusCode(false, "The given community id is not a valid integer");
            }

            // Ensure the parameters are valid values
            if (!Validator.isValidUserName((String) request.getParameter(Registration.USER_FIRSTNAME))) {
                return new ValidatorStatusCode(
                        false,
                        "The given first name is not valid-- please refer to the help files to "
                                + "see the proper format");
            }

            // Ensure the parameters are valid values
            if (!Validator.isValidUserName((String) request.getParameter(Registration.USER_LASTNAME))) {
                return new ValidatorStatusCode(
                        false,
                        "The given last name is not valid-- please refer to the help files to "
                                + "see the proper format");
            }

            // Ensure the parameters are valid values
            if (!Validator.isValidEmail((String) request.getParameter(Registration.USER_EMAIL))) {
                return new ValidatorStatusCode(
                        false,
                        "The given email address is not valid-- please refer to the help files to see the proper "
                                + "format");
            }

            // Ensure the parameters are valid values
            if (!Validator.isValidInstitution((String) request.getParameter(Registration.USER_INSTITUTION))) {
                return new ValidatorStatusCode(
                        false,
                        "The given institution is not valid-- please refer to the help files to see the proper format");
            }

            int userIdOfRequest = -1;
            try {
                userIdOfRequest = SessionUtil.getUserId(request);
            } catch (Exception e) {
                // this occurs when someone tries to register, as they have no user ID
            }

            // administrators don't need to provide a message
            if (!GeneralSecurity.hasAdminWritePrivileges(userIdOfRequest)) {
                if (!Validator.isValidRequestMessage(request.getParameter(Registration.USER_MESSAGE))) {
                    return new ValidatorStatusCode(
                            false,
                            "The given request message is not valid-- please refer to the help files to see the proper"
                                    + " format");
                }
            }

            boolean notUniqueEmail = Users.getUserByEmail(request.getParameter(Registration.USER_EMAIL));
            if (notUniqueEmail) {
                return new ValidatorStatusCode(false, "The email address you specified has already been registered");
            }

            return new ValidatorStatusCode(true);
        } catch (Exception e) {
            log.warn(e.getMessage(), e);
        }
        return new ValidatorStatusCode(false, "There was an internal error processing your registration request");
    }
}
