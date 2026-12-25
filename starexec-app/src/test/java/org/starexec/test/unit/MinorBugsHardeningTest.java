package org.starexec.test.unit;

import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.tomcat.jdbc.pool.ConnectionPool;
import org.apache.tomcat.jdbc.pool.PooledConnection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.backend.CpuAttestationRecord;
import org.starexec.backend.KubernetesCpuAttestation;
import org.starexec.backend.SafeArtifactFiles;
import org.starexec.data.database.Benchmarks;
import org.starexec.data.database.Common;
import org.starexec.data.database.Solvers;
import org.starexec.data.security.GeneralSecurity;
import org.starexec.data.to.Benchmark;
import org.starexec.data.to.Solver;
import org.starexec.data.to.Space;
import org.starexec.servlets.Download;
import org.starexec.servlets.UploadConfiguration;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for minor bugs #16 (UTF-8 config validation), #18 (bounded/no-symlink
 * artifact reads), #20 (disambiguate typo + admin space export), and #21 (Common
 * connection counter tracking across try-with-resources).
 */
public class MinorBugsHardeningTest {

    @TempDir
    public Path tempDir;

    @Test
    public void uploadConfigurationAcceptsUtf8TextAndRejectsBinaryControlChars() throws Exception {
        Path utf8Config = tempDir.resolve("starexec_run_utf8");
        Files.writeString(
            utf8Config,
            "#!/bin/bash\n# Configuración en español: café, naïve, αβγ, 日本語\nexec ./solver \"$1\"\n",
            StandardCharsets.UTF_8
        );

        Path binaryConfig = tempDir.resolve("starexec_run_bin");
        byte[] binBytes = new byte[200];
        for (int i = 0; i < binBytes.length; i++) {
            binBytes[i] = (i % 5 == 0) ? (byte) 0x01 : (byte) 'A';
        }
        Files.write(binaryConfig, binBytes);

        Method validator = UploadConfiguration.class.getDeclaredMethod("isPlainTextFile", File.class);
        validator.setAccessible(true);
        UploadConfiguration servlet = new UploadConfiguration();

        assertTrue((Boolean) validator.invoke(servlet, utf8Config.toFile()),
            "UTF-8 multibyte characters must not be miscounted as control characters");
        assertFalse((Boolean) validator.invoke(servlet, binaryConfig.toFile()),
            "Files with excessive ASCII control characters must still be rejected");
    }

    @Test
    public void safeArtifactFilesRefusesSymlinksAndOversizedFiles() throws Exception {
        Path secret = tempDir.resolve("secret.txt");
        Files.writeString(secret, "{\"cpusAllowedList\":\"0-3\"}", StandardCharsets.UTF_8);

        Path symlink = tempDir.resolve("cpu-topology.json");
        Files.createSymbolicLink(symlink, secret);

        assertThrows(
            SafeArtifactFiles.UnsafeArtifactException.class,
            () -> SafeArtifactFiles.readBoundedUtf8(symlink, 1024L),
            "Symlink artifacts must be refused"
        );

        // KubernetesCpuAttestation must not follow a symlinked cpu-topology.json
        CpuAttestationRecord record = KubernetesCpuAttestation.evaluate(
            tempDir, 77, 1, "n001", true, "2");
        assertTrue(record != null);
        assertEquals(CpuAttestationRecord.Status.UNQUALIFIED, record.getAttestationStatus());
        assertTrue(
            record.getViolationReason() != null && record.getViolationReason().contains("symbolic link"),
            "Violation reason should report symlink refusal: " + record.getViolationReason()
        );

        Path oversized = tempDir.resolve("status.json");
        Files.writeString(oversized, "x".repeat(512), StandardCharsets.UTF_8);
        assertThrows(
            SafeArtifactFiles.UnsafeArtifactException.class,
            () -> SafeArtifactFiles.readBoundedUtf8(oversized, 128L),
            "Oversized artifacts must be refused"
        );

        Path normal = tempDir.resolve("var.out");
        Files.writeString(normal, "TIMEOUT=false\nMEMOUT=false\n", StandardCharsets.UTF_8);
        assertEquals(List.of("TIMEOUT=false", "MEMOUT=false"), SafeArtifactFiles.readBoundedLines(normal, 1024L));
    }

