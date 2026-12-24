package org.starexec.app;

import org.starexec.logger.StarLogger;
import org.starexec.util.CsrfUtil;

import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Servlet filter that enforces CSRF token validation on all state-modifying
 * POST, PUT, PATCH and DELETE requests to /secure/*, /services/* and public registration.
 *
 * <p>The StarExecCommand CLI client is exempted because it sends the custom
 * {@code StarExecCommand: StarExecCommand} header on every request.  Browsers
 * cannot include arbitrary custom headers in cross-site requests without a
 * CORS preflight, so this header is a reliable, non-spoofable signal from a
 * same-process HTTP client (not a browser).
 *
 * <p>The CSRF token is accepted from:
 * <ul>
 *   <li>The {@code X-CSRF-Token} request header — set by the global jQuery
 *       {@code $.ajaxSetup} in master.js for all AJAX requests.
 *   <li>The {@code csrfToken} query-string or form parameter — set by the
 *       master.js form-submit handler:
 *       <ul>
 *         <li>URL-encoded forms: injected as a hidden {@code <input>} field.
 *         <li>Multipart forms: appended to the form {@code action} URL as a
 *             query parameter. This is required because Tomcat cannot expose
 *             {@code multipart/form-data} body parameters via
 *             {@code request.getParameter()} at the filter level (the
 *             servlet's {@code @MultipartConfig} has not yet been applied to
 *             the request object when the filter chain runs). Query-string
 *             parameters are always readable regardless of body content-type.
 *       </ul>
 * </ul>
 *
 * @see CsrfUtil
 */
public class CsrfFilter implements Filter {

    private static final StarLogger log = StarLogger.getLogger(CsrfFilter.class);

    /** Header name used by the JavaScript AJAX setup in master.js */
    public static final String CSRF_HEADER = "X-CSRF-Token";

    /** Header sent by StarExecCommand CLI on every request (Connection.setHeaders). */
    private static final String STAREXEC_COMMAND_HEADER = "StarExecCommand";

    @Override
    public void init(FilterConfig filterConfig) throws ServletException {
        // no-op
    }

    @Override
    public void destroy() {
        // no-op
    }

    @Override
    public void doFilter(ServletRequest servletRequest,
                         ServletResponse servletResponse,
                         FilterChain chain)
            throws IOException, ServletException {

        HttpServletRequest  request  = (HttpServletRequest)  servletRequest;
        HttpServletResponse response = (HttpServletResponse) servletResponse;

        String method = request.getMethod();
        if ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method) || "DELETE".equalsIgnoreCase(method)) {
            // The container has decoded and mapped this path; the raw URI may
            // contain encoded characters or path parameters before a separator.
            String path = request.getServletPath();
            if (path == null || path.isEmpty()) {
                path = request.getPathInfo();
            }

            boolean isSecure = path != null && (path.equals("/secure") || path.startsWith("/secure/"));
            boolean isService = path != null && (path.equals("/services") || path.startsWith("/services/"));
            boolean isRegistration = path != null && (path.equals("/public/registration")
                    || path.startsWith("/public/registration/"));

            if (isSecure || isService || isRegistration) {
                if (!isApiClient(request) && !isTokenValid(request)) {
                    log.warn("doFilter",
                            "CSRF token validation failed for " + path
                                    + " [UA=" + request.getHeader("User-Agent") + "]");
                    response.sendError(HttpServletResponse.SC_FORBIDDEN,
                            "Invalid or missing CSRF token");
                    return;
                }
            }
        }

        chain.doFilter(request, response);
    }

    /**
     * Returns true if the request carries a valid CSRF token.
     * Accepts the token from the {@code X-CSRF-Token} header (set by the
     * global jQuery AJAX setup in master.js) or from a form parameter named
     * {@code csrfToken}.
     */
    private boolean isTokenValid(HttpServletRequest request) {
        String sessionToken = getSessionToken(request);
        if (sessionToken == null) {
            log.warn("doFilter", "CSRF validation: no token in session");
            return false;
        }

        String submitted = request.getHeader(CSRF_HEADER);
        if (submitted == null) {
            if (org.starexec.servlets.MultipartRequests.isMultipart(request)) {
                submitted = extractQueryParam(request.getQueryString(), CsrfUtil.CSRF_TOKEN_PARAM);
            } else {
                submitted = request.getParameter(CsrfUtil.CSRF_TOKEN_PARAM);
            }
        }

        if (submitted == null) {
            log.warn("doFilter", "CSRF validation: no token submitted");
            return false;
        }

        boolean valid = constantTimeEquals(sessionToken, submitted);
        if (!valid) {
            log.warn("doFilter", "CSRF validation: token mismatch");
        }
        return valid;
    }

    private String getSessionToken(HttpServletRequest request) {
        jakarta.servlet.http.HttpSession session = request.getSession(false);
        if (session == null) return null;
        return (String) session.getAttribute(CsrfUtil.CSRF_TOKEN_ATTR);
    }

    /** Constant-time string comparison to prevent timing attacks. */
    private boolean constantTimeEquals(String a, String b) {
        try {
            return MessageDigest.isEqual(
                    a.getBytes(StandardCharsets.UTF_8),
                    b.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isApiClient(HttpServletRequest request) {
        return request.getHeader(STAREXEC_COMMAND_HEADER) != null;
    }

    /**
     * Reads a query-string parameter directly without triggering servlet container
     * multipart body parsing (which would otherwise run before upload servlets'
     * size-limit error handling).
     */
    private static String extractQueryParam(String queryString, String name) {
        if (queryString == null || queryString.isEmpty()) {
            return null;
        }
        for (String pair : queryString.split("&")) {
            int eq = pair.indexOf('=');
            String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
            String decodedKey = decodeQueryComponent(rawKey);
            if (name.equals(decodedKey)) {
                return eq >= 0 ? decodeQueryComponent(pair.substring(eq + 1)) : "";
            }
        }
        return null;
    }

    private static String decodeQueryComponent(String raw) {
        try {
            return java.net.URLDecoder.decode(raw, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return raw;
        }
    }
}
