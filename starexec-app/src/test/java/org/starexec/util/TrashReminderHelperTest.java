package org.starexec.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.starexec.constants.R;
import org.starexec.data.to.TrashSummary;
import org.starexec.data.to.User;

public class TrashReminderHelperTest {

	private static final long ONE_GIB = 1024L * 1024L * 1024L;
	private static final long TEN_MIN_MS = 600_000L;

	@BeforeEach
	public void resetVersions() {
		TrashReminderHelper.clearInvalidationVersionsForTesting();
	}

	@Test
	public void shouldRemindHandlesEmptyThresholdsQuotaEdgeCasesAndOverflow() {
		// Empty trash never triggers, even with small or zero quota
		assertFalse(TrashReminderHelper.shouldRemind(null, ONE_GIB, ONE_GIB, 10, 500));
		assertFalse(TrashReminderHelper.shouldRemind(TrashSummary.EMPTY, 0L, ONE_GIB, 10, 500));
		assertFalse(TrashReminderHelper.shouldRemind(TrashSummary.EMPTY, ONE_GIB, ONE_GIB, 10, 500));

		// Below all thresholds
		TrashSummary small = new TrashSummary(2, 10, 50L * 1024L * 1024L); // 50 MiB, 12 items
		assertFalse(TrashReminderHelper.shouldRemind(small, 10L * ONE_GIB, ONE_GIB, 10, 500));

		// Absolute byte threshold (>= 1 GiB)
		TrashSummary bigBytes = new TrashSummary(1, 0, ONE_GIB);
		assertTrue(TrashReminderHelper.shouldRemind(bigBytes, 100L * ONE_GIB, ONE_GIB, 10, 500));

		// Quota percentage threshold (>= 10% of 500 MiB = 50 MiB)
		TrashSummary quotaHit = new TrashSummary(0, 5, 50L * 1024L * 1024L);
		assertTrue(TrashReminderHelper.shouldRemind(quotaHit, 500L * 1024L * 1024L, ONE_GIB, 10, 500));

		// Zero or unlimited quota must not divide by zero or overflow
		assertFalse(TrashReminderHelper.shouldRemind(small, 0L, ONE_GIB, 10, 500));
		assertFalse(TrashReminderHelper.shouldRemind(small, -1L, ONE_GIB, 10, 500));
		assertFalse(TrashReminderHelper.shouldRemind(
				new TrashSummary(1, 1, 100L), Long.MAX_VALUE, ONE_GIB, 10, 500));
		assertTrue(TrashReminderHelper.shouldRemind(
				new TrashSummary(1, 1, Long.MAX_VALUE / 5), Long.MAX_VALUE, 0L, 10, 500));

		// Item count threshold (>= 500 small items even if bytes are tiny)
		TrashSummary manySmall = new TrashSummary(100, 400, 1024L);
		assertTrue(TrashReminderHelper.shouldRemind(manySmall, 100L * ONE_GIB, ONE_GIB, 10, 500));
	}

	@Test
	public void publicUnauthenticatedLocalAndRecycleBinRequestsNeverQueryDatabase() {
		AtomicInteger calls = new AtomicInteger(0);
		AtomicLong clock = new AtomicLong(1_000_000L);

		// Unauthenticated (no session)
		HttpServletRequest anonReq = mockRequest("/starexec/public/about.jsp", null);
		assertEquals("", TrashReminderHelper.renderBannerHtmlIfNeeded(
				anonReq, false, "/starexec", uid -> { calls.incrementAndGet(); return new TrashSummary(0, 600, ONE_GIB); },
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS));
		assertEquals(0, calls.get());

		// Public user in session
		User publicUser = new User();
		publicUser.setId(R.PUBLIC_USER_ID);
		HttpSession publicSession = mockSession(publicUser);
		assertEquals("", TrashReminderHelper.renderBannerHtmlIfNeeded(
				mockRequest("/starexec/secure/explore/spaces.jsp", publicSession),
				false, "/starexec", uid -> { calls.incrementAndGet(); return new TrashSummary(0, 600, ONE_GIB); },
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS));
		assertEquals(0, calls.get());

		// Local job page
		User user = authenticatedUser(42, 10L * ONE_GIB);
		HttpSession session = mockSession(user);
		assertEquals("", TrashReminderHelper.renderBannerHtmlIfNeeded(
				mockRequest("/starexec/secure/details/job.jsp", session),
				true, "/starexec", uid -> { calls.incrementAndGet(); return new TrashSummary(0, 600, ONE_GIB); },
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS));
		assertEquals(0, calls.get());

		// Already on recycleBin.jsp
		assertEquals("", TrashReminderHelper.renderBannerHtmlIfNeeded(
				mockRequest("/starexec/secure/details/recycleBin.jsp", session),
				false, "/starexec", uid -> { calls.incrementAndGet(); return new TrashSummary(0, 600, ONE_GIB); },
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS));
		assertEquals(0, calls.get());
	}

