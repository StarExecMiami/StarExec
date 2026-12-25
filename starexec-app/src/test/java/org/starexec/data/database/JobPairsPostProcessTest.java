package org.starexec.data.database;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.data.to.Benchmark;
import org.starexec.data.to.JobPair;
import org.starexec.data.to.Processor;
import org.starexec.data.to.Status.StatusCode;
import org.starexec.util.Util;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression tests for {@link JobPairs#postProcessPair} and {@link JobPairs#addJobPairAttr}:
 * sandbox cleanup on processor failure, ERROR_POST_PROCESSOR status instead of silent STATUS_COMPLETE,
 * and JDBC Savepoint protection against PostgreSQL 25P02 aborted-transaction loops.
 */
public class JobPairsPostProcessTest {

    @Test
    public void postProcessPairCleansUpSandboxAndMarksErrorPostProcessorOnFailure() throws Exception {
        Path sandboxDir = Files.createTempDirectory("jobpairs-postproc-sandbox-");
        Path benchFile = Files.createTempFile("jobpairs-bench-", ".p");
        Path procDir = Files.createTempDirectory("jobpairs-proc-");
        Path outFile = Files.createTempFile("jobpairs-out-", ".txt");
        try {
            Benchmark bench = new Benchmark();
            bench.setPath(benchFile.toString());
            JobPair pair = new JobPair();
            pair.setId(42);
            pair.setBench(bench);

            Processor proc = new Processor();
            proc.setFilePath(procDir.toString());

            Connection con = mock(Connection.class);
            when(con.getAutoCommit()).thenReturn(true);

            try (MockedStatic<JobPairs> jobPairs = Mockito.mockStatic(JobPairs.class, Mockito.CALLS_REAL_METHODS);
                 MockedStatic<Processors> processors = Mockito.mockStatic(Processors.class);
                 MockedStatic<Util> util = Mockito.mockStatic(Util.class);
                 MockedStatic<Common> common = Mockito.mockStatic(Common.class)) {

                jobPairs.when(() -> JobPairs.getPairDetailed(42)).thenReturn(pair);
                jobPairs.when(() -> JobPairs.getFilePath(pair, 1)).thenReturn(outFile.toString());
                jobPairs.when(() -> JobPairs.setPairStatus(eq(42), anyInt(), eq(con))).thenAnswer(inv -> null);
                jobPairs.when(() -> JobPairs.setPairStageStatus(eq(42), anyInt(), eq(1), eq(con))).thenAnswer(inv -> null);

                processors.when(() -> Processors.get(7)).thenReturn(proc);
                util.when(() -> Util.copyFilesToNewSandbox(anyList())).thenReturn(sandboxDir.toFile());
                util.when(() -> Util.executeProcessorSandboxCommand(any(), any(), any()))
                    .thenThrow(new IOException("Command timed out after 120 seconds"));
                common.when(() -> Common.inTransaction(any())).thenAnswer(inv -> {
                    Common.TransactionalWork<?> work = inv.getArgument(0);
                    return work.run(con);
                });

                JobPairs.postProcessPair(42, 1, 7);

                assertFalse(Files.exists(sandboxDir),
                    "Sandbox directory must be removed in finally even when post-processor throws");
                jobPairs.verify(() -> JobPairs.addJobPairAttributes(anyInt(), anyInt(), any(), any(Connection.class)), never());
                jobPairs.verify(() -> JobPairs.addJobPairAttributes(anyInt(), anyInt(), any(), any(Integer.class)), never());
                jobPairs.verify(() -> JobPairs.setPairStatus(42, StatusCode.ERROR_POST_PROCESSOR.getVal(), con), times(1));
                jobPairs.verify(() -> JobPairs.setPairStageStatus(42, StatusCode.ERROR_POST_PROCESSOR.getVal(), 1, con), times(1));
                jobPairs.verify(() -> JobPairs.setPairStatus(42, StatusCode.STATUS_COMPLETE.getVal(), con), never());
            }
        } finally {
            Files.deleteIfExists(benchFile);
            Files.deleteIfExists(outFile);
            Files.deleteIfExists(procDir);
            Files.deleteIfExists(sandboxDir);
        }
    }

    @Test
    public void addJobPairAttrRollsBackSavepointOnNonStaleSqlErrorWithoutAbortingTransaction() throws Exception {
        Connection con = mock(Connection.class);
        Savepoint savepoint = mock(Savepoint.class);
        PreparedStatement ps = mock(PreparedStatement.class);

        when(con.getAutoCommit()).thenReturn(false);
        when(con.setSavepoint()).thenReturn(savepoint);
        when(con.prepareStatement("CALL starexec.AddJobAttr(?, ?, ?, ?, ?)")).thenReturn(ps);
        when(ps.execute()).thenThrow(new SQLException("value too long for type character varying(128)", "22001"));

        boolean keepGoing = JobPairs.addJobPairAttr(con, 42, 1, "long_attr", "x".repeat(200), null);

        assertTrue(keepGoing, "Non-stale SQL errors remain non-fatal while preserving transaction health");
        verify(con, times(1)).setSavepoint();
        verify(con, times(1)).rollback(savepoint);
        verify(con, times(1)).releaseSavepoint(savepoint);
        verify(ps, times(1)).close();
    }

    @Test
    public void addJobPairAttrDoesNotRollbackSavepointAndReturnsFalseOnStaleAttemptRefusal() throws Exception {
        Connection con = mock(Connection.class);
        Savepoint savepoint = mock(Savepoint.class);
        PreparedStatement ps = mock(PreparedStatement.class);

        when(con.getAutoCommit()).thenReturn(false);
        when(con.setSavepoint()).thenReturn(savepoint);
        when(con.prepareStatement("CALL starexec.AddJobAttr(?, ?, ?, ?, ?)")).thenReturn(ps);
        when(ps.execute()).thenThrow(new SQLException("Stale attempt 1 for pair 42 (current is 2)", "SX185"));

        boolean keepGoing = JobPairs.addJobPairAttr(con, 42, 1, "starexec-result", "sat", 1);

        assertFalse(keepGoing, "Stale attempt refusal must return false so caller aborts the transaction");
        verify(con, never()).rollback(savepoint);
        verify(ps, times(1)).close();
    }

    @Test
    public void postProcessPairMarksCompleteAndWritesAttributesOnSuccess() throws Exception {
        Path sandboxDir = Files.createTempDirectory("jobpairs-postproc-ok-");
        Path benchFile = Files.createTempFile("jobpairs-bench-ok-", ".p");
        Path procDir = Files.createTempDirectory("jobpairs-proc-ok-");
        Path outFile = Files.createTempFile("jobpairs-out-ok-", ".txt");
        try {
            Benchmark bench = new Benchmark();
            bench.setPath(benchFile.toString());
            JobPair pair = new JobPair();
            pair.setId(43);
            pair.setBench(bench);

            Processor proc = new Processor();
            proc.setFilePath(procDir.toString());

            Connection con = mock(Connection.class);

            try (MockedStatic<JobPairs> jobPairs = Mockito.mockStatic(JobPairs.class, Mockito.CALLS_REAL_METHODS);
                 MockedStatic<Processors> processors = Mockito.mockStatic(Processors.class);
                 MockedStatic<Util> util = Mockito.mockStatic(Util.class);
                 MockedStatic<Common> common = Mockito.mockStatic(Common.class)) {

                jobPairs.when(() -> JobPairs.getPairDetailed(43)).thenReturn(pair);
                jobPairs.when(() -> JobPairs.getFilePath(pair, 1)).thenReturn(outFile.toString());
                jobPairs.when(() -> JobPairs.addJobPairAttributes(eq(43), eq(1), any(Properties.class), eq(con))).thenReturn(true);
                jobPairs.when(() -> JobPairs.setPairStatus(eq(43), anyInt(), eq(con))).thenAnswer(inv -> null);
                jobPairs.when(() -> JobPairs.setPairStageStatus(eq(43), anyInt(), eq(1), eq(con))).thenAnswer(inv -> null);

                processors.when(() -> Processors.get(7)).thenReturn(proc);
                util.when(() -> Util.copyFilesToNewSandbox(anyList())).thenReturn(sandboxDir.toFile());
                util.when(() -> Util.executeProcessorSandboxCommand(any(), any(), any()))
                    .thenReturn("starexec-result=Theorem\n");
                common.when(() -> Common.inTransaction(any())).thenAnswer(inv -> {
                    Common.TransactionalWork<?> work = inv.getArgument(0);
                    return work.run(con);
                });

                JobPairs.postProcessPair(43, 1, 7);

                assertFalse(Files.exists(sandboxDir), "Sandbox must be cleaned up on success");
                jobPairs.verify(() -> JobPairs.addJobPairAttributes(eq(43), eq(1), any(Properties.class), eq(con)), times(1));
                jobPairs.verify(() -> JobPairs.setPairStatus(43, StatusCode.STATUS_COMPLETE.getVal(), con), times(1));
                jobPairs.verify(() -> JobPairs.setPairStageStatus(43, StatusCode.STATUS_COMPLETE.getVal(), 1, con), times(1));
            }
        } finally {
            Files.deleteIfExists(benchFile);
            Files.deleteIfExists(outFile);
            Files.deleteIfExists(procDir);
            Files.deleteIfExists(sandboxDir);
        }
    }
}
