package org.starexec.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import java.util.HashMap;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.constants.R;
import org.starexec.data.database.Benchmarks;
import org.starexec.data.database.Communities;
import org.starexec.data.database.Jobs;
import org.starexec.data.database.Processors;
import org.starexec.data.security.ProcessorSecurity;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.Processor;
import org.starexec.util.DataTablesQuery;
import org.starexec.util.SessionUtil;
import org.starexec.util.Validator;

/**
 * Ids and numbers that arrive as request parameters are refused with the endpoint's
 * invalid-parameters answer when they are not integers, instead of escaping as a
 * NumberFormatException and an HTTP 500.
 */
class MalformedRequestParameterTest {

    private static final Gson gson = new Gson();
    private static final String INVALID_PARAMS = "The supplied parameters are invalid";

    @BeforeAll
    static void loadPatterns() {
        Validator.initialize();
    }

    private static ValidatorStatusCode status(String json) {
        return gson.fromJson(json, ValidatorStatusCode.class);
    }

    @Test
    void recycleBenchmarksRefusesANonNumericId() {
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getParameterValues("selectedIds[]")).thenReturn(new String[] {"3", "x"});

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(7);

            ValidatorStatusCode status = status(new RESTServices().recycleBenchmarks(request));

            assertFalse(status.isSuccess());
            assertEquals(INVALID_PARAMS, status.getMessage());
            benchmarks.verifyNoInteractions();
        }
    }

    @Test
    void deleteJobsRefusesANonNumericId() {
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getParameterValues("selectedIds[]")).thenReturn(new String[] {"12abc"});

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<Jobs> jobs = Mockito.mockStatic(Jobs.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(7);

            ValidatorStatusCode status = status(new RESTServices().deleteJobs(request));

            assertFalse(status.isSuccess());
            assertEquals(INVALID_PARAMS, status.getMessage());
            jobs.verifyNoInteractions();
        }
    }

    @Test
    void copyBenchToSpaceRefusesANonNumericSourceSpace() {
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getParameterValues("selectedIds[]")).thenReturn(new String[] {"3"});
        Mockito.when(request.getParameter("copy")).thenReturn("false");
        Mockito.when(request.getParameter("fromSpace")).thenReturn("space-one");

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(7);

            ValidatorStatusCode status =
                    status(new RESTServices().copyBenchToSpace(5, request, Mockito.mock(HttpServletResponse.class)));

            assertFalse(status.isSuccess());
            assertEquals(INVALID_PARAMS, status.getMessage());
        }
    }

    @Test
    void editProcessorRefusesANonNumericSyntaxBeforeWriting() {
        final int processorId = 42;
        final int userId = 7;
        Processor processor = new Processor();
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getParameter("name")).thenReturn("renamed");
        Mockito.when(request.getParameter("syntax")).thenReturn("latex");

        try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
                MockedStatic<ProcessorSecurity> processorSecurity = Mockito.mockStatic(ProcessorSecurity.class);
                MockedStatic<Processors> processors = Mockito.mockStatic(Processors.class)) {
            sessionUtil.when(() -> SessionUtil.getUserId(request)).thenReturn(userId);
            processors.when(() -> Processors.get(processorId)).thenReturn(processor);
            processorSecurity
                    .when(() -> ProcessorSecurity.canUserEditProcessor(processorId, userId, "renamed", ""))
                    .thenReturn(new ValidatorStatusCode(true));

            ValidatorStatusCode status = status(new RESTServices().editProcessor(processorId, request));

            assertFalse(status.isSuccess());
            assertEquals(INVALID_PARAMS, status.getMessage());
            processors.verify(() -> Processors.updateName(Mockito.anyInt(), Mockito.anyString()), Mockito.never());
            processors.verify(() -> Processors.updateSyntax(Mockito.anyInt(), Mockito.anyInt()), Mockito.never());
        }
    }

    @Test
    void sortOverrideIsAppliedWhenNumeric() {
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getParameter("sort_by")).thenReturn("3");
        Mockito.when(request.getParameter("sort_dir")).thenReturn("true");
        DataTablesQuery query = new DataTablesQuery(0, 10, 0, false, "");

        assertTrue(RESTHelpers.applySortOverride(query, request));

        assertEquals(3, query.getSortColumn());
        assertTrue(query.isSortASC());
    }

    @Test
    void sortOverrideIsRefusedWhenNotNumeric() {
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        Mockito.when(request.getParameter("sort_by")).thenReturn("name");
        DataTablesQuery query = new DataTablesQuery(0, 10, 1, false, "");

        assertFalse(RESTHelpers.applySortOverride(query, request));

        assertEquals(1, query.getSortColumn());
    }

    @Test
    void absentSortOverrideLeavesTheQueryAlone() {
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        DataTablesQuery query = new DataTablesQuery(0, 10, 1, false, "");

        assertTrue(RESTHelpers.applySortOverride(query, request));

        assertEquals(1, query.getSortColumn());
        assertFalse(query.isSortASC());
    }

    @Test
    void communityOverviewReportsADatabaseErrorWhenCommunitiesCannotBeRead() {
        HashMap<Integer, HashMap<String, Long>> previous = R.COMM_INFO_MAP;
        R.COMM_INFO_MAP = new HashMap<>();
        try (MockedStatic<Communities> communities = Mockito.mockStatic(Communities.class)) {
            communities.when(Communities::getAll).thenReturn(null);

            ValidatorStatusCode status =
                    status(new RESTServices().getCommunityOverview(Mockito.mock(HttpServletRequest.class)));

            assertFalse(status.isSuccess());
            assertEquals(RESTServices.ERROR_DATABASE.getMessage(), status.getMessage());
        } finally {
            R.COMM_INFO_MAP = previous;
        }
    }
}