	@Test
	public void cachesSummaryInSessionExpiresAfterTtlAndInvalidatesAcrossSessions() {
		User user = authenticatedUser(42, 10L * ONE_GIB);
		HttpSession sessionA = mockSession(user);
		HttpSession sessionB = mockSession(user);
		HttpServletRequest reqA = mockRequest("/starexec/secure/explore/spaces.jsp", sessionA);
		HttpServletRequest reqB = mockRequest("/starexec/secure/explore/spaces.jsp", sessionB);
		AtomicInteger calls = new AtomicInteger(0);
		AtomicLong clock = new AtomicLong(1_000_000L);
		TrashSummary[] current = { new TrashSummary(10, 550, 2L * ONE_GIB) };

		// First render loads once and caches in sessionA
		String html1 = TrashReminderHelper.renderBannerHtmlIfNeeded(
				reqA, false, "/starexec", uid -> { calls.incrementAndGet(); return current[0]; },
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS);
		assertTrue(html1.contains("id='trash-size-reminder'"));
		assertTrue(html1.contains("560 items"));
		assertEquals(1, calls.get());

		// Second render within TTL hits sessionA cache (0 additional loads)
		clock.addAndGet(60_000L);
		String html2 = TrashReminderHelper.renderBannerHtmlIfNeeded(
				reqA, false, "/starexec", uid -> { calls.incrementAndGet(); return current[0]; },
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS);
		assertEquals(html1, html2);
		assertEquals(1, calls.get());

		// Populate sessionB too
		TrashReminderHelper.renderBannerHtmlIfNeeded(
				reqB, false, "/starexec", uid -> { calls.incrementAndGet(); return current[0]; },
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS);
		assertEquals(2, calls.get());

		// Invalidate via sessionA (e.g. user emptied trash) -> clears sessionA AND bumps version for sessionB
		current[0] = TrashSummary.EMPTY;
		TrashReminderHelper.invalidate(reqA, 42);

		assertEquals("", TrashReminderHelper.renderBannerHtmlIfNeeded(
				reqA, false, "/starexec", uid -> { calls.incrementAndGet(); return current[0]; },
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS));
		assertEquals(3, calls.get());

		assertEquals("", TrashReminderHelper.renderBannerHtmlIfNeeded(
				reqB, false, "/starexec", uid -> { calls.incrementAndGet(); return current[0]; },
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS));
		assertEquals(4, calls.get());

		// Advance clock past TTL -> refreshes automatically
		current[0] = new TrashSummary(0, 500, 100L);
		clock.addAndGet(TEN_MIN_MS + 1L);
		String htmlAfterTtl = TrashReminderHelper.renderBannerHtmlIfNeeded(
				reqA, false, "/starexec", uid -> { calls.incrementAndGet(); return current[0]; },
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS);
		assertTrue(htmlAfterTtl.contains("500 items"));
		assertEquals(5, calls.get());
	}

	@Test
	public void failsOpenOnLoaderErrorWithoutCachingFailure() {
		User user = authenticatedUser(99, 10L * ONE_GIB);
		HttpSession session = mockSession(user);
		HttpServletRequest req = mockRequest("/starexec/secure/index.jsp", session);
		AtomicLong clock = new AtomicLong(1_000_000L);
		AtomicInteger calls = new AtomicInteger(0);

		// Throwing loader fails open
		assertEquals("", TrashReminderHelper.renderBannerHtmlIfNeeded(
				req, false, "/starexec", uid -> {
					calls.incrementAndGet();
					throw new RuntimeException("simulated DB outage");
				},
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS));
		assertEquals(1, calls.get());

		// Returning null also fails open and is not cached
		assertEquals("", TrashReminderHelper.renderBannerHtmlIfNeeded(
				req, false, "/starexec", uid -> { calls.incrementAndGet(); return null; },
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS));
		assertEquals(2, calls.get());

		// Recovery succeeds on the very next request without waiting for TTL
		String recovered = TrashReminderHelper.renderBannerHtmlIfNeeded(
				req, false, "/starexec", uid -> {
					calls.incrementAndGet();
					return new TrashSummary(1, 0, ONE_GIB);
				},
				clock::get, ONE_GIB, 10, 500, TEN_MIN_MS);
		assertTrue(recovered.contains("1 item"));
		assertEquals(3, calls.get());
	}

	@Test
	public void formatBannerHtmlEscapesRootAndEmitsAccessibleMarkup() {
		String html = TrashReminderHelper.formatBannerHtml(
				new TrashSummary(3, 7, 2L * ONE_GIB),
				17,
				"/starexec'\"<>");
		assertTrue(html.contains("id='trash-size-reminder'"));
		assertTrue(html.contains("class='trash-reminder alert alert--info'"));
		assertTrue(html.contains("role='status'"));
		assertTrue(html.contains("data-user-id='17'"));
		assertTrue(html.contains("data-trash-items='10'"));
		assertTrue(html.contains("aria-label='Dismiss trash bin reminder'"));
		assertFalse(html.contains("/starexec'\"<>"));
	}

	private static User authenticatedUser(int id, long diskQuota) {
		User u = new User();
		u.setId(id);
		u.setDiskQuota(diskQuota);
		return u;
	}

	private static HttpSession mockSession(User user) {
		Map<String, Object> attrs = new HashMap<>();
		if (user != null) {
			attrs.put(SessionUtil.USER, user);
		}
		return (HttpSession) Proxy.newProxyInstance(
				HttpSession.class.getClassLoader(),
				new Class<?>[] { HttpSession.class },
				(proxy, method, args) -> {
					switch (method.getName()) {
						case "getAttribute":
							return attrs.get(args[0]);
						case "setAttribute":
							attrs.put((String) args[0], args[1]);
							return null;
						case "removeAttribute":
							attrs.remove(args[0]);
							return null;
						default:
							return null;
					}
				});
	}

	private static HttpServletRequest mockRequest(String uri, HttpSession session) {
		return (HttpServletRequest) Proxy.newProxyInstance(
				HttpServletRequest.class.getClassLoader(),
				new Class<?>[] { HttpServletRequest.class },
				(proxy, method, args) -> {
					switch (method.getName()) {
						case "getRequestURI":
							return uri;
						case "getSession":
							return session;
						default:
							return null;
					}
				});
	}
}
