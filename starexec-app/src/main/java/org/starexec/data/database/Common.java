package org.starexec.data.database;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.sql.SQLFeatureNotSupportedException;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.tomcat.jdbc.pool.DataSource;
import org.apache.tomcat.jdbc.pool.PoolProperties;
import org.starexec.constants.R;
import org.starexec.logger.NonSavingStarLogger;
import org.starexec.util.NamedParameterStatement;
import org.starexec.util.Util;
import org.starexec.util.functionalInterfaces.ThrowingBiFunction;
import org.starexec.util.functionalInterfaces.ThrowingConsumer;
import org.starexec.util.functionalInterfaces.ThrowingFunction;

/**
 * The common database class which provides common methods used by other database accessors such
 * as transaction management and rollback support. Also provides connections and maintains an active
 * data pool of available connections to the PostgreSQL database.
 */
public class Common {
    // We have to use the non saving star logger here because this class is used by the ErrorLogs class. If ErrorLogs
    // calls this class and this class logs an error then that error will be saved to the database via ErrorLogs (if we
    // were using StarLogger instead of NonSavingStarLogger). This could cause infinite recursion.
    private static final NonSavingStarLogger log = NonSavingStarLogger.getLogger(Common.class);
    private static volatile DataSource dataPool = null;

    // Bookkeeping only: borrowing and returning connections must never wait on a shared lock, or
    // a thread blocked on an exhausted pool would stop other threads from returning the connection
    // it is waiting for.
    private static final AtomicInteger connectionsOpened = new AtomicInteger();
    private static final AtomicInteger connectionsDrift = new AtomicInteger();
    private static final AtomicInteger connectionsDriftObserved = new AtomicInteger();
    private static final ThreadLocal<Boolean> TRACKING_BORROW = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_SAFE_CLOSE = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> DECREMENTED_ON_CLOSE = new ThreadLocal<>();

    /**
     * Tomcat JDBC Pool interceptor that decrements {@link #connectionsOpened} when a
     * connection borrowed through {@link #getConnection()} is closed — including callers
     * using try-with-resources instead of {@link #safeClose(Connection)} and abandoned
     * connections evicted by the pool.
     */
    public static final class ConnectionTrackingInterceptor extends org.apache.tomcat.jdbc.pool.JdbcInterceptor {
        private final java.util.concurrent.atomic.AtomicBoolean trackedBorrow =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        public ConnectionTrackingInterceptor() {}

        @Override
        public void reset(
                org.apache.tomcat.jdbc.pool.ConnectionPool parent,
                org.apache.tomcat.jdbc.pool.PooledConnection con) {
            trackedBorrow.set(con != null && Boolean.TRUE.equals(TRACKING_BORROW.get()));
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (compare(CLOSE_VAL, method)) {
                releaseTrackedBorrow();
            }
            return super.invoke(proxy, method, args);
        }

        @Override
        public void disconnected(
                org.apache.tomcat.jdbc.pool.ConnectionPool parent,
                org.apache.tomcat.jdbc.pool.PooledConnection con,
                boolean finalizing) {
            releaseTrackedBorrow();
        }

        private void releaseTrackedBorrow() {
            if (trackedBorrow.compareAndSet(true, false)) {
                connectionsOpened.decrementAndGet();
                if (Boolean.TRUE.equals(IN_SAFE_CLOSE.get())) {
                    DECREMENTED_ON_CLOSE.set(Boolean.TRUE);
                }
            }
        }
    }

    // args to append to the database URL
    private static final String POSTGRES_URL_ARGUMENTS =
            "?sslmode=disable&stringtype=unspecified&currentSchema=starexec,public&ApplicationName=StarExec&socketTimeout=30&connectTimeout=10&tcpKeepAlive=true";
    public static final int LONG_OPERATION_SOCKET_TIMEOUT_MS = 180_000;
    public static final String LONG_OPERATION_STATEMENT_TIMEOUT_EXTENDED = "150s";
    public static final String LONG_OPERATION_STATEMENT_TIMEOUT_FALLBACK = "25s";
    public static final String LONG_OPERATION_IDLE_TX_TIMEOUT = "180s";

