package org.starexec.test.junit.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.Response;
import java.io.ByteArrayInputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.app.RESTServices;
import org.starexec.constants.R;
import org.starexec.data.database.UploadSessions;
import org.starexec.data.security.UploadSecurity;
import org.starexec.data.security.UploadSessionSecurity;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.UploadJob;
import org.starexec.data.to.UploadSession;
import org.starexec.util.SessionUtil;

public class RESTServicesUploadSessionTests {

    @Test
    public void createUploadSessionRejectsOversizedRequestBody() throws Exception {
        RESTServices services = new RESTServices();
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);

        byte[] oversized = new byte[(64 * 1024) + 1];
        for (int i = 0; i < oversized.length; i++) {
            oversized[i] = 'a';
        }

        ByteArrayInputStream bais = new ByteArrayInputStream(oversized);
        ServletInputStream sis = new ServletInputStream() {
            @Override
            public int read() {
                return bais.read();
            }

            @Override
            public boolean isFinished() {
                return bais.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener readListener) {
                // Not used in tests.
            }
        };

        Mockito.when(request.getInputStream()).thenReturn(sis);

        try (MockedStatic<UploadSecurity> uploadSecurityMock = Mockito.mockStatic(UploadSecurity.class)) {
            uploadSecurityMock.when(UploadSecurity::uploadsFrozen).thenReturn(false);
            String response = services.createUploadSession(request);
            assertTrue(response.contains("\"success\":false"));
            assertTrue(response.contains("Invalid request body"));
        }
    }

    @Test
    public void uploadSessionChunkAcceptsGeneratedTimestampDirectory() throws Exception {
        RESTServices services = new RESTServices();
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Path sessionDir = benchmarkRoot().resolve("41/20260618-13.22.18.964/upload-session-generated");
        Files.createDirectories(sessionDir);
        UploadSession session = new UploadSession();
        session.setId(41L);
        session.setUserId(41);
        session.setFileName("AllProblems.tgz");
        session.setStagingPath(sessionDir.resolve("AllProblems.tgz.part").toString());
        session.setTotalBytes(4L);
        session.setChunkSize(4);
        session.setTotalChunks(1);
        session.setStatus("UPLOADING");

        Mockito.when(request.getContentLengthLong()).thenReturn(4L);
        Mockito.when(request.getInputStream()).thenReturn(servletInputStream("data".getBytes(StandardCharsets.UTF_8)));

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<UploadSessionSecurity> security = Mockito.mockStatic(UploadSessionSecurity.class);
                MockedStatic<UploadSessions> uploadSessions = Mockito.mockStatic(UploadSessions.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(41);
            security.when(() -> UploadSessionSecurity.canUserManageUploadSession(41L, 41))
                    .thenReturn(true);
            uploadSessions.when(() -> UploadSessions.getSession(41L)).thenReturn(Optional.of(session));
            uploadSessions.when(() -> UploadSessions.isChunkRecorded(41L, 0)).thenReturn(false);
            uploadSessions
                    .when(() -> UploadSessions.recordChunkIfAbsent(41L, 0, 4))
                    .thenReturn(true);

            String response = services.uploadSessionChunk(41L, 0, request);

            assertTrue(response.contains("\"success\":true"));
            assertFalse(response.contains("Upload session path is invalid"));
            assertTrue(Files.exists(sessionDir.resolve("AllProblems.tgz.part.chunks/chunk_0.bin")));
        } finally {
            org.apache.commons.io.FileUtils.deleteQuietly(sessionDir.toFile());
        }
    }

    @Test
    public void finalizeUploadSessionReturnsAcceptedIdempotentlyForConcurrentFinalizer() {
        List<Runnable> scheduled = new ArrayList<>();
        RESTServices services = new RESTServices(scheduled::add);
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        UploadSession session = new UploadSession();
        session.setId(12L);
        session.setUserId(7);
        session.setStatus("READY");
        session.setBytesReceived(10L);
        session.setTotalBytes(10L);
        session.setNextChunkIndex(1);
        session.setTotalChunks(1);
        UploadSession finalizing = new UploadSession();
        finalizing.setId(12L);
        finalizing.setUserId(7);
        finalizing.setStatus("FINALIZING");
        finalizing.setBytesReceived(10L);
        finalizing.setTotalBytes(10L);
        finalizing.setNextChunkIndex(1);
        finalizing.setTotalChunks(1);

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<UploadSessionSecurity> security = Mockito.mockStatic(UploadSessionSecurity.class);
                MockedStatic<UploadSessions> uploadSessions = Mockito.mockStatic(UploadSessions.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(7);
            security.when(() -> UploadSessionSecurity.canUserManageUploadSession(12L, 7))
                    .thenReturn(true);
            uploadSessions
                    .when(() -> UploadSessions.getSession(12L))
                    .thenReturn(Optional.of(session), Optional.of(finalizing));
            uploadSessions.when(() -> UploadSessions.markFinalizing(12L)).thenReturn(false);

            Response httpResponse = services.finalizeUploadSession(12L, request);
            String response = httpResponse.getEntity().toString();

            assertEquals(202, httpResponse.getStatus());
            assertTrue(response.contains("\"success\":true"));
            assertTrue(response.contains("\"status\":\"FINALIZING\""));
            assertTrue(response.contains("\"sessionId\":12"));
            assertTrue(scheduled.isEmpty(), "retry during FINALIZING must not schedule a duplicate worker");
            uploadSessions.verify(
                    () -> UploadSessions.failSession(Mockito.eq(12L), Mockito.anyString()), Mockito.never());
        }
    }

    @Test
    public void finalizeUploadSessionReturnsAcceptedWhenSessionIsAlreadyFinalizing() {
        List<Runnable> scheduled = new ArrayList<>();
        RESTServices services = new RESTServices(scheduled::add);
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        UploadSession finalizing = new UploadSession();
        finalizing.setId(13L);
        finalizing.setUserId(7);
        finalizing.setStatus("FINALIZING");
        finalizing.setBytesReceived(10L);
        finalizing.setTotalBytes(10L);
        finalizing.setNextChunkIndex(1);
        finalizing.setTotalChunks(1);

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<UploadSessionSecurity> security = Mockito.mockStatic(UploadSessionSecurity.class);
                MockedStatic<UploadSessions> uploadSessions = Mockito.mockStatic(UploadSessions.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(7);
            security.when(() -> UploadSessionSecurity.canUserManageUploadSession(13L, 7))
                    .thenReturn(true);
            uploadSessions.when(() -> UploadSessions.getSession(13L)).thenReturn(Optional.of(finalizing));

            Response httpResponse = services.finalizeUploadSession(13L, request);
            String response = httpResponse.getEntity().toString();

            assertEquals(202, httpResponse.getStatus());
            assertTrue(response.contains("\"success\":true"));
            assertTrue(response.contains("\"status\":\"FINALIZING\""));
            assertTrue(scheduled.isEmpty());
            uploadSessions.verify(() -> UploadSessions.markFinalizing(Mockito.anyLong()), Mockito.never());
        }
    }

    @Test
    public void finalizeUploadSessionRejectsUnauthorizedUser() {
        RESTServices services = new RESTServices();
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<UploadSessionSecurity> security = Mockito.mockStatic(UploadSessionSecurity.class);
                MockedStatic<UploadSessions> uploadSessions = Mockito.mockStatic(UploadSessions.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(33);
            security.when(() -> UploadSessionSecurity.canUserManageUploadSession(33L, 33))
                    .thenReturn(false);

            Response httpResponse = services.finalizeUploadSession(33L, request);
            String response = httpResponse.getEntity().toString();

            assertTrue(response.contains("\"success\":false"));
            assertTrue(response.contains("You do not have permission to finalize this upload session"));
            uploadSessions.verify(() -> UploadSessions.getSession(Mockito.anyLong()), Mockito.never());
        }
    }

    @Test
    public void finalizeUploadSessionRejectsMissingSession() {
        RESTServices services = new RESTServices();
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<UploadSessionSecurity> security = Mockito.mockStatic(UploadSessionSecurity.class);
                MockedStatic<UploadSessions> uploadSessions = Mockito.mockStatic(UploadSessions.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(34);
            security.when(() -> UploadSessionSecurity.canUserManageUploadSession(34L, 34))
                    .thenReturn(true);
            uploadSessions.when(() -> UploadSessions.getSession(34L)).thenReturn(Optional.empty());

            Response httpResponse = services.finalizeUploadSession(34L, request);
            String response = httpResponse.getEntity().toString();

            assertTrue(response.contains("\"success\":false"));
            assertTrue(response.contains("Upload session not found"));
            uploadSessions.verify(() -> UploadSessions.markFinalizing(Mockito.anyLong()), Mockito.never());
        }
    }

    @Test
    public void finalizeUploadSessionReturnsExistingJobForAlreadyCompleteSession() {
        RESTServices services = new RESTServices();
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        UploadSession complete = new UploadSession();
        complete.setId(35L);
        complete.setUserId(35);
        complete.setStatus("COMPLETE");
        complete.setJobId(77L);

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<UploadSessionSecurity> security = Mockito.mockStatic(UploadSessionSecurity.class);
                MockedStatic<UploadSessions> uploadSessions = Mockito.mockStatic(UploadSessions.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(35);
            security.when(() -> UploadSessionSecurity.canUserManageUploadSession(35L, 35))
                    .thenReturn(true);
            uploadSessions.when(() -> UploadSessions.getSession(35L)).thenReturn(Optional.of(complete));

            Response httpResponse = services.finalizeUploadSession(35L, request);
            String response = httpResponse.getEntity().toString();

            assertEquals(200, httpResponse.getStatus());
            assertTrue(response.contains("\"success\":true"));
            assertTrue(response.contains("\"status\":\"COMPLETE\""));
            assertTrue(response.contains("\"jobId\":77"));
            uploadSessions.verify(() -> UploadSessions.markFinalizing(Mockito.anyLong()), Mockito.never());
        }
    }

    @Test
    public void finalizeUploadSessionRejectsIncompleteUpload() {
        RESTServices services = new RESTServices();
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        UploadSession incomplete = new UploadSession();
        incomplete.setId(36L);
        incomplete.setUserId(36);
        incomplete.setStatus("READY");
        incomplete.setBytesReceived(3L);
        incomplete.setTotalBytes(4L);
        incomplete.setNextChunkIndex(0);
        incomplete.setTotalChunks(1);

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<UploadSessionSecurity> security = Mockito.mockStatic(UploadSessionSecurity.class);
                MockedStatic<UploadSessions> uploadSessions = Mockito.mockStatic(UploadSessions.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(36);
            security.when(() -> UploadSessionSecurity.canUserManageUploadSession(36L, 36))
                    .thenReturn(true);
            uploadSessions.when(() -> UploadSessions.getSession(36L)).thenReturn(Optional.of(incomplete));

            Response httpResponse = services.finalizeUploadSession(36L, request);
            String response = httpResponse.getEntity().toString();

            assertTrue(response.contains("\"success\":false"));
            assertTrue(response.contains("Upload is incomplete and cannot be finalized"));
            uploadSessions.verify(() -> UploadSessions.markFinalizing(Mockito.anyLong()), Mockito.never());
        }
    }

    @Test
    public void finalizeUploadSessionAcceptsAsyncAssemblesArchiveQueuesJobAndExposesPollingState() throws Exception {
        List<Runnable> pending = new ArrayList<>();
        RESTServices services = new RESTServices(pending::add);
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Path tempDir = benchmarkRoot().resolve("21/20260705/upload-session-happy");
        Path chunksDir = tempDir.resolve("archive.tgz.part.chunks");
        Files.createDirectories(chunksDir);
        Files.write(chunksDir.resolve("chunk_0.bin"), "data".getBytes(StandardCharsets.UTF_8));
        UploadSession session = readySession(21L, 21, tempDir, 4L);
        UploadSession finalizingView = readySession(21L, 21, tempDir, 4L);
        finalizingView.setStatus("FINALIZING");
        UploadSession completedView = readySession(21L, 21, tempDir, 4L);
        completedView.setStatus("COMPLETE");
        completedView.setJobId(55L);

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<UploadSessionSecurity> security = Mockito.mockStatic(UploadSessionSecurity.class);
                MockedStatic<UploadSessions> uploadSessions =
                        Mockito.mockStatic(UploadSessions.class, Mockito.CALLS_REAL_METHODS)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(21);
            security.when(() -> UploadSessionSecurity.canUserManageUploadSession(21L, 21))
                    .thenReturn(true);
            security.when(() -> UploadSessionSecurity.canUserSeeUploadSession(21L, 21))
                    .thenReturn(true);
            uploadSessions
                    .when(() -> UploadSessions.getSession(21L))
                    .thenReturn(Optional.of(session), Optional.of(finalizingView), Optional.of(completedView));
            uploadSessions.when(() -> UploadSessions.markFinalizing(21L)).thenReturn(true);
            uploadSessions
                    .when(() -> UploadSessions.finalizeSessionWithUploadJob(
                            Mockito.eq(21L), Mockito.anyString(), Mockito.<UploadJob.UploadJobRequest>any()))
                    .thenReturn(Optional.of(55L));

            Response httpResponse = services.finalizeUploadSession(21L, request);
            String response = httpResponse.getEntity().toString();

            assertEquals(202, httpResponse.getStatus());
            assertTrue(response.contains("\"success\":true"));
            assertTrue(response.contains("\"status\":\"FINALIZING\""));
            assertEquals(1, pending.size());
            assertTrue(Files.exists(chunksDir), "chunks must still be present before background task executes");

            String midPoll = services.getUploadSession(21L, request);
            assertTrue(midPoll.contains("\"status\":\"FINALIZING\""));

            pending.get(0).run();

            assertFalse(Files.exists(chunksDir));
            assertTrue(Files.exists(tempDir.resolve("archive.tgz")));

            String donePoll = services.getUploadSession(21L, request);
            assertTrue(donePoll.contains("\"status\":\"COMPLETE\""));
            assertTrue(donePoll.contains("\"jobId\":55"));
        } finally {
            org.apache.commons.io.FileUtils.deleteQuietly(tempDir.toFile());
        }
    }

    @Test
    public void finalizeUploadSessionTransitionsToFailedWhenBackgroundAssemblyFails() throws Exception {
        List<Runnable> pending = new ArrayList<>();
        RESTServices services = new RESTServices(pending::add);
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Path tempDir = benchmarkRoot().resolve("24/20260705/upload-session-missing-chunk");
        Path chunksDir = tempDir.resolve("archive.tgz.part.chunks");
        Files.createDirectories(chunksDir);
        // Intentionally omit chunk_0.bin so background assembly fails cleanly.
        UploadSession session = readySession(24L, 24, tempDir, 4L);
        UploadSession failedView = readySession(24L, 24, tempDir, 4L);
        failedView.setStatus("FAILED");
        failedView.setErrorMessage("Missing chunk 0");

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<UploadSessionSecurity> security = Mockito.mockStatic(UploadSessionSecurity.class);
                MockedStatic<UploadSessions> uploadSessions =
                        Mockito.mockStatic(UploadSessions.class, Mockito.CALLS_REAL_METHODS)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(24);
            security.when(() -> UploadSessionSecurity.canUserManageUploadSession(24L, 24))
                    .thenReturn(true);
            security.when(() -> UploadSessionSecurity.canUserSeeUploadSession(24L, 24))
                    .thenReturn(true);
            uploadSessions
                    .when(() -> UploadSessions.getSession(24L))
                    .thenReturn(Optional.of(session), Optional.of(failedView));
            uploadSessions.when(() -> UploadSessions.markFinalizing(24L)).thenReturn(true);
            uploadSessions
                    .when(() -> UploadSessions.failSession(Mockito.eq(24L), Mockito.anyString()))
                    .thenReturn(true);

            Response httpResponse = services.finalizeUploadSession(24L, request);
            assertEquals(202, httpResponse.getStatus());
            assertEquals(1, pending.size());

            pending.get(0).run();

            uploadSessions.verify(() -> UploadSessions.failSession(24L, "Missing chunk 0"));
            String failedPoll = services.getUploadSession(24L, request);
            assertTrue(failedPoll.contains("\"status\":\"FAILED\""));
            assertTrue(failedPoll.contains("\"errorMessage\":\"Missing chunk 0\""));
        } finally {
            org.apache.commons.io.FileUtils.deleteQuietly(tempDir.toFile());
        }
    }

    @Test
    public void finalizeUploadSessionReturnsExistingJobForConcurrentCompletedFinalizer() {
        List<Runnable> scheduled = new ArrayList<>();
        RESTServices services = new RESTServices(scheduled::add);
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        UploadSession initial = new UploadSession();
        initial.setId(22L);
        initial.setUserId(22);
        initial.setStatus("READY");
        initial.setBytesReceived(4L);
        initial.setTotalBytes(4L);
        initial.setNextChunkIndex(1);
        initial.setTotalChunks(1);
        UploadSession complete = new UploadSession();
        complete.setId(22L);
        complete.setUserId(22);
        complete.setStatus("COMPLETE");
        complete.setJobId(66L);

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<UploadSessionSecurity> security = Mockito.mockStatic(UploadSessionSecurity.class);
                MockedStatic<UploadSessions> uploadSessions = Mockito.mockStatic(UploadSessions.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(22);
            security.when(() -> UploadSessionSecurity.canUserManageUploadSession(22L, 22))
                    .thenReturn(true);
            uploadSessions
                    .when(() -> UploadSessions.getSession(22L))
                    .thenReturn(Optional.of(initial), Optional.of(complete));
            uploadSessions.when(() -> UploadSessions.markFinalizing(22L)).thenReturn(false);

            Response httpResponse = services.finalizeUploadSession(22L, request);
            String response = httpResponse.getEntity().toString();

            assertEquals(200, httpResponse.getStatus());
            assertTrue(response.contains("\"success\":true"));
            assertTrue(response.contains("\"status\":\"COMPLETE\""));
            assertTrue(response.contains("\"jobId\":66"));
            assertTrue(scheduled.isEmpty());
            uploadSessions.verify(
                    () -> UploadSessions.finalizeSessionWithUploadJob(
                            Mockito.eq(22L), Mockito.anyString(), Mockito.<UploadJob.UploadJobRequest>any()),
                    Mockito.never());
        }
    }

    @Test
    public void finalizeUploadSessionCleansArtifactsWhenSchedulingFails() throws Exception {
        Executor directExecutor = Runnable::run;
        RESTServices services = new RESTServices(directExecutor);
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Path tempDir = benchmarkRoot().resolve("23/20260705/upload-session-schedule-fail");
        Path chunksDir = tempDir.resolve("archive.tgz.part.chunks");
        Path finalArchive = tempDir.resolve("archive.tgz");
        Files.createDirectories(chunksDir);
        Files.write(chunksDir.resolve("chunk_0.bin"), "data".getBytes(StandardCharsets.UTF_8));
        UploadSession session = readySession(23L, 23, tempDir, 4L);

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<UploadSessionSecurity> security = Mockito.mockStatic(UploadSessionSecurity.class);
                MockedStatic<UploadSessions> uploadSessions =
                        Mockito.mockStatic(UploadSessions.class, Mockito.CALLS_REAL_METHODS)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(23);
            security.when(() -> UploadSessionSecurity.canUserManageUploadSession(23L, 23))
                    .thenReturn(true);
            uploadSessions.when(() -> UploadSessions.getSession(23L)).thenReturn(Optional.of(session));
            uploadSessions.when(() -> UploadSessions.markFinalizing(23L)).thenReturn(true);
            uploadSessions
                    .when(() -> UploadSessions.finalizeSessionWithUploadJob(
                            Mockito.eq(23L), Mockito.anyString(), Mockito.<UploadJob.UploadJobRequest>any()))
                    .thenReturn(Optional.empty());
            uploadSessions
                    .when(() -> UploadSessions.failSession(Mockito.eq(23L), Mockito.anyString()))
                    .thenReturn(true);

            Response httpResponse = services.finalizeUploadSession(23L, request);

            assertEquals(202, httpResponse.getStatus());
            assertFalse(Files.exists(chunksDir));
            assertFalse(Files.exists(finalArchive));
            uploadSessions.verify(() -> UploadSessions.failSession(23L, "Failed to schedule upload processing"));
        } finally {
            org.apache.commons.io.FileUtils.deleteQuietly(tempDir.toFile());
        }
    }

    @Test
    public void moveWithAtomicFallbackNoReplaceDoesNotOverwriteTarget() throws Exception {
        Path tempDir = Files.createTempDirectory("rest-services-upload-session-tests");
        Path source = tempDir.resolve("source.bin");
        Path target = tempDir.resolve("target.bin");
        Files.write(source, "source-data".getBytes(StandardCharsets.UTF_8));
        Files.write(target, "target-data".getBytes(StandardCharsets.UTF_8));

        Method method = RESTServices.class.getDeclaredMethod(
                "moveWithAtomicFallbackNoReplace", java.nio.file.Path.class, java.nio.file.Path.class);
        method.setAccessible(true);

        boolean threw = false;
        try {
            method.invoke(null, source, target);
        } catch (InvocationTargetException e) {
            threw = e.getCause() instanceof java.nio.file.FileAlreadyExistsException;
        }

        assertTrue(threw, "Expected FileAlreadyExistsException when target exists");
        assertTrue(Files.exists(target), "Target file should remain present");
        assertTrue(Files.exists(source), "Source file should remain present after failed move");
        assertTrue(new String(Files.readAllBytes(target), StandardCharsets.UTF_8).equals("target-data"));

        Files.deleteIfExists(source);
        Files.deleteIfExists(target);
        Files.deleteIfExists(tempDir);
    }

    @Test
    public void cleanupUploadSessionChunksDeletesChunkDirectory() throws Exception {
        RESTServices services = new RESTServices();
        Path tempDir = benchmarkRoot().resolve("11/20260705/upload-session-cleanup");
        Path chunksDir = tempDir.resolve("archive.tgz.part.chunks");
        Files.createDirectories(chunksDir);
        Files.write(chunksDir.resolve("chunk_0.bin"), "data".getBytes(StandardCharsets.UTF_8));

        UploadSession session = new UploadSession();
        session.setId(11L);
        session.setUserId(11);
        session.setFileName("archive.tgz");
        session.setStagingPath(tempDir.resolve("archive.tgz.part").toString());

        Method method = RESTServices.class.getDeclaredMethod(
                "cleanupUploadSessionChunks", UploadSession.class, java.nio.file.Path.class);
        method.setAccessible(true);
        method.invoke(services, session, chunksDir);

        assertFalse(Files.exists(chunksDir));
        Files.deleteIfExists(tempDir);
    }

    @Test
    public void assembleUploadSessionChunksRemovesAssemblingFileWhenSizeMismatchOccurs() throws Exception {
        RESTServices services = new RESTServices();
        Path tempDir = benchmarkRoot().resolve("12/20260705/upload-session-assemble");
        Path chunksDir = tempDir.resolve("archive.tgz.part.chunks");
        Files.createDirectories(chunksDir);
        Files.write(chunksDir.resolve("chunk_0.bin"), "data".getBytes(StandardCharsets.UTF_8));

        UploadSession session = new UploadSession();
        session.setId(12L);
        session.setUserId(12);
        session.setFileName("archive.tgz");
        session.setStagingPath(tempDir.resolve("archive.tgz.part").toString());
        session.setTotalChunks(1);
        session.setTotalBytes(10L);

        Path finalArchive = tempDir.resolve("archive.tgz");

        Method method = RESTServices.class.getDeclaredMethod(
                "assembleUploadSessionChunks", UploadSession.class, java.nio.file.Path.class, java.nio.file.Path.class);
        method.setAccessible(true);
        ValidatorStatusCode status = (ValidatorStatusCode) method.invoke(services, session, chunksDir, finalArchive);

        assertFalse(status.isSuccess());
        assertFalse(Files.exists(Path.of(session.getStagingPath() + ".assembling")));
        assertFalse(Files.exists(finalArchive));
        org.apache.commons.io.FileUtils.deleteQuietly(tempDir.toFile());
    }

    /**
     * A user deletion removes the session's directory along with the session's row. A chunk request
     * that read the session just before must not create the directory again, and leave its chunk in
     * it (#275).
     */
    @Test
    public void uploadSessionChunkDoesNotRecreateADeletedSessionDirectory() throws Exception {
        RESTServices services = new RESTServices();
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Path userDir = benchmarkRoot().resolve("4343");
        Path sessionDir = userDir.resolve("20261023-10.00.00.000/upload-session-deleted");
        org.apache.commons.io.FileUtils.deleteQuietly(userDir.toFile());
        UploadSession session = new UploadSession();
        session.setId(4343L);
        session.setUserId(4343);
        session.setFileName("AllProblems.tgz");
        session.setStagingPath(sessionDir.resolve("AllProblems.tgz.part").toString());
        session.setTotalBytes(4L);
        session.setChunkSize(4);
        session.setTotalChunks(1);
        session.setStatus("UPLOADING");

        Mockito.when(request.getContentLengthLong()).thenReturn(4L);
        Mockito.when(request.getInputStream()).thenReturn(servletInputStream("data".getBytes(StandardCharsets.UTF_8)));

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<UploadSessionSecurity> security = Mockito.mockStatic(UploadSessionSecurity.class);
                MockedStatic<UploadSessions> uploadSessions = Mockito.mockStatic(UploadSessions.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(4343);
            security.when(() -> UploadSessionSecurity.canUserManageUploadSession(4343L, 4343))
                    .thenReturn(true);
            uploadSessions.when(() -> UploadSessions.getSession(4343L)).thenReturn(Optional.of(session));
            uploadSessions.when(() -> UploadSessions.isChunkRecorded(4343L, 0)).thenReturn(false);
            // The session's row went with its user.
            uploadSessions
                    .when(() -> UploadSessions.recordChunkIfAbsent(4343L, 0, 4))
                    .thenReturn(false);

            String response = services.uploadSessionChunk(4343L, 0, request);

            assertFalse(Files.exists(userDir), "the deleted user's directory is created again");
            assertTrue(response.contains("\"success\":false"), response);
        } finally {
            org.apache.commons.io.FileUtils.deleteQuietly(userDir.toFile());
        }
    }

    private Path benchmarkRoot() throws Exception {
        Path root = Path.of(R.getBenchmarkPath()).toAbsolutePath().normalize();
        Files.createDirectories(root);
        return root;
    }

    private ServletInputStream servletInputStream(byte[] content) {
        ByteArrayInputStream input = new ByteArrayInputStream(content);
        return new ServletInputStream() {
            @Override
            public int read() {
                return input.read();
            }

            @Override
            public boolean isFinished() {
                return input.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener readListener) {
                // Not used in tests.
            }
        };
    }

    private UploadSession readySession(long sessionId, int userId, Path sessionDir, long totalBytes) {
        UploadSession session = new UploadSession();
        session.setId(sessionId);
        session.setUserId(userId);
        session.setSpaceId(4);
        session.setFileName("archive.tgz");
        session.setStagingPath(sessionDir.resolve("archive.tgz.part").toString());
        session.setStatus("READY");
        session.setBytesReceived(totalBytes);
        session.setTotalBytes(totalBytes);
        session.setNextChunkIndex(1);
        session.setTotalChunks(1);
        session.setUploadMethod("dump");
        session.setBenchmarkTypeId(1);
        return session;
    }
}
