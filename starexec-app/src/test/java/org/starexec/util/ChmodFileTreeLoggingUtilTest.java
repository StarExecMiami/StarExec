package org.starexec.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.slf4j.LoggerFactory;
import org.starexec.data.database.ErrorLogs;

public class ChmodFileTreeLoggingUtilTest {

    private Logger utilLogger;
    private Level originalLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    public void setUp() {
        utilLogger = (Logger) LoggerFactory.getLogger(Util.class);
        originalLevel = utilLogger.getLevel();
        utilLogger.setLevel(Level.INFO);
        appender = new ListAppender<>();
        appender.start();
        utilLogger.addAppender(appender);
    }

    @AfterEach
    public void tearDown() {
        utilLogger.detachAppender(appender);
        appender.stop();
        utilLogger.setLevel(originalLevel);
    }

    @Test
    public void massiveAccessDeniedFailuresAreBoundedAndSummarized(@TempDir Path tempDir) throws Exception {
        Path subA = Files.createDirectories(tempDir.resolve("a"));
        Path subB = Files.createDirectories(tempDir.resolve("b"));
        for (int i = 0; i < 30; i++) {
            Files.writeString(subA.resolve("file-a-" + i + ".txt"), "data");
            Files.writeString(subB.resolve("file-b-" + i + ".txt"), "data");
        }

        try (MockedStatic<ErrorLogs> errorLogs = mockStatic(ErrorLogs.class)) {
            errorLogs.when(() -> ErrorLogs.add(anyString(), any())).thenReturn(Optional.of(1));

            Util.chmodFileTree(tempDir.toFile(), "g+rwx", (path, permission) -> {
                if (Files.isRegularFile(path)) {
                    throw new AccessDeniedException(path.toString(), null, "Operation not permitted");
                }
            });

            List<ILoggingEvent> warnings = eventsAt(Level.WARN);
            List<ILoggingEvent> errors = eventsAt(Level.ERROR);

            assertEquals(Util.MAX_CHMOD_TREE_FAILURE_LOGS + 1, warnings.size());
            assertEquals(0, errors.size());
            for (ILoggingEvent warning : warnings) {
                assertNull(
                    warning.getThrowableProxy(),
                    "WARN events should not attach per-file stack traces: " + warning.getFormattedMessage()
                );
            }

            String summary = warnings.get(warnings.size() - 1).getFormattedMessage();
            assertTrue(summary.contains(tempDir.toAbsolutePath().toString()), summary);
            assertTrue(summary.contains("60 failures"), summary);
            assertTrue(
                summary.contains((60 - Util.MAX_CHMOD_TREE_FAILURE_LOGS) + " additional warnings suppressed"),
                summary
            );
            assertTrue(summary.contains("AccessDeniedException"), summary);
            errorLogs.verify(() -> ErrorLogs.add(anyString(), any()), times(Util.MAX_CHMOD_TREE_FAILURE_LOGS + 1));
        }
    }

