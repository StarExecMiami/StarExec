package org.starexec.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.starexec.config.EnvironmentConfig;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic unit tests for bounded processor execution in {@link Util}:
 * {@code prlimit --as} command wrapping and disable switch, descendant-tree
 * termination on timeout, bounded stream draining/truncation over 1 MiB,
 * and non-zero exit code propagation.
 */
public class BenchmarkProcessorLimitsTest {

    @Test
    public void environmentConfigDefaultsForProcessorLimits() {
        assertEquals(1536, EnvironmentConfig.DEFAULT_PROCESSOR_MEMORY_LIMIT_MB);
        assertEquals(120L, EnvironmentConfig.DEFAULT_PROCESSOR_TIMEOUT_SECONDS);
    }

    @Test
    public void wrapWithMemoryLimitPrependsPrlimitWhenEnabledAndExecutable(@TempDir Path tempDir) throws IOException {
        Path fakePrlimit = tempDir.resolve("prlimit");
        Files.writeString(fakePrlimit, "#!/bin/sh\nexit 0\n", StandardCharsets.UTF_8);
        assertTrue(fakePrlimit.toFile().setExecutable(true));

        String[] original = new String[] {"./process", "/tmp/bench.p"};
        String[] wrapped = Util.wrapWithMemoryLimit(original, 1536, fakePrlimit);

        long expectedBytes = 1536L * 1024L * 1024L;
        assertArrayEquals(
            new String[] {fakePrlimit.toString(), "--as=" + expectedBytes, "--", "./process", "/tmp/bench.p"},
            wrapped
        );
    }

    @Test
    public void wrapWithMemoryLimitDisabledWhenZeroNegativeOrMissingBinary(@TempDir Path tempDir) {
        String[] original = new String[] {"./process", "/tmp/bench.p"};
        Path missingBinary = tempDir.resolve("no-such-prlimit");

        assertArrayEquals(original, Util.wrapWithMemoryLimit(original, 0, Util.DEFAULT_PRLIMIT_BINARY));
        assertArrayEquals(original, Util.wrapWithMemoryLimit(original, -512, Util.DEFAULT_PRLIMIT_BINARY));
        assertArrayEquals(original, Util.wrapWithMemoryLimit(original, 1536, missingBinary));
    }

    @Test
    public void executeProcessorSandboxCommandRunsWithPrlimitAndDisablesWhenZero(@TempDir Path tempDir) throws IOException {
        String[] cmd = new String[] {"/bin/echo", "starexec-valid=true"};

        String withPrlimit = Util.executeProcessorSandboxCommand(
            cmd,
            null,
            tempDir.toFile(),
            10L,
            256,
            Util.MAX_COMMAND_OUTPUT_BYTES,
            Util.DEFAULT_PRLIMIT_BINARY
        );
        assertEquals("starexec-valid=true" + System.lineSeparator(), withPrlimit);

        String disabled = Util.executeProcessorSandboxCommand(
            cmd,
            null,
            tempDir.toFile(),
            10L,
            0,
            Util.MAX_COMMAND_OUTPUT_BYTES,
            Util.DEFAULT_PRLIMIT_BINARY
        );
        assertEquals("starexec-valid=true" + System.lineSeparator(), disabled);
    }

    @Test
    public void executeProcessorSandboxCommandKillsGrandchildProcessesOnTimeout(@TempDir Path tempDir) throws Exception {
        Path pidFile = tempDir.resolve("grandchild.pid");
        Path script = tempDir.resolve("spawn_grandchild.sh");
        Files.writeString(
            script,
            "#!/bin/sh\n"
                + "sleep 60 &\n"
                + "echo $! > \"" + pidFile.toAbsolutePath() + "\"\n"
                + "wait\n",
            StandardCharsets.UTF_8
        );
        assertTrue(script.toFile().setExecutable(true));

        IOException thrown = assertThrows(
            IOException.class,
            () -> Util.executeProcessorSandboxCommand(
                new String[] {"/bin/sh", script.toAbsolutePath().toString()},
                null,
                tempDir.toFile(),
                1L,
                0,
                Util.MAX_COMMAND_OUTPUT_BYTES,
                Util.DEFAULT_PRLIMIT_BINARY
            )
        );
        assertTrue(
            thrown.getMessage().contains("timed out after 1 seconds"),
            "unexpected timeout message: " + thrown.getMessage()
        );

        assertTrue(Files.exists(pidFile), "grandchild pid file should have been written before timeout");
        long grandchildPid = Long.parseLong(Files.readString(pidFile, StandardCharsets.UTF_8).trim());

        boolean alive = true;
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (System.nanoTime() < deadline) {
            alive = ProcessHandle.of(grandchildPid).map(ProcessHandle::isAlive).orElse(false);
            if (!alive) {
                break;
            }
            Thread.sleep(50L);
        }
        if (alive) {
            ProcessHandle.of(grandchildPid).ifPresent(ProcessHandle::destroyForcibly);
        }
        assertFalse(alive, "grandchild process " + grandchildPid + " must be terminated on timeout");
    }

    @Test
    public void executeProcessorSandboxCommandDrainsAndTruncatesOutputOverOneMiBWithoutDeadlock(@TempDir Path tempDir) throws IOException {
        Path script = tempDir.resolve("noisy_processor.sh");
        Files.writeString(
            script,
            "#!/bin/sh\n"
                + "printf 'starexec-valid=true\\n'\n"
                + "dd if=/dev/zero bs=1024 count=1600 2>/dev/null | tr '\\0' 'A'\n",
            StandardCharsets.UTF_8
        );
        assertTrue(script.toFile().setExecutable(true));

        String output = Util.executeProcessorSandboxCommand(
            new String[] {"/bin/sh", script.toAbsolutePath().toString()},
            null,
            tempDir.toFile(),
            15L,
            0,
            Util.MAX_COMMAND_OUTPUT_BYTES,
            Util.DEFAULT_PRLIMIT_BINARY
        );

        assertTrue(output.startsWith("starexec-valid=true\n"), "leading output should be preserved");
        assertTrue(
            output.contains("# [output truncated after " + Util.MAX_COMMAND_OUTPUT_BYTES + " bytes;"),
            "truncation marker should be appended"
        );
        assertTrue(output.contains("bytes discarded]"), "discarded byte count should be reported");
        assertTrue(
            output.length() < Util.MAX_COMMAND_OUTPUT_BYTES + 256,
            "captured output must stay bounded near 1 MiB, got " + output.length()
        );

        Properties parsed = new Properties();
        parsed.load(new StringReader(output));
        assertEquals("true", parsed.getProperty("starexec-valid"));
    }

    @Test
    public void executeProcessorSandboxCommandPropagatesNonZeroExitCode(@TempDir Path tempDir) throws IOException {
        Path script = tempDir.resolve("fail_processor.sh");
        Files.writeString(
            script,
            "#!/bin/sh\n"
                + "echo 'processor stdout line'\n"
                + "echo 'processor stderr line' >&2\n"
                + "exit 42\n",
            StandardCharsets.UTF_8
        );
        assertTrue(script.toFile().setExecutable(true));

        IOException thrown = assertThrows(
            IOException.class,
            () -> Util.executeProcessorSandboxCommand(
                new String[] {"/bin/sh", script.toAbsolutePath().toString()},
                null,
                tempDir.toFile(),
                10L,
                0,
                Util.MAX_COMMAND_OUTPUT_BYTES,
                Util.DEFAULT_PRLIMIT_BINARY
            )
        );
        assertTrue(thrown.getMessage().contains("exit code 42"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("processor stdout line"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("processor stderr line"), thrown.getMessage());
    }
}