    /**
     * Removes surrounding JDBC ODBC escape braces if present. Callers historically pass strings like
     * "{SELECT * FROM starexec.SomeFunc(?)}" using the ODBC escape syntax. PostgreSQL JDBC chokes on
     * the braces, so normalize the SQL before preparing the call.
     */
    private static String stripBraces(String sql) {
        if (sql == null) return null;
        String s = sql.trim();
        if (s.startsWith("{") && s.endsWith("}")) {
            return s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    /**
     * Create a CallableStatement when possible. If the SQL looks like a regular SELECT/INSERT/UPDATE/DELETE
     * or a CTE (WITH ...), use a PreparedStatement for efficiency and compatibility with Postgres. Because
     * callers expect a CallableStatement, we return a dynamic proxy that implements CallableStatement but
     * delegates supported methods to the underlying PreparedStatement. Methods that are specific to
     * CallableStatement (like registerOutParameter/getXXX for OUT params) will throw SQLFeatureNotSupportedException.
     */
    private static CallableStatement prepareCallable(Connection con, String sql) throws SQLException {
        String normalized = stripBraces(sql);
        if (normalized == null) return con.prepareCall(normalized);
        String up = normalized.trim().toUpperCase();
        boolean usePrepared = up.startsWith("SELECT")
                || up.startsWith("INSERT")
                || up.startsWith("UPDATE")
                || up.startsWith("DELETE")
                || up.startsWith("WITH");
        if (!usePrepared) {
            return con.prepareCall(normalized);
        }
        final PreparedStatement ps = con.prepareStatement(normalized);
        return callableFromPrepared(ps);
    }

    /**
     * Returns a dynamic proxy implementing CallableStatement which delegates to the provided PreparedStatement
     * for common methods. Callable-specific methods will throw SQLFeatureNotSupportedException.
     */
    private static CallableStatement callableFromPrepared(final PreparedStatement ps) {
        InvocationHandler handler = new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                String name = method.getName();
                try {
                    // Try to find the same method on PreparedStatement and invoke it
                    Method m = null;
                    try {
                        m = ps.getClass().getMethod(name, method.getParameterTypes());
                    } catch (NoSuchMethodException e) {
                        // Not found on PreparedStatement
                    }
                    if (m != null) {
                        return m.invoke(ps, args);
                    }
                    // Handle a few common cases explicitly
                    if ("close".equals(name)) {
                        ps.close();
                        return null;
                    }
                    if (name.startsWith("get")
                            || name.startsWith("registerOutParameter")
                            || name.startsWith("wasNull")
                            || name.startsWith("getObject")) {
                        throw new SQLFeatureNotSupportedException(
                                "CallableStatement OUT parameters are not supported on PreparedStatement-backed proxy");
                    }
                    throw new SQLFeatureNotSupportedException("Method '" + name
                            + "' is not supported on PreparedStatement-backed CallableStatement proxy");
                } catch (Throwable t) {
                    // Unwrap invocation target exceptions
                    if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) {
                        throw t.getCause();
                    }
                    throw t;
                }
            }
        };
        Object proxy = Proxy.newProxyInstance(
                CallableStatement.class.getClassLoader(), new Class[] {CallableStatement.class}, handler);
        return (CallableStatement) proxy;
    }

    /**
     * Records one login in the logins table. The table only holds the logins since the last weekly report:
     * the weekly reports task in {@code PeriodicTasks} empties it with {@link Logins#resetLogins()}.
     * @param userId The user that has logged in
     * @param ipAddress The IP address the user logged in from
     * @param browser The browser/agent information about the browser the user logged in with
     */
    public static void addLoginRecord(int userId, String ipAddress, String browser) {
        Connection con = null;
        CallableStatement procedure = null;
        ResultSet rs = null;
        try {
            con = Common.getConnection();
            String callSql = stripBraces("{SELECT starexec.LoginRecord(?, ?, ?)}");
            procedure = prepareCallable(con, callSql);
            procedure.setInt(1, userId);
            procedure.setString(2, ipAddress);
            procedure.setString(3, browser);
            // Use execute() to handle functions that may return a result. If a ResultSet is returned, close it.
            procedure.execute();
            rs = procedure.getResultSet();
            if (rs != null) {
                Common.safeClose(rs);
            }
        } catch (SQLException e) {
            log.error("addLoginRecord", e);
        } finally {
            Common.safeClose(con);
            Common.safeClose(rs);
            Common.safeClose(procedure);
        }
    }

    /**
     * Begins a transaction by turning off auto-commit.
     *
     * @throws SQLException if the underlying JDBC call fails.  Callers must
     *     propagate this exception; silencing it would leave the connection in
     *     autoCommit mode while the caller believes it is transactional.
     */
    protected static void beginTransaction(Connection con) throws SQLException {
        con.setAutoCommit(false);
    }

    /**
     * Rolls back any actions not committed to the database.
     *
     * <p>The rollback is only attempted when the connection is actively in a
     * transaction (i.e. autoCommit is {@code false}).  This prevents the
     * spurious "Database transaction rollback" log entry that used to appear
     * on every successful operation because callers placed this method
     * unconditionally in their {@code finally} blocks — even after a
     * successful {@link #endTransaction} which already restored autoCommit.
     */
    protected static void doRollback(Connection con) {
        if (con == null) {
            return;
        }
        try {
            if (!con.getAutoCommit()) {
                con.rollback();
                con.setAutoCommit(true);
                log.warn("doRollback", "Database transaction rollback.");
            }
        } catch (SQLException e) {
            // Ignore any errors
        }
    }

    /**
     * Turns on auto-commit
     */
    protected static void enableAutoCommit(Connection con) {
        try {
            con.setAutoCommit(true);
        } catch (SQLException e) {
            // Ignore any errors
        }
    }

    /**
     * Logs the total number of connections idle and active at the time this is called
     */
    public static void logConnectionsOpen() {
        if (dataPool == null) {
            // Data pool not initialized (tests or early startup). Nothing to log.
            log.info("logConnectionsOpen", "dataPool is null");
            return;
        }

        log.info(
                "logConnectionsOpen",
                "idle=" + dataPool.getIdle()
                        + "\tactive=" + dataPool.getActive()
                        + "\tinternal count=" + connectionsOpened.get());
    }

    /** Work to run inside a transaction owned by {@link #inTransaction} or {@link #runTransactional}. */
    @FunctionalInterface
    public interface TransactionalWork<T> {
        T run(Connection con) throws Exception;
    }

    /**
     * Runs {@code work} inside one transaction on a borrowed connection, committing exactly
     * once on normal return and rolling back exactly once on any failure.
     *
     * <p>This is the transaction <em>owner</em>. Everything {@code work} calls receives that
     * connection and must not commit, roll back, close it, change its autoCommit setting, or
     * acquire a connection of its own -- one independently committing helper is enough to
     * break atomicity, because its writes survive this rollback.
     *
     * <h2>Why cleanup failures are not swallowed</h2>
     *
     * Returning a connection with {@code autoCommit=false}, or inside an aborted transaction,
     * poisons whichever request borrows it next -- a failure that surfaces nowhere near the
     * request that caused it. {@code close()} does not prevent that here: it returns the
     * connection to the pool, and this pool is configured with neither {@code rollbackOnReturn}
     * nor a {@code ConnectionState} interceptor, so nothing resets autoCommit or rolls back on
     * return. {@code setDefaultAutoCommit(true)} applies when a physical connection is
     * <em>created</em>, not when one is handed back. {@code testOnBorrow} would catch an
     * aborted transaction, but {@code validationInterval} is 30s, so a connection returned
     * inside that window is handed out unvalidated.
     *
     * <p>So restoration is part of the operation, not a courtesy:
     *
     * <ul>
     *   <li>work or commit fails -> roll back, restore, and report the <em>original</em>
     *       failure with any rollback or restoration failure attached as suppressed;</li>
     *   <li>work and commit succeed but restoration fails -> discard the connection, log the
     *       failure, and <em>return normally</em>. Once {@code commit()} has returned the
     *       write is durable; turning that into an exception would have callers report a
     *       failure for work that succeeded, and a client acting on it could submit again.</li>
     * </ul>
     *
     * <p>This is also why it does not use {@link #endTransaction}, which turns a failed commit
     * into a silent rollback and returns normally, leaving the caller believing its writes are
     * durable.
     *
     * <h2>Ownership precondition</h2>
     *
     * The connection must arrive in autoCommit mode. A connection already inside a transaction
     * belongs to some other owner, and committing or rolling it back here would settle work
     * this method did not do. Nested transactions would need savepoints, which this
     * deliberately does not implement.
     *
     * <p>Deliberately explicit rather than thread-local: the connection is a parameter, so
     * every signature says whether that method takes part in a caller's transaction.
     *
     * @param con  a borrowed connection in autoCommit mode; the caller closes it
     * @param work the writes that must all commit or none
     */
    public static <T> T runTransactional(Connection con, TransactionalWork<T> work) throws SQLException {
        if (!con.getAutoCommit()) {
            throw new SQLException("runTransactional was given a connection that is already in a"
                    + " transaction; it will not commit or roll back a transaction it does not own");
        }

        SQLException failure = null;
        T result = null;
        boolean committed = false;
        try {
            con.setAutoCommit(false);
            result = work.run(con);
            con.commit();
            committed = true;
        } catch (Exception e) {
            failure = (e instanceof SQLException)
                    ? (SQLException) e
                    : new SQLException("Transaction rolled back: " + e.getMessage(), e);
        }

        if (failure != null && !committed) {
            try {
                con.rollback();
            } catch (SQLException rollbackFailure) {
                if (failure != rollbackFailure) failure.addSuppressed(rollbackFailure);
            }
        }

        try {
            con.setAutoCommit(true);
        } catch (SQLException restoreFailure) {
            // The connection's state is now unknown, so it must not go back into rotation.
            discard(con, restoreFailure);
            if (failure != null) {
                // Cleanup must not overwrite the reason the caller needs to see.
                if (failure != restoreFailure) failure.addSuppressed(restoreFailure);
            } else {
                // The commit returned. The caller's write is durable, exactly once, and that
                // is the answer the caller needs -- reporting a failure here would have it
                // tell the user nothing happened and invite a retry that writes it twice.
                // What failed is the connection, and that is an operator's problem: it has
                // been discarded above, and this is the record of why.
                log.error(
                        "runTransactional",
                        "transaction COMMITTED but the connection could"
                                + " not be restored; it has been discarded. The caller's write is"
                                + " durable and was reported as successful.",
                        restoreFailure);
            }
        }

        if (failure != null) {
            throw failure;
        }
        return result;
    }

    /**
     * Takes a connection out of rotation whose state could not be restored.
     *
     * <p>{@code close()} is not enough. It hands the connection back to the pool, and this
     * pool neither rolls back nor resets autoCommit on return; {@code testOnBorrow} would
     * catch a broken one, but {@code validationInterval} is 30s, so a connection returned
     * inside that window is handed to the next borrower unvalidated.
     *
     * <p>Two mechanisms, because neither is guaranteed on its own. Tomcat JDBC's
     * {@code PooledConnection.setDiscarded(true)} makes the pool destroy the physical
     * connection rather than recycle it, and is the mechanism that actually applies here.
     * {@link Connection#abort} is the JDBC-standard way to terminate the physical connection,
     * and covers the case where the pool cannot be unwrapped. Failures of either are recorded
     * against the caller's exception rather than raised: this runs while something has already
     * gone wrong, and losing the original reason would be worse than a leaked connection.
     */
    private static void discard(Connection con, SQLException reason) {
        try {
            org.apache.tomcat.jdbc.pool.PooledConnection pooled =
                    con.unwrap(org.apache.tomcat.jdbc.pool.PooledConnection.class);
            if (pooled != null) {
                pooled.setDiscarded(true);
            }
        } catch (SQLException | RuntimeException e) {
            if (reason != e) reason.addSuppressed(e);
        }
        try {
            con.abort(Runnable::run);
        } catch (SQLException | RuntimeException | AbstractMethodError e) {
            if (reason != e) {
                reason.addSuppressed(new SQLException("could not abort the unrestorable connection", e));
            }
        }
    }

    static void discardConnection(Connection con, SQLException reason) {
        if (con != null) {
            discard(con, reason);
        }
    }

    /** As {@link #runTransactional}, acquiring and returning the connection as well. */
    public static <T> T inTransaction(TransactionalWork<T> work) throws SQLException {
        Connection con = null;
        try {
            con = getConnection();
            return runTransactional(con, work);
        } finally {
            safeClose(con);
        }
    }

    /**
     * Runs {@code work} inside a transaction with extended JDBC socket timeout and bounded
     * PostgreSQL {@code statement_timeout}/{@code idle_in_transaction_session_timeout}.
     * Timed-out or unrestorable connections are aborted and discarded instead of returning
     * to the pool with dangling locks or half-closed sockets.
     */
    public static <T> T inLongTransaction(TransactionalWork<T> work) throws SQLException {
        Connection con = null;
        Integer previousTimeoutMs = null;
        boolean discardConnection = false;
        SQLException failure = null;
        T result = null;
        boolean committed = false;
        try {
            con = getConnection();
            previousTimeoutMs = extendNetworkTimeout(con, LONG_OPERATION_SOCKET_TIMEOUT_MS);
            String statementTimeout = (previousTimeoutMs != null)
                    ? LONG_OPERATION_STATEMENT_TIMEOUT_EXTENDED
                    : LONG_OPERATION_STATEMENT_TIMEOUT_FALLBACK;
            if (!con.getAutoCommit()) {
                throw new SQLException("inLongTransaction was given a connection that is already in a"
                        + " transaction; it will not commit or roll back a transaction it does not own");
            }
            con.setAutoCommit(false);
            applyTransactionTimeouts(con, statementTimeout, LONG_OPERATION_IDLE_TX_TIMEOUT);
            result = work.run(con);
            con.commit();
            committed = true;
        } catch (Exception e) {
            failure = (e instanceof SQLException)
                    ? (SQLException) e
                    : new SQLException("Long transaction rolled back: " + e.getMessage(), e);
            if (hasSocketTimeoutCause(e)) {
                discardConnection = true;
            }
        } finally {
            if (con != null) {
                if (failure != null && !committed && !discardConnection) {
                    try {
                        if (!con.getAutoCommit()) {
                            con.rollback();
                        }
                    } catch (SQLException rollbackFailure) {
                        discardConnection = true;
                        if (failure != rollbackFailure) {
                            failure.addSuppressed(rollbackFailure);
                        }
                    }
                }
                if (!discardConnection) {
                    try {
                        if (!con.getAutoCommit()) {
                            con.setAutoCommit(true);
                        }
                    } catch (SQLException restoreFailure) {
                        discardConnection = true;
                        if (failure != null) {
                            if (failure != restoreFailure) {
                                failure.addSuppressed(restoreFailure);
                            }
                        } else {
                            log.error(
                                    "inLongTransaction",
                                    "transaction COMMITTED but autoCommit could"
                                            + " not be restored; connection discarded.",
                                    restoreFailure);
                        }
                    }
                }
                if (!discardConnection && !restoreNetworkTimeout(con, previousTimeoutMs, failure)) {
                    discardConnection = true;
                }
                if (discardConnection) {
                    discard(
                            con,
                            failure != null ? failure : new SQLException("discarding unrestorable long connection"));
                }
            }
            safeClose(con);
        }
        if (failure != null) {
            throw failure;
        }
        return result;
    }

    /**
     * Runs {@code work} on a pooled connection with extended JDBC socket timeout and
     * session-scoped {@code statement_timeout} (reset before returning to the pool).
     * Timed-out or unrestorable connections are aborted and discarded cleanly.
     */
    public static <T> T withLongConnection(TransactionalWork<T> work) throws SQLException {
        Connection con = null;
        Integer previousTimeoutMs = null;
        boolean discardConnection = false;
        boolean sessionTimeoutApplied = false;
        SQLException failure = null;
        T result = null;
        try {
            con = getConnection();
            previousTimeoutMs = extendNetworkTimeout(con, LONG_OPERATION_SOCKET_TIMEOUT_MS);
            String statementTimeout = (previousTimeoutMs != null)
                    ? LONG_OPERATION_STATEMENT_TIMEOUT_EXTENDED
                    : LONG_OPERATION_STATEMENT_TIMEOUT_FALLBACK;
            sessionTimeoutApplied = applySessionStatementTimeout(con, statementTimeout);
            result = work.run(con);
        } catch (Exception e) {
            failure = (e instanceof SQLException)
                    ? (SQLException) e
                    : new SQLException("Long operation failed: " + e.getMessage(), e);
            if (hasSocketTimeoutCause(e)) {
                discardConnection = true;
            }
        } finally {
            if (con != null) {
                if (!discardConnection && sessionTimeoutApplied) {
                    try (Statement reset = con.createStatement()) {
                        reset.execute("RESET statement_timeout");
                    } catch (SQLException resetEx) {
                        discardConnection = true;
                        if (failure != null && failure != resetEx) {
                            failure.addSuppressed(resetEx);
                        }
                    }
                }
                if (!discardConnection && !restoreNetworkTimeout(con, previousTimeoutMs, failure)) {
                    discardConnection = true;
                }
                if (discardConnection) {
                    discard(
                            con,
                            failure != null ? failure : new SQLException("discarding unrestorable long connection"));
                }
            }
            safeClose(con);
        }
        if (failure != null) {
            throw failure;
        }
        return result;
    }

    static Integer extendNetworkTimeout(Connection con, int timeoutMs) {
        try {
            int prev = con.getNetworkTimeout();
            con.setNetworkTimeout(Runnable::run, timeoutMs);
            return prev;
        } catch (SQLException | AbstractMethodError | RuntimeException timeoutUnsupported) {
            log.debug("extendNetworkTimeout", "Could not extend JDBC network timeout", timeoutUnsupported);
            return null;
        }
    }

    static boolean restoreNetworkTimeout(Connection con, Integer previousTimeoutMs, Throwable failure) {
        if (previousTimeoutMs == null) {
            return true;
        }
        try {
            con.setNetworkTimeout(Runnable::run, previousTimeoutMs);
            return true;
        } catch (SQLException | AbstractMethodError | RuntimeException restoreEx) {
            if (failure != null && failure != restoreEx) {
                failure.addSuppressed(restoreEx);
            }
            return false;
        }
    }

    static void applyTransactionTimeouts(Connection con, String statementTimeout, String idleInTransactionTimeout)
            throws SQLException {
        try (PreparedStatement ps = con.prepareStatement("SELECT set_config('statement_timeout', ?, true)")) {
            if (ps != null) {
                ps.setString(1, statementTimeout);
                ps.execute();
            }
        }
        if (idleInTransactionTimeout != null) {
            try (PreparedStatement ps =
                    con.prepareStatement("SELECT set_config('idle_in_transaction_session_timeout', ?, true)")) {
                if (ps != null) {
                    ps.setString(1, idleInTransactionTimeout);
                    ps.execute();
                }
            }
        }
    }

    private static boolean applySessionStatementTimeout(Connection con, String statementTimeout) throws SQLException {
        try (PreparedStatement ps = con.prepareStatement("SELECT set_config('statement_timeout', ?, false)")) {
            if (ps == null) {
                return false;
            }
            ps.setString(1, statementTimeout);
            ps.execute();
            return true;
        }
    }

    static boolean hasSocketTimeoutCause(Throwable error) {
        Throwable current = error;
        int depth = 0;
        while (current != null && depth++ < 16) {
            if (current instanceof java.net.SocketTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    static void cancelQuietly(Statement statement) {
        if (statement == null) {
            return;
        }
        try {
            statement.cancel();
        } catch (SQLException | RuntimeException ignored) {
            // Best-effort cancellation before aborting the physical connection.
        }
    }

    static boolean isPoolInitialized() {
        return dataPool != null;
    }

    /**
     * Ends a transaction by committing any changes and re-enabling auto-commit
     */
    protected static void endTransaction(Connection con) {
        try {
            con.commit();
            enableAutoCommit(con);
        } catch (SQLException e) {
            Common.doRollback(con);
        }
    }

    /**
     * @return a new connection to the database from the connection pool
     * @author Tyler Jensen
     */
    protected static Connection getConnection() throws SQLException {
        TRACKING_BORROW.set(Boolean.TRUE);
        try {
            Connection c = dataPool.getConnection();
            connectionsOpened.incrementAndGet();
            checkConnectionsCount();
            return c;
        } catch (SQLException e) {
            log.error("getConnection", "connectionsOpened: " + connectionsOpened.get(), e);
            throw e;
        } finally {
            TRACKING_BORROW.remove();
        }
    }

    private static void checkConnectionsCount() {
        DataSource pool = dataPool;
        if (pool == null) {
            // No pool initialized (unit tests or early startup). Skip checks.
            return;
        }

        int opened = connectionsOpened.get();
        int active = pool.getActive();
        int drift = opened - active;
        // The two counts are read without a common lock, so a borrow or return in progress
        // makes the drift flicker. Report a new drift only once two consecutive observations
        // agree on it, so a real leak is still logged without a line on every busy call.
        int previouslyObserved = connectionsDriftObserved.getAndSet(drift);
        if (drift == previouslyObserved && connectionsDrift.getAndSet(drift) != drift) {
            log.info(
                    "logConnectionsOpen",
                    "Number of active connections reported by dataPool differs from internal count."
                            + "\n\tconnectionsOpened:    "
                            + opened + "\n\tdataPool.getActive(): "
                            + active);
        }
    }

    /** The hand-maintained count of connections borrowed through getConnection and not yet closed. */
    static int connectionsOpenedForTests() {
        return connectionsOpened.get();
    }

    /**
     * Gets information on the data pool.  Used to track down connection leak.
     * @return Returns true if not nearing max active connections
     */
    public static Boolean getDataPoolData() {
        if (dataPool == null) {
            // Not initialized — treat as "not nearing max" for callers in test environments.
            log.info("getDataPoolData", "dataPool is null");
            return true;
        }

        log.info("Data Pool has " + dataPool.getActive() + " active connections.  ");
        if (dataPool.getWaitCount() > 0) {
            log.info("# of threads waiting for a connection = " + dataPool.getWaitCount());
        }
        return dataPool.getActive() <= .5 * R.POSTGRES_POOL_MAX_SIZE;
    }

    /**
     * Reports whether the database is currently reachable. Intended for readiness
     * probes, which run unattended and on a fixed period.
     *
     * <p>Deliberately <b>not</b> {@code synchronized}. A probe that took a shared
     * monitor while a borrower blocks inside {@code dataPool.getConnection()} would
     * queue behind — and lengthen — the exact stall it exists to report, once per
     * probe period, forever. A health check must never be able to deepen the outage
     * it is reporting. ({@link #getConnection()} and {@link #safeClose(Connection)}
     * no longer take the class monitor either, for the same reason.)
     *
     * <p>Borrowing is itself the round trip: the pool is built with
     * {@code testOnBorrow=true} and {@code validationQuery="SELECT 1"}, so a
     * connection handed back has already answered the database. {@code isValid}
     * then bounds the check explicitly, because the pool's {@code maxWait} is 10s —
     * longer than a probe's timeout budget — and an unbounded check would be scored
     * as a timeout rather than a definite answer.
     *
     * <p>This bypasses {@link #getConnection()} on purpose, so it does not touch the
     * hand-maintained {@code connectionsOpened} counter, and it closes through
     * try-with-resources rather than {@code safeClose} for the same reason. Both
     * sides of that counter stay balanced.
     *
     * @param timeoutSeconds how long the validation itself may take
     * @return true if a pooled connection was obtained and validated
     */
    public static boolean isDatabaseReachable(int timeoutSeconds) {
        if (dataPool == null) {
            // Never initialized: early startup, or a unit test with no pool. Not
            // reachable is the honest answer — "true" here would report a process
            // that has no database at all as ready to serve.
            return false;
        }
        try (Connection con = dataPool.getConnection()) {
            return con.isValid(timeoutSeconds);
        } catch (SQLException e) {
            log.warn("isDatabaseReachable", "database probe failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * Configures and sets up the Tomcat JDBC connection pool for PostgreSQL.
     * This method can only be called once in the lifetime of the application.
     * @author Tyler Jensen (adapted for Postgres)
     */
    public static void initialize() {
        try {
            if (Util.isNullOrEmpty(R.POSTGRES_USERNAME)) {
                log.warn("Attempted to initialize datapool without POSTGRES properties being set");
                return;
            } else if (dataPool != null) {
                log.warn("Attempted to initialize datapool when it was already initialized");
                return;
            }

            log.debug("Setting up data connection pool properties (Postgres)");
            PoolProperties poolProp =
                    new PoolProperties(); // Set up the Tomcat JDBC connection pool with the following properties
            log.info("Setting up data connection pool with these properties:");
            log.info(R.POSTGRES_URL);
            log.info(R.POSTGRES_DRIVER);
            log.info(R.POSTGRES_USERNAME);

            // URL to the database we want to use (append Postgres-specific args)
            poolProp.setUrl(R.POSTGRES_URL + POSTGRES_URL_ARGUMENTS);
            poolProp.setDriverClassName(R.POSTGRES_DRIVER); // JDBC driver for Postgres
            poolProp.setUsername(R.POSTGRES_USERNAME); // Database username
            poolProp.setPassword(R.POSTGRES_PASSWORD); // Database password for the given username
            poolProp.setTestOnBorrow(true); // Check if a connection is live every time we take one from the pool
            poolProp.setValidationQuery("SELECT 1"); // Query to check if a connection is live
            poolProp.setValidationInterval(
                    30000); // Only check live connection every 30 seconds when borrowing (milliseconds)
            poolProp.setMaxActive(R.POSTGRES_POOL_MAX_SIZE); // Max active connections in the pool
            poolProp.setInitialSize(R.POSTGRES_POOL_MIN_SIZE); // How many connections the pool will start out with
            poolProp.setMinIdle(R.POSTGRES_POOL_MIN_SIZE); // Minimum number of connections to keep ready
            poolProp.setDefaultAutoCommit(true); // Turn autocommit on (transactions disabled by default)
            poolProp.setJmxEnabled(false); // Turn JMX off
            // Abandoned connection handling (seconds)
            poolProp.setRemoveAbandonedTimeout(18000);
            poolProp.setRemoveAbandoned(true);
            poolProp.setLogAbandoned(true);
            // PostgreSQL-specific optimizations
            poolProp.setDefaultTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            poolProp.setMaxWait(10000); // Max wait time for a connection (10 seconds)
            poolProp.setJdbcInterceptors(ConnectionTrackingInterceptor.class.getName());

            log.debug("Creating new datapool with supplied properties (Postgres)");
            dataPool = new DataSource(poolProp); // Create the connection pool with the supplied properties

            log.debug("Datapool successfully created!");
        } catch (Exception e) {
            log.fatal("initialize", e);
        }
    }

    /**
     * Makes a query and allows the user to make additional calls on the same connection.
     * @param callPreparationSql the SQL to prepare the SQL Procedure (e.g. "{Call MyProcedure(?, ?)}")
     * @param setParameters lambda used to set arguments to procedure.
     * @param connectionResultsFunction lambda used to transform results to desired type and use open DB connection.
     * @param <T> the type we want to transform the results to.
     * @return the results of the query as type T.
     * @throws SQLException if there is a database error.
     */
    static <T> T queryKeepConnection(
            String callPreparationSql,
            ThrowingConsumer<CallableStatement, SQLException> setParameters,
            ThrowingBiFunction<Connection, ResultSet, T, SQLException> connectionResultsFunction)
            throws SQLException {
        Connection con = null;
        try {
            con = Common.getConnection();
            return queryUsingConnectionKeepConnection(
                    callPreparationSql, con, setParameters, connectionResultsFunction);
        } finally {
            Common.safeClose(con);
        }
    }

    /**
     * This method will start a new transaction and do an update. Does a rollback if there is an error.
     * @param callPreparationSql the SQL needed to prepare the call.
     * @param setParameters the code that should be run to setup the procedure. (Set parameters)
     * @throws SQLException
     */
    public static void update(
            String callPreparationSql, ThrowingConsumer<CallableStatement, SQLException> setParameters)
            throws SQLException {
        Common.inTransaction(con -> {
            updateUsingConnection(con, callPreparationSql, setParameters);
            return null;
        });
    }

    /**
     * Runs an update that produces some output.
     * @param callPreparationSql The SQL to call the stored procedure.
     * @param setParameters a void function (consumer) that sets the parameters of the procedure.
     * @param getOutput a function that gets the output from the procedure after it is run.
     * @param <T> the type of the output
     * @return the output of the procedure.
     * @throws SQLException on database error.
     */
    static <T> T updateWithOutput(
            String callPreparationSql,
            ThrowingConsumer<CallableStatement, SQLException> setParameters,
            ThrowingFunction<CallableStatement, T, SQLException> getOutput)
            throws SQLException {
        return Common.inTransaction(con -> {
            try (CallableStatement procedure = prepareCallable(con, callPreparationSql)) {
                setParameters.accept(procedure);
                procedure.executeUpdate();
                return getOutput.accept(procedure);
            }
        });
    }

    /**
     * Runs some SQL code. Useful for testing purposes.
     * @param sql the sql to run.
     * @throws SQLException on database error.
     */
    public static void execute(String sql) throws SQLException {
        Common.inTransaction(con -> {
            try (Statement statement = con.createStatement()) {
                statement.execute(sql);
            }
            return null;
        });
    }

    /**
     * Executes the given statement and consumes any result sets it returns. This is useful for SELECT-based stored
     * procedures that are invoked primarily for their side effects but still return a row.
     *
     * @implNote The implementation iterates over every returned result set/update-count pair. If a procedure accidentally
     * returns a very large result set this method will fully iterate it, so procedures that are meant to be
     * side-effect-only should keep their result sets empty or tiny.
     *
     * @param ps The prepared statement to execute.
     * @throws SQLException on database error.
     */
    public static void executeAndDrain(PreparedStatement ps) throws SQLException {
        boolean hasResults = ps.execute();
        int updateCount = ps.getUpdateCount();
        do {
            if (hasResults) {
                try (ResultSet rs = ps.getResultSet()) {
                    if (rs != null) {
                        while (rs.next()) {
                            // Drain rows to allow PostgreSQL to free resources.
                        }
                    }
                }
            }
            hasResults = ps.getMoreResults();
            updateCount = ps.getUpdateCount();
        } while (hasResults || updateCount != -1);
    }

    public static <E extends Exception> void runInTransaction(ThrowingConsumer<Connection, E> work)
            throws SQLException, E {
        runInTransaction(con -> {
            work.accept(con);
            return null;
        });
    }

    public static <T, E extends Exception> T runInTransaction(ThrowingFunction<Connection, T, E> work)
            throws SQLException, E {
        Connection con = null;
        try {
            con = Common.getConnection();
            if (!con.getAutoCommit()) {
                throw new SQLException("runInTransaction was given a connection that is already in a"
                        + " transaction; it will not commit or roll back a transaction it does not own");
            }
            Exception failure = null;
            T result = null;
            boolean committed = false;
            try {
                con.setAutoCommit(false);
                result = work.accept(con);
                con.commit();
                committed = true;
            } catch (Exception e) {
                failure = e;
            }

            if (failure != null && !committed) {
                try {
                    con.rollback();
                } catch (SQLException rollbackFailure) {
                    if (failure != rollbackFailure) failure.addSuppressed(rollbackFailure);
                }
            }

            try {
                con.setAutoCommit(true);
            } catch (SQLException restoreFailure) {
                discard(con, restoreFailure);
                if (failure != null) {
                    if (failure != restoreFailure) failure.addSuppressed(restoreFailure);
                } else {
                    log.error(
                            "runInTransaction",
                            "transaction COMMITTED but the connection could"
                                    + " not be restored; it has been discarded. The caller's write is"
                                    + " durable and was reported as successful.",
                            restoreFailure);
                }
            }

            if (failure != null) {
                if (failure instanceof SQLException) {
                    throw (SQLException) failure;
                }
                if (failure instanceof RuntimeException) {
                    throw (RuntimeException) failure;
                }
                throw rethrowAs(failure);
            }
            return result;
        } finally {
            Common.safeClose(con);
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Exception> E rethrowAs(Exception e) throws E {
        throw (E) e;
    }

    /**
     * This method performs an update to the database given a connection.
     * This method is NOT responsible for closing the connection or doing rollbacks.
     * @param con The connection to use for performing the db update.
     * @param callPreparationSql a String that wil be passed to JDBC Connection.prepareCall
     * @param setParameters the action to perform on the procedure (setting parameters)
     * @throws SQLException
     */
    protected static void updateUsingConnection(
            Connection con, String callPreparationSql, ThrowingConsumer<CallableStatement, SQLException> setParameters)
            throws SQLException {

        CallableStatement procedure = null;

        try {
            procedure = prepareCallable(con, callPreparationSql);
            setParameters.accept(procedure);
            procedure.executeUpdate();
        } finally {
            Common.safeClose(procedure);
        }
    }

    /**
     * IMPORTANT: This method must only be used for queries and not updates. No transaction will be started and no rollback will
     * occur on failure.
     * This function accepts a ResultsConsumer lambda and queries the database. It handles the opening and closing
     * of the connection and closing other resources.
     * @param resultsConsumer The query lambda (Connection, CallableStatement, ResultSet) -> T
     * @param <T> The type parameter that determines what exactly we are querying for and returning.
     * @return Whatever we queried for and assembled from our ResultSet.
     * @throws SQLException
     */
    public static <T> T query(
            String callPreparationSql,
            ThrowingConsumer<CallableStatement, SQLException> setParameters,
            ResultsConsumer<T> resultsConsumer)
            throws SQLException {
        Connection con = null;
        try {
            con = Common.getConnection();
            return queryUsingConnection(con, callPreparationSql, setParameters, resultsConsumer);
        } finally {
            Common.safeClose(con);
        }
    }

    /**
     * IMPORTANT: This method must only be used for queries and not updates. No transaction will be started and no rollback will
     * occur on failure.
     * This function accepts a ResultsConsumer lambda and queries the database. It handles the opening and closing
     * of the connection and closing other resources.
     * @param setParameters lambda responsible for setting arguments to the procedure. (prepareCall is already done for you)
     * @param resultsConsumer lambda responsible for converting the results to the desired type.
     * @param <T> The type parameter that determines what exactly we are querying for and returning.
     * @return Whatever we queried for and assembled from our ResultSet.
     * @throws SQLException
     */
    protected static <T> T queryUsingConnection(
            Connection con,
            String callPreparationSql,
            ThrowingConsumer<CallableStatement, SQLException> setParameters,
            ResultsConsumer<T> resultsConsumer)
            throws SQLException {
        CallableStatement procedure = null;
        ResultSet results = null;
        try {
            procedure = prepareCallable(con, callPreparationSql);
            setParameters.accept(procedure);
            results = procedure.executeQuery();
            return resultsConsumer.query(results);
        } finally {
            Common.safeClose(procedure);
            Common.safeClose(results);
        }
    }

    protected static <T> T queryUsingConnectionKeepConnection(
            String callPreparationSql,
            Connection con,
            ThrowingConsumer<CallableStatement, SQLException> setParameters,
            ThrowingBiFunction<Connection, ResultSet, T, SQLException> connectionResultsFunction)
            throws SQLException {
        CallableStatement procedure = null;
        ResultSet results = null;
        try {
            procedure = prepareCallable(con, callPreparationSql);
            setParameters.accept(procedure);
            results = procedure.executeQuery();
            return connectionResultsFunction.accept(con, results);
        } finally {
            Common.safeClose(procedure);
            Common.safeClose(results);
        }
    }

    /**
     * Cleans up the database connection pool. This class must be reinitialized after this is called.
     */
    public static void release() {
        if (dataPool != null) {
            dataPool.close();
        }
    }

    protected static void safeClose(Statement statement) {
        try {
            if (statement != null && !statement.isClosed()) {
                statement.close();
            }
        } catch (SQLException e) {
            log.error("safeClose", e);
        }
    }

    protected static void safeClose(NamedParameterStatement statement) {
        try {
            if (statement != null) {
                statement.close();
            }
        } catch (SQLException e) {
            log.error("safeClose", e);
        }
    }

    /**
     * Closes a result set
     * @param r The result set close
     */
    protected static void safeClose(ResultSet r) {
        try {
            if (r != null && !r.isClosed()) {
                r.close();
            }
        } catch (SQLException e) {
            log.error("safeClose", e);
        }
    }

    /**
     * Method which safely closes a connection pool connection
     * and doesn't raise any errors
     * @param c The connection to safely close
     */
    protected static void safeClose(Connection c) {
        try {
            if (c != null) {
                // Per connection, so two threads closing the same connection decrement once.
                synchronized (c) {
                    if (!c.isClosed()) {
                        IN_SAFE_CLOSE.set(Boolean.TRUE);
                        DECREMENTED_ON_CLOSE.remove();
                        try {
                            c.close();
                        } finally {
                            boolean alreadyDecremented = Boolean.TRUE.equals(DECREMENTED_ON_CLOSE.get());
                            DECREMENTED_ON_CLOSE.remove();
                            IN_SAFE_CLOSE.remove();
                            if (!alreadyDecremented) {
                                connectionsOpened.decrementAndGet();
                            }
                        }
                    }
                }
            }
        } catch (SQLException e) {
            // Do nothing
            log.error("safeClose", e);
        }
        checkConnectionsCount();
    }
}
