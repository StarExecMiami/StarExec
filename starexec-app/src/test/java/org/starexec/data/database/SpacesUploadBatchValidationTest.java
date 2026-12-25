package org.starexec.data.database;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.data.to.Benchmark;
import org.starexec.data.to.Permission;
import org.starexec.data.to.TraversalProgressListener;
import org.starexec.exceptions.StarExecException;
import org.starexec.util.Validator;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

/**
 * Regression tests for {@link Spaces#traverseAndAddBenchmarks} batch validation error handling
 * and heartbeat/progress reporting (#565).
 */
public class SpacesUploadBatchValidationTest {

    private Path tempRoot;
    private Path extractDir;
    private Path persistentDir;

    @BeforeEach
    public void setUp() throws IOException {
        tempRoot = Files.createTempDirectory("spaces-batch-validation-test");
        extractDir = Files.createDirectories(tempRoot.resolve("extract"));
        persistentDir = Files.createDirectories(tempRoot.resolve("persistent"));
    }

    @AfterEach
    public void tearDown() throws IOException {
        if (tempRoot != null && Files.exists(tempRoot)) {
            try (Stream<Path> paths = Files.walk(tempRoot)) {
                paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
    }

    private void createBenchFiles(int count) throws IOException {
        for (int i = 1; i <= count; i++) {
            Path p = extractDir.resolve(String.format("KLE%03d+1.p", i));
            Files.write(p, ("% problem " + i + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    private static Benchmark makeBenchmark(File f) {
        Benchmark b = new Benchmark();
        b.setName(f.getName());
        b.setPath(f.getAbsolutePath());
        return b;
    }

    @Test
    public void failsFastWithoutQuadraticReprocessingWhenStatusIdIsNull() throws Exception {
        createBenchFiles(55); // Exceeds batchSize=50 to catch un-cleared batch O(N^2) retries
        Connection con = mock(Connection.class);
        List<Integer> observedBatchSizes = new ArrayList<>();
        List<String> listenerErrors = new ArrayList<>();
        AtomicBoolean completed = new AtomicBoolean(false);
        AtomicInteger progressCalls = new AtomicInteger(0);

        TraversalProgressListener listener = new TraversalProgressListener() {
            @Override public void onSpaceCreated(int spaceId, String spacePath) {}
            @Override public void onBenchmarksProcessed(int processedCount, int totalProcessed) {}
            @Override public void onProgress(int dirs, int found, int processed, int spaces) {
                progressCalls.incrementAndGet();
            }
            @Override public void onComplete(int found, int processed, int spaces) {
                completed.set(true);
            }
            @Override public void onError(String errorMessage) {
                listenerErrors.add(errorMessage);
            }
        };

        try (MockedStatic<Common> common = Mockito.mockStatic(Common.class);
             MockedStatic<Validator> validator = Mockito.mockStatic(Validator.class);
             MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class);
             MockedStatic<Uploads> uploads = Mockito.mockStatic(Uploads.class)) {

            common.when(Common::getConnection).thenReturn(con);
            validator.when(() -> Validator.shouldIgnoreFile(anyString())).thenReturn(false);
            validator.when(() -> Validator.isValidBenchName(anyString())).thenReturn(true);
            benchmarks.when(() -> Benchmarks.constructBenchmark(any(File.class), anyInt(), anyBoolean(), anyInt()))
                .thenAnswer(inv -> makeBenchmark(inv.getArgument(0)));
            benchmarks.when(() -> Benchmarks.validateForUpload(anyList(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    List<Benchmark> batch = inv.getArgument(0);
                    observedBatchSizes.add(batch.size());
                    return "KLE168+1.p";
                });

            StarExecException thrown = assertThrows(StarExecException.class, () ->
                Spaces.traverseAndAddBenchmarks(
                    extractDir.toFile(),
                    29883,
                    5,
                    32,
                    true,
                    new Permission(),
                    null, // statusId == null (async upload_jobs worker)
                    true,
                    29884,
                    true,
                    listener,
                    null,
                    persistentDir.toFile()
                )
            );

            assertTrue(thrown.getMessage().contains("Benchmark dependencies failed to validate: KLE168+1.p"),
                "Expected exact dependency failure message, got: " + thrown.getMessage());
            assertEquals(List.of(50), observedBatchSizes,
                "Must abort after the first failing batch of 50 without O(N^2) re-validation");
            assertEquals(List.of("Benchmark dependencies failed to validate: KLE168+1.p"), listenerErrors);
            assertFalse(completed.get(), "onComplete must not fire after validation failure");
            assertTrue(progressCalls.get() >= 1, "onProgress should refresh heartbeat before validation");
            uploads.verify(() -> Uploads.setBenchmarkErrorMessage(any(), anyString()), never());
            benchmarks.verify(() -> Benchmarks.addAndAssociate(anyList(), anyInt(), any(), any()), never());
        }
    }

    @Test
    public void preservesLegacyStatusIdErrorReportingAndFailsFast() throws Exception {
        createBenchFiles(53);
        Connection con = mock(Connection.class);
        List<Integer> observedBatchSizes = new ArrayList<>();

        try (MockedStatic<Common> common = Mockito.mockStatic(Common.class);
             MockedStatic<Validator> validator = Mockito.mockStatic(Validator.class);
             MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class);
             MockedStatic<Uploads> uploads = Mockito.mockStatic(Uploads.class)) {

            common.when(Common::getConnection).thenReturn(con);
            validator.when(() -> Validator.shouldIgnoreFile(anyString())).thenReturn(false);
            validator.when(() -> Validator.isValidBenchName(anyString())).thenReturn(true);
            benchmarks.when(() -> Benchmarks.constructBenchmark(any(File.class), anyInt(), anyBoolean(), anyInt()))
                .thenAnswer(inv -> makeBenchmark(inv.getArgument(0)));
            benchmarks.when(() -> Benchmarks.validateForUpload(anyList(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    List<Benchmark> batch = inv.getArgument(0);
                    observedBatchSizes.add(batch.size());
                    return "AXIOM_MISSING.ax";
                });

            StarExecException thrown = assertThrows(StarExecException.class, () ->
                Spaces.traverseAndAddBenchmarks(
                    extractDir.toFile(),
                    29883,
                    5,
                    32,
                    true,
                    new Permission(),
                    77, // legacy statusId != null
                    true,
                    29884,
                    true,
                    null,
                    null,
                    persistentDir.toFile()
                )
            );

            assertTrue(thrown.getMessage().contains("Benchmark dependencies failed to validate: AXIOM_MISSING.ax"));
            assertEquals(List.of(50), observedBatchSizes);
            uploads.verify(() -> Uploads.setBenchmarkErrorMessage(
                eq(77), eq("Benchmark dependencies failed to validate: AXIOM_MISSING.ax")), times(1));
        }
    }

    @Test
    public void failsFastWhenPersistentDirIsNull() throws Exception {
        createBenchFiles(52);
        Connection con = mock(Connection.class);
        List<Integer> observedBatchSizes = new ArrayList<>();
        List<String> listenerErrors = new ArrayList<>();

        TraversalProgressListener listener = new TraversalProgressListener() {
            @Override public void onSpaceCreated(int spaceId, String spacePath) {}
            @Override public void onBenchmarksProcessed(int processedCount, int totalProcessed) {}
            @Override public void onProgress(int dirs, int found, int processed, int spaces) {}
            @Override public void onComplete(int found, int processed, int spaces) {}
            @Override public void onError(String errorMessage) { listenerErrors.add(errorMessage); }
        };

        try (MockedStatic<Common> common = Mockito.mockStatic(Common.class);
             MockedStatic<Validator> validator = Mockito.mockStatic(Validator.class);
             MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class);
             MockedStatic<Uploads> uploads = Mockito.mockStatic(Uploads.class)) {

            common.when(Common::getConnection).thenReturn(con);
            validator.when(() -> Validator.shouldIgnoreFile(anyString())).thenReturn(false);
            validator.when(() -> Validator.isValidBenchName(anyString())).thenReturn(true);
            benchmarks.when(() -> Benchmarks.constructBenchmark(any(File.class), anyInt(), anyBoolean(), anyInt()))
                .thenAnswer(inv -> makeBenchmark(inv.getArgument(0)));
            benchmarks.when(() -> Benchmarks.validateForUpload(anyList(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    List<Benchmark> batch = inv.getArgument(0);
                    observedBatchSizes.add(batch.size());
                    return "MISSING_DEP.ax";
                });

            StarExecException thrown = assertThrows(StarExecException.class, () ->
                Spaces.traverseAndAddBenchmarks(
                    extractDir.toFile(),
                    29883,
                    5,
                    32,
                    true,
                    new Permission(),
                    null,
                    true,
                    29884,
                    true,
                    listener,
                    null,
                    null // non-scratch path
                )
            );

            assertTrue(thrown.getMessage().contains("Benchmark dependencies failed to validate: MISSING_DEP.ax"));
            assertEquals(List.of(50), observedBatchSizes);
            assertEquals(List.of("Benchmark dependencies failed to validate: MISSING_DEP.ax"), listenerErrors);
            uploads.verify(() -> Uploads.setBenchmarkErrorMessage(any(), anyString()), never());
            benchmarks.verify(() -> Benchmarks.addAndAssociate(anyList(), anyInt(), any(), any()), never());
        }
    }

    @Test
    public void validBatchesCommitAndRefreshProgressAndHeartbeatPerBatch() throws Exception {
        createBenchFiles(55); // Two batches: 50 + 5
        Connection con = mock(Connection.class);
        List<Integer> observedBatchSizes = new ArrayList<>();
        List<Integer> committedTotals = new ArrayList<>();
        AtomicInteger progressCalls = new AtomicInteger(0);
        AtomicInteger completeFound = new AtomicInteger(-1);
        AtomicInteger completeProcessed = new AtomicInteger(-1);

        TraversalProgressListener listener = new TraversalProgressListener() {
            @Override public void onSpaceCreated(int spaceId, String spacePath) {}
            @Override public void onBenchmarksProcessed(int processedCount, int totalProcessed) {}
            @Override public void onProgress(int dirs, int found, int processed, int spaces) {
                progressCalls.incrementAndGet();
            }
            @Override public void onComplete(int found, int processed, int spaces) {
                completeFound.set(found);
                completeProcessed.set(processed);
            }
            @Override public void onError(String errorMessage) {}
            @Override public void onBatchCommitted(String lastProcessedPath, int totalProcessed) {
                committedTotals.add(totalProcessed);
            }
        };

        try (MockedStatic<Common> common = Mockito.mockStatic(Common.class);
             MockedStatic<Validator> validator = Mockito.mockStatic(Validator.class);
             MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class)) {

            common.when(Common::getConnection).thenReturn(con);
            validator.when(() -> Validator.shouldIgnoreFile(anyString())).thenReturn(false);
            validator.when(() -> Validator.isValidBenchName(anyString())).thenReturn(true);
            benchmarks.when(() -> Benchmarks.constructBenchmark(any(File.class), anyInt(), anyBoolean(), anyInt()))
                .thenAnswer(inv -> makeBenchmark(inv.getArgument(0)));
            benchmarks.when(() -> Benchmarks.validateForUpload(anyList(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    List<Benchmark> batch = inv.getArgument(0);
                    observedBatchSizes.add(batch.size());
                    return null;
                });
            benchmarks.when(() -> Benchmarks.isBenchValid(any())).thenReturn(true);
            benchmarks.when(() -> Benchmarks.addAndAssociate(anyList(), anyInt(), any(), any()))
                .thenReturn(List.of(1));

            Spaces.traverseAndAddBenchmarks(
                extractDir.toFile(),
                29883,
                5,
                32,
                true,
                new Permission(),
                null,
                true,
                29883,
                true,
                listener,
                null,
                persistentDir.toFile()
            );

            assertEquals(List.of(50, 5), observedBatchSizes);
            assertEquals(List.of(50, 55), committedTotals);
            assertEquals(55, completeFound.get());
            assertEquals(55, completeProcessed.get());
            assertTrue(progressCalls.get() >= 2,
                "Expected per-batch heartbeat/progress notifications, got " + progressCalls.get());
        }
    }

    @Test
    public void clearsBatchAndRestoresPathsOnProcessorFailureWithoutQuadraticRetries() throws Exception {
        createBenchFiles(55); // First batch of 50 fails in processor/addAndAssociate, remaining 5 must flush cleanly
        Connection con = mock(Connection.class);
        List<Integer> observedBatchSizes = new ArrayList<>();
        List<String> listenerErrors = new ArrayList<>();
        AtomicInteger addCalls = new AtomicInteger(0);

        TraversalProgressListener listener = new TraversalProgressListener() {
            @Override public void onSpaceCreated(int spaceId, String spacePath) {}
            @Override public void onBenchmarksProcessed(int processedCount, int totalProcessed) {}
            @Override public void onProgress(int dirs, int found, int processed, int spaces) {}
            @Override public void onComplete(int found, int processed, int spaces) {}
            @Override public void onError(String errorMessage) { listenerErrors.add(errorMessage); }
        };

        try (MockedStatic<Common> common = Mockito.mockStatic(Common.class);
             MockedStatic<Validator> validator = Mockito.mockStatic(Validator.class);
             MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class)) {

            common.when(Common::getConnection).thenReturn(con);
            validator.when(() -> Validator.shouldIgnoreFile(anyString())).thenReturn(false);
            validator.when(() -> Validator.isValidBenchName(anyString())).thenReturn(true);
            benchmarks.when(() -> Benchmarks.constructBenchmark(any(File.class), anyInt(), anyBoolean(), anyInt()))
                .thenAnswer(inv -> makeBenchmark(inv.getArgument(0)));
            benchmarks.when(() -> Benchmarks.validateForUpload(anyList(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    List<Benchmark> batch = inv.getArgument(0);
                    observedBatchSizes.add(batch.size());
                    return null;
                });
            benchmarks.when(() -> Benchmarks.isBenchValid(any())).thenReturn(true);
            benchmarks.when(() -> Benchmarks.addAndAssociate(anyList(), anyInt(), any(), any()))
                .thenAnswer(inv -> {
                    if (addCalls.incrementAndGet() == 1) {
                        throw new StarExecException("Processor timed out after 120 seconds");
                    }
                    return List.of(1);
                });

            Spaces.traverseAndAddBenchmarks(
                extractDir.toFile(),
                29883,
                5,
                32,
                true,
                new Permission(),
                null,
                false,
                29883,
                false,
                listener,
                null,
                persistentDir.toFile()
            );

            assertEquals(List.of(50, 5), observedBatchSizes,
                "Failed batch must be cleared in finally so remaining files do not retry in O(N^2)");
            assertEquals(1, listenerErrors.size());
            assertTrue(listenerErrors.get(0).contains("Processor timed out after 120 seconds"));
            try (Stream<Path> persisted = Files.list(persistentDir)) {
                assertEquals(5, persisted.count(), "Rolled-back first batch must be removed; second batch kept");
            }
        }
    }

    @Test
    public void reportsPostVisitDirectoryFlushErrorToProgressListener() throws Exception {
        createBenchFiles(3); // < batchSize so flush happens in postVisitDirectory
        Connection con = mock(Connection.class);
        List<String> listenerErrors = new ArrayList<>();

        TraversalProgressListener listener = new TraversalProgressListener() {
            @Override public void onSpaceCreated(int spaceId, String spacePath) {}
            @Override public void onBenchmarksProcessed(int processedCount, int totalProcessed) {}
            @Override public void onProgress(int dirs, int found, int processed, int spaces) {}
            @Override public void onComplete(int found, int processed, int spaces) {}
            @Override public void onError(String errorMessage) { listenerErrors.add(errorMessage); }
        };

        try (MockedStatic<Common> common = Mockito.mockStatic(Common.class);
             MockedStatic<Validator> validator = Mockito.mockStatic(Validator.class);
             MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class)) {

            common.when(Common::getConnection).thenReturn(con);
            validator.when(() -> Validator.shouldIgnoreFile(anyString())).thenReturn(false);
            validator.when(() -> Validator.isValidBenchName(anyString())).thenReturn(true);
            benchmarks.when(() -> Benchmarks.constructBenchmark(any(File.class), anyInt(), anyBoolean(), anyInt()))
                .thenAnswer(inv -> makeBenchmark(inv.getArgument(0)));
            benchmarks.when(() -> Benchmarks.validateForUpload(anyList(), any(), any(), any(), any()))
                .thenReturn(null);
            benchmarks.when(() -> Benchmarks.isBenchValid(any())).thenReturn(true);
            benchmarks.when(() -> Benchmarks.addAndAssociate(anyList(), anyInt(), any(), any()))
                .thenThrow(new StarExecException("Post-visit processor failure"));

            Spaces.traverseAndAddBenchmarks(
                extractDir.toFile(),
                29883,
                5,
                32,
                true,
                new Permission(),
                null,
                false,
                29883,
                false,
                listener,
                null,
                persistentDir.toFile()
            );

            assertEquals(1, listenerErrors.size());
            assertTrue(listenerErrors.get(0).contains("Post-visit processor failure"));
        }
    }

    @Test
    public void borrowsAndClosesFreshConnectionPerBatchAfterValidation() throws Exception {
        createBenchFiles(55); // Two batches: 50 + 5
        Connection firstCon = mock(Connection.class);
        Connection secondCon = mock(Connection.class);
        AtomicInteger borrowedCount = new AtomicInteger(0);
        AtomicInteger borrowedDuringValidation = new AtomicInteger(0);
        List<Connection> connectionsPassedToAdd = new ArrayList<>();

        try (MockedStatic<Common> common = Mockito.mockStatic(Common.class);
             MockedStatic<Validator> validator = Mockito.mockStatic(Validator.class);
             MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class)) {

            common.when(Common::getConnection).thenAnswer(inv -> {
                int idx = borrowedCount.incrementAndGet();
                return idx == 1 ? firstCon : secondCon;
            });
            validator.when(() -> Validator.shouldIgnoreFile(anyString())).thenReturn(false);
            validator.when(() -> Validator.isValidBenchName(anyString())).thenReturn(true);
            benchmarks.when(() -> Benchmarks.constructBenchmark(any(File.class), anyInt(), anyBoolean(), anyInt()))
                .thenAnswer(inv -> makeBenchmark(inv.getArgument(0)));
            benchmarks.when(() -> Benchmarks.validateForUpload(anyList(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    // During batch 1 validation, zero connections may be borrowed; during batch 2
                    // validation, only batch 1's already-closed connection should have been borrowed.
                    borrowedDuringValidation.addAndGet(borrowedCount.get());
                    return null;
                });
            benchmarks.when(() -> Benchmarks.isBenchValid(any())).thenReturn(true);
            benchmarks.when(() -> Benchmarks.addAndAssociate(anyList(), anyInt(), any(), any(Connection.class)))
                .thenAnswer(inv -> {
                    connectionsPassedToAdd.add(inv.getArgument(3));
                    return List.of(1);
                });

            Spaces.traverseAndAddBenchmarks(
                extractDir.toFile(),
                29883,
                5,
                32,
                true,
                new Permission(),
                null,
                false,
                29883,
                false,
                null,
                null,
                persistentDir.toFile()
            );

            assertEquals(2, borrowedCount.get(),
                "Each batch must borrow its own short-lived connection instead of holding one across walkFileTree");
            assertEquals(1, borrowedDuringValidation.get(),
                "Validation for batch 1 must run with 0 connections borrowed, and batch 2 with only batch 1's closed connection");
            assertEquals(List.of(firstCon, secondCon), connectionsPassedToAdd);
            Mockito.verify(firstCon, times(1)).close();
            Mockito.verify(secondCon, times(1)).close();
        }
    }

    @Test
    public void legacyOverloadBorrowsAndClosesFreshConnectionPerBatchAfterValidation() throws Exception {
        createBenchFiles(55); // Two batches: 50 + 5
        Connection firstCon = mock(Connection.class);
        Connection secondCon = mock(Connection.class);
        AtomicInteger borrowedCount = new AtomicInteger(0);
        List<Connection> connectionsPassedToAdd = new ArrayList<>();

        try (MockedStatic<Common> common = Mockito.mockStatic(Common.class);
             MockedStatic<Validator> validator = Mockito.mockStatic(Validator.class);
             MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class)) {

            common.when(Common::getConnection).thenAnswer(inv -> {
                int idx = borrowedCount.incrementAndGet();
                return idx == 1 ? firstCon : secondCon;
            });
            validator.when(() -> Validator.shouldIgnoreFile(anyString())).thenReturn(false);
            validator.when(() -> Validator.isValidBenchName(anyString())).thenReturn(true);
            benchmarks.when(() -> Benchmarks.constructBenchmark(any(File.class), anyInt(), anyBoolean(), anyInt()))
                .thenAnswer(inv -> makeBenchmark(inv.getArgument(0)));
            benchmarks.when(() -> Benchmarks.validateForUpload(anyList(), any(), any(), any(), any()))
                .thenReturn(null);
            benchmarks.when(() -> Benchmarks.addAndAssociate(anyList(), anyInt(), any(), any(Connection.class)))
                .thenAnswer(inv -> {
                    connectionsPassedToAdd.add(inv.getArgument(3));
                    return List.of(1);
                });

            Spaces.traverseAndAddBenchmarks(
                extractDir.toFile(),
                29883,
                5,
                32,
                true,
                new Permission(),
                77,
                false,
                29883,
                false
            );

            assertEquals(2, borrowedCount.get());
            assertEquals(List.of(firstCon, secondCon), connectionsPassedToAdd);
            Mockito.verify(firstCon, times(1)).close();
            Mockito.verify(secondCon, times(1)).close();
        }
    }
}
