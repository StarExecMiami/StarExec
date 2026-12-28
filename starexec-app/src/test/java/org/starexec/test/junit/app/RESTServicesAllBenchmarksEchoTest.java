package org.starexec.test.junit.app;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.app.RESTServices;
import org.starexec.data.database.Benchmarks;
import org.starexec.data.security.SpaceSecurity;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.Benchmark;
import org.starexec.util.SessionUtil;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies that {@code RESTServices#getAllBenchmarksInSpace} echoes valid non-negative
 * DataTables {@code sEcho} values and falls back to {@code 1} (never {@code -1}) when
 * {@code sEcho} is absent, negative, or non-numeric.
 */
public class RESTServicesAllBenchmarksEchoTest {

	private static Benchmark sampleBenchmark(int id, String name) {
		Benchmark b = new Benchmark();
		b.setId(id);
		b.setName(name);
		return b;
	}

	private static JsonObject invokeEndpoint(String sEchoParam) {
		RESTServices services = new RESTServices();
		HttpServletRequest request = mock(HttpServletRequest.class);
		when(request.getParameter("sEcho")).thenReturn(sEchoParam);

		try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
			 MockedStatic<SpaceSecurity> spaceSecurity = Mockito.mockStatic(SpaceSecurity.class);
			 MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class)) {
			sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(7);
			spaceSecurity.when(() -> SpaceSecurity.canUserSeeSpace(42, 7))
					.thenReturn(new ValidatorStatusCode(true));
			benchmarks.when(() -> Benchmarks.getBySpace(42))
					.thenReturn(List.of(sampleBenchmark(10, "b1.smt2"), sampleBenchmark(11, "b2.smt2")));

			String rawJson = services.getAllBenchmarksInSpace(42, request);
			return JsonParser.parseString(rawJson).getAsJsonObject();
		}
	}

	@ParameterizedTest
	@CsvSource({"0,0", "1,1", "2,2", "17,17"})
	public void echoesValidNonNegativeSEchoValues(String requested, int expected) {
		JsonObject page = invokeEndpoint(requested);
		assertEquals(expected, page.get("sEcho").getAsInt());
		assertEquals(2, page.get("iTotalRecords").getAsInt());
		assertEquals(2, page.get("iTotalDisplayRecords").getAsInt());
		assertEquals(2, page.getAsJsonArray("aaData").size());
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = {"-1", "-42", "abc", "1.5", "   "})
	public void fallsBackToOneWhenSEchoIsMissingNegativeOrInvalid(String invalidEcho) {
		JsonObject page = invokeEndpoint(invalidEcho);
		int sEcho = page.get("sEcho").getAsInt();
		assertEquals(1, sEcho, "invalid or missing sEcho must fall back to 1 rather than -1");
		assertTrue(sEcho >= 1);
	}

	@Test
	public void neverReturnsNegativeSEcho() {
		JsonObject page = invokeEndpoint(null);
		assertTrue(page.get("sEcho").getAsInt() >= 0, "sEcho must never be negative");
	}
}
