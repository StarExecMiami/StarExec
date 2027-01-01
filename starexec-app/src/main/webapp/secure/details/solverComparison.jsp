<%@page contentType="text/html" pageEncoding="UTF-8"
        import="org.starexec.data.database.Jobs,org.starexec.data.database.Permissions, org.starexec.data.database.Solvers, org.starexec.data.database.Spaces, org.starexec.data.security.JobSecurity, org.starexec.data.to.Job, org.starexec.data.to.JobSpace, org.starexec.data.to.Solver, org.starexec.logger.StarLogger, org.starexec.util.SessionUtil, java.util.Set" %>
<%@taglib prefix="star" tagdir="/WEB-INF/tags" %>
<%@taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
<%@taglib prefix="fmt" uri="http://java.sun.com/jsp/jstl/fmt" %>
<%@taglib prefix="fn" uri="http://java.sun.com/jsp/jstl/functions" %>
<%
	final StarLogger log = StarLogger.getLogger(getClass());
	try {
		int userId = SessionUtil.getUserId(request);
		int configId = Integer.parseInt(request.getParameter("c1"));
		int configId2 = Integer.parseInt(request.getParameter("c2"));
		int jobSpaceId = Integer.parseInt(request.getParameter("sid"));
		JobSpace space = Spaces.getJobSpace(jobSpaceId);
		if (space == null ||
				!JobSecurity.canUserSeeJob(space.getJobId(), userId)
				            .isSuccess()) {
			response.sendError(
					HttpServletResponse.SC_FORBIDDEN,
					"This job does not exist or is restricted"
			);
			return;
		}
		Job j = Jobs.get(space.getJobId());

		if (j != null) {
			JobSpace s = Spaces.getJobSpace(jobSpaceId);
			Set<Integer> jobConfigIds = Solvers.getConfigIdSetByJob(space.getJobId());
			if (!jobConfigIds.contains(configId) || !jobConfigIds.contains(configId2)) {
				response.sendError(
						HttpServletResponse.SC_NOT_FOUND,
						"The requested solver configuration does not exist for this job"
				);
				return;
			}

			Solver solver = Solvers.getSolverByConfig(configId, true);
			Solver solver2 = Solvers.getSolverByConfig(configId2, true);
			if (solver == null || solver2 == null ||
					!Permissions.canUserSeeSolver(solver.getId(), userId) ||
					!Permissions.canUserSeeSolver(solver2.getId(), userId)) {
				response.sendError(
						HttpServletResponse.SC_NOT_FOUND,
						"The requested solver configuration does not exist or is restricted"
				);
				return;
			}

			request.setAttribute("space", s);
			request.setAttribute("configId1", configId);
			request.setAttribute("configId2", configId2);

			request.setAttribute("config1", solver.getConfigurations().get(0));
			request.setAttribute("config2", solver2.getConfigurations().get(0));

			request.setAttribute("solver", solver);
			request.setAttribute("solver2", solver2);

			request.setAttribute("jobId", space.getJobId());
		} else {
			if (Jobs.isJobDeleted(space.getJobId())) {
				response.sendError(
						HttpServletResponse.SC_NOT_FOUND,
						"This job has been deleted. You likely want to remove it from your spaces"
				);
				return;
			} else {
				response.sendError(
						HttpServletResponse.SC_NOT_FOUND,
						"Job does not exist or is restricted"
				);
				return;
			}
		}
	} catch (NumberFormatException nfe) {
		response.sendError(
				HttpServletResponse.SC_BAD_REQUEST,
				"The given job id was in an invalid format"
		);
		return;
	} catch (Exception e) {
		log.error("Exception", e);
		response.sendError(
				HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
				"An internal error occurred while loading the solver comparison"
		);
		return;
	}
%>

<star:template
		title="Comparison of ${fn:escapeXml(solver.name)} (${fn:escapeXml(config1.name)}) and ${fn:escapeXml(solver2.name)} (${fn:escapeXml(config2.name)}) in ${fn:escapeXml(space.name)} hierarchy"
		js="lib/jquery.dataTables.min, util/jobDetailsUtilityFunctions, util/datatablesUtility, common/delaySpinner, details/shared, details/solverComparison, lib/jquery.ba-throttle-debounce.min"
		css="common/table, details/shared, details/pairsInSpace">
	<span style="display:none" id="jobId" value="${jobId}"> </span>
	<span style="display:none" id="spaceId" value="${space.id}"> </span>
	<span style="display:none" id="configId1" value="${configId}"> </span>
	<span style="display:none" id="configId2" value="${configId2}"> </span>

	<fieldset id="comparisonTblField">
		<legend>comparison</legend>
		<fieldset id="actions" class="tableActions">
			<button class="changeTime">Use CPU Time</button>

		</fieldset>
		<table id="comparisonTable" class="shaded">
			<thead>
			<tr>
				<th id="benchHead">benchmark</th>
				<th>solver 1 time</th>
				<th>solver 2 time</th>
				<th>time difference (1-2)</th>
				<th>solver 1 result</th>
				<th>solver 2 result</th>
				<th>same result</th>
			</tr>
			</thead>
			<tbody>
			<!-- This will be populated by the pagination feature -->
			</tbody>
		</table>
	</fieldset>
</star:template>
