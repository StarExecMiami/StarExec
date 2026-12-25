package org.starexec.test.junit.database;

import org.apache.tomcat.jdbc.pool.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.starexec.constants.R;
import org.starexec.data.database.Benchmarks;
import org.starexec.data.database.Common;
import org.starexec.data.database.Spaces;
import org.starexec.data.to.Permission;
import org.starexec.data.to.Space;
import org.starexec.data.to.TraversalProgressListener;
import org.starexec.test.util.DatabaseTestSupport;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies against a real PostgreSQL instance and Tomcat JDBC Pool that
 * {@link Spaces#traverseAndAddBenchmarks} survives multi-batch uploads whose total
 * wall-clock duration exceeds {@code removeAbandonedTimeout}, with zero
 * "Connection has already been closed" errors and zero {@code connectionsOpened} drift.
 */
public class SpacesUploadConnectionLifetimeSqlTest extends Common {

    private Path tempRoot;
    private int createdSpaceId = -1;

    @BeforeAll
    public static void ensureDatabase() {
        DatabaseTestSupport.assumeDatabaseAvailable("SpacesUploadConnectionLifetimeSqlTest");
        Common.initialize();
    }

    @AfterEach
    public void cleanup() throws Exception {
        if (createdSpaceId > 0) {
            try (Connection con = Common.getConnection()) {
                try (PreparedStatement ps = con.prepareStatement(
                        "DELETE FROM starexec.benchmarks WHERE id IN ("
                        + "SELECT bench_id FROM starexec.bench_assoc WHERE space_id IN ("
                        + "SELECT descendant FROM starexec.closure WHERE ancestor = ?))")) {
                    ps.setInt(1, createdSpaceId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = con.prepareStatement(
                        "DELETE FROM starexec.spaces WHERE id IN ("
                        + "SELECT descendant FROM starexec.closure WHERE ancestor = ?)")) {
                    ps.setInt(1, createdSpaceId);
                    ps.executeUpdate();
                }
            }
            createdSpaceId = -1;
        }
        if (tempRoot != null && Files.exists(tempRoot)) {
            try (Stream<Path> paths = Files.walk(tempRoot)) {
                paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
    }

    @Test
    public void multiBatchUploadExceedingAbandonedTimeoutSucceedsWithZeroPoolDrift() throws Exception {
        int adminUserId;
        try (Connection con = Common.getConnection();
             PreparedStatement ps = con.prepareStatement("SELECT id FROM starexec.users ORDER BY id LIMIT 1");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next(), "Seeded user required");
            adminUserId = rs.getInt(1);
        }

        Space testRoot = new Space();
        testRoot.setName("conn_lifetime_test_" + System.nanoTime());
        testRoot.setParentSpace(1);
        testRoot.setDescription("Temporary upload lifetime test space");
        testRoot.setPermission(new Permission(true));
        createdSpaceId = Spaces.add(testRoot, adminUserId);
        assertTrue(createdSpaceId > 0, "Failed to create temporary root space");

        tempRoot = Files.createTempDirectory("spaces-conn-lifetime-sql");
        Path extractDir = Files.createDirectories(tempRoot.resolve("extract"));
        Path subDir = Files.createDirectories(extractDir.resolve("sub1"));
        Path persistentDir = Files.createDirectories(tempRoot.resolve("persistent"));

        // 55 files in root (2 batches: 50 + 5) + 3 files in subspace sub1 (1 subspace + 1 batch)
        for (int i = 1; i <= 55; i++) {
            Files.writeString(
                extractDir.resolve(String.format("bench_%03d.smt2", i)),
                "(check-sat)\n",
                StandardCharsets.UTF_8
            );
        }
        for (int i = 1; i <= 3; i++) {
            Files.writeString(
                subDir.resolve(String.format("sub_%03d.smt2", i)),
                "(check-sat)\n",
                StandardCharsets.UTF_8
            );
        }

        DataSource ds = getPoolDataSource();
        int origAbandonedTimeout = ds.getRemoveAbandonedTimeout();
        int origEvictionRunMs = ds.getTimeBetweenEvictionRunsMillis();
        boolean origRemoveAbandoned = ds.isRemoveAbandoned();

        Field openField = Common.class.getDeclaredField("connectionsOpened");
        openField.setAccessible(true);
        int openedBefore = ((AtomicInteger) openField.get(null)).get();

        List<String> listenerErrors = new ArrayList<>();
        AtomicInteger batchesCommitted = new AtomicInteger(0);

        TraversalProgressListener slowListener = new TraversalProgressListener() {
            @Override public void onSpaceCreated(int spaceId, String spacePath) {}
            @Override public void onBenchmarksProcessed(int processedCount, int totalProcessed) {}
            @Override public void onProgress(int dirs, int found, int processed, int spaces) {
                // Sleep past the 1-second removeAbandonedTimeout between batches to simulate a
                // multi-hour upload whose total duration exceeds the pool abandoned threshold.
                try {
                    Thread.sleep(1300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            @Override public void onComplete(int found, int processed, int spaces) {}
            @Override public void onError(String errorMessage) {
                listenerErrors.add(errorMessage);
            }
            @Override public void onBatchCommitted(String lastProcessedPath, int totalProcessed) {
                batchesCommitted.incrementAndGet();
            }
        };

        try {
            ds.setRemoveAbandoned(true);
            ds.setRemoveAbandonedTimeout(1);
            ds.setTimeBetweenEvictionRunsMillis(250);

            Spaces.traverseAndAddBenchmarks(
                extractDir.toFile(),
                createdSpaceId,
                adminUserId,
                R.NO_TYPE_PROC_ID,
                true,
                new Permission(true),
                null,
                false,
                null,
                false,
                slowListener,
                null,
                persistentDir.toFile()
            );
        } finally {
            ds.setRemoveAbandonedTimeout(origAbandonedTimeout);
            ds.setTimeBetweenEvictionRunsMillis(origEvictionRunMs);
            ds.setRemoveAbandoned(origRemoveAbandoned);
        }

        assertTrue(listenerErrors.isEmpty(), "Expected zero upload errors, got: " + listenerErrors);
        assertEquals(3, batchesCommitted.get(), "Expected 3 batches committed (50 + 5 + 3)");

        int insertedCount;
        try (Connection con = Common.getConnection();
             PreparedStatement ps = con.prepareStatement(
                 "SELECT count(*) FROM starexec.bench_assoc WHERE space_id IN ("
                 + "SELECT descendant FROM starexec.closure WHERE ancestor = ?)")) {
            ps.setInt(1, createdSpaceId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                insertedCount = rs.getInt(1);
            }
        }
        assertEquals(58, insertedCount, "All 58 benchmarks across root and subspace must be persisted");

        int openedAfter = ((AtomicInteger) openField.get(null)).get();
        assertEquals(openedBefore, openedAfter,
            "Short-lived per-batch connections must return to the pool with zero connectionsOpened drift");
    }

    private static DataSource getPoolDataSource() throws Exception {
        Field f = Common.class.getDeclaredField("dataPool");
        f.setAccessible(true);
        return (DataSource) f.get(null);
    }
}
