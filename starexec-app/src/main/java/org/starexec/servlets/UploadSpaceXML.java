package org.starexec.servlets;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.MultipartConfig;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.io.FilenameUtils;
import org.starexec.backend.storage.PrivateUploadStage;
import org.starexec.constants.R;
import org.starexec.data.database.Permissions;
import org.starexec.data.database.Uploads;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.Permission;
import org.starexec.logger.StarLogger;
import org.starexec.util.*;

/**
 * Allows for the uploading of space hierarchies represented in xml. Files can come in .zip, .tar, or .tar.gz format.
 *
 * @author Benton McCune
 */
// SECURITY: Limit space XML uploads to 50MB to prevent DoS while allowing moderate-sized hierarchies
@MultipartConfig(
        fileSizeThreshold = 1024 * 1024, // 1MB buffer in memory
        maxFileSize = 50L * 1024L * 1024L, // 50MB max per file
        maxRequestSize = 50L * 1024L * 1024L // 50MB max per request
        )
public class UploadSpaceXML extends HttpServlet {

    private static final StarLogger log = StarLogger.getLogger(UploadSpaceXML.class);
    private static final String SPACE_ID = R.SPACE;
    private static final String UPLOAD_FILE = "f";

    protected void doPost(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        int userId = SessionUtil.getUserId(request);
        try {
            // If we're dealing with an upload request...
            if (MultipartRequests.isMultipart(request)) {
                HashMap<String, Object> form = MultipartRequests.parseOrSendBadRequest(request, response);
                if (form == null) { return; }

                ValidatorStatusCode status = this.isValidRequest(form);
                // Make sure the request is valid
                if (!status.isSuccess()) {
                    // attach the message as a cookie so we don't need to be parsing HTML in StarexecCommand
                    response.addCookie(Util.createEncodedCookie(R.STATUS_MESSAGE_COOKIE, status.getMessage()));
                    response.sendError(HttpServletResponse.SC_BAD_REQUEST, status.getMessage());
                    return;
                }

                Integer spaceId = Integer.parseInt((String) form.get(SPACE_ID));
                if (!userMayUploadSpaceXML(userId, spaceId)) {
                    response.sendError(
                            HttpServletResponse.SC_FORBIDDEN, "You do not have permission to add a space here.");
                    return;
                }

                BatchUtil batchUtil = new BatchUtil();
                int statusId = Uploads.createSpaceXMLUploadStatus(userId);
                this.handleXMLFile(userId, spaceId, form, batchUtil, statusId);

                // Note: Inherit users is handled in BatchUtil's createSpaceFromElement(...)

                // Redirect based on success/failure

                response.sendRedirect(Util.docRoot("secure/details/XMLuploadStatus.jsp?id=" + statusId));
            } else {
                // Got a non multi-part request, invalid
                response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            }
        } catch (Exception e) {
            log.error("Failed to upload Space XML", e);
            response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Failed to upload Space XML");
            log.error("Caught Exception in UploadSpaceXML.doPost", e);
        }
    }

    private boolean userMayUploadSpaceXML(int userId, int spaceId) {
        Permission userPermission = Permissions.get(userId, spaceId);
        return userPermission != null && userPermission.canAddSpace();
    }

