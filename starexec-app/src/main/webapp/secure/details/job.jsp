<%@page contentType="text/html" pageEncoding="UTF-8"
        import="org.starexec.data.database.Analytics, org.starexec.logger.StarLogger, org.starexec.util.JspHelpers" %>
<%@taglib prefix="star" tagdir="/WEB-INF/tags" %>
<%@taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
<%@taglib prefix="fmt" uri="http://java.sun.com/jsp/jstl/fmt" %>
<%@taglib prefix="fn" uri="http://java.sun.com/jsp/jstl/functions" %>
<%
	try {
		JspHelpers.handleJobPage(request, response);
		if (response.getStatus() == 200) {
			Analytics.JOB_DETAILS.record();
		}
	} catch (NumberFormatException nfe) {
		response.sendError(
				HttpServletResponse.SC_BAD_REQUEST,
				"The given job id was in an invalid format"
		);
		return;
	} catch (Exception e) {
		StarLogger.getLogger(getClass()).error("Exception", e);
		response.sendError(
				HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
				"An internal error occurred while loading this job"
		);
		return;
	}
%>
<star:template title="${fn:escapeXml(pageTitle)}"
               js="${'true' eq param.localJobPage ? '' : 'lib/chart.min, '}util/sortButtons, util/jobDetailsUtilityFunctions, util/datatablesUtility, common/delaySpinner, lib/jstree.min, util/tree, lib/jquery.dataTables.min, details/shared, details/job, lib/jquery.ba-throttle-debounce.min, common/heatcolor"
               css="jstree/default-dark/style.min, common/table, common/delaySpinner, explore/common, details/shared, details/job">
	<script>
		star = star || {};
		<c:if test="${!isLocalJobPage and !isPublicUser && !isComplete}">
		star.isUserSubscribedToJob = ${isUserSubscribedToJob};
		</c:if>
	</script>
	<c:if test="${!isAnonymousPage}">
		<p id="displayJobID" class="accent">job id = ${job.id}</p>
		<span style="display:none" id="jobId" value="${job.id}"> </span>
	</c:if>
	<span style="display:none" id="isAnonymousPage"
	      value="${ isAnonymousPage }"></span>
	<span style="display:none" id="primitivesToAnonymize"
	      value="${ primitivesToAnonymize }"></span>
	<span style="display:none" id="spaceId" value="${jobspace.id}"></span>
	<span style="display:none" id="starexecUrl" value="${starexecUrl}"></span>
	<c:if test="${isLocalJobPage}">
		<span style="display:none" id="isLocalJobPage"
		      value="${isLocalJobPage}"></span>
		<%-- Get the JSON Data for the space explorer --%>
		<span style="display:none" id="jobSpaceTreeJson"
		      value='${jobSpaceTreeJson}'></span>
		<%-- This is the json with all the subspace data --%>
		<c:forEach var="jsIdKey"
		        items="${jobSpaceIdToSubspaceJsonMap.keySet()}">
			<span style='display:none' id='subspacePanelJson${jsIdKey}'
			    value='${jobSpaceIdToSubspaceJsonMap.get(jsIdKey)}'></span>
		</c:forEach>
		<%-- This space has all the solver stats json. They are all of the format
			 "solverStats" + time + "____cludeUnknown. see below for examples"
		--%>
		<%-- This is the solver stats with cpu time and unknowns--%>
		<c:forEach var="jsIdKey"
		           items="${jobSpaceIdToCpuTimeSolverStatsJsonMapIncludeUnknowns.keySet()}">
			<span style='display:none' id='solverStatsCpuTimeIncludeUnknowns${jsIdKey}'
			      value='${jobSpaceIdToCpuTimeSolverStatsJsonMapIncludeUnknowns.get(jsIdKey)}'></span>
		</c:forEach>
		<%-- This is the solver stats with wallclock time and unknowns--%>
		<c:forEach var="jsIdKey"
		           items="${jobSpaceIdToWallclockTimeSolverStatsJsonMapIncludeUnknowns.keySet()}">
			<span style='display:none'
			      id='solverStatsWallTimeIncludeUnknowns${jsIdKey}'
			      value='${jobSpaceIdToWallclockTimeSolverStatsJsonMapIncludeUnknowns.get(jsIdKey)}'></span>
		</c:forEach>

		<%-- This is the solver stats with cpu time and NO unknowns--%>
		<c:forEach var="jsIdKey"
		           items="${jobSpaceIdToCpuTimeSolverStatsJsonMapExcludeUnknowns.keySet()}">
			<span style='display:none' id='solverStatsCpuTimeExcludeUnknowns${jsIdKey}'
			      value='${jobSpaceIdToCpuTimeSolverStatsJsonMapExcludeUnknowns.get(jsIdKey)}'></span>
		</c:forEach>
		<%-- This is the solver stats with wallclock time and NO unknowns--%>
		<c:forEach var="jsIdKey"
		           items="${jobSpaceIdToWallclockTimeSolverStatsJsonMapExcludeUnknowns.keySet()}">
			<span style='display:none'
			      id='solverStatsWallTimeExcludeUnknowns${jsIdKey}'
			      value='${jobSpaceIdToWallclockTimeSolverStatsJsonMapExcludeUnknowns.get(jsIdKey)}'></span>
		</c:forEach>
	</c:if>

	<div id="explorer" class="jobDetails">
		<h3>spaces</h3>
		<div id="exploreList" aria-label="Job spaces"></div>
	</div>
	<div id="detailPanel" class="jobDetails">
		<h3 class="spaceName"><c:out value="${initialSpaceName}"/></h3>
		<c:if test="${!isAnonymousPage}">
			<p id="displayJobSpaceID" class="accent"
			   title="The job space is a snapshot of the space hierarchy used to create the job. It exists independently of the actual space hierarchy.">
				job space id = ${job.primarySpace}</p>
			<button id="matrixViewButton" class="btn btn-secondary" type="button"><span class="ui-icon ui-icon-newwin"></span> matrix view</button>
			<button id="jobPairAttributes" class="btn btn-secondary" type="button"><span class="ui-icon ui-icon-newwin"></span> attributes summary
			</button>
		</c:if>
		<button id="includeUnknown" class="btn btn-secondary"><span class="ui-icon ui-icon-refresh"></span> include unknown status</button>
		<c:if test="${isAnonymousPage && (job.userId == userId || isAdmin) }">
			<button id="solverNameKeyButton" class="btn btn-secondary" type="button"><span class="ui-icon ui-icon-newwin"></span> solver name key
			</button>
		</c:if>
		<fieldset id="statsErrorField">
			<legend>solver summary</legend>
			<p> There are too many job pairs in this space hierarchy to
				efficiently compile them into stats and graphs. Please navigate
				to a subspace with fewer pairs</p>
		</fieldset>
		<fieldset id="subspaceSummaryField">
			<legend class="expd" id="subspaceExpd">subspace summaries</legend>
			<fieldset id="panelActions" class="tableActions">
				<c:if test="${!isAnonymousPage && !isLocalJobPage}">
					<button id="popoutPanels" class="btn btn-secondary"><span class="ui-icon ui-icon-extlink"></span> Popout</button>
				</c:if>
				<button id="collapsePanels" class="btn btn-secondary"><span class="ui-icon ui-icon-folder-collapsed"></span> Collapse All</button>
				<button id="openPanels" class="btn btn-secondary"><span class="ui-icon ui-icon-folder-open"></span> Open All</button>
				<button class="btn btn-secondary changeTime"><span class="ui-icon ui-icon-refresh"></span> Use CPU Time</button>
				<label class="stageSelectorLabel"
				       for="subspaceSummaryStageSelector">Stage: </label>
				<select id="subspaceSummaryStageSelector" class="stageSelector">
					<option value="0">Primary</option>
					<c:forEach var="i" begin="1" end="${jobspace.maxStages}">
						<option value="${i}">${i}</option>
					</c:forEach>
				</select>
			</fieldset>
		</fieldset>

		<fieldset id="solverSummaryField">
			<legend>solver summary</legend>
			<fieldset id="statActions" class="tableActions">
				<button class="btn btn-secondary changeTime"><span class="ui-icon ui-icon-refresh"></span> Use CPU Time</button>
				<label class="stageSelectorLabel"
				       for="solverSummaryStageSelector">Stage: </label>
				<select id="solverSummaryStageSelector" class="stageSelector">
					<option value="0">Primary</option>
					<c:forEach var="i" begin="1" end="${jobspace.maxStages}">
						<option value="${i}">${i}</option>
					</c:forEach>
				</select>
				<c:if test="${ !isAnonymousPage }">
					<button id="compareSolvers" class="btn btn-primary"><span class="ui-icon ui-icon-arrowthick-1-s"></span> compare selected solvers
					</button>
				</c:if>
			</fieldset>
			<c:choose>
				<c:when test="${isLocalJobPage}">
					<table id="${jobspaceIdKey}solveTbl" class="shaded">
						<thead>
						<tr>
							<th class="solverHead">solver</th>
							<th class="configHead">config</th>
							<th class="solvedHead"><span
									title="Number of completed job pairs with a defined expected result whose actual result matched it. Pairs with no expected result, or with actual or expected result starexec-unknown, are not counted.">solved</span>
							</th>
							<th class="wrongHead"><span
									title="Number of completed job pairs with a defined expected result whose actual result was missing or did not match it. Pairs with actual or expected result starexec-unknown are not counted.">wrong</span>
							</th>
							<th class="resourceHead"><span
									title="Number of job pairs for which there was a timeout or memout">resource out</span>
							</th>
							<th class="failedHead"><span
									title="Number of job pairs that failed due to some sort of internal error, such as job script or benchmark errors">failed</span>
							</th>
							<th class="unknownHead"><span
									title="Number of completed job pairs whose actual result was starexec-unknown, whose expected result was starexec-unknown, or whose benchmark had no expected result">unknown</span>
							</th>
							<th class="incompleteHead"><span
									title="Number of job pairs that are still waiting to run or are running right now">incomplete</span>
							</th>
							<th class="timeHead"><span
									title="total wallclock or cpu time for all job pairs run that were solved correctly">time</span>
							</th>
							<th class="conflictsHead"><span
									title="Number of job pairs that had conflicting results for this solver/config.">conflics</span>
							</th>
						</tr>
						</thead>
						<tbody>
							<%-- this will get filled out by the js on a local job page--%>
						</tbody>
						
					</table>
				</c:when>
				<c:otherwise>
					<table id="solveTbl" class="shaded">
						<thead>
						<tr>
							<th class="solverHead">solver</th>
							<th class="configHead">config</th>
							<th class="solvedHead"><span
									title="Number of completed job pairs with a defined expected result whose actual result matched it. Pairs with no expected result, or with actual or expected result starexec-unknown, are not counted.">solved</span>
							</th>
							<th class="wrongHead"><span
									title="Number of completed job pairs with a defined expected result whose actual result was missing or did not match it. Pairs with actual or expected result starexec-unknown are not counted.">wrong</span>
							</th>
							<th class="resourceHead"><span
									title="Number of job pairs for which there was a timeout or memout">resource out</span>
							</th>
							<th class="failedHead"><span
									title="Number of job pairs that failed due to some sort of internal error, such as job script or benchmark errors">failed</span>
							</th>
							<th class="unknownHead"><span
									title="Number of completed job pairs whose actual result was starexec-unknown, whose expected result was starexec-unknown, or whose benchmark had no expected result">unknown</span>
							</th>
							<th class="incompleteHead"><span
									title="Number of job pairs that are still waiting to run or are running right now">incomplete</span>
							</th>
							<th class="timeHead"><span
									title="total wallclock or cpu time for all job pairs run that were solved correctly">time</span>
							</th>
							<th class="conflictsHead"><span
									title="Number of job pairs that had conflicting results for this solver/config.">conflics</span>
							</th>
						</tr>
						</thead>
						<tbody>
							<%-- This will be populated by the job pair pagination feature --%>
						</tbody>
					</table>
				</c:otherwise>
			</c:choose>
		</fieldset>

		<c:if test="${!isLocalJobPage}">
			<fieldset id="graphField">
				<legend>graphs</legend>
				<fieldset style="width:95%" id="graphActions" class="tableActions">
					<button id="selectSpaceOverview" class="btn btn-secondary" type="button"><span class="ui-icon ui-icon-arrowrefresh-1-e"></span> Show Space Overview</button>
					<button id="selectSolverComparison" class="btn btn-secondary" type="button"><span class="ui-icon ui-icon-arrowrefresh-1-e"></span> Show Solver Comparison</button>
					<button id="selectPairTimeGraph" class="btn btn-secondary" type="button"><span class="ui-icon ui-icon-arrowrefresh-1-e"></span> Show Pairs vs. Time</button>
				</fieldset>
				<div id="spaceOverview" class="job-chart is-loading" role="button" tabindex="0"
				     aria-label="Space overview chart, click to enlarge">
					<canvas id="spaceOverviewCanvas" class="job-chart__canvas"
					        aria-label="Space overview chart"></canvas>
					<img class="job-chart__state" src="${starexecRoot}/images/loadingGraph.svg"
					     alt="Space overview chart status"/>
				</div>
				<div id="solverComparison300" class="job-chart is-loading" role="button" tabindex="0"
				     aria-label="Solver comparison chart, click to enlarge">
					<canvas id="solverComparison300Canvas" class="job-chart__canvas"
					        aria-label="Solver comparison chart"></canvas>
					<img class="job-chart__state" src="${starexecRoot}/images/loadingGraph.svg"
					     alt="Solver comparison chart status"/>
				</div>
				<div id="pairTimeGraph" class="job-chart is-loading" role="button" tabindex="0"
				     aria-label="Completed pairs vs time chart, click to enlarge">
					<canvas id="pairTimeGraphCanvas" class="job-chart__canvas"
					        aria-label="Completed pairs vs time chart"></canvas>
					<img class="job-chart__state" src="${starexecRoot}/images/loadingGraph.svg"
					     alt="Completed pairs vs time chart status"/>
				</div>
				<br>
				<fieldset id="optionField">
					<legend>options</legend>
					<fieldset id="spaceOverviewOptionField">
						<legend>space overview options</legend>
						<input type="checkbox" id="logScale"/> <span>use log scale</span>
						<select multiple size="5" id="spaceOverviewSelections">
						</select>
						<button id="spaceOverviewUpdate" class="btn btn-primary" type="button"><span class="ui-icon ui-icon-arrowrefresh-1-e"></span> Update</button>
					</fieldset>
					<fieldset id="solverComparisonOptionField">
						<legend>solver comparison options</legend>
						<select id="solverChoice1">
						</select>
						<select id="solverChoice2">
						</select>
						<button id="solverComparisonUpdate" class="btn btn-primary" type="button"><span class="ui-icon ui-icon-arrowrefresh-1-e"></span> Update</button>
					</fieldset>
					<fieldset id="pairTimeOptionField">
						<legend>pair vs time options</legend>
						<button id="pairTimeUpdate" class="btn btn-primary" type="button"><span class="ui-icon ui-icon-arrowrefresh-1-e"></span> Update</button>
					</fieldset>
				</fieldset>
			</fieldset>
		</c:if>

		<fieldset id="errorField">
			<legend>job pairs</legend>
			<p>There are too many job pairs in this space to display. Please
				navigate to a subspace with fewer pairs.</p>
		</fieldset>
		<fieldset id="pairTblField">
			<legend>job pairs</legend>
			<fieldset  style="width:95%" id="pairActions" class="tableActions">
				<button class="btn btn-secondary changeTime"><span class="ui-icon ui-icon-refresh"></span> Use CPU Time</button>
				<c:if test="${!isLocalJobPage}">
					<button title="sorts pairs by their ids, which is the order they are submitted to be run"
					        asc="true" class="btn btn-secondary sortButton" id="idSort" value="6">
						sort by id
					</button>
					<button title="sorts pairs in the order they finished running"
					        asc="true" class="btn btn-secondary sortButton" id="completionSort"
					        value="7">sort by completion order
					</button>
					<button title="show only job pairs that have been solved by every solver/configuration combination in this space"
					        id="syncResults" class="btn btn-secondary"><span class="ui-icon ui-icon-gear"></span> synchronize results
					</button>
					<span id="pairFilterStatus"></span>
					<button id="clearPairFilter" class="btn btn-secondary" type="button"><span class="ui-icon ui-icon-close"></span> show selected space</button>
				</c:if>
				<label class="stageSelectorLabel"
				       for="subspaceSummaryStageSelector">Stage: </label>
				<select id="pairTableStageSelector" class="stageSelector">
					<option value="0">Primary</option>
					<c:forEach var="i" begin="1" end="${jobspace.maxStages}">
						<option value="${i}">${i}</option>
					</c:forEach>
				</select>
			</fieldset>
			<c:choose>
				<c:when test="${isLocalJobPage}">
					<c:forEach var="jsId"
					           items="${jobSpaceIdToPairMap.keySet()}">
						<table id="${jsId}pairTbl" class="shaded offline-pair-table">
							<thead>
							<tr>
								<th class="benchHead">benchmark</th>
								<th>solver</th>
								<th>config</th>
								<th>status</th>
								<th>time</th>
								<th>result</th>
							</tr>
							</thead>
							<tbody>
							<c:forEach var="pair"
							           items="${jobSpaceIdToPairMap.get(jsId)}">
								<tr>
									<td><a class="offline-pair-link" href="./pair_${pair.getId()}.html"><c:out value="${pair.getBench().getName()}"/></a></td>
									<td><c:out value="${pair.getPrimarySolver().getName()}"/></td>
									<td><c:out value="${pair.getPrimaryConfiguration().getName()}"/></td>
									<td><c:out value="${pair.getPrimaryStage().getStatus().getStatus()}"/>
										(${pair.getPrimaryStage().getStatus().getCode().getVal()})
									</td>
									<td>
										<span class="wallclockTime">${pair.getPrimaryWallclockTime()}</span>
										<span class="cpuTime">${pair.getPrimaryCpuTime()}</span>
										s
									</td>

									<td><c:out value="${pair.getPrimaryStage().getStarexecResult()}"/></td>
								</tr>
							</c:forEach>
								<%-- This will be populated by the job pair pagination feature --%>
							</tbody>
						</table>
					</c:forEach>
				</c:when>
				<c:otherwise>
					<table id="pairTbl" class="shaded">
						<thead>
						<tr>
							<th class="benchHead">benchmark</th>
							<th>solver</th>
							<th>config</th>
							<th>status</th>
							<th>time</th>
							<th>result</th>
						</tr>
						</thead>
						<tbody>
							<%-- This will be populated by the job pair pagination feature --%>
						</tbody>
					</table>
				</c:otherwise>
			</c:choose>
		</fieldset>
		<c:if test="${ !isAnonymousPage }">
			<fieldset id="detailField">
				<legend>job overview</legend>
				<table id="detailTbl" class="shaded">
					<thead>
					<tr>
						<th>property</th>
						<th>value</th>
					</tr>
					</thead>
					<tbody>
					<tr title="the job's name">
						<td id="jobNameTitle">name (click to edit)</td>
						<td id="jobName">
							<span id="jobNameText"><c:out value="${job.name}"/></span>
							<span id="editJobNameWrapper">
										<input id="editJobName" type="text"
										       value="${fn:escapeXml(job.name)}"></input>
										<button id="editJobNameButton" class="btn btn-primary">change</button>
									</span>
						</td>
					</tr>
					<tr title="${isComplete ? 'this job has no pending pairs for execution' : 'this job has 1 or more pairs pending execution'}">
						<td>status</td>
						<c:if test="${isPaused}">
							<td>paused</td>
						</c:if>
						<c:if test="${isAdminPaused}">
							<td>Paused(admin)</td>
						</c:if>
						<c:if test="${isKilled}">
							<td>killed</td>
						</c:if>
						<c:if test="${not isPaused && not isKilled && not isAdminPaused}">
							<td>${isComplete ? 'complete' : 'incomplete'}</td>
						</c:if>
					</tr>
					<tr title="the job creator's description for this job">
						<td id="jobDescriptionTitle">description (click to
							edit)
						</td>
						<td>
							<span id="jobDescriptionText"><c:out value="${job.description}"/></span>
							<span id="editJobDescriptionWrapper">
										<textarea id="editJobDescription"><c:out value="${job.description}"/></textarea>
										<button id="editJobDescriptionButton" class="btn btn-primary">change</button>
									</span>
						</td>
					</tr>
					<tr title="the user who submitted this job">
						<td>owner</td>
						<c:choose>
							<c:when test="${!isLocalJobPage}">
								<td><star:user value="${usr}"/></td>
							</c:when>
							<c:otherwise>
								<td>${usr}</td>
							</c:otherwise>
						</c:choose>
					</tr>
					<tr title="the benchmarking framework used to run the job">
						<td>benchmarking framework</td>
						<td>${job.benchmarkingFramework.toString().toLowerCase()}</td>
					</tr>
					<tr title="the date/time the job was created on StarExec">
						<td>created</td>
						<td><fmt:formatDate pattern="MMM dd yyyy  hh:mm:ss a"
						                    value="${job.createTime}"/></td>
					</tr>
					<tr title="the date/time the job was completed">
						<td>completed</td>
						<td><fmt:formatDate pattern="MMM dd yyyy  hh:mm:ss a"
						                    value="${job.completeTime}"/></td>
					</tr>
					<tr title="the preprocessor that was used to process benchmarks for this job">
						<td>preprocessor</td>
						<c:if test="${not empty firstPreProc}">
							<td title="${fn:escapeXml(firstPreProc.description)}"><c:out value="${firstPreProc.name}"/></td>
						</c:if>
						<c:if test="${empty firstPreProc}">
							<td>none</td>
						</c:if>
					</tr>
					<tr title="the postprocessor that was used to process output for this job">
						<td>postprocessor</td>
						<c:if test="${not empty firstPostProc}">
							<td title="${fn:escapeXml(firstPostProc.description)}"><c:out value="${firstPostProc.name}"/></td>
						</c:if>
						<c:if test="${empty firstPostProc}">
							<td>none</td>
						</c:if>
					</tr>
					<tr title="the execution queue this job was submitted to">
						<td>queue</td>
						<c:if test="${not empty job.queue}">
							<td>
								<a href="${starexecRoot}/secure/explore/cluster.jsp">
										<c:out value="${job.queue.name}"/>
								</a>
							</td>
						</c:if>
						<c:if test="${empty job.queue}">
							<td>unknown</td>
						</c:if>
					</tr>
					<c:if test="${job.softTimeLimit > 0}">
						<tr title="">
							<td>soft time limit</td>
							<td>${job.softTimeLimit}</td>
						</tr>
					</c:if>
					<tr title="the wallclock timeout each pair in the job was subjected to">
						<td>wallclock timeout</td>
						<td>${wallclock}</td>
					</tr>
					<tr title="the cpu timeout each pair in the job was subjected to">
						<td>cpu timeout</td>
						<td>${cpu}</td>
					</tr>
					<tr title="the maximum memory each pair in the job was allowed to use, in gigabytes">
						<td>max memory</td>
						<td>${maxMemory}</td>
					</tr>
					<tr title="the random seed given to the preprocessor used by each job pair">
						<td>random seed</td>
						<td>${seed}</td>
					</tr>
					<tr title="the amount of disk space this job is using">
						<td>disk usage</td>
						<td>${diskUsage}</td>
					</tr>
					<c:if test="${job.killDelay > 0}">
						<tr title="">
							<td>kill delay</td>
							<td>${job.killDelay}</td>
						</tr>
					</c:if>
					</tbody>
				</table>
			</fieldset>
			<fieldset id="actionField">
				<legend>actions</legend>
				<ul id="actionList">
					<li><a id="jobOutputDownload" class="btn btn-secondary btnDown"
					       href="${starexecRoot}/secure/download?type=j_outputs&id=${job.id}"><span class="ui-icon ui-icon-arrowthick-1-s"></span> job
						output</a></li>
					<li><a id="jobDownload" class="btn btn-secondary btnDown"
					       href="${starexecRoot}/secure/download?type=job&id=${job.id}"><span class="ui-icon ui-icon-arrowthick-1-s"></span> job
						information</a></li>
					<c:if test="${job.userId == userId or isAdmin}">
						<li>
							<button type="button" class="btn btn-danger" id="deleteJob"><span class="ui-icon ui-icon-minus"></span> delete job
							</button>
						</li>
						<c:if test="${not buildJob}">
							<li>
								<a class="btn btn-primary btnRun" href="${starexecRoot}/secure/edit/resubmitPairs.jsp?id=${job.id}"
								   id="rerunPairs"><span class="ui-icon ui-icon-arrowreturnthick-1-e"></span> rerun pairs</a></li>
						</c:if>
						<c:if test="${isRunning}">
							<li>
								<button type="button" class="btn btn-secondary" id="pauseJob"><span class="ui-icon ui-icon-pause"></span> pause job
								</button>
							</li>
						</c:if>
						<c:if test="${isPaused and queueExists and (not queueIsEmpty)}">
							<li>
								<button type="button" class="btn btn-primary" id="resumeJob"><span class="ui-icon ui-icon-play"></span> resume
									job
								</button>
							</li>
						</c:if>
					</c:if>
				</ul>
			</fieldset>
			<fieldset id="advancedActionField">
				<legend>advanced actions</legend>
				<ul class='actionList'>
					<li><a id="jobXMLDownload" class="btn btn-secondary btnDown"
					       href="${starexecRoot}/secure/download?type=jobXML&id=${job.id}"><span class="ui-icon ui-icon-arrowthick-1-s"></span> job
						xml download</a></li>
					<li><a id="downloadJobPageButton" class="btn btn-secondary btnDown" role="button" tabindex="0"><span class="ui-icon ui-icon-arrowthick-1-s"></span> download job
						page</a></li>
					<c:if test="${job.userId == userId or isAdmin}">
						<c:if test="${(isPaused or isComplete) and (not buildJob)}">
							<li><a id="addJobPairs" class="btn btn-secondary btnAdd"
							       href="${starexecRoot}/secure/add/jobPairs.jsp?jobId=${job.id}"><span class="ui-icon ui-icon-arrowthick-1-n"></span> add/delete
								job pairs</a></li>
						</c:if>
						<li><a id="anonymousLink" class="btn btn-secondary" role="button" tabindex="0">get anonymous link</a></li>
					</c:if>
					<c:if test="${isAdmin}">
						<li><a id="clearCache" class="btn btn-secondary" role="button" tabindex="0"><span class="ui-icon ui-icon-arrowrefresh-1-e"></span> clear cache</a></li>
						<li><a id="recompileSpaces" class="btn btn-secondary" role="button" tabindex="0"><span class="ui-icon ui-icon-arrowrefresh-1-e"></span> recompile spaces</a></li>
					</c:if>
					<c:if test="${job.userId == userId or isAdmin}">
						<c:if test="${isComplete}">
							<li><a id="postProcess" class="btn btn-secondary" role="button" tabindex="0"><span class="ui-icon ui-icon-arrowthick-1-n"></span> run new postprocessor</a>
							</li>
						</c:if>
					</c:if>
					<c:if test="${isPaused or isAdminPaused}">
						<li><a id="changeQueue" class="btn btn-secondary" role="button" tabindex="0"><span class="ui-icon ui-icon-transferthick-e-w"></span> Change Queue</a></li>
					</c:if>
					<c:if test="${!isHighPriority}">
						<li><a id="setHighPriority" class="btn btn-secondary" role="button" tabindex="0"><span class="ui-icon ui-icon-gear"></span> set as high priority</a>
						</li>
					</c:if>
					<c:if test="${isHighPriority}">
						<li><a id="setLowPriority" class="btn btn-secondary" role="button" tabindex="0"><span class="ui-icon ui-icon-gear"></span> set as low priority</a></li>
					</c:if>
				</ul>
			</fieldset>
			<div id="dialog-confirm-delete" title="confirm delete"
			     class="hiddenDialog">
				<p><span class="ui-icon ui-icon-alert" aria-hidden="true"></span><span
						id="dialog-confirm-delete-txt"></span></p>
			</div>
			<div id="dialog-return-ids" title="return ids" class="hiddenDialog">
				<p><span id="dialog-return-ids-txt"></span></p>
				<div class="dialog-option-row">
					<input type="checkbox" name="includeids" id="includeids"
					       checked="checked"/>
					<label for="includeids">include ids</label>
				</div>
				<div class="dialog-option-row">
					<input type="checkbox" name="getcompleted" id="getcompleted"/>
					<label for="getcompleted">completed pairs only</label>
				</div>
			</div>
			<div id="dialog-solverComparison" title="solver comparison chart"
			     class="hiddenDialog">
				<div id="solverComparison800" class="job-chart job-chart--dialog is-empty">
					<canvas id="solverComparison800Canvas" class="job-chart__canvas"
					        aria-label="Solver comparison chart (large)"></canvas>
					<img class="job-chart__state" src="${starexecRoot}/images/noDisplayGraph.svg"
					     alt="Solver comparison chart status"/>
				</div>
			</div>
			<div id="dialog-warning" title="warning" class="hiddenDialog">
				<p><span class="ui-icon ui-icon-alert" aria-hidden="true"></span><span
						id="dialog-warning-txt"></span></p>
			</div>
			<div id="dialog-postProcess" title="run new postprocessor"
			     class="hiddenDialog">
				<p><span id="dialog-postProcess-txt"></span></p><br/>
				<p>
					<label for="postProcessorSelection">Post Processor</label>
					<select id="postProcessorSelection">
						<c:forEach var="proc" items="${postProcs}">
							<option value="${proc.id}"><c:out value="${proc.name}"/>
								(${proc.id})
							</option>
						</c:forEach>
					</select></p>
				<p>
					<label class="noPrimaryStage stageSelectorLabel"
					       for="postProcessorStageSelector">Stage: </label>
					<select id="postProcessorStageSelector"
					        class="stageSelector">
						<c:forEach var="i" begin="1"
						           end="${jobspace.maxStages}">
							<option value="${i}">${i}</option>
						</c:forEach>
					</select>
				</p>
			</div>
			<div id="dialog-changeQueue" title="change queue"
			     class="hiddenDialog">
				<p><span id="dialog-changeQueue-txt"></span></p><br/>
				<p><select id="changeQueueSelection">
					<c:forEach var="q" items="${queues}">
						<option value="${q.id}"><c:out value="${q.name}"/> (${q.id})</option>
					</c:forEach>
				</select></p>
			</div>
			<div id="dialog-spaceOverview" title="space overview chart"
			     class="hiddenDialog">
				<div id="bigSpaceOverview" class="job-chart job-chart--dialog is-empty">
					<canvas id="bigSpaceOverviewCanvas" class="job-chart__canvas"
					        aria-label="Space overview chart (large)"></canvas>
					<img class="job-chart__state" src="${starexecRoot}/images/noDisplayGraph.svg"
					     alt="Space overview chart status"/>
				</div>
			</div>
			<div id="dialog-pairTimeGraph" title="completed pairs vs time chart"
			     class="hiddenDialog">
				<div id="bigPairTimeGraph" class="job-chart job-chart--dialog is-empty">
					<canvas id="bigPairTimeGraphCanvas" class="job-chart__canvas"
					        aria-label="Completed pairs vs time chart (large)"></canvas>
					<img class="job-chart__state" src="${starexecRoot}/images/noDisplayGraph.svg"
					     alt="Completed pairs vs time chart status"/>
				</div>
			</div>
			<div id="dialog-show-anonymous-link" title="anonymous link"
			     class="hiddenDialog">
				<p>
					<span class="ui-icon ui-icon-info" aria-hidden="true"></span>
					<span id="dialog-show-anonymous-link-txt"></span>
				</p>
			</div>
			<div id="dialog-confirm-anonymous-link"
			     title="confirm anonymous link" class="hiddenDialog">
				<p><span class="ui-icon ui-icon-info" aria-hidden="true"></span><span
						id="dialog-confirm-anonymous-link-txt"></span></p>
			</div>
		</c:if>
	</div>
</star:template>