    @Test
    public void spaceExportUsesCorrectDisambiguateDirectoryAndAllowsAdminRead() throws Exception {
        Path bench1File = tempDir.resolve("b1.p");
        Path bench2File = tempDir.resolve("b2.p");
        Files.writeString(bench1File, "fof(a,axiom,p).", StandardCharsets.UTF_8);
        Files.writeString(bench2File, "fof(b,axiom,q).", StandardCharsets.UTF_8);

        Path solverDir = tempDir.resolve("solver_priv");
        Files.createDirectories(solverDir);
        Files.writeString(solverDir.resolve("run.sh"), "#!/bin/sh\n", StandardCharsets.UTF_8);

        Benchmark b1 = new Benchmark();
        b1.setId(101);
        b1.setName("dup.p");
        b1.setUserId(99);
        b1.setDownloadable(false);
        b1.setPath(bench1File.toString());

        Benchmark b2 = new Benchmark();
        b2.setId(102);
        b2.setName("dup.p");
        b2.setUserId(99);
        b2.setDownloadable(false);
        b2.setPath(bench2File.toString());

        Solver privSolver = new Solver();
        privSolver.setId(201);
        privSolver.setName("PrivSolver");
        privSolver.setUserId(99);
        privSolver.setDownloadable(false);
        privSolver.setPath(solverDir.toString());

        Space space = new Space();
        space.setId(5);
        space.setName("root");

        ByteArrayOutputStream zipBytes = new ByteArrayOutputStream();
        try (MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class);
             MockedStatic<Solvers> solvers = Mockito.mockStatic(Solvers.class);
             MockedStatic<GeneralSecurity> sec = Mockito.mockStatic(GeneralSecurity.class);
             ZipArchiveOutputStream zos = new ZipArchiveOutputStream(zipBytes)) {
            benchmarks.when(() -> Benchmarks.getBySpace(5)).thenReturn(List.of(b1, b2));
            solvers.when(() -> Solvers.getBySpace(5)).thenReturn(List.of(privSolver));
            sec.when(() -> GeneralSecurity.hasAdminReadPrivileges(1)).thenReturn(true);

            Method store = Download.class.getDeclaredMethod(
                "storeSpaceHierarchy",
                Space.class, int.class, String.class, boolean.class, boolean.class,
                boolean.class, ZipArchiveOutputStream.class, boolean.class
            );
            store.setAccessible(true);
            store.invoke(new Download(), space, 1, "root", true, true, false, zos, false);
            zos.finish();
        }

        Set<String> entries = new HashSet<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes.toByteArray()))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                entries.add(e.getName().replace('\\', '/'));
            }
        }
        assertTrue(entries.contains("root/__starexec_disambiguate/101/dup.p"), "Entries: " + entries);
        assertTrue(entries.contains("root/__starexec_disambiguate/102/dup.p"), "Entries: " + entries);
        assertTrue(entries.stream().noneMatch(n -> n.contains("__starexex_disambiguate")), "Typo must be gone: " + entries);
        assertTrue(entries.contains("root/solvers/PrivSolver/run.sh"), "Admin must export non-downloadable solver: " + entries);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void connectionTrackingInterceptorBalancesTryWithResourcesAndIgnoresUntrackedBorrows() throws Throwable {
        Field openedField = Common.class.getDeclaredField("connectionsOpened");
        openedField.setAccessible(true);
        AtomicInteger opened = (AtomicInteger) openedField.get(null);

        Field trackingBorrowField = Common.class.getDeclaredField("TRACKING_BORROW");
        trackingBorrowField.setAccessible(true);
        ThreadLocal<Boolean> trackingBorrow = (ThreadLocal<Boolean>) trackingBorrowField.get(null);

        int before = opened.get();
        Common.ConnectionTrackingInterceptor interceptor = new Common.ConnectionTrackingInterceptor();
        org.apache.tomcat.jdbc.pool.JdbcInterceptor next = mock(org.apache.tomcat.jdbc.pool.JdbcInterceptor.class);
        interceptor.setNext(next);
        ConnectionPool pool = mock(ConnectionPool.class);
        Method closeMethod = java.sql.Connection.class.getMethod("close");

        // 1. Tracked borrow (as from Common.getConnection) closed via try-with-resources (Connection.close)
        PooledConnection tracked = mock(PooledConnection.class);
        trackingBorrow.set(Boolean.TRUE);
        try {
            interceptor.reset(pool, tracked);
        } finally {
            trackingBorrow.remove();
        }
        opened.incrementAndGet();
        assertEquals(before + 1, opened.get());

        // Simulated try-with-resources close() through interceptor chain
        interceptor.invoke(new Object(), closeMethod, null);
        assertEquals(before, opened.get(), "try-with-resources close() must decrement connectionsOpened");

        // Second close / disconnected call is idempotent
        interceptor.invoke(new Object(), closeMethod, null);
        interceptor.disconnected(pool, tracked, true);
        assertEquals(before, opened.get());

        // 2. Abandoned eviction (disconnected without close()) also decrements once
        trackingBorrow.set(Boolean.TRUE);
        try {
            interceptor.reset(pool, tracked);
        } finally {
            trackingBorrow.remove();
        }
        opened.incrementAndGet();
        interceptor.disconnected(pool, tracked, true);
        assertEquals(before, opened.get());

        // 3. Untracked borrow (e.g. Common.isDatabaseReachable) must not alter connectionsOpened
        PooledConnection untracked = mock(PooledConnection.class);
        interceptor.reset(pool, untracked);
        interceptor.invoke(new Object(), closeMethod, null);
        interceptor.disconnected(pool, untracked, false);
        assertEquals(before, opened.get());
    }
}
