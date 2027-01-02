<%@page contentType="text/html" pageEncoding="UTF-8"
        import="org.starexec.data.database.Requests, org.starexec.data.database.Communities, org.starexec.data.database.Users, org.starexec.data.to.Space, org.starexec.util.SessionUtil, org.starexec.util.Util, org.starexec.logger.StarLogger"
        session="true" %>
<%@taglib prefix="star" tagdir="/WEB-INF/tags" %>
<%@taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
<%@taglib prefix="fn" uri="http://java.sun.com/jsp/jstl/functions" %>
<%
	final StarLogger log = StarLogger.getLogger(getClass());

	try {
		int comId = Integer.parseInt((String) request.getParameter("cid"));
		Space com = Communities.getDetails(comId);

	/*
	*  If the user is attempting to join a community they are apart of, redirect them
	*  back to the community explorer
	*/
		int userId = SessionUtil.getUserId(request);
		if (Users.isMemberOfSpace(userId, comId)) {
			response.sendRedirect(Util.docRoot(
					"secure/explore/communities.jsp?result=alreadyMember"));
			return;
		} else {
			request.setAttribute("requestExists",
					Requests.communityRequestExistsForUser(userId, comId));
		}

		if (com == null) {
			response.sendError(HttpServletResponse.SC_NOT_FOUND);
			return;
		} else {
			request.setAttribute("com", com);
		}
	} catch (Exception e) {
		log.error("Exception", e);
		response.sendError(HttpServletResponse.SC_BAD_REQUEST);
		return;
	}
%>

<%
	request.setAttribute("csrfToken", org.starexec.util.CsrfUtil.getOrCreateToken(request));
%>

<star:template title="Join ${fn:escapeXml(com.name)}" css="add/to_community"
               js="lib/jquery.validate.min, add/to_community">
	<c:if test="${requestExists}">
		<div class="pending-notice">
			<h2>Request is pending</h2>
			<p>You already have a community request pending.</p>
		</div>
	</c:if>
	<c:if test="${not requestExists}">
	<form method="POST" action="to_community/request" id="inviteForm">
		<input type="hidden" name="csrfToken" value="${csrfToken}"/>
		<fieldset>
			<legend>community information</legend>
			<table id="communityInformation" class="shaded">
				<thead>
				<tr>
					<th>attribute</th>
					<th>value</th>
				</tr>
				</thead>
				<tbody>
				<tr>
					<td class="label">community</td>
					<td>
						<p><c:out value="${com.name}"/></p>
					</td>
				</tr>
				<tr>
					<td class="label">reason for joining</td>
					<td><textarea name="msg" id="reason"></textarea></td>
				</tr>
				<tr>
					<td class="label">notice</td>
					<td><p>all community leaders of <c:out value="${com.name}"/> will be e-mailed
						your request to join their community</p></td>
				</tr>
				<tr>
					<td colspan="3">
						<input type="hidden" name="cm" value="${com.id}"/>
						<button type="submit" id="btnSubmit" value="Submit">send
							request
						</button>
					</td>
				</tr>
				</tbody>
			</table>
		</fieldset>
	</form>
	</c:if>
	<c:if test="${not empty param.result and param.result == 'requestSent'}">
		<div class="success-notice">
			<p>Request sent successfully - you will receive an email when a leader of that community approves/declines your request.</p>
		</div>
	</c:if>

</star:template>
