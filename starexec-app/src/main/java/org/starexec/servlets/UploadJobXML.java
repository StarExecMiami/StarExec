package org.starexec.servlets;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.MultipartConfig;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.io.FilenameUtils;
import org.starexec.backend.storage.PrivateUploadStage;
import org.starexec.constants.R;
import org.starexec.data.database.Permissions;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.Permission;
import org.starexec.data.to.enums.ConfigXmlAttribute;
import org.starexec.data.to.enums.JobXmlType;
import org.starexec.data.to.tuples.ConfigAttrMapPair;
import org.starexec.exceptions.StarExecException;
import org.starexec.logger.StarLogger;
import org.starexec.util.*;

/**
 * Allows for the creation of job pairs as represented in xml. Files can come in .zip, .tar, or .tar.gz format.
 *
 * @author Tim Smith
 */
// SECURITY: Limit job XML uploads to 50MB to prevent DoS while allowing moderate-sized job definitions
@MultipartConfig(
        fileSizeThreshold = 1024 * 1024, // 1MB buffer in memory
        maxFileSize = 50L * 1024L * 1024L, // 50MB max per file
        maxRequestSize = 50L * 1024L * 1024L // 50MB max per request
        )
public class UploadJobXML extends HttpServlet {

    private static final StarLogger log = StarLogger.getLogger(UploadJobXML.class);
    private static final String UPLOAD_FILE = "f";
    private static final String SPACE_ID = R.SPACE;

    protected void doPost(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        final String method = "doPost";
        log.entry(method);
        int userId = SessionUtil.getUserId(request);
        try {
            // If we're dealing with an upload request...
            if (MultipartRequests.isMultipart(request)) {
                log.info(method, "Got request to upload job xml from user with id=" + userId);

                log.info(method, "Parsing job xml upload request.");
                HashMap<String, Object> form = MultipartRequests.parseOrSendBadRequest(request, response);
                if (form == null) { return; }
                log.info(method, "Finished parsing job xml upload request.");

                // Make sure the request is valid
                log.info(method, "Checking that the job xml upload request is valid.");
                ValidatorStatusCode status = this.isValidRequest(form);
                log.info(method, "Finished checking that the job xml upload request is valid.");

                if (!status.isSuccess()) {
                    log.info(method, "Request to upload job xml was not valid. Sending bad request error.");
                    // attach the message as a cookie so we don't need to be parsing HTML in StarexecCommand
                    response.addCookie(Util.createEncodedCookie(R.STATUS_MESSAGE_COOKIE, status.getMessage()));
                    response.sendError(HttpServletResponse.SC_BAD_REQUEST, status.getMessage());
                    return;
                }

                Integer spaceId = Integer.parseInt((String) form.get(SPACE_ID));
                if (!userMayUploadJobXML(userId, spaceId)) {
                    response.sendError(
                            HttpServletResponse.SC_FORBIDDEN, "You are not allowed to run jobs in this space.");
                    return;
                }

                JobUtil jobUtil = new JobUtil();

                List<Integer> result = this.handleXMLFile(userId, spaceId, form, jobUtil);

                // Redirect based on success/failure
                if (result != null) {
                    // send back new ids to the user
                    log.info(method, "Sending back new job ids to user.");
                    response.addCookie(Util.createIdCookie("New_ID", Util.makeCommaSeparatedList(result)));
                    response.sendRedirect(Util.docRoot("secure/explore/spaces.jsp"));
                } else {
                    // Not every failure is the request's fault. A database failure answered
                    // with 400 tells the user to fix a document that is already correct, and
                    // an authorization failure answered the same way hides what went wrong.
                    switch (jobUtil.getFailureKind()) {
                        case PERMISSION:
                            response.sendError(HttpServletResponse.SC_FORBIDDEN, jobUtil.getErrorMessage());
                            break;
                        case INTERNAL:
                            // The message is for the log. It can carry SQL text, a stored
                            // routine signature or a server path, none of which the client
                            // gets to see.
                            log.error(
                                    method,
                                    "Job XML upload failed internally for user " + userId + ": "
                                            + jobUtil.getErrorMessage());
                            response.sendError(
                                    HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                                    "The job could not be created. No jobs were"
                                            + " created; please try again or contact an"
                                            + " administrator.");
                            break;
                        default:
                            response.sendError(
                                    HttpServletResponse.SC_BAD_REQUEST,
                                    "Failed to upload Job XML:\n" + jobUtil.getErrorMessage());
                    }
                }
            } else {
                // Got a non multi-part request, invalid
                response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            }
        } catch (Exception e) {
            // The exception message can carry SQL text or a server path; it belongs in the log.
            log.error("Caught Exception in UploadJobXML.doPost", e);
            response.sendError(
                    HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
                    "The job could not be created. Please try again or contact an" + " administrator.");
        }
    }

