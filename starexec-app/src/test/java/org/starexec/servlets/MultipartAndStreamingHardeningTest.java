package org.starexec.servlets;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.annotation.MultipartConfig;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.Part;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.app.CsrfFilter;
import org.starexec.app.RESTServices;
import org.starexec.constants.R;
import org.starexec.data.database.JobPairs;
import org.starexec.data.database.UploadSessions;
import org.starexec.data.security.UploadSessionSecurity;
import org.starexec.data.to.JobPair;
import org.starexec.data.to.Status;
import org.starexec.data.to.UploadSession;
import org.starexec.util.CsrfUtil;
import org.starexec.util.PartWrapper;
import org.starexec.util.SessionUtil;
import org.starexec.util.Util;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for multipart hardening, PartWrapper stream cleanup, CsrfFilter
 * query-string token reading without premature multipart parsing, streaming ZIP
 * download, truncated upload chunk rejection, and RESTEasy 6 async SSE wiring.
 */
public class MultipartAndStreamingHardeningTest {

    @TempDir
    public Path tempDir;

    @Test
    public void partWrapperClosesInputStreamInGetStringAndWrite() throws Exception {
        AtomicBoolean getStringClosed = new AtomicBoolean(false);
        Part stringPart = mock(Part.class);
        when(stringPart.getHeader("content-disposition")).thenReturn("form-data; name=\"desc\"");
        when(stringPart.getInputStream()).thenReturn(trackingStream("hello-utf8", getStringClosed));

        PartWrapper stringWrapper = new PartWrapper(stringPart);
        assertEquals("hello-utf8", stringWrapper.getString());
        assertTrue(getStringClosed.get(), "PartWrapper.getString must close Part.getInputStream()");

        AtomicBoolean writeClosed = new AtomicBoolean(false);
        Part filePart = mock(Part.class);
        when(filePart.getHeader("content-disposition")).thenReturn("form-data; name=\"f\"; filename=\"solver.zip\"");
        when(filePart.getInputStream()).thenReturn(trackingStream("zip-bytes", writeClosed));

        File dest = tempDir.resolve("solver.zip").toFile();
        new PartWrapper(filePart).write(dest);
        assertTrue(writeClosed.get(), "PartWrapper.write must close Part.getInputStream()");
        assertEquals("zip-bytes", Files.readString(dest.toPath(), StandardCharsets.UTF_8));
    }

    @Test
    public void uploadSolverMultipartConfigLeavesRequestSizeHeadroomAboveMaxFileSize() {
        MultipartConfig cfg = UploadSolver.class.getAnnotation(MultipartConfig.class);
        assertTrue(cfg != null, "UploadSolver must declare @MultipartConfig");
        assertTrue(
            cfg.maxRequestSize() > cfg.maxFileSize(),
            "maxRequestSize must exceed maxFileSize to allow multipart boundaries and form fields"
        );
    }

    @Test
    public void parseOrSendBadRequestMapsSizeLimitToHttp400() throws Exception {
        HttpServletRequest req = mock(HttpServletRequest.class);
        HttpServletResponse resp = mock(HttpServletResponse.class);
        IllegalStateException sizeLimit = new IllegalStateException(
            "org.apache.tomcat.util.http.fileupload.impl.SizeLimitExceededException: the request exceeds its maximum permitted size"
        );

        try (MockedStatic<Util> util = Mockito.mockStatic(Util.class)) {
            util.when(() -> Util.parseMultipartRequest(req)).thenThrow(sizeLimit);

            assertNull(MultipartRequests.parseOrSendBadRequest(req, resp));
            verify(resp).sendError(
                eq(HttpServletResponse.SC_BAD_REQUEST),
                eq("Uploaded file or request exceeds the maximum allowed size")
            );
        }
    }

