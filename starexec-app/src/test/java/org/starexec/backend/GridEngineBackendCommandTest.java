package org.starexec.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.starexec.util.Util;

/**
 * The read-only SGE queries and qdel take fixed arguments, so GridEngineBackend passes them as
 * separate arguments instead of a command line for /bin/sh to parse.
 */
class GridEngineBackendCommandTest {

    private static List<String[]> recordArgv(MockedStatic<Util> util, String output) {
        List<String[]> argv = new ArrayList<>();
        util.when(() -> Util.executeCommand(any(String[].class))).thenAnswer(inv -> {
            argv.add(inv.getArgument(0));
            return output;
        });
        util.when(() -> Util.executeCommand(anyString()))
                .thenThrow(new AssertionError("an SGE query went through a shell"));
        return argv;
    }

    @Test
    void killPairPassesTheExecutionIdAsOneArgument() {
        try (MockedStatic<Util> util = mockStatic(Util.class)) {
            List<String[]> argv = recordArgv(util, "");

            assertTrue(new GridEngineBackend().killPair(42));

            assertArrayEquals(new String[] {"qdel", "42"}, argv.get(0));
        }
    }

    @Test
    void getSlotsInQueuePassesTheQueueNameAsOneArgument() throws Exception {
        try (MockedStatic<Util> util = mockStatic(Util.class)) {
            List<String[]> argv = recordArgv(util, "qname all.q\nslots 4\n");

            assertEquals(4, new GridEngineBackend().getSlotsInQueue("all.q"));

            assertArrayEquals(new String[] {"qconf", "-sq", "all.q"}, argv.get(0));
        }
    }

    @Test
    void getActiveExecutionIdsQueriesQstatWithoutAShell() throws Exception {
        try (MockedStatic<Util> util = mockStatic(Util.class)) {
            List<String[]> argv = recordArgv(util, "  17 0.5 job.bash tomcat r\n");

            assertEquals(Set.of(17), new GridEngineBackend().getActiveExecutionIds());

            assertArrayEquals(new String[] {"qstat", "-s", "a"}, argv.get(0));
        }
    }
}
