<%@page contentType="text/html" pageEncoding="UTF-8"
        import="org.starexec.constants.DB, org.starexec.data.database.Queues, org.starexec.data.database.Spaces, org.starexec.data.to.Queue, org.starexec.data.to.Space, org.starexec.logger.StarLogger, java.util.List" %>
<%@taglib prefix="star" tagdir="/WEB-INF/tags" %>
<%@taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
<%@taglib prefix="fn" uri="http://java.sun.com/jsp/jstl/functions" %>
<%
	final StarLogger log = StarLogger.getLogger(getClass());
	try {
		int id = Integer.parseInt(request.getParameter("id"));
		Queue q = Queues.get(id);
		if (q == null) {
			response.sendError(
					HttpServletResponse.SC_NOT_FOUND,
					"queue does not exist"
			);
			return;
		}

		List<Space> communities = Spaces.getNonAttachedCommunities(id);
		request.setAttribute("queueNameLen", DB.QUEUE_NAME_LEN);
		request.setAttribute("queueName", q.getName());
		request.setAttribute("communities", communities);
	} catch (NumberFormatException nfe) {
		response.sendError(
				HttpServletResponse.SC_BAD_REQUEST,
				"The given user id was in an invalid format"
		);
		return;
	} catch (Exception e) {
		String errorId = java.util.UUID.randomUUID().toString().substring(0, 8);
		log.error("Error loading queue communities [errorId=" + errorId + "]", e);
		response.sendError(
				HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
				"Unable to load queue information. Reference ID: " + errorId
		);
		return;
	}
%>
<%
	request.setAttribute("csrfToken", org.starexec.util.CsrfUtil.getOrCreateToken(request));
%>

<star:template title="Give Communities Access to Queues"
               js="admin/assocCommunity, lib/dataTables.min, common/heatcolor,lib/jquery.validate.min"
               css="common/table, details/shared, explore/common, explore/spaces, admin/admin">
	<form id="addForm" method="POST"
	      action="${starexecRoot}/secure/assoc/communities" class="queue">
		<input type="hidden" name="csrfToken" value="${csrfToken}"/>
		<fieldset id="fieldStep1">
			<legend>Give community leaders access to queue</legend>
			<table id="tblConfig" class="shaded contentTbl">
				<thead>
				<tr>
					<th>attribute</th>
					<th>value</th>
				</tr>
				</thead>
				<tbody>
				<tr id="queueName" class="noHover">
					<td class="label"><p>queue name</p></td>
					<td>
						<input type="hidden" name="name" value="${fn:escapeXml(queueName)}"/>
						<p><c:out value="${queueName}"/></p></td>
				</tr>
				</tbody>
			</table>
		</fieldset>
		<fieldset id="fieldSelectLeaderSpace">
			<legend>community selection</legend>
			<table id="tblCommunities" class="contentTbl">
				<thead>
				<tr>
					<th>communitiy</th>
				</tr>
				</thead>
				<tbody>
				<c:forEach var="c" items="${communities}">
					<tr id="community_${u.id}">
						<td>
							<input type="hidden" name="community"
							       value="${c.id}"/>
							<p><c:out value="${c.name}"/></p>
						</td>
					</tr>
				</c:forEach>
				</tbody>
			</table>
		</fieldset>
		<div id="actionBar">
			<fieldset>
				<legend>actions</legend>
				<ul id="actionList">
					<li>
						<button type="submit" id="btnDone">Give Access</button>
					</li>
				</ul>
			</fieldset>
		</div>
	</form>
</star:template>
