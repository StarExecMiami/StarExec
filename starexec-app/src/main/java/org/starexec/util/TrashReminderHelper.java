package org.starexec.util;

import org.starexec.config.EnvironmentConfig;
import org.starexec.constants.R;
import org.starexec.data.database.Users;
import org.starexec.data.security.GeneralSecurity;
import org.starexec.data.to.TrashSummary;
import org.starexec.data.to.User;
import org.starexec.logger.StarLogger;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.io.Serializable;
import java.math.BigInteger;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;

/**
 * Evaluates and renders the per-user trash bin size/count reminder banner.
 *
 * <p>Design invariants:
 * <ul>
 *   <li>Zero database queries for public, unauthenticated, local job, or recycle-bin views.</li>
 *   <li>Per-session caching with a bounded TTL ({@code STAREXEC_TRASH_REMINDER_CACHE_TTL_SECONDS})
 *       combined with a lightweight per-user invalidation version so mutations across tabs,
 *       background threads, or admin actions invalidate cached summaries promptly.</li>
 *   <li>Strict fail-open behavior: any lookup or formatting failure logs a warning and omits
 *       the banner so page rendering is never disrupted.</li>
 * </ul>
 */
public final class TrashReminderHelper {
	private static final StarLogger log = StarLogger.getLogger(TrashReminderHelper.class);

	static final String SESSION_CACHE_ATTR = "starexec.trashSummaryCache";
	private static final int MAX_TRACKED_INVALIDATION_USERS = 10_000;
	private static final ConcurrentHashMap<Integer, AtomicLong> USER_INVALIDATION_VERSIONS =
			new ConcurrentHashMap<>();

	private TrashReminderHelper() {}

	/**
	 * Session-scoped cached trash summary with expiration timestamp and invalidation epoch.
	 */
	static final class CachedTrashSummary implements Serializable {
		private static final long serialVersionUID = 1L;

		final int userId;
		final TrashSummary summary;
		final long expiresAtMs;
		final long invalidationVersion;

		CachedTrashSummary(int userId, TrashSummary summary, long expiresAtMs, long invalidationVersion) {
			this.userId = userId;
			this.summary = summary;
			this.expiresAtMs = expiresAtMs;
			this.invalidationVersion = invalidationVersion;
		}
	}

	/**
	 * Invalidates the cached trash summary for the calling session and bumps the user's
	 * process-wide invalidation version so other sessions refresh on their next request.
	 */
	public static void invalidate(HttpServletRequest request, int userId) {
		if (request != null) {
			try {
				HttpSession session = request.getSession(false);
				if (session != null) {
					session.removeAttribute(SESSION_CACHE_ATTR);
				}
			} catch (IllegalStateException e) {
				// Session already invalidated; nothing to remove.
			}
		}
		invalidateForUser(userId);
	}

	/**
	 * Bumps the per-user invalidation version without requiring an {@link HttpServletRequest}
	 * (for example, in background threads or when an admin mutates another user's primitives).
	 */
	public static void invalidateForUser(int userId) {
		if (userId <= 0 || userId == R.PUBLIC_USER_ID) {
			return;
		}
		if (USER_INVALIDATION_VERSIONS.size() > MAX_TRACKED_INVALIDATION_USERS
				&& !USER_INVALIDATION_VERSIONS.containsKey(userId)) {
			USER_INVALIDATION_VERSIONS.clear();
		}
		USER_INVALIDATION_VERSIONS
				.computeIfAbsent(userId, ignored -> new AtomicLong(0L))
				.incrementAndGet();
	}

	static long currentInvalidationVersion(int userId) {
		AtomicLong version = USER_INVALIDATION_VERSIONS.get(userId);
		return version == null ? 0L : version.get();
	}

	static void clearInvalidationVersionsForTesting() {
		USER_INVALIDATION_VERSIONS.clear();
	}

	/**
	 * Evaluates whether the trash reminder should be shown based on size, quota ratio, or item count.
	 * Safe against null summaries, empty trash, zero/unlimited disk quota, and 64-bit multiplication overflow.
	 */
	public static boolean shouldRemind(
			TrashSummary summary,
			long diskQuotaBytes,
			long thresholdBytes,
			int quotaPercent,
			int itemCountThreshold) {
		if (summary == null || summary.isEmpty()) {
			return false;
		}
		if (thresholdBytes > 0L && summary.getTotalBytes() >= thresholdBytes) {
			return true;
		}
		if (quotaPercent > 0 && diskQuotaBytes > 0L && summary.getTotalBytes() > 0L) {
			BigInteger lhs = BigInteger.valueOf(summary.getTotalBytes()).multiply(BigInteger.valueOf(100L));
			BigInteger rhs = BigInteger.valueOf(diskQuotaBytes).multiply(BigInteger.valueOf(quotaPercent));
			if (lhs.compareTo(rhs) >= 0) {
				return true;
			}
		}
		return itemCountThreshold > 0 && summary.getTotalItemCount() >= itemCountThreshold;
	}

