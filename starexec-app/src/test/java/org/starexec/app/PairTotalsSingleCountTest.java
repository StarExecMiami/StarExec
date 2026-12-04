package org.starexec.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.starexec.data.database.Jobs;
import org.starexec.util.DataTablesQuery;

/**
 * The pairs-by-configuration table counts its pairs once when nothing is being searched for.
 *
 * <p>It ran the same count twice on every redraw: once for the total and once, with an empty
 * search, for the filtered total. The database answers are Mockito doubles.
 */
public class PairTotalsSingleCountTest {

	private static final int JOB_SPACE = 12;
	private static final int CONFIG = 34;
	private static final int STAGE = 1;
	private static final String TYPE = "all";
	private static final int TOTAL = 80_000;
	private static final int MATCHING = 17;

	private MockedStatic<Jobs> jobs;

	@BeforeEach
	public void setUp() {
		jobs = mockStatic(Jobs.class);
		jobs.when(() -> Jobs.getCountOfJobPairsByConfigInJobSpaceHierarchy(JOB_SPACE, CONFIG, TYPE, STAGE))
				.thenReturn(TOTAL);
		jobs.when(() -> Jobs.getCountOfJobPairsByConfigInJobSpaceHierarchy(JOB_SPACE, CONFIG, TYPE, "sat", STAGE))
				.thenReturn(MATCHING);
	}

	@AfterEach
	public void tearDown() {
		jobs.close();
	}

	@Test
	public void withoutASearchTheTotalIsCountedOnce() {
		DataTablesQuery query = new DataTablesQuery(0, 10, 0, true, "");

		RESTHelpers.setPairTotalsByConfigInSpaceHierarchy(query, JOB_SPACE, CONFIG, TYPE, STAGE);

		assertEquals(TOTAL, query.getTotalRecords());
		assertEquals(TOTAL, query.getTotalRecordsAfterQuery());
		jobs.verify(() -> Jobs.getCountOfJobPairsByConfigInJobSpaceHierarchy(JOB_SPACE, CONFIG, TYPE, STAGE),
				times(1));
		jobs.verify(() -> Jobs.getCountOfJobPairsByConfigInJobSpaceHierarchy(anyInt(), anyInt(), anyString(),
				anyString(), anyInt()), never());
	}

	@Test
	public void aNullSearchIsNoSearch() {
		DataTablesQuery query = new DataTablesQuery(0, 10, 0, true, null);

		RESTHelpers.setPairTotalsByConfigInSpaceHierarchy(query, JOB_SPACE, CONFIG, TYPE, STAGE);

		assertEquals(TOTAL, query.getTotalRecordsAfterQuery());
		jobs.verify(() -> Jobs.getCountOfJobPairsByConfigInJobSpaceHierarchy(anyInt(), anyInt(), anyString(),
				anyString(), anyInt()), never());
	}

	@Test
	public void aSearchStillCountsItsMatches() {
		DataTablesQuery query = new DataTablesQuery(0, 10, 0, true, "sat");

		RESTHelpers.setPairTotalsByConfigInSpaceHierarchy(query, JOB_SPACE, CONFIG, TYPE, STAGE);

		assertEquals(TOTAL, query.getTotalRecords());
		assertEquals(MATCHING, query.getTotalRecordsAfterQuery());
		jobs.verify(() -> Jobs.getCountOfJobPairsByConfigInJobSpaceHierarchy(JOB_SPACE, CONFIG, TYPE, "sat", STAGE),
				times(1));
	}
}
