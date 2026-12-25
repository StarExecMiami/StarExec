package org.starexec.servlets;

import java.io.IOException;
import java.util.HashMap;
import java.util.Locale;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.starexec.logger.StarLogger;
import org.starexec.util.Util;

/**
 * Decides whether an upload request carries a multipart body that
 * {@link org.starexec.util.Util#parseMultipartRequest} can read, and provides
 * consistent HTTP 400 error mapping for malformed or oversized multipart uploads.
 *
 * <p>The rule is the one commons-fileupload applied: a POST whose content type starts with
 * {@code multipart/}, in any letter case. It lives in its own class, not in {@code Util}, so tests
 * that replace {@code Util}'s static methods with mocks do not also replace this decision.
 */
public final class MultipartRequests {

    private static final StarLogger log = StarLogger.getLogger(MultipartRequests.class);

    private MultipartRequests() {}

    /**
     * @param request The request to inspect
     * @return true for a POST with a {@code multipart/} content type
     */
    public static boolean isMultipart(HttpServletRequest request) {
        if (request == null || !"POST".equalsIgnoreCase(request.getMethod())) {
            return false;
        }
        String contentType = request.getContentType();
        return contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("multipart/");
    }

    /**
     * Returns true when a multipart parsing failure is caused by Tomcat's configured
     * {@code @MultipartConfig} file or request size limit.
     */
    public static boolean isSizeLimitExceeded(Throwable ex) {
        Throwable cur = ex;
        for (int depth = 0; cur != null && depth < 16; cur = cur.getCause(), depth++) {
            String className = cur.getClass().getName();
            String msg = cur.getMessage();
            if (className.contains("SizeLimitExceeded") || className.contains("FileSizeLimitExceeded")) {
                return true;
            }
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("exceeds its maximum permitted size")
                        || lower.contains("exceeds the configured maximum")
                        || lower.contains("sizelimitexceeded")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns true when a multipart parsing failure is caused by a malformed multipart
     * payload (bad boundary, invalid filename, servlet multipart error) rather than an
     * unexpected internal error.
     */
    public static boolean isMalformedMultipart(Throwable ex) {
        Throwable cur = ex;
        for (int depth = 0; cur != null && depth < 16; cur = cur.getCause(), depth++) {
            if (cur instanceof IllegalArgumentException
                    || cur instanceof jakarta.servlet.ServletException) {
                return true;
            }
            String className = cur.getClass().getName();
            if (className.contains("FileUpload")
                    || className.contains("InvalidContentType")
                    || className.contains("MalformedStream")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Parses a multipart request, sending HTTP 400 and returning {@code null} on malformed
     * or oversized multipart payloads while rethrowing unexpected internal exceptions so
     * callers can return sanitized HTTP 500 responses.
     */
    public static HashMap<String, Object> parseOrSendBadRequest(
            HttpServletRequest request,
            HttpServletResponse response
    ) throws Exception {
        try {
            HashMap<String, Object> form = Util.parseMultipartRequest(request);
            if (form == null) {
                response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Malformed multipart request");
                return null;
            }
            return form;
        } catch (Exception ex) {
            if (isSizeLimitExceeded(ex)) {
                log.warn("parseOrSendBadRequest", "Multipart size limit exceeded: " + ex.getMessage(), ex);
                response.sendError(
                        HttpServletResponse.SC_BAD_REQUEST,
                        "Uploaded file or request exceeds the maximum allowed size"
                );
                return null;
            }
            if (isMalformedMultipart(ex)) {
                log.warn("parseOrSendBadRequest", "Malformed multipart request: " + ex.getMessage(), ex);
                response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Failed to parse multipart request");
                return null;
            }
            throw ex;
        }
    }
}