	/**
	 * Renders the trash reminder HTML for the current request if the user is authenticated,
	 * not already viewing the recycle bin, and exceeds configured thresholds.
	 *
	 * <p>Always fails open: returns an empty string on any error.
	 */
	public static String renderBannerHtmlIfNeeded(
			HttpServletRequest request,
			boolean isLocalJobPage,
			String starexecRoot) {
		return renderBannerHtmlIfNeeded(
				request,
				isLocalJobPage,
				starexecRoot,
				Users::getTrashSummary,
				System::currentTimeMillis,
				EnvironmentConfig.getTrashReminderBytes(),
				EnvironmentConfig.getTrashReminderQuotaPercent(),
				EnvironmentConfig.getTrashReminderItemCount(),
				EnvironmentConfig.getTrashReminderCacheTtlSeconds() * 1000L);
	}

	static String renderBannerHtmlIfNeeded(
			HttpServletRequest request,
			boolean isLocalJobPage,
			String starexecRoot,
			IntFunction<TrashSummary> summaryLoader,
			LongSupplier clockMs,
			long thresholdBytes,
			int quotaPercent,
			int itemCountThreshold,
			long cacheTtlMs) {
		if (request == null || isLocalJobPage) {
			return "";
		}
		try {
			String uri = request.getRequestURI();
			if (uri != null && uri.endsWith("/secure/details/recycleBin.jsp")) {
				return "";
			}

			HttpSession session = request.getSession(false);
			if (session == null) {
				return "";
			}
			Object userObj = session.getAttribute(SessionUtil.USER);
			if (!(userObj instanceof User)) {
				return "";
			}
			User user = (User) userObj;
			int userId = user.getId();
			if (userId <= 0 || userId == R.PUBLIC_USER_ID) {
				return "";
			}

			TrashSummary summary = getCachedOrLoad(session, userId, summaryLoader, clockMs, cacheTtlMs);
			if (summary == null) {
				return "";
			}
			if (!shouldRemind(summary, user.getDiskQuota(), thresholdBytes, quotaPercent, itemCountThreshold)) {
				return "";
			}
			return formatBannerHtml(summary, userId, starexecRoot);
		} catch (Exception e) {
			log.warn("renderBannerHtmlIfNeeded", "Failed to evaluate trash reminder banner; skipping", e);
			return "";
		}
	}

	private static TrashSummary getCachedOrLoad(
			HttpSession session,
			int userId,
			IntFunction<TrashSummary> summaryLoader,
			LongSupplier clockMs,
			long cacheTtlMs) {
		long nowMs = clockMs.getAsLong();
		long version = currentInvalidationVersion(userId);

		Object cachedObj = session.getAttribute(SESSION_CACHE_ATTR);
		if (cachedObj instanceof CachedTrashSummary) {
			CachedTrashSummary cached = (CachedTrashSummary) cachedObj;
			if (cached.userId == userId
					&& cached.invalidationVersion == version
					&& nowMs < cached.expiresAtMs
					&& cached.summary != null) {
				return cached.summary;
			}
		}

		TrashSummary loaded = summaryLoader.apply(userId);
		if (loaded == null) {
			return null;
		}
		long versionAfterLoad = currentInvalidationVersion(userId);
		if (versionAfterLoad == version && cacheTtlMs > 0L) {
			session.setAttribute(
					SESSION_CACHE_ATTR,
					new CachedTrashSummary(userId, loaded, nowMs + cacheTtlMs, version));
		}
		return loaded;
	}

	/**
	 * Formats the accessible, XSS-safe HTML markup for the trash bin reminder banner.
	 */
	public static String formatBannerHtml(TrashSummary summary, int userId, String starexecRoot) {
		if (summary == null || summary.isEmpty()) {
			return "";
		}
		String root = starexecRoot == null ? "" : starexecRoot.trim();
		while (root.endsWith("/")) {
			root = root.substring(0, root.length() - 1);
		}
		String recycleUrl = root + "/secure/details/recycleBin.jsp";
		String safeUrl = GeneralSecurity.getHTMLAttributeSafeString(recycleUrl);

		long itemCount = summary.getTotalItemCount();
		String itemLabel = itemCount == 1L ? "item" : "items";
		String sizeLabel = Util.byteCountToDisplaySize(summary.getTotalBytes());
		String message = "Your trash bin currently holds " + sizeLabel + " (" + itemCount + " " + itemLabel
				+ "). Emptying it frees disk quota and helps keep StarExec fast.";
		String safeMessage = GeneralSecurity.getHTMLSafeString(message);

		return "<div id='trash-size-reminder' class='trash-reminder alert alert--info'"
				+ " role='status' aria-live='polite' aria-atomic='true'"
				+ " data-user-id='" + userId + "'"
				+ " data-trash-bytes='" + summary.getTotalBytes() + "'"
				+ " data-trash-items='" + itemCount + "'>"
				+ "<span class='alert__icon' aria-hidden='true'>"
				+ "<svg width='20' height='20' viewBox='0 0 24 24' fill='none' stroke='currentColor' stroke-width='2' stroke-linecap='round' stroke-linejoin='round'>"
				+ "<circle cx='12' cy='12' r='10'></circle>"
				+ "<line x1='12' y1='16' x2='12' y2='12'></line>"
				+ "<line x1='12' y1='8' x2='12.01' y2='8'></line>"
				+ "</svg>"
				+ "</span>"
				+ "<div class='alert__content'><p class='alert__message'>"
				+ safeMessage
				+ " <a class='status-message__link' href='" + safeUrl + "'>Manage Trash Bin</a>"
				+ "</p></div>"
				+ "<button type='button' class='alert__close' aria-label='Dismiss trash bin reminder'>&times;</button>"
				+ "</div>";
	}
}
