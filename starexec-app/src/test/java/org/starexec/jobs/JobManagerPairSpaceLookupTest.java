package org.starexec.jobs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.starexec.data.database.Benchmarks;
import org.starexec.data.database.Solvers;
import org.starexec.data.database.Spaces;
import org.starexec.data.to.Benchmark;
import org.starexec.data.to.Configuration;
import org.starexec.data.to.Job;
import org.starexec.data.to.JobPair;
import org.starexec.data.to.Solver;
import org.starexec.data.to.Space;

/**
 * Building a job's pairs reads each space once.
 *
 * <p>The pair builders asked the database for the space of every pair they created, although
 * it is the same space for every pair of a space: a job of 80,000 pairs made 80,000 identical
 * queries before its first pair was stored. The database answers are Mockito doubles, so no
 * database is needed.
 */
public class JobManagerPairSpaceLookupTest {

	private static final int SPACE = 41;
	private static final int CHILD = 42;
	private static final int USER = 7;
	private static final int BENCHMARKS = 5;
	private static final int SOLVERS = 3;

	private MockedStatic<Spaces> spaces;
	private MockedStatic<Benchmarks> benchmarks;
	private MockedStatic<Solvers> solvers;
	private final List<Integer> configIds = List.of(1, 2, 3);

	@BeforeEach
	public void setUp() {
		spaces = mockStatic(Spaces.class);
		benchmarks = mockStatic(Benchmarks.class);
		solvers = mockStatic(Solvers.class);
		spaces.when(() -> Spaces.get(anyInt())).thenAnswer(call -> space(call.getArgument(0)));
		spaces.when(() -> Spaces.getName(SPACE)).thenReturn("root");
		solvers.when(() -> Solvers.getWithConfig(configIds)).thenReturn(solvers(SOLVERS));
	}

	@AfterEach
	public void tearDown() {
		solvers.close();
		benchmarks.close();
		spaces.close();
	}

	@Test
	public void buildJobReadsTheSpaceOnce() {
		List<Integer> benchIds = List.of(10, 11, 12, 13, 14);
		benchmarks.when(() -> Benchmarks.get(benchIds)).thenReturn(benchmarks(BENCHMARKS));
		Job job = new Job();

		JobManager.buildJob(job, benchIds, configIds, SPACE);

		List<JobPair> pairs = job.getJobPairs();
		assertEquals(BENCHMARKS * SOLVERS, pairs.size());
		spaces.verify(() -> Spaces.get(SPACE), times(1));
		assertEveryPairIsIn(pairs, SPACE);
	}

	@Test
	public void buildJobWithoutPairsDoesNotReadTheSpace() {
		List<Integer> benchIds = List.of();
		benchmarks.when(() -> Benchmarks.get(benchIds)).thenReturn(new ArrayList<>());
		Job job = new Job();

		JobManager.buildJob(job, benchIds, configIds, SPACE);

		assertTrue(job.getJobPairs().isEmpty());
		spaces.verify(() -> Spaces.get(anyInt()), never());
	}

	@Test
	public void pairsFromASpaceReadItOnce() {
		benchmarks.when(() -> Benchmarks.getBySpace(SPACE)).thenReturn(benchmarks(BENCHMARKS));

		List<JobPair> pairs = JobManager.addJobPairsFromSpace(SPACE, "root", configIds);

		assertNotNull(pairs);
		assertEquals(BENCHMARKS * SOLVERS, pairs.size());
		spaces.verify(() -> Spaces.get(SPACE), times(1));
		assertEveryPairIsIn(pairs, SPACE);
	}

	@Test
	public void pairsFromAHierarchyReadEachSpaceOnce() {
		List<Space> hierarchy = new ArrayList<>();
		hierarchy.add(space(CHILD));
		spaces.when(() -> Spaces.getSubSpaceHierarchy(SPACE, USER)).thenReturn(hierarchy);
		spaces.when(() -> Spaces.trimSubSpaces(USER, hierarchy)).thenReturn(hierarchy);
		benchmarks.when(() -> Benchmarks.getBySpace(SPACE)).thenReturn(benchmarks(BENCHMARKS));
		benchmarks.when(() -> Benchmarks.getBySpace(CHILD)).thenReturn(benchmarks(BENCHMARKS));
		HashMap<Integer, String> paths = new HashMap<>();
		paths.put(SPACE, "root");
		paths.put(CHILD, "root/child");

		Map<Integer, List<JobPair>> bySpace = JobManager.addBenchmarksFromHierarchy(SPACE, USER, configIds, paths);

		assertNotNull(bySpace);
		assertEquals(BENCHMARKS * SOLVERS, bySpace.get(SPACE).size());
		assertEquals(BENCHMARKS * SOLVERS, bySpace.get(CHILD).size());
		// The root is read once to join the hierarchy and once for its pairs; it was read
		// once more per pair.
		spaces.verify(() -> Spaces.get(SPACE), times(2));
		spaces.verify(() -> Spaces.get(CHILD), times(1));
		assertEveryPairIsIn(bySpace.get(SPACE), SPACE);
		assertEveryPairIsIn(bySpace.get(CHILD), CHILD);
	}

	private static void assertEveryPairIsIn(List<JobPair> pairs, int spaceId) {
		Space shared = pairs.get(0).getSpace();
		assertNotNull(shared);
		assertEquals(spaceId, shared.getId());
		for (JobPair pair : pairs) {
			assertSame(shared, pair.getSpace());
		}
	}

	private static Space space(int id) {
		Space space = new Space();
		space.setId(id);
		return space;
	}

	private static List<Benchmark> benchmarks(int count) {
		List<Benchmark> list = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			Benchmark benchmark = new Benchmark();
			benchmark.setId(100 + i);
			list.add(benchmark);
		}
		return list;
	}

	private static List<Solver> solvers(int count) {
		List<Solver> list = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			Solver solver = new Solver();
			solver.setId(200 + i);
			Configuration configuration = new Configuration();
			configuration.setId(300 + i);
			solver.addConfiguration(configuration);
			list.add(solver);
		}
		return list;
	}
}
