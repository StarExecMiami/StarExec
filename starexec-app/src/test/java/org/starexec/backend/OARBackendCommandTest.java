package org.starexec.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.starexec.util.Util;

/**
 * Queue names come from an administrator's form. OARBackend must pass them to the OAR tools as
 * single arguments, never through a shell, so a name cannot add commands.
 */
class OARBackendCommandTest {

    private static final String HOSTILE = "q; touch /tmp/pwned";

    @Test
    void createQueuePassesTheNameAsOneArgumentWithoutAShell() {
        List<String[]> argv = new ArrayList<>();
        try (MockedStatic<Util> util = mockStatic(Util.class)) {
            util.when(() -> Util.executeCommand(any(String[].class))).thenAnswer(inv -> {
                argv.add(inv.getArgument(0));
                return "";
            });
            util.when(() -> Util.executeCommand(anyString()))
                    .thenThrow(new AssertionError("a queue command went through a shell"));

            assertTrue(new OARBackend().createQueue(HOSTILE, new String[0], new String[0]));
        }
        assertArrayEquals(
                new String[] {"oarnotify", "--add_queue", HOSTILE + ",1,oar_sched_gantt_with_timesharing"},
                argv.get(0));
    }

    @Test
    void deleteQueuePassesTheNameAsOneArgumentWithoutAShell() {
        List<String[]> argv = new ArrayList<>();
        try (MockedStatic<Util> util = mockStatic(Util.class)) {
            util.when(() -> Util.executeCommand(any(String[].class))).thenAnswer(inv -> {
                argv.add(inv.getArgument(0));
                return "";
            });
            util.when(() -> Util.executeCommand(anyString()))
                    .thenThrow(new AssertionError("a queue command went through a shell"));

            new OARBackend().deleteQueue(HOSTILE);
        }
        assertArrayEquals(new String[] {"oarnotify", "--remove_queue", HOSTILE}, argv.get(1));
    }
}
