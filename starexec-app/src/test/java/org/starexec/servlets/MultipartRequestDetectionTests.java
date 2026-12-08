package org.starexec.servlets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

/**
 * The upload servlets decide whether to parse a body as multipart with
 * {@link MultipartRequests#isMultipart}, which keeps the rule commons-fileupload applied: a POST whose
 * content type starts with {@code multipart/}, in any letter case.
 */
public class MultipartRequestDetectionTests {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "multipart/form-data; boundary=upload-boundary",
                "MULTIPART/FORM-DATA; boundary=x",
                "Multipart/Form-Data;charset=UTF-8; boundary=x",
                "multipart/mixed; boundary=x"
            })
    public void detectsMultipartPosts(String contentType) {
        assertTrue(MultipartRequests.isMultipart(request("POST", contentType)));
    }

    @Test
    public void acceptsTheMethodInAnyCase() {
        assertTrue(MultipartRequests.isMultipart(request("post", "multipart/form-data; boundary=x")));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"application/json", "application/x-www-form-urlencoded", "text/plain; boundary=multipart/", ""})
    public void rejectsOtherContentTypes(String contentType) {
        assertFalse(MultipartRequests.isMultipart(request("POST", contentType)));
    }

    @Test
    public void rejectsAMissingContentType() {
        assertFalse(MultipartRequests.isMultipart(request("POST", null)));
    }

    @Test
    public void rejectsNonPostMethods() {
        assertFalse(MultipartRequests.isMultipart(request("GET", "multipart/form-data; boundary=x")));
        assertFalse(MultipartRequests.isMultipart(request("PUT", "multipart/form-data; boundary=x")));
    }

    @Test
    public void rejectsANullRequest() {
        assertFalse(MultipartRequests.isMultipart(null));
    }

    private static HttpServletRequest request(String method, String contentType) {
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getMethod()).thenReturn(method);
        Mockito.when(request.getContentType()).thenReturn(contentType);
        return request;
    }
}
