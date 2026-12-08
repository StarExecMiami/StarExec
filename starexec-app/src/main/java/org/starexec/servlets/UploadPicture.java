package org.starexec.servlets;

import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import javax.imageio.ImageIO;
import javax.servlet.ServletException;
import javax.servlet.annotation.MultipartConfig;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.starexec.constants.R;
import org.starexec.data.security.PictureSecurity;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.logger.StarLogger;
import org.starexec.util.PartWrapper;
import org.starexec.util.PictureFiles;
import org.starexec.util.SessionUtil;
import org.starexec.util.Util;
import org.starexec.util.Validator;

/**
 * This class is to handle the upload of a picture. Notice that this upload will go straight into the file system
 * instead of the database. When a picture is uploaded, the original picture is stored along with a shrunk one for the
 * thumbnail.
 *
 * @author Ruoyu Zhang
 */
// SECURITY: Limit picture uploads to 10MB to prevent DoS attacks
@MultipartConfig(
        fileSizeThreshold = 1024 * 1024, // 1MB buffer in memory
        maxFileSize = 10L * 1024L * 1024L, // 10MB max per file
        maxRequestSize = 10L * 1024L * 1024L // 10MB max per request
        )
public class UploadPicture extends HttpServlet {
    private static final StarLogger log = StarLogger.getLogger(UploadPicture.class);

    // Request attributes
    private static final String PICTURE_FILE = "f";
    private static final String TYPE = "type";
    private static final String ID = "Id";

