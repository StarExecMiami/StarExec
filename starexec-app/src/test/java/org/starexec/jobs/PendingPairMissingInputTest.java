package org.starexec.jobs;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.starexec.data.to.Benchmark;
import org.starexec.data.to.JobPair;
import org.starexec.data.to.Solver;
import org.starexec.data.to.pipelines.JoblineStage;

/**
 * A pending pair that has lost an input is not submitted.
 *
 * <p>The scheduler skipped a pair only when its benchmark was null. A deleted benchmark keeps
 * its row while a pair refers to it, so it arrived as an object marked deleted and the pair was
 * submitted: a worker started, the job script failed to copy a file that no longer exists, and
 * the pair was reported as a run script error.
 */
public class PendingPairMissingInputTest {

	@Test
	public void aPairWithADeletedBenchmarkIsNotSubmitted() {
		JobPair pair = pair();
		assertFalse(JobManager.isMissingSolverOrBenchmark(pair), "a complete pair is submitted");

		pair.getBench().setRecycled(true);
		assertFalse(JobManager.isMissingSolverOrBenchmark(pair),
				"a recycled benchmark still has its file");

		pair.getBench().setDeleted(true);
		assertTrue(JobManager.isMissingSolverOrBenchmark(pair),
				"a deleted benchmark has no file to copy to the worker");
	}

	@Test
	public void aPairWithoutASolverOrBenchmarkIsNotSubmitted() {
		JobPair noBenchmark = pair();
		noBenchmark.setBench(null);
		assertTrue(JobManager.isMissingSolverOrBenchmark(noBenchmark));

		JobPair noSolver = new JobPair();
		noSolver.setBench(new Benchmark());
		assertTrue(JobManager.isMissingSolverOrBenchmark(noSolver));
	}

	private static JobPair pair() {
		JobPair pair = new JobPair();
		pair.setBench(new Benchmark());
		JoblineStage stage = new JoblineStage();
		stage.setStageNumber(1);
		stage.setSolver(new Solver());
		pair.addStage(stage);
		pair.setPrimaryStageNumber(1);
		return pair;
	}
}