    private boolean userMayUploadJobXML(int userId, int spaceId) {
        Permission userPermissions = Permissions.get(userId, spaceId);
        return (userPermissions != null) && userPermissions.canAddJob();
    }

    /**
     * Gets the XML file from the form and tries to create a job from it
     *
     * @param userId the ID of the user making the request
     * @param form a hashmap representation of the form on secure/add/batchJob.jsp
     * @author Tim Smith
     */
    private List<Integer> handleXMLFile(int userId, int spaceId, HashMap<String, Object> form, JobUtil jobUtil)
            throws StarExecException {
        final String method = "handleXMLFile";
        log.entry(method);
        try (PrivateUploadStage stage = PrivateUploadStage.configured()) {
            log.info(method, "Handling Upload of XML File from user with id=" + userId);
            PartWrapper item = (PartWrapper) form.get(UploadJobXML.UPLOAD_FILE);
            File archiveFile =
                    stage.archivePath(FilenameUtils.getName(item.getName())).toFile();
            item.write(archiveFile);
            File uniqueDir;
            try {
                uniqueDir = stage.extractArchive().toFile();
            } catch (PrivateUploadStage.InvalidArchiveException refused) {
                jobUtil.setErrorMessage(ArchiveUtil.NOT_EXTRACTED);
                return null;
            }

            // Typically there will just be 1 file, but might as well allow more

            List<Integer> jobIds = new ArrayList<>();

            // Makes sure there are no directories in archive file.
            checkForIllegalDirectoriesInXMLArchive(uniqueDir);

            log.info(method, "Started creating jobs from XML files");
            for (File file : uniqueDir.listFiles()) {
                final List<Integer> current = jobUtil.createJobsFromFile(
                        file, userId, spaceId, JobXmlType.STANDARD, new ConfigAttrMapPair(ConfigXmlAttribute.ID));

                if (current != null) {
                    jobIds.addAll(current);
                } else {
                    log.debug("the uploaded job xml was not formatted correctly");
                }
            }
            log.info(method, "Finished creating jobs from XML files.");
            if (jobUtil.getJobCreationSuccess()) {
                log.info(method, "Job(s) created successfully.");
                return jobIds;
            }
            log.debug(method, jobUtil.getErrorMessage());
            log.debug(method, "Job(s) could not be created from XML.");
            return null;
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            throw new StarExecException(e.getMessage());
        }
    }

    private void checkForIllegalDirectoriesInXMLArchive(File extractedArchiveDirectory) throws StarExecException {
        final String method = "checkForIllegalDirectoriesInXMLArchive";
        log.info(method, "checking for directories in extracted XML archive.");
        for (String name : extractedArchiveDirectory.list()) {
            log.info(method, "Found file with name=" + name);
            File file = new File(extractedArchiveDirectory, name);
            if (file.isDirectory()) {
                log.info(method, "Found directory in JobXML archive file. Throwing exception.");
                throw new StarExecException("Directories not allowed in job XML archive.");
            }
        }
        log.info(method, "Finished checking for directories in extracted XML archive.");
    }

    private ValidatorStatusCode isValidRequest(HashMap<String, Object> form) {
        try {
            if (!form.containsKey(UploadJobXML.UPLOAD_FILE) || !form.containsKey(SPACE_ID)) {
                return new ValidatorStatusCode(
                        false, "Missing field from the form for the file to upload or the space" + " id");
            }

            if (!Validator.isValidPosInteger((String) form.get(SPACE_ID))) {
                return new ValidatorStatusCode(false, "The supplied space ID was not a valid integer");
            }

            String fileName = FilenameUtils.getName(((PartWrapper) form.get(UploadJobXML.UPLOAD_FILE)).getName());
            if (!Validator.isValidArchiveType(fileName)) {
                return new ValidatorStatusCode(false, "Uploaded files must be .zip, .tar, or .tgz");
            }
            return new ValidatorStatusCode(true);
        } catch (Exception e) {
            log.warn(e.getMessage(), e);
        }
        return new ValidatorStatusCode(false, "Internal error uploading job XML");
    }
}
