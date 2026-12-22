package org.starexec.servlets;

import java.util.Locale;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Decides whether an upload request carries a multipart body that
 * {@link org.starexec.util.Util#parseMultipartRequest} can read.
 *
 * <p>The rule is the one commons-fileupload applied: a POST whose content type starts with
 * {@code multipart/}, in any letter case. It lives in its own class, not in {@code Util}, so tests
 * that replace {@code Util}'s static methods with mocks do not also replace this decision.
 */
public final class MultipartRequests {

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
}
