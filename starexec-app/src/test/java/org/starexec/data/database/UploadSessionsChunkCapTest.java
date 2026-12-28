package org.starexec.data.database;

import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.app.RESTServices;
import org.starexec.config.EnvironmentConfig;
import org.starexec.constants.R;
import org.starexec.data.security.UploadSecurity;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.Permission;
import org.starexec.data.to.Processor;
import org.starexec.data.to.UploadSession;
import org.starexec.data.to.UploadSessionCreateRequest;
import org.starexec.util.SessionUtil;
import org.starexec.util.Validator;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.Response;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies that resumable upload session creation enforces upper and lower bounds on
 * {@code totalBytes} and derived {@code totalChunks} at both the REST validation boundary
 * and {@link UploadSessions#createSession}, preventing integer overflow / saturation to
 * {@link Integer#MAX_VALUE} and unbounded PostgreSQL {@code generate_series} scans.
 */
public class UploadSessionsChunkCapTest {

	private static UploadSessionCreateRequest requestWithBytes(long totalBytes) {
		return new Gson().fromJson(
				"{\"fileName\":\"bench.tgz\",\"totalBytes\":" + totalBytes
						+ ",\"spaceId\":3,\"uploadMethod\":\"dump\",\"benchmarkTypeId\":1}",
				UploadSessionCreateRequest.class);
	}

	private static ValidatorStatusCode invokeValidate(RESTServices services, UploadSessionCreateRequest body,
			HttpServletRequest req) throws Exception {
		Method m = RESTServices.class.getDeclaredMethod(
				"validateUploadSessionCreateRequest", UploadSessionCreateRequest.class, HttpServletRequest.class);
		m.setAccessible(true);
		return (ValidatorStatusCode) m.invoke(services, body, req);
	}

	@Test
	public void restValidationRejectsExtremeAndOverflowingTotalBytes() throws Exception {
		RESTServices services = new RESTServices();
		HttpServletRequest req = mock(HttpServletRequest.class);
		Permission perm = new Permission(true);

		try (MockedStatic<Validator> validator = mockStatic(Validator.class);
			 MockedStatic<Processors> processors = mockStatic(Processors.class);
			 MockedStatic<SessionUtil> sessionUtil = mockStatic(SessionUtil.class)) {
			validator.when(() -> Validator.isValidArchiveType("bench.tgz")).thenReturn(true);
			processors.when(() -> Processors.get(1)).thenReturn(new Processor());
			sessionUtil.when(() -> SessionUtil.getUserId(req)).thenReturn(7);
			sessionUtil.when(() -> SessionUtil.getPermission(req, 3)).thenReturn(perm);

			assertFalse(
					invokeValidate(services, requestWithBytes(Long.MAX_VALUE), req).isSuccess(),
					"Long.MAX_VALUE totalBytes must be rejected before creating an upload session");
			assertFalse(
					invokeValidate(services, requestWithBytes(1024L * 1024 * 1024 * 1024), req).isSuccess(),
					"1 TiB archive exceeding configured upload limit must be rejected");
			assertFalse(
					invokeValidate(services, requestWithBytes(0L), req).isSuccess(),
					"zero totalBytes must be rejected");
			assertFalse(
					invokeValidate(services, requestWithBytes(-1024L), req).isSuccess(),
					"negative totalBytes must be rejected");
			assertTrue(
					invokeValidate(services, requestWithBytes(16L * 1024 * 1024), req).isSuccess(),
					"valid 16 MiB archive within configured bounds must be accepted");
		}
	}

	@Test
	public void createSessionRefusesExtremeTotalBytesWithoutTouchingDbOrDisk(@TempDir File tmp) throws Exception {
		Connection con = mock(Connection.class);
		PreparedStatement insert = mock(PreparedStatement.class);
		ResultSet keys = mock(ResultSet.class);
		when(con.prepareStatement(anyString(), anyInt())).thenReturn(insert);
		when(insert.executeUpdate()).thenReturn(1);
		when(insert.getGeneratedKeys()).thenReturn(keys);
		when(keys.next()).thenReturn(true);
		when(keys.getLong(1)).thenReturn(99L);

		File benchRoot = new File(tmp, "benchmarks");
		assertTrue(benchRoot.mkdirs());

		try (MockedStatic<R> r = mockStatic(R.class);
			 MockedStatic<Common> common = mockStatic(Common.class, Mockito.CALLS_REAL_METHODS)) {
			r.when(R::getBenchmarkPath).thenReturn(benchRoot.getAbsolutePath());
			common.when(Common::getConnection).thenReturn(con);

			Optional<UploadSession> extreme = UploadSessions.createSession(5, requestWithBytes(Long.MAX_VALUE));
			Optional<UploadSession> zero = UploadSessions.createSession(5, requestWithBytes(0L));
			Optional<UploadSession> negative = UploadSessions.createSession(5, requestWithBytes(-1L));

			assertFalse(extreme.isPresent(), "UploadSessions.createSession must reject Long.MAX_VALUE");
			assertFalse(zero.isPresent(), "UploadSessions.createSession must reject 0 bytes");
			assertFalse(negative.isPresent(), "UploadSessions.createSession must reject negative bytes");
			verify(con, never()).prepareStatement(anyString(), anyInt());
			verify(insert, never()).executeUpdate();
			assertEquals(0, benchRoot.list().length, "rejected sizing must not create any staging directory");
		}
	}

	@Test
	public void computeValidatedTotalChunksEnforcesBoundariesAndAvoidsOverflow() {
		assertEquals(1, UploadSessions.computeValidatedTotalChunks(1L, 8, 1024L, 100));
		assertEquals(1, UploadSessions.computeValidatedTotalChunks(8L, 8, 1024L, 100));
		assertEquals(2, UploadSessions.computeValidatedTotalChunks(9L, 8, 1024L, 100));
		assertEquals(100, UploadSessions.computeValidatedTotalChunks(800L, 8, 1024L, 100));

		// Exceeding maxChunks even while totalBytes <= maxTotalBytes
		assertThrows(IllegalArgumentException.class,
				() -> UploadSessions.computeValidatedTotalChunks(801L, 8, 1024L, 100));
		// Invalid chunkSize <= 0
		assertThrows(IllegalArgumentException.class,
				() -> UploadSessions.computeValidatedTotalChunks(100L, 0, 1024L, 100));
		assertThrows(IllegalArgumentException.class,
				() -> UploadSessions.computeValidatedTotalChunks(100L, -8, 1024L, 100));
		// Hard ceiling clamp even if caller passes Integer.MAX_VALUE as maxChunks
		long justOverHardCap = ((long) EnvironmentConfig.HARD_MAX_UPLOAD_SESSION_CHUNKS) * 8L + 1L;
		assertThrows(IllegalArgumentException.class,
				() -> UploadSessions.computeValidatedTotalChunks(
						justOverHardCap, 8, Long.MAX_VALUE, Integer.MAX_VALUE));
		// Overflowing totalBytes
		assertThrows(IllegalArgumentException.class,
				() -> UploadSessions.computeValidatedTotalChunks(
						Long.MAX_VALUE, 1, Long.MAX_VALUE, Integer.MAX_VALUE));
	}

	@Test
	public void createUploadSessionEndpointReturnsHttp400ForExcessiveTotalBytes() throws Exception {
		RESTServices services = new RESTServices();
		HttpServletRequest req = mock(HttpServletRequest.class);
		byte[] bodyBytes = ("{\"fileName\":\"bench.tgz\",\"totalBytes\":" + Long.MAX_VALUE
				+ ",\"spaceId\":3,\"uploadMethod\":\"dump\",\"benchmarkTypeId\":1}")
				.getBytes(StandardCharsets.UTF_8);
		ByteArrayInputStream bais = new ByteArrayInputStream(bodyBytes);
		ServletInputStream sis = new ServletInputStream() {
			@Override public int read() { return bais.read(); }
			@Override public boolean isFinished() { return bais.available() == 0; }
			@Override public boolean isReady() { return true; }
			@Override public void setReadListener(ReadListener readListener) {}
		};
		when(req.getInputStream()).thenReturn(sis);

		try (MockedStatic<UploadSecurity> uploadSecurity = mockStatic(UploadSecurity.class);
			 MockedStatic<Validator> validator = mockStatic(Validator.class);
			 MockedStatic<UploadSessions> uploadSessions = mockStatic(UploadSessions.class, Mockito.CALLS_REAL_METHODS)) {
			uploadSecurity.when(UploadSecurity::uploadsFrozen).thenReturn(false);
			validator.when(() -> Validator.isValidArchiveType("bench.tgz")).thenReturn(true);

			Response httpResponse = services.createUploadSession(req);
			assertEquals(400, httpResponse.getStatus(), "excessive totalBytes must return HTTP 400");
			assertTrue(httpResponse.getEntity().toString().contains("\"success\":false"));
			uploadSessions.verify(() -> UploadSessions.createSession(anyInt(), Mockito.any()), never());
		}
	}
}
