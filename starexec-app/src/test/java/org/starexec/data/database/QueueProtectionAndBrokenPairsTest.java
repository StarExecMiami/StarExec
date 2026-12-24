package org.starexec.data.database;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.app.RESTServices;
import org.starexec.backend.Backend;
import org.starexec.constants.R;
import org.starexec.data.security.GeneralSecurity;
import org.starexec.data.security.QueueSecurity;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.Job;
import org.starexec.data.to.JobPair;
import org.starexec.data.to.Queue;
import org.starexec.data.to.Status.StatusCode;
import org.starexec.util.SessionUtil;

import java.sql.Timestamp;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

/**
 * Unit tests for default queue (all.q) deletion/global guards and
 * Jobs.setBrokenPairsToErrorStatus grace window + deleted-job null safety.
 */
public class QueueProtectionAndBrokenPairsTest {

    @Test
    public void defaultQueueCannotBeDeletedOrStrippedOfGlobalAccessEvenByAdmin() {
        Queue allQ = new Queue();
        allQ.setId(R.DEFAULT_QUEUE_ID);
        allQ.setName(R.DEFAULT_QUEUE_NAME);

        Queue customQ = new Queue();
        customQ.setId(7);
        customQ.setName("custom.q");

        try (MockedStatic<Queues> queues = Mockito.mockStatic(Queues.class, Mockito.CALLS_REAL_METHODS);
             MockedStatic<GeneralSecurity> sec = Mockito.mockStatic(GeneralSecurity.class)) {
            queues.when(() -> Queues.get(R.DEFAULT_QUEUE_ID)).thenReturn(allQ);
            queues.when(() -> Queues.get(7)).thenReturn(customQ);
            sec.when(() -> GeneralSecurity.hasAdminWritePrivileges(1)).thenReturn(true);

            ValidatorStatusCode delDefault = QueueSecurity.canUserDeleteQueue(1, R.DEFAULT_QUEUE_ID);
            assertFalse(delDefault.isSuccess());
            assertTrue(delDefault.getMessage().contains("all.q"));

            ValidatorStatusCode removeGlobalDefault = QueueSecurity.canUserRemoveQueueGlobal(1, R.DEFAULT_QUEUE_ID);
            assertFalse(removeGlobalDefault.isSuccess());
            assertTrue(removeGlobalDefault.getMessage().contains("all.q"));

            assertTrue(QueueSecurity.canUserDeleteQueue(1, 7).isSuccess());
            assertTrue(QueueSecurity.canUserRemoveQueueGlobal(1, 7).isSuccess());

            assertFalse(Queues.removeQueue(R.DEFAULT_QUEUE_ID));
            assertFalse(Queues.delete(R.DEFAULT_QUEUE_ID));
            assertFalse(Queues.removeGlobal(R.DEFAULT_QUEUE_ID));
        }
    }

    @Test
    public void canUserMakeQueueNormalizesDotQSuffixForUniqueness() {
        try (MockedStatic<GeneralSecurity> sec = Mockito.mockStatic(GeneralSecurity.class);
             MockedStatic<Queues> queues = Mockito.mockStatic(Queues.class)) {
            sec.when(() -> GeneralSecurity.hasAdminWritePrivileges(1)).thenReturn(true);
            queues.when(() -> Queues.notUniquePrimitiveName("all.q")).thenReturn(true);
            queues.when(() -> Queues.notUniquePrimitiveName("all")).thenReturn(false);

            ValidatorStatusCode status = QueueSecurity.canUserMakeQueue(1, "all");
            assertFalse(status.isSuccess());
        }
    }

    @Test
    public void restRemoveQueuePropagatesDatabaseFailureInsteadOfReturningSuccess() {
        HttpServletRequest req = mock(HttpServletRequest.class);
        RESTServices rest = new RESTServices();

        try (MockedStatic<SessionUtil> session = Mockito.mockStatic(SessionUtil.class);
             MockedStatic<QueueSecurity> sec = Mockito.mockStatic(QueueSecurity.class);
             MockedStatic<Queues> queues = Mockito.mockStatic(Queues.class)) {
            session.when(() -> SessionUtil.getUserId(req)).thenReturn(1);
            sec.when(() -> QueueSecurity.canUserDeleteQueue(1, 9)).thenReturn(new ValidatorStatusCode(true));
            queues.when(() -> Queues.removeQueue(9)).thenReturn(false);

            String json = rest.removeQueue(9, req);
            assertTrue(json.contains("\"success\":false"), "Failed queue removal must not report success: " + json);
        }
    }

    @Test
    public void setBrokenPairsRespectsSubmissionGraceWindowAndSurvivesDeletedJobs() throws Exception {
        long nowMs = 1_700_000_000_000L;
        long graceMs = Jobs.BROKEN_ENQUEUED_SUBMIT_GRACE_MS;

        JobPair inFlight = new JobPair();
        inFlight.setId(101);
        inFlight.setJobId(10);
        inFlight.setBackendExecId(0);
        inFlight.getStatus().setCode(StatusCode.STATUS_ENQUEUED);
        inFlight.setQueueSubmitTime(new Timestamp(nowMs - 15_000L));

        JobPair crashedOrphan = new JobPair();
        crashedOrphan.setId(102);
        crashedOrphan.setJobId(10);
        crashedOrphan.setBackendExecId(0);
        crashedOrphan.getStatus().setCode(StatusCode.STATUS_ENQUEUED);
        crashedOrphan.setQueueSubmitTime(new Timestamp(nowMs - graceMs - 1_000L));

        JobPair deletedJobPair = new JobPair();
        deletedJobPair.setId(103);
        deletedJobPair.setJobId(999);
        deletedJobPair.setBackendExecId(555);
        deletedJobPair.getStatus().setCode(StatusCode.STATUS_RUNNING);

        JobPair trulyBrokenRunning = new JobPair();
        trulyBrokenRunning.setId(104);
        trulyBrokenRunning.setJobId(10);
        trulyBrokenRunning.setBackendExecId(556);
        trulyBrokenRunning.getStatus().setCode(StatusCode.STATUS_RUNNING);

        Job liveJob = new Job();
        liveJob.setId(10);
        liveJob.setBuildJob(false);

        Backend backend = mock(Backend.class);
        when(backend.getActiveExecutionIds()).thenReturn(Set.of(9999));

        try (MockedStatic<JobPairs> jp = Mockito.mockStatic(JobPairs.class);
             MockedStatic<Jobs> jobs = Mockito.mockStatic(Jobs.class, Mockito.CALLS_REAL_METHODS)) {
            jp.when(JobPairs::getPairsInBackend)
                .thenReturn(List.of(inFlight, crashedOrphan, deletedJobPair, trulyBrokenRunning));
            jobs.when(() -> Jobs.get(10)).thenReturn(liveJob);
            jobs.when(() -> Jobs.get(999)).thenReturn(null);
            jp.when(() -> JobPairs.setBrokenPairStatus(Mockito.any())).thenAnswer(inv -> null);

            Jobs.setBrokenPairsToErrorStatus(backend, nowMs, graceMs);

            jp.verify(() -> JobPairs.setBrokenPairStatus(inFlight), never());
            jp.verify(() -> JobPairs.setBrokenPairStatus(crashedOrphan), times(1));
            jp.verify(() -> JobPairs.setBrokenPairStatus(deletedJobPair), never());
            jp.verify(() -> JobPairs.setBrokenPairStatus(trulyBrokenRunning), times(1));
        }
    }
}
