<%@tag description="Template tag for all starexec pages"%>
<%@tag import="java.util.List, org.starexec.data.to.*, org.starexec.constants.*, org.starexec.util.*, org.starexec.data.database.StatusMessage"%>
<%@tag trimDirectiveWhitespaces="true" %>
<%@taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
<%@taglib prefix="star" tagdir="/WEB-INF/tags" %>

<%@attribute name="title" %>
<%@attribute name="css" %>
<%@attribute name="js" %>

<%

	try {
		String localJobPageParameter = request.getParameter(Web.LOCAL_JOB_PAGE_PARAMETER);
		boolean isLocalJobPage = (localJobPageParameter != null) && localJobPageParameter.equals("true");
		request.setAttribute("isLocalJobPage", isLocalJobPage);

		final String starexecRoot = "starexecRoot";
		if (isLocalJobPage) {
			request.setAttribute(starexecRoot, ".");
		} else {
			request.setAttribute(starexecRoot, "/" + R.STAREXEC_APPNAME);
		}

		request.setAttribute("globalJsFiles", Web.GLOBAL_JS_FILES);
		request.setAttribute("globalCssFiles", Web.GLOBAL_CSS_FILES);

	} catch (Exception e) {
	}
%>

<!DOCTYPE html>
<html lang="en">
	<star:head title="${title}" css="${css}" js="${js}"/>
	<body>
		<div id="wrapper">
			<a class="skip-nav" href="#content">Skip to main content</a>
			<star:header />
			<c:if test="${!isLocalJobPage}">
				<%
					String statusHtml = StatusMessage.getAsHtml();
					if (statusHtml != null && !statusHtml.isEmpty()) {
						out.print(statusHtml);
						out.print("<script>if(window.Alerts){window.Alerts.hideDismissedStatusBanner(\"system-status-message\");}</script>");
					}
				%>
			</c:if>
			<div id="content" class="round" tabindex="-1">
				<div id="mainHeaderWrapper">
					<h1 style="width:100%; word-wrap:break-word;" id="mainTemplateHeader">${title}</h1>
				</div>
				<div id="loader" class="loading-spinner" role="status"><span class="sr-only">Loading</span></div>
				<jsp:doBody/>
			</div>
			<c:if test="${!isLocalJobPage}">
				<%
					Object rootAttr = request.getAttribute("starexecRoot");
					String rootPath = rootAttr instanceof String ? (String) rootAttr : ("/" + R.STAREXEC_APPNAME);
					String trashHtml = TrashReminderHelper.renderBannerHtmlIfNeeded(
							request,
							Boolean.TRUE.equals(request.getAttribute("isLocalJobPage")),
							rootPath);
					if (trashHtml != null && !trashHtml.isEmpty()) {
						out.print(trashHtml);
						out.print("<script>if(window.Alerts){window.Alerts.hideDismissedTrashBanner(\"trash-size-reminder\");}</script>");
					}
				%>
			</c:if>
			<star:footer />
		</div>
	</body>
</html>
