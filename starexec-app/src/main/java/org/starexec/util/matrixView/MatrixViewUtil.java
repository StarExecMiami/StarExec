package org.starexec.util.matrixView;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.starexec.data.database.Jobs;
import org.starexec.data.database.Permissions;
import org.starexec.data.to.Job;
import org.starexec.exceptions.StarExecException;
import org.starexec.logger.StarLogger;

public class MatrixViewUtil {

    private static final StarLogger log = StarLogger.getLogger(MatrixViewUtil.class);

    public static Job getJobIfAvailableToUser(int jobId, int userId, HttpServletResponse response)
            throws IOException, StarExecException {
        final String method = "getJobIfAvailableToUser";
        log.entry(method);
        if (Permissions.canUserSeeJob(jobId, userId).isSuccess()) {
            Job job = Jobs.get(jobId);
            if (job == null) {
                throw new StarExecException("The details for this job could not be obtained");
            }
            int jobSpaceId = job.getPrimarySpace();

            if (jobSpaceId > 0) {
                // Get all the job pairs for the job as well as basic info.
                job = Jobs.getJobForMatrix(jobId);
                if (job == null) {
                    throw new StarExecException("The details for this job could not be obtained");
                }
                if (job.getJobPairs() == null) {
                    throw new StarExecException("Job pairs must be initialized before generating matrix");
                }
            } else {
                response.sendError(
                        HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "The details for this job could not be obtained");
                return null;
            }
            log.debug(method, "No errors encountered getting job for user with id = " + userId);
            log.debug(
                    method,
                    "Number of job pairs in job with id=" + jobId + " is "
                            + job.getJobPairs().size());

            return job;
        } else {
            if (Jobs.isJobDeleted(jobId)) {
                response.sendError(
                        HttpServletResponse.SC_NOT_FOUND,
                        "This job has been deleted. You likely want to remove it from your spaces");
                return null;
            } else {
                response.sendError(HttpServletResponse.SC_NOT_FOUND, "Job does not exist or is restricted");
                return null;
            }
        }
    }
}