    @Test
    public void ioExceptionFailuresDoNotAbortHealthyFilesInSameTree(@TempDir Path tempDir) throws Exception {
        Path failingDir = Files.createDirectories(tempDir.resolve("legacy"));
        Path healthyDir = Files.createDirectories(tempDir.resolve("healthy"));
        Set<Path> failingFiles = new HashSet<>();
        Set<Path> healthyFiles = new HashSet<>();

        for (int i = 0; i < 55; i++) {
            Path f = failingDir.resolve("legacy-" + i + ".txt");
            Files.writeString(f, "legacy");
            failingFiles.add(f);
        }
        for (int i = 0; i < 5; i++) {
            Path f = healthyDir.resolve("ok-" + i + ".txt");
            Files.writeString(f, "ok");
            healthyFiles.add(f);
        }

        List<Path> succeeded = new ArrayList<>();
        try (MockedStatic<ErrorLogs> errorLogs = mockStatic(ErrorLogs.class)) {
            errorLogs.when(() -> ErrorLogs.add(anyString(), any())).thenReturn(Optional.of(1));

            Util.chmodFileTree(tempDir.toFile(), "u+rwx", (path, permission) -> {
                assertEquals("u+rwx", permission);
                if (failingFiles.contains(path)) {
                    throw new IOException(
                        "Command failed with exit code 1: [chmod, u+rwx, " + path + "]\n"
                            + "STDOUT:\n\n"
                            + "STDERR:\n"
                            + "chmod: changing permissions of '" + path + "': Operation not permitted\n"
                    );
                }
                succeeded.add(path);
            });

            for (Path healthy : healthyFiles) {
                assertTrue(succeeded.contains(healthy), "Expected healthy file to receive chmod: " + healthy);
            }
            assertTrue(succeeded.contains(tempDir));
            assertTrue(succeeded.contains(failingDir));
            assertTrue(succeeded.contains(healthyDir));

            List<ILoggingEvent> warnings = eventsAt(Level.WARN);
            assertEquals(Util.MAX_CHMOD_TREE_FAILURE_LOGS + 1, warnings.size());
            assertEquals(0, eventsAt(Level.ERROR).size());
            String summary = warnings.get(warnings.size() - 1).getFormattedMessage();
            assertTrue(summary.contains("55 failures"), summary);
            assertTrue(
                summary.contains((55 - Util.MAX_CHMOD_TREE_FAILURE_LOGS) + " additional warnings suppressed"),
                summary
            );
            assertTrue(summary.contains("Operation not permitted"), summary);
        }
    }

    @Test
    public void cleanTreeEmitsZeroWarningsOrErrors(@TempDir Path tempDir) throws Exception {
        Path nested = Files.createDirectories(tempDir.resolve("sub/deep"));
        Path fileA = Files.writeString(tempDir.resolve("top.txt"), "top");
        Path fileB = Files.writeString(nested.resolve("leaf.txt"), "leaf");

        Set<Path> visited = new HashSet<>();
        try (MockedStatic<ErrorLogs> errorLogs = mockStatic(ErrorLogs.class)) {
            errorLogs.when(() -> ErrorLogs.add(anyString(), any())).thenReturn(Optional.of(1));

            Util.chmodFileTree(tempDir.toFile(), "g+rwx", (path, permission) -> {
                assertEquals("g+rwx", permission);
                visited.add(path);
            });

            assertTrue(visited.contains(tempDir));
            assertTrue(visited.contains(nested));
            assertTrue(visited.contains(fileA));
            assertTrue(visited.contains(fileB));
            assertEquals(0, eventsAt(Level.WARN).size());
            assertEquals(0, eventsAt(Level.ERROR).size());
            errorLogs.verify(() -> ErrorLogs.add(anyString(), any()), never());
        }
    }

    @Test
    public void failuresWithinCapDoNotEmitSuppressionSummary(@TempDir Path tempDir) throws Exception {
        Path bad1 = Files.writeString(tempDir.resolve("bad1.txt"), "x");
        Path bad2 = Files.writeString(tempDir.resolve("bad2.txt"), "x");
        Path good = Files.writeString(tempDir.resolve("good.txt"), "ok");

        Set<Path> succeeded = new HashSet<>();
        try (MockedStatic<ErrorLogs> errorLogs = mockStatic(ErrorLogs.class)) {
            errorLogs.when(() -> ErrorLogs.add(anyString(), any())).thenReturn(Optional.of(1));

            Util.chmodFileTree(tempDir.toFile(), "g+rwx", (path, permission) -> {
                if (path.equals(bad1) || path.equals(bad2)) {
                    throw new AccessDeniedException(path.toString());
                }
                succeeded.add(path);
            });

            assertTrue(succeeded.contains(good));
            List<ILoggingEvent> warnings = eventsAt(Level.WARN);
            assertEquals(2, warnings.size());
            assertEquals(0, eventsAt(Level.ERROR).size());
            for (ILoggingEvent warning : warnings) {
                assertFalse(warning.getFormattedMessage().contains("suppressed"));
                assertNull(warning.getThrowableProxy());
            }
        }
    }

    private List<ILoggingEvent> eventsAt(Level level) {
        return appender.list.stream()
            .filter(event -> event.getLevel() == level)
            .collect(Collectors.toList());
    }
}
