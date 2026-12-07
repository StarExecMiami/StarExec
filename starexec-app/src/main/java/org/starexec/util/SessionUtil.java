package org.starexec.util;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.Collection;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.starexec.constants.R;
import org.starexec.data.database.Permissions;
import org.starexec.data.database.Spaces;
import org.starexec.data.to.Permission;
import org.starexec.data.to.User;
import org.starexec.logger.StarLogger;

/**
 * Contains handy methods for accessing data within a user's session
 * @author Tyler Jensen
 */
public class SessionUtil {
    private static final StarLogger log = StarLogger.getLogger(SessionUtil.class);
    public static final String USER = "user"; // The string we store the user's User object under
    public static final String PERMISSION_CACHE =
            "perm"; // The string we store the user's permission cache object under
    private static final String PERMISSION_CACHE_EPOCH = "perm_epoch";
    private static final ConcurrentHashMap<Integer, AtomicLong> USER_PERMISSION_EPOCHS = new ConcurrentHashMap<>();
    /**
     * @param request The request to retrieve the user object from
     * @return The user object representing the currently logged in user
     */
    public static User getUser(HttpServletRequest request) {
        final String method = "getUser";

        // If they have a valid session, then check for the user object
        User u = null;
        try {
            HttpSession session = request.getSession(false);
            if (session != null) {
                u = (User) session.getAttribute(SessionUtil.USER);
            }
        } catch (Exception e) {
            log.trace(method, "Exception getting user: " + e.getMessage(), e);
        }

        // Only log when there's an issue (reduce log spam)
        if (u == null && request.getSession(false) != null) {
            log.trace(method, "User session exists but user not found in session");
        }

        return u;
    }
    /**
     * @param request The request to get the user's id from
     * @return The current user's id
     */
    public static int getUserId(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return R.PUBLIC_USER_ID;
        }
        return SessionUtil.getUserId(session);
    }

    /**
     * @param session The session to get the user's id from
     * @return The current user's id
     */
    private static int getUserId(HttpSession session) {
        if (session.getAttribute(SessionUtil.USER) == null) {
            return R.PUBLIC_USER_ID;
        }
        return ((User) session.getAttribute(SessionUtil.USER)).getId();
    }

    /**
     * @param request The request to get the user's cache from
     * @return The current user's permission cache
     */
    public static HashMap<Integer, Permission> getPermissionCache(HttpServletRequest request) {
        return SessionUtil.getPermissionCache(request.getSession(false));
    }

    /**
     * @param session The session to get the user's cache from
     * @return The current user's permission cache
     */
    @SuppressWarnings("unchecked")
    public static HashMap<Integer, Permission> getPermissionCache(HttpSession session) {
        if (session == null) {
            return new HashMap<>();
        }
        if (session.getAttribute(SessionUtil.PERMISSION_CACHE) == null) {
            HashMap<Integer, Permission> newCache = new HashMap<>();
            session.setAttribute(SessionUtil.PERMISSION_CACHE, newCache);
            session.setAttribute(
                    SessionUtil.PERMISSION_CACHE_EPOCH, currentPermissionEpoch(SessionUtil.getUserId(session)));
            return newCache;
        }
        return (HashMap<Integer, Permission>) session.getAttribute(SessionUtil.PERMISSION_CACHE);
    }

    /**
     * @param request The request to get the permission from
     * @param spaceId The space to get the current user's permissions for
     * @return The permission associated with the given space
     */
    public static Permission getPermission(HttpServletRequest request, int spaceId) {
        return SessionUtil.getPermission(request.getSession(false), spaceId);
    }

    private static long currentPermissionEpoch(int userId) {
        AtomicLong epoch = USER_PERMISSION_EPOCHS.get(userId);
        return epoch == null ? 0L : epoch.get();
    }

    /**
     * Marks all cached space permissions for {@code userId} across all active HTTP
     * sessions as stale so the next lookup reloads fresh permissions from the database.
     */
    public static void invalidateUserPermissions(int userId) {
        if (userId <= 0) {
            return;
        }
        USER_PERMISSION_EPOCHS.computeIfAbsent(userId, k -> new AtomicLong(0L)).incrementAndGet();
    }

    /**
     * Marks all cached space permissions for every user ID in {@code userIds} as stale.
     */
    public static void invalidateUsersPermissions(Collection<Integer> userIds) {
        if (userIds == null) {
            return;
        }
        for (Integer userId : userIds) {
            if (userId != null) {
                invalidateUserPermissions(userId);
            }
        }
    }

    /**
     * @param session The session to get the permission from
     * @param spaceId The space to get the current user's permissions for
     * @return The permission associated with the given space
     */
    private static Permission getPermission(HttpSession session, int spaceId) {
        if (session == null) {
            return new Permission();
        }
        final int userId = SessionUtil.getUserId(session);
        final long expectedEpoch = currentPermissionEpoch(userId);
        HashMap<Integer, Permission> cache = SessionUtil.getPermissionCache(session);
        synchronized (cache) {
            Object recordedEpochObj = session.getAttribute(PERMISSION_CACHE_EPOCH);
            if (recordedEpochObj instanceof Long && ((Long) recordedEpochObj).longValue() != expectedEpoch) {
                cache.clear();
                session.setAttribute(PERMISSION_CACHE_EPOCH, expectedEpoch);
            }
            if (!cache.containsKey(spaceId)) {
                SessionUtil.cachePermission(session, spaceId);
            } else {
                log.trace("Cache hit for spaceId=" + spaceId);
            }

            Permission p = cache.get(spaceId);
            if (p != null) {
                log.trace("Returning cached permission: " + p);
                return p;
            }

            boolean isPublic = Spaces.isPublicSpace(spaceId);

            if (userId != R.PUBLIC_USER_ID) {
                // For a real (logged in) user, attempt a one-time forced reload before falling back.
                forceReloadPermission(session, spaceId);
                p = cache.get(spaceId); // cache reference unchanged; entry may have been added
                if (p != null) {
                    log.trace("Reload succeeded, returning permission: " + p);
                    return p;
                }
            }

            if (isPublic) {
                if (userId == R.PUBLIC_USER_ID) {
                    log.trace("Public space and public user; returning empty permission");
                } else {
                    log.trace("Public space but no specific permission row; returning empty permission");
                }
                return Permissions.getEmptyPermission();
            }

            log.trace("Permission unresolved (private space) returning null");
            return null;
        }
    }

    /**
     * Looks up the user's permissions on the given space from the database and adds it
     * to the user's permission cache
     * @param session The session where the cache is located
     * @param spaceId The id of the space to cache the permission for
     */
    private static void cachePermission(HttpSession session, int spaceId) {
        if (session == null) {
            return;
        }
        HashMap<Integer, Permission> cache = SessionUtil.getPermissionCache(session);
        int userId = SessionUtil.getUserId(session);
        long epochBeforeLoad = currentPermissionEpoch(userId);
        synchronized (cache) {
            if (cache.containsKey(spaceId)) {
                return;
            }
        }
        Permission p = Permissions.get(userId, spaceId);
        if (p != null) {
            synchronized (cache) {
                if (currentPermissionEpoch(userId) == epochBeforeLoad) {
                    cache.put(spaceId, p);
                    if (session.getAttribute(PERMISSION_CACHE_EPOCH) == null) {
                        session.setAttribute(PERMISSION_CACHE_EPOCH, epochBeforeLoad);
                    }
                }
            }
        }
    }

    // Force re-query permission ignoring existing cached absence
    private static void forceReloadPermission(HttpSession session, int spaceId) {
        if (session == null) {
            return;
        }
        HashMap<Integer, Permission> cache = SessionUtil.getPermissionCache(session);
        synchronized (cache) {
            cache.remove(spaceId);
        }
        cachePermission(session, spaceId);
    }

    /**
     * Removes a user's permission for a given space from cache; this prevents
     * the cached permissions and the actual permissions from becoming desynchronized
     *
     * @param request the session where the cache is located
     * @param spaceId the id of the space to remove permissions from cache for
     * @author Todd Elvers
     */
    public static void removeCachePermission(HttpServletRequest request, int spaceId) {
        if (request == null) {
            return;
        }
        HttpSession session = request.getSession(false);
        if (session == null) {
            return;
        }
        HashMap<Integer, Permission> cache = SessionUtil.getPermissionCache(session);
        synchronized (cache) {
            cache.remove(spaceId);
        }
        int userId = SessionUtil.getUserId(session);
        if (userId != R.PUBLIC_USER_ID) {
            invalidateUserPermissions(userId);
        }
    }
}
