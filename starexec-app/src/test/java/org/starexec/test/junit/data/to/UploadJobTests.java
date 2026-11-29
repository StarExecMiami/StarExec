package org.starexec.test.junit.data.to;

import org.junit.jupiter.api.Test;
import org.starexec.data.to.UploadJob;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class UploadJobTests {

    @Test
    public void getProgressPercentageClampsAtHundredWhenProcessedExceedsFound() {
        UploadJob job = new UploadJob();
        job.setTotalFilesFound(2340);
        job.setTotalFilesProcessed(2390);

        assertEquals(100, job.getProgressPercentage());
    }

    @Test
    public void getProgressPercentageReturnsZeroWhenFoundIsZeroOrNegative() {
        UploadJob job = new UploadJob();
        job.setTotalFilesFound(0);
        job.setTotalFilesProcessed(10);
        assertEquals(0, job.getProgressPercentage());

        job.setTotalFilesFound(-5);
        job.setTotalFilesProcessed(10);
        assertEquals(0, job.getProgressPercentage());
    }

    @Test
    public void getProgressPercentageUsesCompressedBytesDuringExtractingPhase() {
        UploadJob job = new UploadJob();
        job.setStatus("PROCESSING");
        job.setPhase(UploadJob.PHASE_EXTRACTING);
        job.setArchiveSize(1000L);
        job.setArchiveBytesRead(350L);
        job.setTotalFilesFound(1400);
        job.setTotalFilesProcessed(0);

        assertEquals(35, job.getProgressPercentage());

        job.setArchiveBytesRead(1500L);
        assertEquals(100, job.getProgressPercentage());
    }

    @Test
    public void getProgressPercentageUsesProcessedBenchmarksDuringProcessingPhase() {
        UploadJob job = new UploadJob();
        job.setStatus("PROCESSING");
        job.setPhase(UploadJob.PHASE_PROCESSING);
        job.setArchiveSize(1000L);
        job.setArchiveBytesRead(1000L);
        job.setTotalFilesFound(200);
        job.setTotalFilesProcessed(50);

        assertEquals(25, job.getProgressPercentage());
    }

    @Test
    public void getEffectivePhaseDerivesFromStatusWhenUnset() {
        UploadJob job = new UploadJob();
        job.setStatus("PENDING");
        assertEquals(UploadJob.PHASE_QUEUED, job.getEffectivePhase());

        job.setStatus("COMPLETED_WITH_ERRORS");
        assertEquals(UploadJob.PHASE_COMPLETED, job.getEffectivePhase());

        job.setStatus("PROCESSING");
        job.setPhase(UploadJob.PHASE_EXTRACTING);
        assertEquals(UploadJob.PHASE_EXTRACTING, job.getEffectivePhase());
    }
}