    /**
     * UploadPicture doesn't handle doGet request
     */
    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        response.sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED, "Wrong type of request.");
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        int userIdOfCaller = SessionUtil.getUserId(request);
        try {
            // Extract data from the multipart request
            HashMap<String, Object> form = Util.parseMultipartRequest(request);
            if (form == null) {
                response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Malformed multipart request.");
                return;
            }

            String rawPrimId = (String) form.get(UploadPicture.ID);
            int primId = 0;
            if (Validator.isValidPosInteger(rawPrimId)) {
                primId = Integer.parseInt(rawPrimId);
            } else {
                response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Id for request was not an integer.");
                return;
            }

            // This id names a different entity depending on type, so it has to be
            // authorized as that entity. It was previously compared against the caller's
            // user id whatever the type was, so a caller whose own user id happened to
            // equal some solver's or benchmark's id passed the check and then overwrote
            // that primitive's picture -- handleUploadRequest writes to
            // /solvers/Pic<id> or /benchmarks/Pic<id> from the very same parameter.
            String type = (String) form.get(UploadPicture.TYPE);
            if (!PictureSecurity.canChangePicture(type, primId, userIdOfCaller)) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN, "You cannot change this picture.");
                return;
            }

            ValidatorStatusCode status = this.isRequestValid(form);
            // If the request is valid
            if (status.isSuccess()) {
                try {
                    String redirectUrl = this.handleUploadRequest(userIdOfCaller, primId, form);
                    if (redirectUrl != null) {
                        response.sendRedirect(redirectUrl);
                    } else {
                        log.error(
                                "Picture upload failed: handleUploadRequest returned null for user " + userIdOfCaller);
                        response.addCookie(Util.createEncodedCookie(
                                R.STATUS_MESSAGE_COOKIE, "Picture upload failed. Please check server logs."));
                        response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Picture upload failed");
                    }
                } catch (Exception e) {
                    log.error("Failed to upload picture for user " + userIdOfCaller + ": " + e.getMessage(), e);
                    response.addCookie(Util.createEncodedCookie(
                            R.STATUS_MESSAGE_COOKIE, "Picture upload failed. Please check server logs."));
                    response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Picture upload failed");
                }
            } else {
                // attach the message as a cookie so we don't need to be parsing HTML in StarexecCommand
                response.addCookie(Util.createEncodedCookie(R.STATUS_MESSAGE_COOKIE, status.getMessage()));
                // Or else the request was invalid, send bad request error
                response.sendError(HttpServletResponse.SC_BAD_REQUEST, status.getMessage());
            }
        } catch (Exception e) {
            log.warn("Caught Exception in UploadPicture.doPost", e);
            if (!response.isCommitted()) {
                response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Picture upload failed");
            }
        }
    }

    /**
     * Upload the picture to the file system and return the redirection string.
     *
     * @param userId The user uploading picture.
     * @param form the form submitted for the upload.
     * @return the redirection string.
     * @throws Exception
     * @author Ruoyu Zhang
     */
    private String handleUploadRequest(int userId, int primId, HashMap<String, Object> form) throws Exception {
        PartWrapper item = (PartWrapper) form.get(UploadPicture.PICTURE_FILE);
        String type = (String) form.get(UploadPicture.TYPE);

        log.info("Starting picture upload for userId=" + userId + " type=" + type + " id=" + primId);

        String redir;
        switch (type) {
            case PictureFiles.SOLVER:
                redir = Util.docRoot("secure/details/solver.jsp?id=" + primId);
                break;
            case PictureFiles.BENCHMARK:
                redir = Util.docRoot("secure/details/benchmark.jsp?id=" + primId);
                break;
            default:
                redir = Util.docRoot("secure/edit/account.jsp");
                break;
        }

        // The parsed id, not the raw form string: "007" and "7" must name the same file, the
        // one the delete endpoint removes.
        String filenameupload = PictureFiles.original(type, primId).getPath();
        log.debug("Picture file path: " + filenameupload);

        // Ensure parent directories exist with proper error handling
        File archiveFile = new File(filenameupload);
        File parentDir = archiveFile.getParentFile();
        if (parentDir != null && !parentDir.exists() && !parentDir.mkdirs() && !parentDir.exists()) {
            throw new IOException("Failed to create directory: " + parentDir.getAbsolutePath());
        }

        String fileNameThumbnail = PictureFiles.thumbnail(type, primId).getPath();
        File thumbnailFile = new File(fileNameThumbnail);
        File thumbParentDir = thumbnailFile.getParentFile();
        if (thumbParentDir != null
                && !thumbParentDir.exists()
                && !thumbParentDir.mkdirs()
                && !thumbParentDir.exists()) {
            throw new IOException("Failed to create directory: " + thumbParentDir.getAbsolutePath());
        }

        Path tempOriginal = null;
        Path tempThumb = null;
        try {
            tempOriginal = Files.createTempFile(parentDir.toPath(), ".upload-", ".tmp");
            tempThumb = Files.createTempFile(thumbParentDir.toPath(), ".thumb-", ".jpg.tmp");

            log.debug("Staging picture file: " + tempOriginal.toAbsolutePath());
            item.write(tempOriginal.toFile());

            log.debug("Thumbnail file path: " + fileNameThumbnail);
            log.debug("Creating thumbnail with dimensions 320x320");
            scale(tempOriginal.toString(), 320, 320, tempThumb.toString());

            moveReplacing(tempOriginal, archiveFile.toPath());
            tempOriginal = null;
            moveReplacing(tempThumb, thumbnailFile.toPath());
            tempThumb = null;
            log.debug("Picture and thumbnail committed successfully");
        } finally {
            if (tempOriginal != null) {
                Files.deleteIfExists(tempOriginal);
            }
            if (tempThumb != null) {
                Files.deleteIfExists(tempThumb);
            }
        }

        log.info("Picture upload completed successfully for userId=" + userId);
        return redir;
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Validates a picture upload request to determine if it can be acted on or not.
     *
     * @param form A list of form items contained in the request
     * @return True if the request is valid to act on, false otherwise
     * @author Ruoyu Zhang
     */
    private ValidatorStatusCode isRequestValid(HashMap<String, Object> form) {
        try {
            if (!form.containsKey(PICTURE_FILE)) {
                return new ValidatorStatusCode(false, "No picture was supplied");
            }
            if (!Validator.isValidPosInteger((String) form.get(ID))) {
                return new ValidatorStatusCode(false, "The supplied ID is not a valid integer");
            }
            String type = (String) form.get(TYPE);
            if (type == null || (!type.equals(R.SOLVER) && !type.equals("user") && !type.equals("benchmark"))) {
                return new ValidatorStatusCode(false, "The supplied image type is not valid");
            }

            return new ValidatorStatusCode(true);
        } catch (Exception e) {
            log.warn(e.getMessage(), e);
        }

        return new ValidatorStatusCode(false, "Internal error handling picture upload request");
    }

    /**
     * Scale the source file into a shrunk one with the width and height specified in the parameter.
     *
     * @param srcFile The original source file need to shrink
     * @param destWidth The width of the shrunk picture.
     * @param destHeight The height of the shrunk picture.
     * @param destFile The file of the shrunk picture.
     * @throws IOException
     * @author Ruoyu Zhang
     */
    public static void scale(String srcFile, int destWidth, int destHeight, String destFile) throws IOException {

        BufferedImage src = ImageIO.read(new File(srcFile));
        if (src == null) {
            throw new IOException("Uploaded file is not a valid image or is not in a supported format");
        }

        BufferedImage dest = new BufferedImage(destWidth, destHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dest.createGraphics();
        try {
            AffineTransform at = AffineTransform.getScaleInstance(
                    (double) destWidth / src.getWidth(), (double) destHeight / src.getHeight());
            g.drawRenderedImage(src, at);
        } finally {
            g.dispose();
        }
        if (!ImageIO.write(dest, "JPG", new File(destFile))) {
            throw new IOException("Failed to write scaled JPEG thumbnail");
        }
    }
}
