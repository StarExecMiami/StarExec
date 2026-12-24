package org.starexec.servlets;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.MultipartConfig;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.starexec.constants.R;
import org.starexec.data.database.Solvers;
import org.starexec.data.security.SolverSecurity;
import org.starexec.data.security.UploadSecurity;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.Configuration;
import org.starexec.data.to.Solver;
import org.starexec.logger.StarLogger;
import org.starexec.util.PartWrapper;
import org.starexec.util.SessionUtil;
import org.starexec.util.Util;
import org.starexec.util.Validator;

/**
 * Supports the uploading of new configuration files to the Starexec file system
 *
 * @author Todd Elvers
 */
// SECURITY: Limit configuration uploads to 1MB (text files should be small)
@MultipartConfig(
        fileSizeThreshold = 1024 * 1024, // 1MB buffer in memory
        maxFileSize = 1024L * 1024L, // 1MB max per file
        maxRequestSize = 1024L * 1024L // 1MB max per request
        )
public class UploadConfiguration extends HttpServlet {
    private static final StarLogger log = StarLogger.getLogger(UploadConfiguration.class);

    // Param constants to use to process the form
    private static final String CONFIG_DESC = "uploadConfigDesc";
    private static final String SOLVER_ID = "solverId";
    private static final String UPLOAD_FILE = "file";
    private static final String CONFIG_NAME = "uploadConfigName";

