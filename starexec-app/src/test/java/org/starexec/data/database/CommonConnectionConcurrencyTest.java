package org.starexec.data.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.tomcat.jdbc.pool.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Borrowing a connection must not stop other threads from returning theirs.
 *
 * <p>When the pool is exhausted, {@code dataPool.getConnection()} blocks until another thread
 * returns a connection. If borrowing and returning shared one lock, the blocked borrower would hold
 * it and the returning thread could never release the connection it waits for, until the pool's
 * maxWait expired.
 */
class CommonConnectionConcurrencyTest {
    private Field poolField;
    private Object previousPool;
    private int countBefore;

    @BeforeEach
    void rememberPool() throws Exception {
        poolField = Common.class.getDeclaredField("dataPool");
        poolField.setAccessible(true);
        previousPool = poolField.get(null);
        countBefore = Common.connectionsOpenedForTests();
    }

    @AfterEach
    void restorePool() throws Exception {
        poolField.set(null, previousPool);
        Field opened = Common.class.getDeclaredField("connectionsOpened");
        opened.setAccessible(true);
        ((AtomicInteger) opened.get(null)).set(countBefore);
    }

    @Test
    void aBorrowerBlockedOnAnExhaustedPoolDoesNotStopAnotherThreadReturningAConnection() throws Exception {
        CountDownLatch borrowerInsidePool = new CountDownLatch(1);
        CountDownLatch connectionReturned = new CountDownLatch(1);
        Connection handedOut = mock(Connection.class);
        DataSource pool = mock(DataSource.class);
        when(pool.getConnection()).thenAnswer(inv -> {
            borrowerInsidePool.countDown();
            // An exhausted pool: wait until some other thread returns a connection.
            if (!connectionReturned.await(10, TimeUnit.SECONDS)) {
                throw new java.sql.SQLException("timed out waiting for a returned connection");
            }
            return handedOut;
        });
        poolField.set(null, pool);

        Connection held = mock(Connection.class);
        doAnswer(inv -> {
                    connectionReturned.countDown();
                    return null;
                })
                .when(held)
                .close();

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Connection> borrowed = executor.submit(Common::getConnection);
            assertTrue(borrowerInsidePool.await(5, TimeUnit.SECONDS), "the borrower never reached the pool");

            assertTimeoutPreemptively(
                    Duration.ofSeconds(3),
                    () -> Common.safeClose(held),
                    "returning a connection waited on the blocked borrower");
            assertEquals(handedOut, borrowed.get(5, TimeUnit.SECONDS));
            Common.safeClose(handedOut);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void theOpenConnectionCountStaysBalancedUnderConcurrentUse() throws Exception {
        DataSource pool = mock(DataSource.class);
        when(pool.getConnection()).thenAnswer(inv -> mock(Connection.class));
        poolField.set(null, pool);

        int threads = 8;
        int rounds = 500;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> work = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                work.add(executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < rounds; i++) {
                        Common.safeClose(Common.getConnection());
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : work) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
        assertEquals(countBefore, Common.connectionsOpenedForTests());
    }

    @Test
    void twoThreadsClosingTheSameConnectionCountItOnce() throws Exception {
        DataSource pool = mock(DataSource.class);
        Connection shared = mock(Connection.class);
        AtomicBoolean closed = new AtomicBoolean();
        when(shared.isClosed()).thenAnswer(inv -> closed.get());
        doAnswer(inv -> {
                    // A slow close leaves both callers time to see the connection still open.
                    Thread.sleep(200);
                    closed.set(true);
                    return null;
                })
                .when(shared)
                .close();
        when(pool.getConnection()).thenReturn(shared);
        poolField.set(null, pool);

        Connection c = Common.getConnection();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> closers = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                closers.add(executor.submit(() -> {
                    start.await();
                    Common.safeClose(c);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : closers) {
                f.get(5, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
        assertEquals(countBefore, Common.connectionsOpenedForTests());
    }
}