    @Test
    public void csrfFilterReadsMultipartQueryTokenWithoutCallingGetParameter() throws Exception {
        HttpServletRequest req = mock(HttpServletRequest.class);
        HttpServletResponse resp = mock(HttpServletResponse.class);
        HttpSession session = mock(HttpSession.class);
        FilterChain chain = mock(FilterChain.class);

        when(req.getMethod()).thenReturn("POST");
        when(req.getServletPath()).thenReturn("/secure/upload/solvers");
        when(req.getContentType()).thenReturn("multipart/form-data; boundary=----abc");
        when(req.getSession(false)).thenReturn(session);
        when(session.getAttribute(CsrfUtil.CSRF_TOKEN_ATTR)).thenReturn("tok+123/=");
        when(req.getQueryString()).thenReturn("foo=bar&csrfToken=tok%2B123%2F%3D");

        new CsrfFilter().doFilter(req, resp, chain);

        verify(chain).doFilter(req, resp);
        verify(req, never()).getParameter(anyString());
    }

    @Test
    public void addJobPairsToZipOutputStreamsArchiveAndHonorsNotModified() throws Exception {
        Path outFile = tempDir.resolve("10.txt");
        Files.writeString(outFile, "solver-output-body", StandardCharsets.UTF_8);
        long fileMod = outFile.toFile().lastModified();

        Status running = new Status();
        running.setCode(Status.StatusCode.STATUS_RUNNING.getVal());
        JobPair runningPair = new JobPair();
        runningPair.setId(10);
        runningPair.setStatus(running);

        Method m = Download.class.getDeclaredMethod(
            "addJobPairsToZipOutput",
            List.class, HttpServletResponse.class, String.class, boolean.class, Long.class
        );
        m.setAccessible(true);

        // 1. Unchanged running pair (earlyDate >= fileMod) -> HTTP 304 without writing ZIP bytes
        ByteArrayOutputStream body304 = new ByteArrayOutputStream();
        HttpServletResponse resp304 = mock(HttpServletResponse.class);
        when(resp304.getOutputStream()).thenReturn(servletOutputStream(body304));
        try (MockedStatic<JobPairs> jp = Mockito.mockStatic(JobPairs.class)) {
            jp.when(() -> JobPairs.getOutputPaths(runningPair)).thenReturn(List.of(outFile.toFile()));
            m.invoke(null, List.of(runningPair), resp304, "Job1_output", false, fileMod + 10_000L);
        }
        verify(resp304).setStatus(HttpServletResponse.SC_NOT_MODIFIED);
        assertEquals(0, body304.size());

        // 2. Newer file -> sets Last-Modified and streams valid ZIP
        ByteArrayOutputStream body200 = new ByteArrayOutputStream();
        HttpServletResponse resp200 = mock(HttpServletResponse.class);
        when(resp200.getOutputStream()).thenReturn(servletOutputStream(body200));
        try (MockedStatic<JobPairs> jp = Mockito.mockStatic(JobPairs.class)) {
            jp.when(() -> JobPairs.getOutputPaths(runningPair)).thenReturn(List.of(outFile.toFile()));
            m.invoke(null, List.of(runningPair), resp200, "Job1_output", false, fileMod - 10_000L);
        }
        verify(resp200).setDateHeader("Last-Modified", fileMod);
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(body200.toByteArray()))) {
            ZipEntry entry = zis.getNextEntry();
            assertEquals("Job1_output/10/10.txt", entry.getName().replace('\\', '/'));
            assertEquals("solver-output-body", new String(zis.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    public void uploadSessionChunkRejectsTruncatedStreamAndCleansUpTempFile() throws Exception {
        RESTServices services = new RESTServices();
        HttpServletRequest req = mock(HttpServletRequest.class);
        Path sessionDir = Path.of(R.getBenchmarkPath()).toAbsolutePath().normalize()
            .resolve("991/20261224-12.00.00.000/upload-session-truncated");
        Files.createDirectories(sessionDir);

        UploadSession session = new UploadSession();
        session.setId(991L);
        session.setUserId(991);
        session.setFileName("archive.tgz");
        session.setStagingPath(sessionDir.resolve("archive.tgz.part").toString());
        session.setTotalBytes(16L);
        session.setChunkSize(16);
        session.setTotalChunks(1);
        session.setStatus("UPLOADING");

        // Declare unknown Content-Length (-1) and deliver only 6 of 16 expected bytes
        when(req.getContentLengthLong()).thenReturn(-1L);
        when(req.getInputStream()).thenReturn(servletInputStream("123456".getBytes(StandardCharsets.UTF_8)));

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
             MockedStatic<UploadSessionSecurity> sec = Mockito.mockStatic(UploadSessionSecurity.class);
             MockedStatic<UploadSessions> uploadSessions = Mockito.mockStatic(UploadSessions.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(req)).thenReturn(991);
            sec.when(() -> UploadSessionSecurity.canUserManageUploadSession(991L, 991)).thenReturn(true);
            uploadSessions.when(() -> UploadSessions.getSession(991L)).thenReturn(Optional.of(session));
            uploadSessions.when(() -> UploadSessions.isChunkRecorded(991L, 0)).thenReturn(false);

            String json = services.uploadSessionChunk(991L, 0, req);
            assertTrue(json.contains("\"success\":false"), "Truncated chunk must fail: " + json);
            assertTrue(json.contains("incomplete upload chunk"), json);
            uploadSessions.verify(() -> UploadSessions.recordChunkIfAbsent(anyLong(), anyInt(), anyInt()), never());

            Path chunksDir = sessionDir.resolve("archive.tgz.part.chunks");
            assertFalse(Files.exists(chunksDir.resolve("chunk_0.bin")), "Truncated chunk must not be promoted");
            try (var entries = Files.list(chunksDir)) {
                assertEquals(0L, entries.count(), "Temp chunk file must be deleted after truncation");
            }
        } finally {
            org.apache.commons.io.FileUtils.deleteQuietly(sessionDir.toFile());
        }
    }

    @Test
    public void webXmlEnablesAsyncSupportForResteasySseFilterChain() throws Exception {
        File webXml = new File("src/main/webapp/WEB-INF/web.xml");
        if (!webXml.exists()) {
            webXml = new File("starexec-app/src/main/webapp/WEB-INF/web.xml");
        }
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document doc = dbf.newDocumentBuilder().parse(webXml);

        assertElementHasAsyncTrue(doc, "filter", "filter-name", "CsrfFilter");
        assertElementHasAsyncTrue(doc, "filter", "filter-name", "SessionFilter");
        Element resteasy = assertElementHasAsyncTrue(doc, "servlet", "servlet-name", "Resteasy");
        String servletClass = resteasy.getElementsByTagName("servlet-class").item(0).getTextContent().trim();
        assertEquals("org.jboss.resteasy.plugins.server.servlet.HttpServlet30Dispatcher", servletClass);
        // Verify class is loadable on runtime classpath
        Class<?> dispatcher = Class.forName(servletClass);
        assertTrue(jakarta.servlet.http.HttpServlet.class.isAssignableFrom(dispatcher));
    }

    private static Element assertElementHasAsyncTrue(Document doc, String tag, String nameTag, String expectedName) {
        NodeList list = doc.getElementsByTagName(tag);
        for (int i = 0; i < list.getLength(); i++) {
            Element el = (Element) list.item(i);
            String name = el.getElementsByTagName(nameTag).item(0).getTextContent().trim();
            if (expectedName.equals(name)) {
                NodeList async = el.getElementsByTagName("async-supported");
                assertEquals(1, async.getLength(), expectedName + " must declare <async-supported>true</async-supported>");
                assertEquals("true", async.item(0).getTextContent().trim());
                return el;
            }
        }
        throw new AssertionError("Missing <" + tag + "> named " + expectedName);
    }

    private static InputStream trackingStream(String content, AtomicBoolean closed) {
        ByteArrayInputStream delegate = new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
        return new InputStream() {
            @Override public int read() { return delegate.read(); }
            @Override public int read(byte[] b, int off, int len) { return delegate.read(b, off, len); }
            @Override public void close() throws IOException {
                closed.set(true);
                delegate.close();
            }
        };
    }

    private static ServletOutputStream servletOutputStream(ByteArrayOutputStream out) {
        return new ServletOutputStream() {
            @Override public boolean isReady() { return true; }
            @Override public void setWriteListener(WriteListener writeListener) {}
            @Override public void write(int b) { out.write(b); }
        };
    }

    private static ServletInputStream servletInputStream(byte[] data) {
        ByteArrayInputStream bais = new ByteArrayInputStream(data);
        return new ServletInputStream() {
            @Override public int read() { return bais.read(); }
            @Override public boolean isFinished() { return bais.available() == 0; }
            @Override public boolean isReady() { return true; }
            @Override public void setReadListener(ReadListener readListener) {}
        };
    }
}
