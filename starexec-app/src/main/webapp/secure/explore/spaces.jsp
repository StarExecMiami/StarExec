<%@page contentType="text/html" pageEncoding="UTF-8"
        import="org.starexec.constants.R,org.starexec.data.database.Spaces,org.starexec.data.database.Users,org.starexec.data.security.GeneralSecurity, org.starexec.data.security.SpaceSecurity, org.starexec.util.SessionUtil, org.starexec.logger.StarLogger, java.util.List, jakarta.servlet.http.Cookie" %>
<%@taglib prefix="star" tagdir="/WEB-INF/tags" %>
<%@taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
<%@taglib prefix="fmt" uri="http://java.sun.com/jsp/jstl/fmt" %>
<%@taglib prefix="fn" uri="http://java.sun.com/jsp/jstl/functions" %>
<%
	// Response varies by cookie (Last-Space-Id); prevent caching stale HTML (see plan 1.3).
	response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
	response.setHeader("Pragma", "no-cache");
	response.setHeader("Vary", "Cookie");

	final StarLogger log = StarLogger.getLogger(getClass());
	int uid = SessionUtil.getUserId(request);
	String pageTitle = "Space Explorer";
	final String COOKIE_LAST_SPACE_ID = "starexec_last_space_id";
	String contextPath = request.getContextPath();
	if (contextPath == null || contextPath.isEmpty()) {
		contextPath = "/";
	}
	String secureCookieAttr = (R.SECURE_COOKIES || request.isSecure()
		|| "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto"))) ? "; Secure" : "";

	String spaceChain = "";
	boolean explicitSpaceRequest = false;
	int effectiveSpaceId = -1;
	try {
		String idParam = request.getParameter("id");
		if (idParam != null && !idParam.isEmpty()) {
			int spaceId = Integer.parseInt(idParam);
			if (SpaceSecurity.canUserSeeSpace(spaceId, uid).isSuccess() && spaceId > 0) {
				explicitSpaceRequest = true;
				effectiveSpaceId = spaceId;
				List<Integer> idChain = Spaces.getChainToRoot(spaceId);
				StringBuilder stringChain = new StringBuilder();
				for (Integer id : idChain) {
					stringChain.append(id);
					stringChain.append(",");
				}
				stringChain.delete(stringChain.length() - 1, stringChain.length());
				spaceChain = stringChain.toString();
				pageTitle = Spaces.get(spaceId).getName();
				// Keep this non-auth UI preference cookie writable by spaces.js so client-side tree navigation stays in sync.
				String cookieValue = COOKIE_LAST_SPACE_ID + "=" + spaceId + "; Path=" + contextPath + "; Max-Age=" + (365 * 24 * 60 * 60) + "; SameSite=Lax" + secureCookieAttr;
				response.addHeader("Set-Cookie", cookieValue);
			}
		} else {
			// No id in URL: expose cookie chain only as a non-explicit fallback for subspaces when localStorage is empty.
			Cookie[] cookies = request.getCookies();
			if (cookies != null) {
				for (Cookie c : cookies) {
					if (COOKIE_LAST_SPACE_ID.equals(c.getName())) {
						String val = c.getValue();
						if (val != null && !val.isEmpty()) {
							try {
								int cookieSpaceId = Integer.parseInt(val.trim());
								if (cookieSpaceId > 0 && SpaceSecurity.canUserSeeSpace(cookieSpaceId, uid).isSuccess()) {
									effectiveSpaceId = cookieSpaceId;
									if (cookieSpaceId > 1) {
										List<Integer> idChain = Spaces.getChainToRoot(cookieSpaceId);
										StringBuilder stringChain = new StringBuilder();
										for (Integer id : idChain) {
											stringChain.append(id);
											stringChain.append(",");
										}
										stringChain.delete(stringChain.length() - 1, stringChain.length());
										spaceChain = stringChain.toString();
										pageTitle = Spaces.get(cookieSpaceId).getName();
									}
								}
							} catch (NumberFormatException nfe) {
								// invalid cookie value
							}
						}
						// Migrate pre-#567 HttpOnly cookies by re-emitting without HttpOnly when valid,
						// or clear the cookie when invalid, deleted, or no longer permitted.
						if (effectiveSpaceId > 0) {
							String migrateCookieHeader = COOKIE_LAST_SPACE_ID + "=" + effectiveSpaceId + "; Path=" + contextPath + "; Max-Age=" + (365 * 24 * 60 * 60) + "; SameSite=Lax" + secureCookieAttr;
							response.addHeader("Set-Cookie", migrateCookieHeader);
						} else {
							String clearCookieHeader = COOKIE_LAST_SPACE_ID + "=; Path=" + contextPath + "; Max-Age=0; SameSite=Lax" + secureCookieAttr;
							response.addHeader("Set-Cookie", clearCookieHeader);
						}
						break;
					}
				}
			}
		}
	} catch (Exception e) {
		log.error("Exception", e);
	}
	request.setAttribute("spaceChain", spaceChain);
	request.setAttribute("explicitSpaceRequest", explicitSpaceRequest);

	request.setAttribute("userId", uid);
	boolean canViewPermissions = !Users.isPublicUser(uid);
	request.setAttribute("canViewPermissions", canViewPermissions);
	request.setAttribute("canViewOtherUserPermissions", canViewPermissions && GeneralSecurity.hasAdminReadPrivileges(uid));
	request.setAttribute("pageTitle", pageTitle);
