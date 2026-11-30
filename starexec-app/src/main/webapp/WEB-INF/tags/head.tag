<%@tag description="Standard html header info for all starexec pages"%>
<%@tag import="java.util.List, org.starexec.util.Validator, org.starexec.util.Util, org.starexec.util.SessionUtil, org.starexec.util.CsrfUtil, org.starexec.data.database.Users, org.starexec.data.to.*, org.starexec.constants.*"%>
<%@tag trimDirectiveWhitespaces="true" %>
<%@taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
<%@taglib prefix="fn" uri="http://java.sun.com/jsp/jstl/functions" %>

<%@attribute name="title" %>
<%@attribute name="css" %>
<%@attribute name="js" %>
<%@attribute name="localJs" %>

<head>
	<title>${title} - StarExec</title>
	<meta charset="utf-8" />
	<%-- This viewport meta tag should not be deleted. Allows website to render on phones. --%>
	<meta name="viewport" content="width=device-width, initial-scale=1" />
	<meta name="csrf-token" content="<%= CsrfUtil.getOrCreateToken(request) %>" />
	<meta name="csrf-header" content="X-CSRF-Token" />
	<%
		Integer userId = SessionUtil.getUserId(request);

		try {
			//try to use a cookie first so we don't always need to ask the database
			String
			defaultPageSize=String.valueOf(Users.getDefaultPageSize(userId));
			request.setAttribute("pagesize", defaultPageSize);
		} catch (Exception e) {
			//no user could be found
			request.setAttribute("pagesize", 10);
		}

		boolean debugMode = Users.isDeveloper(userId);
		request.setAttribute("debugMode", debugMode);
		boolean localJob = Boolean.TRUE.equals(request.getAttribute("isLocalJobPage"));
		request.setAttribute("assetQuery", localJob ? "" : "?v=" + Web.ASSET_VERSION);
	%>
	<c:forEach var="globalCssFile" items="${globalCssFiles}">
		<link rel="stylesheet" href="${starexecRoot}/css/${globalCssFile}.css${assetQuery}" />
	</c:forEach>
	<c:forEach var="cssFile" items="${css}">
		<link rel="stylesheet" href="${starexecRoot}/css/${fn:trim(cssFile)}.css${assetQuery}" />
	</c:forEach>
	<script>
		var starexecRoot="${starexecRoot}/";
		var defaultPageSize=${pagesize};
		var isLocalJobPage=${isLocalJobPage};
		var debugMode=${debugMode};
	</script>
	<c:forEach var="globalJsFile" items="${globalJsFiles}">
		<script type="text/javascript" src="${starexecRoot}/js/${globalJsFile}.js${assetQuery}"></script>
	</c:forEach>
	<c:forEach var="jsFile" items="${js}">
		<script type="text/javascript" src="${starexecRoot}/js/${fn:trim(jsFile)}.js${assetQuery}"></script>
	</c:forEach>
	<link rel="icon" type="image/svg+xml" href="${starexecRoot}/images/favicon.svg${assetQuery}">
	<link rel="icon" type="image/x-icon" sizes="any" href="${starexecRoot}/images/favicon.ico${assetQuery}">
</head>
