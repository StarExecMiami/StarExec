package org.starexec.data.database;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import java.util.ArrayList;
import java.util.Collection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.slf4j.LoggerFactory;
import org.starexec.data.to.SolverStats;

/**
 * Computing a job's solver statistics counts its pairs only for the debug line that reports it.
 *
 * <p>The count ran on every call, because the message was built before the logger decided
 * whether to write it: one more scan of the job's pairs for each view of a job page.
 */
public class SolverStatsDebugCountTest {

	private static final int JOB = 77;

	private Logger logger;
	private Level originalLevel;
	private MockedStatic<Jobs> jobs;

	@BeforeEach
	public void setUp() {
		logger = (Logger) LoggerFactory.getLogger(Jobs.class);
		originalLevel = logger.getLevel();
		jobs = mockStatic(Jobs.class);
		jobs.when(() -> Jobs.processPairsToSolverStats(anyInt(), any(), anyBoolean())).thenCallRealMethod();
	}

	@AfterEach
	public void tearDown() {
		jobs.close();
		logger.setLevel(originalLevel);
	}

	@Test
	public void thePairsAreNotCountedWhenDebugIsOff() {
		logger.setLevel(Level.INFO);

		Collection<SolverStats> stats = Jobs.processPairsToSolverStats(JOB, new ArrayList<>(), true);

		assertNotNull(stats);
		assertTrue(stats.isEmpty());
		jobs.verify(() -> Jobs.getPairCount(anyInt()), never());
	}

	@Test
	public void thePairsAreCountedForTheDebugLine() {
		logger.setLevel(Level.DEBUG);

		Collection<SolverStats> stats = Jobs.processPairsToSolverStats(JOB, new ArrayList<>(), true);

		assertNotNull(stats);
		jobs.verify(() -> Jobs.getPairCount(JOB), times(1));
	}
}