%>
<star:template title="${fn:escapeXml(pageTitle)}"
               js="util/draggable, util/spaceTree, util/sortButtons, common/delaySpinner, lib/dataTables.min, lib/jstree.min, util/tree, explore/spaces, util/datatablesUtility, common/heatcolor, lib/jquery.ba-throttle-debounce.min, shared/sharedFunctions, util/selectInDatatable"
               css="jstree/default-dark/style.min, common/delaySpinner, common/table, explore/common, explore/spaces">
	<span id="userId" value="${userId}"></span>
	<span id="spaceChain" value="${spaceChain}" data-explicit-space="${explicitSpaceRequest}"></span>
	<div id="explorer">
		<h3>Spaces</h3>
		<div id="exploreList" aria-label="Spaces"></div>
	</div>

	<div id="detailPanel">
		<h3 class="spaceName"></h3>

		<star:userLoggedIn>
			<a id="trashcan" class="btn btn-secondary btn-icon icon-only active" role="button" tabindex="0" aria-label="Recycle Bin">
				<span class="ui-icon ui-icon-trash"></span>
			</a>
		</star:userLoggedIn>

		<p id="spaceDesc" class="accent"></p>
		<p id="spaceID" class="accent"></p>
		<star:panel title="jobs" withCount="true" expandable="true">
			<ul class="actionList">
				<li><a class="btn btn-secondary btnRun" id="addJob"
				       href="${starexecRoot}/secure/add/job.jsp"><span class="ui-icon ui-icon-gear"></span> create job</a>
				</li>
				<li><a class="btn btn-secondary btnRun" id="addQuickJob"
				       href="${starexecRoot}/secure/add/quickJob.jsp"><span class="ui-icon ui-icon-gear"></span> quick
					job</a></li>
				<li><a class="btn btn-secondary btnUp" id="uploadJobXML"
				       href="${starexecRoot}/secure/add/batchJob.jsp"><span class="ui-icon ui-icon-arrowthick-1-n"></span> upload job
					xml</a></li>
			</ul>
			<div id="job-removal-status" role="status"></div>
			<table id="jobs">
				<thead>
				<tr>
					<th id="jobNameHead">name</th>
					<th id="jobStatusHead">status</th>
					<th id="jobCompletedHead"><span
							title="Job pairs that have finished running">completed</span>
					</th>
					<th id="jobTotalHead"><span
							title="The total number of job pairs in this job">total</span>
					</th>
					<th id="jobFailedHead"><span
							title="Job pairs for which there was a timeout, mem-out, or internal error">failed</span>
					</th>
					<th id="jobTimeHead">time</th>
				</tr>
				</thead>
			</table>
			<div class="selectWrap">
				<p class="selectAllJobs">
					<span class="ui-icon ui-icon-circlesmall-plus" aria-hidden="true"></span>All
				</p> |
				<p class="unselectAllJobs">
					<span class="ui-icon ui-icon-circlesmall-plus" aria-hidden="true"></span>None
			</div>
		</star:panel>

		<star:panel title="solvers" withCount="true" expandable="true">
			<ul class="actionList">
				<li><a class="btn btn-secondary btnUp" id="uploadSolver"
				       href="${starexecRoot}/secure/add/solver.jsp"><span class="ui-icon ui-icon-arrowthick-1-n"></span> upload
					solver</a></li>
			</ul>
			<table id="solvers">
				<thead>
				<tr>
					<th id="solverNameHead">name</th>
					<th id="solverDescHead">description</th>
					<th id="solverTypeHead">Type</th>
				</tr>
				</thead>
			</table>
			<div class="selectWrap">
				<p class="selectAllSolvers">
					<span class="ui-icon ui-icon-circlesmall-plus" aria-hidden="true"></span>All
				</p> |
				<p class="unselectAllSolvers">
					<span class="ui-icon ui-icon-circlesmall-plus" aria-hidden="true"></span>None
			</div>
		</star:panel>

		<star:panel title="benchmarks" withCount="true" expandable="true">
			<ul class="actionList">
				<li>
					<button title="sorts benchmarks in the order they were added to this space"
					        asc="true" class="btn btn-secondary sortButton" id="additionSort"
					        value="2">sort by addition order
					</button>
				</li>
				<li><a class="btn btn-secondary btnUp" id="uploadBench"
				       href="${starexecRoot}/secure/add/benchmarks.jsp"><span class="ui-icon ui-icon-arrowthick-1-n"></span> upload
					benchmarks</a></li>
				<li><a class="btn btn-primary btnRun" id="processBenchmarks"
				       href="${starexecRoot}/secure/edit/processBenchmarks.jsp"><span class="ui-icon ui-icon-gear"></span> process
					benchmarks</a></li>
			</ul>
			<table id="benchmarks">
				<thead>
				<tr>
					<th id="benchNameHead">name</th>
					<th id="benchTypeHead">type</th>
				</tr>
				</thead>
			</table>
			<div class="selectWrap">
				<p class="selectAllBenchmarks">
					<span class="ui-icon ui-icon-circlesmall-plus" aria-hidden="true"></span>All
				</p> |
				<p class="unselectAllBenchmarks">
					<span class="ui-icon ui-icon-circlesmall-plus" aria-hidden="true"></span>None
			</div>
		</star:panel>

		<star:panel title="users" withCount="true" expandable="true">
				<table id="users" data-permission-viewer="${canViewPermissions}"
				       data-permission-viewer-all="${canViewOtherUserPermissions}">
				<thead>
				<tr>
					<th id="userNameHead">name</th>
					<th id="userInstitutionHead">institution</th>
					<th id="userEmailHead">email</th>
				</tr>
				</thead>
			</table>
			<div class="selectWrap">
				<p class="selectAllUsers">
					<span class="ui-icon ui-icon-circlesmall-plus" aria-hidden="true"></span>All
				</p> |
				<p class="unselectAllUsers">
					<span class="ui-icon ui-icon-circlesmall-plus" aria-hidden="true"></span>None
			</div>
		</star:panel>

		<star:panel title="subspaces" withCount="true" expandable="true">
			<ul class="actionList">
				<li><a class="btn btn-secondary btnAdd" id="addSpace"
				       href="${starexecRoot}/secure/add/space.jsp"><span class="ui-icon ui-icon-plus"></span> add
					subspace</a></li>
				<li><a class="btn btn-secondary btnUp" id="uploadXML"
				       href="${starexecRoot}/secure/add/batchSpace.jsp"><span class="ui-icon ui-icon-arrowthick-1-n"></span> upload
					space xml</a></li>
			</ul>
			<table id="spaces">
				<thead>
				<tr>
					<th id="spaceNameHead">name</th>
					<th id="spaceDescriptionHead">description</th>
				</tr>
				</thead>
			</table>
		</star:panel>

		<star:panel title="space actions" withCount="false" expandable="false">
			<ul class="actionList">
				<li><a class="btn btn-secondary btnEdit" id="editSpace"
				       href="${starexecRoot}/secure/edit/space.jsp"><span class="ui-icon ui-icon-pencil"></span> edit
					space</a></li>
				<li><a class="btn btn-secondary btnEdit" id="editSpacePermissions"
				       href="${starexecRoot}/secure/edit/spacePermissions.jsp"><span class="ui-icon ui-icon-pencil"></span> edit
					space permissions</a></li>
				<li><a class="btn btn-secondary btnDown" id="downloadXML" role="button" tabindex="0"><span class="ui-icon ui-icon-arrowthick-1-s"></span> download space xml</a>
				</li>
				<li><a class="btn btn-secondary btnDown" id="downloadSpace" role="button" tabindex="0"><span class="ui-icon ui-icon-arrowthick-1-s"></span> download space</a>
				</li>
			</ul>
		</star:panel>

	</div>
	<br class="clear"/>
	<div id="space-permission-dialog" title="User permissions" class="hiddenDialog space-permission-dialog">
		<p id="space-permission-status" role="status"></p>
		<div id="space-permission-results"></div>
		<button id="space-permission-retry" type="button" class="btn btn-secondary" hidden>Retry</button>
		<a id="space-permission-edit" class="btn btn-secondary"
		   href="${starexecRoot}/secure/edit/spacePermissions.jsp" hidden>Edit space permissions</a>
	</div>
	<div id="dialog-confirm-space-copy" title="confirm copy"
	     class="hiddenDialog">
		<p><span class="ui-icon ui-icon-info" aria-hidden="true"></span><span
				id="dialog-confirm-space-copy-txt"></span></p>
		<select id="hier-copy-options" class="copy-options-hidden"
		        name="copySpace">
			<option value="false">copy space</option>
			<option value="true">copy hierarchy</option>
			<option value="move">move hierarchy</option>
		</select>
		<br class="clear"/>
		<div id="copy-primitives-options" class="copy-options-hidden">
			<span class="ui-icon ui-icon-info" aria-hidden="true"></span>
			<span>would you like to copy or link primitives to the new space?</span>
			<select name="copyPrimitives" id="copyPrimitives">
				<option value="LINK">link primitives</option>
				<option value="COPY">copy primitives</option>
				<option value="NO_JOBS_LINK_SOLVERS_SAMPLE_BENCHMARKS">link
					solvers, link sample of benchmarks
				</option>
			</select>
			<div id="sampleRateDiv">
				Probability of sampling a benchmark in the hierarchy (0-1):
				<input id="sampleRate" type="number" step="0.01" min="0" max="1"
				       value="0.50"/>
			</div>
		</div>
	</div>
	<div id="dialog-confirm-copy" title="confirm copy" class="hiddenDialog">
		<p><span class="ui-icon ui-icon-info" aria-hidden="true"></span><span
				id="dialog-confirm-copy-txt"></span></p>
	</div>
	<div id="dialog-confirm-delete" title="confirm delete" class="hiddenDialog">
		<p><span class="ui-icon ui-icon-alert" aria-hidden="true"></span><span
				id="dialog-confirm-delete-txt"></span></p>
		<div id="hierarchy-action-container" class="hidden">
			<label for="applyActionInHierarchy">Apply Action in hierarchy?</label>
			<input type="checkbox" id="applyActionInHierarchy"/>
		</div>
	</div>
	<div id="dialog-spacexml" title="xml properties" class="hiddenDialog">
		<p><span id="dialog-spacexml-attributes-txt"></span></p>
		<input type="radio" value="true" name="att"/>Yes
		<input type="radio" value="false" name="att" checked/>No
		<div style='position: absolute; left: 0; width: 100%; bottom: 0;'>
			<p><span><a id="showUpdateDialog" href="#" style="color:
								 rgb(0,0,255)">Download
	  with updates (advanced)</a></span></p>
		</div>
	</div>
	<div id="dialog-spaceUpdateXml" title="Updates" class="hiddenDialog">
		<p><span id="dialog-spacexml-updates-txt"></span></p>
		<div><input type="text" id="updateID"/></div>
	</div>
	<div id="dialog-download-space" title="download space" class="hiddenDialog">
		<div id="downloadHierarchyOptionContainer">
			<p><span class="ui-icon ui-icon-alert" aria-hidden="true"></span>do you want to
				download the single space or the hierarchy?</p><br>
			<input type="radio" name="downloadHierarchyOption"
			       id="downloadSingleSpace" checked="checked"/>space<br>
			<input type="radio" name="downloadHierarchyOption"
			       id="downloadSpaceHierarchy"/>hierarchy</p>
			<hr>
		</div>
		<p><span class="ui-icon ui-icon-alert" aria-hidden="true"></span>do you want to download
			the benchmarks and/or the solvers?</p><br>
		<p><input type="radio" name="downloadOption" id="downloadSolvers"/>
			solvers only<br>
			<input type="radio" name="downloadOption" id="downloadBenchmarks"/>
			benchmarks only<br>
			<input type="radio" name="downloadOption" id="downloadBoth"
			       checked="checked"/> solvers + benchmarks<br></p>
		<hr>
		<p><span class="ui-icon ui-icon-alert" aria-hidden="true"></span>do you want to store
			benchmarks/solvers in id directories?</p><br>
		<input type="radio" name="idDirectoriesOption" id="yesIdDirectories"/>
		yes<br>
		<input type="radio" name="idDirectoriesOption" id="noIdDirectories"
		       checked="checked"/> no<br>
	</div>
	<div id="dialog-warning" title="warning" class="hiddenDialog">
		<p><span class="ui-icon ui-icon-alert" aria-hidden="true"></span><span
				id="dialog-warning-txt"></span></p>
	</div>
</star:template>