    /**
     * This method is responsible for uploading a compressed folder with an xml representation
     *
     * @param userId the user ID of the user making the upload request
     * @param form the HashMap representation of the upload request
     * @param batchUtil a BatchUtil object we can use for setting an error message if a problem is encountered.
     * @throws Exception
     * @author Benton McCune
     */
    public void handleXMLFile(
            final int userId,
            final int spaceId,
            final HashMap<String, Object> form,
            final BatchUtil batchUtil,
            final int statusId) {
        PrivateUploadStage stage = null;
        boolean handedOff = false;
        boolean requestFailed = false;
        // Set by whichever deletes the directory: the task once it starts, or else the request. Deleting it
        // twice could remove a directory that another upload has claimed under the same name since.
        final AtomicBoolean cleanupClaimed = new AtomicBoolean();
        try {
            log.debug("Handling Upload of XML File from User " + userId);
            PartWrapper item = (PartWrapper) form.get(UploadSpaceXML.UPLOAD_FILE);
            stage = PrivateUploadStage.configured();
            File archiveFile =
                    stage.archivePath(FilenameUtils.getName(item.getName())).toFile();
            item.write(archiveFile);
            final PrivateUploadStage owned = stage;
            Util.threadPoolExecute(() -> {
                if (!cleanupClaimed.compareAndSet(false, true)) {
                    return; // the request has given this upload up and deleted its directory
                }
                try (owned) {
                    File archiveLocation;
                    try {
                        archiveLocation = owned.extractArchive().toFile();
                    } catch (PrivateUploadStage.InvalidArchiveException refused) {
                        archiveLocation = null;
                    }
                    Uploads.XMLFileUploadComplete(statusId);
                    if (archiveLocation == null) {
                        Uploads.setXMLErrorMessage(statusId, ArchiveUtil.NOT_EXTRACTED);
                    } else {
                        // Typically there will just be 1 file, but might as well allow more
                        for (File file : archiveLocation.listFiles()) {
                            if (!file.isFile()) {
                                Uploads.setXMLErrorMessage(
                                        statusId,
                                        "The file '" + file.getName()
                                                + "' is not a regular file.  Only regular files containing space XML are "
                                                + "allowed in the uploaded archive.");
                            } else {
                                List<Integer> current = batchUtil.createSpacesFromFile(file, userId, spaceId, statusId);
                                if (current == null) {
                                    Uploads.setXMLErrorMessage(statusId, batchUtil.getErrorMessage());
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    log.error(Util.getStackTrace(e));
                    Uploads.setXMLErrorMessage(
                            statusId,
                            "The XML upload could not be processed. Please try again or contact an administrator.");
                }
                Uploads.XMLEverythingComplete(statusId);
            });
            handedOff = true;
        } catch (Exception e) {
            log.error(e.getMessage(), e);
            requestFailed = true;
        } finally {
            // Once the task is handed off or has started, the task deletes the directory. It can start in this
            // thread, when the pool's queue is full, and throw before handedOff is set.
            if (!handedOff && cleanupClaimed.compareAndSet(false, true)) {
                if (stage != null) {
                    try {
                        stage.close();
                    } catch (IOException cleanupFailure) {
                        log.error("Could not clean up XML upload staging", cleanupFailure);
                    }
                }
                if (requestFailed) {
                    Uploads.setXMLErrorMessage(
                            statusId,
                            "The XML upload could not be prepared or queued. Please try again or contact an administrator.");
                    Uploads.XMLEverythingComplete(statusId);
                }
            }
        }
    }

    /**
     * Sees if a given String -> Object HashMap is a valid Upload Space XML request. Checks to see if it contains all
     * the information needed and if the information is in the right format.
     *
     * @param form the HashMap representing the upload request.
     * @return true iff the request is valid
     * @author Benton McCune
     */
    private ValidatorStatusCode isValidRequest(HashMap<String, Object> form) {
        try {

            if (!Validator.isValidPosInteger((String) form.get(SPACE_ID))) {
                return new ValidatorStatusCode(false, "The given space ID is not a valid integer");
            }
            Integer.parseInt((String) form.get(SPACE_ID));

            String fileName = FilenameUtils.getName(((PartWrapper) form.get(UploadSpaceXML.UPLOAD_FILE)).getName());
            if (!Validator.isValidArchiveType(fileName)) {
                return new ValidatorStatusCode(false, "Uploaded archives must be .zip, .tar, or .tgz");
            }
            return new ValidatorStatusCode(true);
        } catch (Exception e) {
            log.warn(e.getMessage(), e);
        }

        return new ValidatorStatusCode(false, "Internal error uploading space XML");
    }
}
