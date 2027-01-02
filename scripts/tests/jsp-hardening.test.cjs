const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const REPO_ROOT = path.resolve(__dirname, '..', '..');

function readWeb(relPath) {
  return fs.readFileSync(
    path.join(REPO_ROOT, 'starexec-app/src/main/webapp', relPath),
    'utf8'
  );
}

test('spaces.jsp escapes the stored page title before passing it to the template', () => {
  const jsp = readWeb('secure/explore/spaces.jsp');
  assert.ok(jsp.includes('<%@taglib prefix="fn" uri="http://java.sun.com/jsp/jstl/functions" %>'));
  assert.ok(jsp.includes('<star:template title="${fn:escapeXml(pageTitle)}"'));
  assert.ok(!jsp.includes('<star:template title="${pageTitle}"'));
});

test('solverComparison.jsp scopes config lookups to the job, checks solver visibility, and returns 404', () => {
  const jsp = readWeb('secure/details/solverComparison.jsp');
  assert.ok(jsp.includes('Solvers.getConfigIdSetByJob(space.getJobId())'));
  assert.ok(jsp.includes('!jobConfigIds.contains(configId) || !jobConfigIds.contains(configId2)'));
  assert.ok(jsp.includes('Permissions.canUserSeeSolver(solver.getId(), userId)'));
  assert.ok(jsp.includes('Permissions.canUserSeeSolver(solver2.getId(), userId)'));
  assert.ok(jsp.includes('solver == null || solver2 == null'));
  assert.ok(jsp.includes('HttpServletResponse.SC_NOT_FOUND'));
  assert.doesNotMatch(jsp, /sendError\s*\([^;]*e\.getMessage\(\)/);
  assert.ok(jsp.includes('StarLogger.getLogger(getClass())'));
});

test('jobPairs.jsp rejects malformed job ids with 400 and never exposes a stack trace', () => {
  const jsp = readWeb('secure/add/jobPairs.jsp');
  assert.ok(jsp.includes('catch (NumberFormatException nfe)'));
  assert.ok(jsp.includes('HttpServletResponse.SC_BAD_REQUEST'));
  assert.ok(!jsp.includes('Util.getStackTrace(e)'));
  assert.ok(!jsp.includes('e.getMessage()'));
  assert.ok(jsp.includes('Reference ID:'));
});

test('to_community.jsp returns immediately after redirecting an existing member', () => {
  const jsp = readWeb('secure/add/to_community.jsp');
  assert.match(
    jsp,
    /sendRedirect\([\s\S]*?secure\/explore\/communities\.jsp\?result=alreadyMember[\s\S]*?\);\s*return;\s*\}/
  );
});

test('assocCommunity.jsp returns 404 for missing queues and logs generic server errors', () => {
  const jsp = readWeb('secure/admin/assocCommunity.jsp');
  assert.ok(jsp.includes('if (q == null)'));
  assert.ok(jsp.includes('HttpServletResponse.SC_NOT_FOUND'));
  assert.ok(!jsp.includes('e.getMessage()'));
  assert.ok(jsp.includes('log.error('));
  assert.ok(jsp.includes('Reference ID:'));
});

test('configuration.jsp null-checks configuration and solver before dereferencing them', () => {
  const jsp = readWeb('secure/edit/configuration.jsp');
  const conNullCheck = jsp.indexOf('if (con == null)');
  const conDeref = jsp.indexOf('con.getSolverId()');
  assert.ok(conNullCheck > 0 && conDeref > conNullCheck);
  assert.ok(jsp.includes('solver == null || solver.getUserId() != userId'));
  assert.ok(jsp.includes('HttpServletResponse.SC_NOT_FOUND'));
});

test('account.jsp and community.jsp rely on Websites.getAllForHTML escaping without double escaping', () => {
  const account = readWeb('secure/edit/account.jsp');
  assert.ok(account.includes('Websites.getAllForHTML'));
  assert.ok(account.includes('href="${s.url}"'));
  assert.ok(account.includes('${s.name}'));
  assert.ok(!account.includes('fn:escapeXml(s.url)'));
  assert.ok(!account.includes('fn:escapeXml(s.name)'));

  const community = readWeb('secure/edit/community.jsp');
  assert.ok(community.includes('Websites.getAllForHTML'));
  assert.ok(community.includes('href="${site.url}"'));
  assert.ok(community.includes('${site.name}'));
  assert.ok(!community.includes('fn:escapeXml(site.url)'));
  assert.ok(!community.includes('fn:escapeXml(site.name)'));
});

test('job page admin flag is provided by JspHelpers and consumed by job.jsp', () => {
  const helper = fs.readFileSync(
    path.join(REPO_ROOT, 'starexec-app/src/main/java/org/starexec/util/JspHelpers.java'),
    'utf8'
  );
  assert.ok(helper.includes(
    'request.setAttribute("isAdmin", GeneralSecurity.hasAdminWritePrivileges(SessionUtil.getUserId(request)));'
  ));
  const job = readWeb('secure/details/job.jsp');
  assert.ok(job.includes('or isAdmin'));
  assert.ok(job.includes('<c:if test="${isAdmin}">'));
  assert.doesNotMatch(job, /sendError\s*\([^;]*e\.getMessage\(\)/);
});

test('benchmarks.jsp radio labels are associated with their inputs', () => {
  const jsp = readWeb('secure/add/benchmarks.jsp');
  assert.ok(jsp.includes('<label for="linked">yes</label>'));
  assert.ok(jsp.includes('<label for="notLinked">no</label>'));
});

test('pair.jsp uses HTTPS for TPTP submission endpoints and generic error responses', () => {
  const jsp = readWeb('secure/details/pair.jsp');
  assert.ok(jsp.includes('form.action = "https://tptp.org/idv/idv"'));
  assert.ok(jsp.includes('form.action = "https://www.tptp.org/cgi-bin/SystemOnTPTPFormReply"'));
  assert.ok(!/form\.action\s*=\s*["']http:\/\//.test(jsp));
  assert.doesNotMatch(jsp, /sendError\s*\([^;]*e\.getMessage\(\)/);
});