    protected void doGet(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        response.sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED, "Wrong type of request.");
    }

    protected void doPost(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        int userId = SessionUtil.getUserId(request);
        try {
            if (UploadSecurity.uploadsFrozen()) {
                response.sendError(
                        HttpServletResponse.SC_SERVICE_UNAVAILABLE,
                        "Uploading solver configurations is currently disabled");
                return;
            }

            // Ensure request is a file upload request (i.e. a multipart request)
            if (MultipartRequests.isMultipart(request)) {

                // Get the configuration form attributes from add/configuration.jsp
                HashMap<String, Object> configAttrMap = MultipartRequests.parseOrSendBadRequest(request, response);
                if (configAttrMap == null) { return; }

                // Parameter validation
                ValidatorStatusCode status = isValidRequest(configAttrMap);

                if (!status.isSuccess()) {
                    response.addCookie(Util.createEncodedCookie(R.STATUS_MESSAGE_COOKIE, status.getMessage()));
                    response.sendError(HttpServletResponse.SC_UNAUTHORIZED, status.getMessage());
                    return;
                }

                status = SolverSecurity.canUserAddConfiguration(
                        Integer.parseInt((String) configAttrMap.get(SOLVER_ID)), userId);
                if (!status.isSuccess()) {
                    // attach the message as a cookie so we don't need to be parsing HTML in StarexecCommand
                    response.addCookie(Util.createEncodedCookie(R.STATUS_MESSAGE_COOKIE, status.getMessage()));
                    response.sendError(HttpServletResponse.SC_UNAUTHORIZED, status.getMessage());
                    return;
                }

                // Process the configuration file and write it to the parent solver's /bin directory, then update the
                // solver's disk_size attribute
                ValidatorStatusCode result = handleConfiguration(configAttrMap);

                // Redirect user based on how the configuration handling went
                if (!result.isSuccess()) {
                    response.addCookie(Util.createEncodedCookie(R.STATUS_MESSAGE_COOKIE, result.getMessage()));

                    response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, result.getMessage());
                } else {

                    // result should be the new ID of the configuration
                    response.addCookie(Util.createIdCookie("New_ID", String.valueOf(result.getStatusCode())));
                    response.sendRedirect(Util.docRoot(
                            "secure/details/solver.jsp?id=" + Integer.parseInt((String) configAttrMap.get(SOLVER_ID))));
                }
            } else {
                response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            }
        } catch (Exception e) {
            log.error("Internal error adding configuration", e);
            response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Internal error adding configuration");
            log.warn("Caught Exception in UploadConfiguration.doPost", e);
        }
    }

    /**
     * Writes a newly uploaded configuration file to disk in its parent solver's bin directory, normalizes its file
     * endings, then updates the parent solver's disk_size attribute to reflect the newly added configuration file
     *
     * @param configAttrMap the map of form fields -> form values from the add/configurations.jsp page
     * @return the id of the newly created configuration file,<br> -1 if a general error occurred while handling the
     * new
     * configuration,<br> -2 if a configuration file already exists on disk with the same name
     * @author Todd Elvers
     */
    public ValidatorStatusCode handleConfiguration(HashMap<String, Object> configAttrMap) {
        try {
            // Set up a new configuration object with the submitted information
            PartWrapper uploadedFile = (PartWrapper) configAttrMap.get(UPLOAD_FILE);
            Solver solver = Solvers.get(Integer.parseInt((String) configAttrMap.get(SOLVER_ID)));
            Configuration newConfig = new Configuration();
            newConfig.setName((String) configAttrMap.get(CONFIG_NAME));
            newConfig.setDescription((String) configAttrMap.get(CONFIG_DESC));
            newConfig.setSolverId(solver.getId());

            // Build a path to the appropriate solver bin directory
            Path configPath = configPathInBin(solver.getPath(), newConfig.getName());
            if (configPath == null) {
                return new ValidatorStatusCode(
                        false, "The given name is invalid-- please refer to the help pages to see the proper format");
            }
            File newConfigFile = configPath.toFile();

            // If a configuration file exists on disk with the same name, append an integer to the file to make it
            // unique
            // If this cannot be done, and error is returned
            if (newConfigFile.exists()) {
                boolean fileAlreadyExists = true;
                int intSuffix = 0;
                while (fileAlreadyExists) {
                    File temp = new File(newConfigFile.getAbsolutePath() + (++intSuffix));
                    if (!temp.exists()) {
                        newConfigFile = temp;
                        newConfig.setName((String) configAttrMap.get(CONFIG_NAME) + intSuffix);
                        fileAlreadyExists = false;
                        if (!Validator.isValidConfigurationName(newConfig.getName())) {
                            return new ValidatorStatusCode(
                                    false,
                                    "The solver already has a configuration with this name, and a new name could not "
                                            + "be generated because the name was already the maximum length");
                        }
                    }
                }
            }

            // Write the new configuration file to disk
            uploadedFile.write(newConfigFile);

            // SECURITY: Validate file is plain text before making executable
            // This prevents binary malware from being uploaded as "configuration"
            if (!isPlainTextFile(newConfigFile)) {
                newConfigFile.delete();
                return new ValidatorStatusCode(
                        false, "Configuration file must be plain text. Binary files are not allowed.");
            }

            // Make sure the configuration has the right line endings
            Util.normalizeFile(newConfigFile);

            // Makes executable
            newConfigFile.setExecutable(true);

            // Delete underlying storage for the file item now that it's on disk elsewhere
            uploadedFile.delete();

            // Pass new configuration, and the parent solver objects, to the database & return the result
            int configId = Solvers.addConfiguration(solver, newConfig);
            if (configId > 0) {
                return new ValidatorStatusCode(true, "", configId);
            }
        } catch (Exception e) {
            log.error(e.getMessage(), e);
        }

        return new ValidatorStatusCode(false, "Internal error adding configuration");
    }

    /**
     * Resolves where a configuration named {@code configName} is written: a file directly inside the
     * solver's bin directory.
     *
     * <p>The request validator already refuses names with a path separator or made only of dots, so a
     * valid name cannot leave that directory. This repeats the check on the resolved path, so the file
     * write does not depend on that pattern alone.
     *
     * @param solverPath the solver's directory
     * @param configName the configuration's name
     * @return the normalized absolute path of the configuration file, or null if it would not be a
     * direct child of the solver's bin directory
     */
    static Path configPathInBin(String solverPath, String configName) {
        String path = Util.getSolverConfigPath(solverPath, configName);
        if (path == null) {
            return null;
        }
        Path binDir = Paths.get(solverPath + R.SOLVER_BIN_DIR).toAbsolutePath().normalize();
        Path configPath = Paths.get(path).toAbsolutePath().normalize();
        if (!configPath.startsWith(binDir) || !binDir.equals(configPath.getParent())) {
            return null;
        }
        return configPath;
    }

    /**
     * Validates the parameters of a configuration upload request (request parameters must already be in a HashMap)
     *
     * @param configAttrMap the map of form fields -> form values from the add/configurations.jsp page
     * @return true iff the configuration upload request is valid, false otherwise
     * @author Todd Elvers
     */
    private ValidatorStatusCode isValidRequest(HashMap<String, Object> configAttrMap) {
        try {
            // Ensure the map contains all relevant keys
            if (!configAttrMap.containsKey(UPLOAD_FILE)) {
                return new ValidatorStatusCode(false, "No configuration file was given");
            }

            if (!Validator.isValidPosInteger((String) configAttrMap.get(SOLVER_ID))) {
                return new ValidatorStatusCode(false, "The given solver ID is not a valid integer");
            }

            if (configAttrMap.containsKey(CONFIG_DESC)) {
                if (!Validator.isValidPrimDescription((String) configAttrMap.get(CONFIG_DESC))) {

                    return new ValidatorStatusCode(
                            false,
                            "The given description is invalid-- please refer to the help pages to see the proper "
                                    + "format");
                }
            }
            // Ensure the configuration's name and description are valid
            if (!Validator.isValidConfigurationName((String) configAttrMap.get(CONFIG_NAME))) {

                return new ValidatorStatusCode(
                        false, "The given name is invalid-- please refer to the help pages to see the proper format");
            }

            return new ValidatorStatusCode(true);
        } catch (Exception e) {
            log.warn(e.getMessage(), e);
        }

        return new ValidatorStatusCode(false, "Internal error uploading configuration");
    }

    /**
     * SECURITY: Validates that a file contains only plain text (no binary content).
     * This prevents malicious binaries from being uploaded and made executable.
     *
     * Uses multiple heuristics:
     * 1. Checks for null bytes (0x00) - common in binaries, rare in text
     * 2. Validates UTF-8/ASCII encoding
     * 3. Checks for ELF/PE/Mach-O magic numbers (executable headers)
     *
     * @param file The file to validate
     * @return true if file appears to be plain text, false if binary or suspicious
     */
    private boolean isPlainTextFile(File file) {
        try {
            // Read first 8KB of file (sufficient for magic number detection)
            byte[] buffer = new byte[8192];
            int bytesRead;

            try (FileInputStream fis = new FileInputStream(file)) {
                bytesRead = fis.read(buffer);
            }

            if (bytesRead == -1) {
                // Empty file is technically "text"
                return true;
            }

            // Check for binary executable magic numbers (must check BEFORE null byte scan)
            // ELF: 0x7F 0x45 0x4C 0x46
            if (bytesRead >= 4 && buffer[0] == 0x7F && buffer[1] == 0x45 && buffer[2] == 0x4C && buffer[3] == 0x46) {
                log.warn("ELF binary executable detected in configuration upload");
                return false;
            }

            // PE/COFF: 0x4D 0x5A (MZ)
            if (bytesRead >= 2 && buffer[0] == 0x4D && buffer[1] == 0x5A) {
                log.warn("Windows PE executable detected in configuration upload");
                return false;
            }

            // Mach-O: 0xFE 0xED 0xFA 0xCE or 0xCE 0xFA 0xED 0xFE
            if (bytesRead >= 4
                    && ((buffer[0] == (byte) 0xFE
                                    && buffer[1] == (byte) 0xED
                                    && buffer[2] == (byte) 0xFA
                                    && buffer[3] == (byte) 0xCE)
                            || (buffer[0] == (byte) 0xCE
                                    && buffer[1] == (byte) 0xFA
                                    && buffer[2] == (byte) 0xED
                                    && buffer[3] == (byte) 0xFE))) {
                log.warn("Mach-O executable detected in configuration upload");
                return false;
            }

            // Check for null bytes (0x00) - very rare in text files, common in binaries
            int nullByteCount = 0;
            for (int i = 0; i < bytesRead; i++) {
                if (buffer[i] == 0) {
                    nullByteCount++;
                    // Allow a few null bytes (could be padding), but not many
                    if (nullByteCount > 5) {
                        log.warn("Excessive null bytes detected in configuration upload (binary file)");
                        return false;
                    }
                }
            }

            // Check for non-printable control characters (except newline, tab, carriage return)
            int controlCharCount = 0;
            for (int i = 0; i < bytesRead; i++) {
                byte b = buffer[i];
                // Allow: tab(9), newline(10), carriage return(13), and printable ASCII (32-126)
                if (b != 9 && b != 10 && b != 13 && (b < 32 || b > 126)) {
                    // Could be UTF-8 multibyte, which is fine
                    // But excessive control characters suggest binary
                    if (b < 32) {
                        controlCharCount++;
                        if (controlCharCount > bytesRead / 100) { // >1% control chars
                            log.warn("Excessive control characters detected in configuration upload");
                            return false;
                        }
                    }
                }
            }

            return true;

        } catch (Exception e) {
            log.error("Error validating configuration file content", e);
            // Fail closed - if we can't validate, reject the file
            return false;
        }
    }
}
