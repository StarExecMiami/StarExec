package org.starexec.test.junit.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.app.JobSpaceService;
import org.starexec.app.RESTServices;
import org.starexec.app.SessionFilter;
import org.starexec.constants.R;
import org.starexec.data.database.Benchmarks;
import org.starexec.data.database.Communities;
import org.starexec.data.database.Jobs;
import org.starexec.data.database.Permissions;
import org.starexec.data.database.Settings;
import org.starexec.data.database.Solvers;
import org.starexec.data.database.Spaces;
import org.starexec.data.database.Uploads;
import org.starexec.data.database.Users;
import org.starexec.data.security.GeneralSecurity;
import org.starexec.data.security.JobSecurity;
import org.starexec.data.security.UploadSecurity;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.Benchmark;
import org.starexec.data.to.BenchmarkUploadStatus;
import org.starexec.data.to.Configuration;
import org.starexec.data.to.DefaultSettings;
import org.starexec.data.to.DefaultSettings.SettingType;
import org.starexec.data.to.JobSpace;
import org.starexec.data.to.Permission;
import org.starexec.servlets.AddJobPairs;
import org.starexec.util.SessionUtil;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression tests for SessionFilter deleted-user bridge fail-closed handling,
 * AddJobPairs solver visibility enforcement, JobSecurity quick-job profile scoping,
 * UploadSecurity fail-closed handling, and JobSpaceService parentId job ownership.
 */
public class SecurityAuthzAndSessionHardeningTest {

	private static final class CountingChain implements FilterChain {
		int calls;

		@Override
		public void doFilter(ServletRequest request, ServletResponse response) {
			calls++;
		}
	}

	// ------------------------------------------------------------ SessionFilter bridge fail-closed

	@Test
	public void sessionFilterFailsClosedWhenContainerPrincipalUserMissingFromDatabase() throws Exception {
		HttpServletRequest req = mock(HttpServletRequest.class);
		HttpServletResponse res = mock(HttpServletResponse.class);
		HttpSession session = mock(HttpSession.class);
		CountingChain chain = new CountingChain();

		when(req.getContextPath()).thenReturn("/starexec");
		when(req.getRequestURI()).thenReturn("/starexec/services/spaces/1/users");
		when(req.getServletPath()).thenReturn("/services/spaces/1/users");
		when(req.getPathInfo()).thenReturn(null);
		when(req.getMethod()).thenReturn("GET");
		when(req.getSession(false)).thenReturn(session);
		when(req.getSession()).thenReturn(session);
		when(req.getRemoteUser()).thenReturn("deleted@example.invalid");
		when(session.getAttribute(SessionUtil.USER)).thenReturn(null);

		try (MockedStatic<Users> users = Mockito.mockStatic(Users.class)) {
			users.when(() -> Users.get("deleted@example.invalid")).thenReturn(null);

			new SessionFilter().doFilter(req, res, chain);

			assertEquals(0, chain.calls, "Deleted container-authenticated user must not reach filter chain");
			verify(session).invalidate();
			verify(req).logout();
			verify(res).sendError(eq(HttpServletResponse.SC_UNAUTHORIZED), anyString());
		}
	}

	// ------------------------------------------------------------ UploadSecurity fail-closed

	@Test
	public void uploadSecurityFailsClosedWhenUploadStatusIsNull() {
		try (MockedStatic<GeneralSecurity> sec = Mockito.mockStatic(GeneralSecurity.class);
				MockedStatic<Uploads> uploads = Mockito.mockStatic(Uploads.class)) {
			sec.when(() -> GeneralSecurity.hasAdminReadPrivileges(42)).thenReturn(false);
			uploads.when(() -> Uploads.getUploadStatusForInvalidBenchmarkId(999)).thenReturn(null);

			ValidatorStatusCode result = UploadSecurity.canViewUnvalidatedBenchmarkOutput(42, 999);
			assertFalse(result.isSuccess(), "Missing upload status must fail closed for non-admin caller");
		}
	}

	@Test
	public void uploadSecurityAllowsOwnerAndAdminAndDeniesOtherUser() {
		BenchmarkUploadStatus status = new BenchmarkUploadStatus();
		status.setUserId(42);

		try (MockedStatic<GeneralSecurity> sec = Mockito.mockStatic(GeneralSecurity.class);
				MockedStatic<Uploads> uploads = Mockito.mockStatic(Uploads.class)) {
			sec.when(() -> GeneralSecurity.hasAdminReadPrivileges(42)).thenReturn(false);
			sec.when(() -> GeneralSecurity.hasAdminReadPrivileges(77)).thenReturn(false);
			sec.when(() -> GeneralSecurity.hasAdminReadPrivileges(1)).thenReturn(true);
			uploads.when(() -> Uploads.getUploadStatusForInvalidBenchmarkId(55)).thenReturn(status);

			assertTrue(UploadSecurity.canViewUnvalidatedBenchmarkOutput(42, 55).isSuccess());
			assertFalse(UploadSecurity.canViewUnvalidatedBenchmarkOutput(77, 55).isSuccess());
			assertTrue(UploadSecurity.canViewUnvalidatedBenchmarkOutput(1, 55).isSuccess());
		}
	}

	// ------------------------------------------------------------ JobSpaceService parentId ownership

	@Test
	public void jobSpaceServiceRejectsParentIdBelongingToDifferentJob() {
		JobSpace foreignSpace = new JobSpace();
		foreignSpace.setId(500);
		foreignSpace.setJobId(999); // Different job than authorized jobId=100

		try (MockedStatic<JobSecurity> jobSec = Mockito.mockStatic(JobSecurity.class);
				MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {
			jobSec.when(() -> JobSecurity.canUserSeeJob(100, 7)).thenReturn(new ValidatorStatusCode(true));
			spaces.when(() -> Spaces.getJobSpace(500)).thenReturn(foreignSpace);

			Response resp = new JobSpaceService().getJobSpaces(500, 100, false, 7);
			assertEquals(Response.Status.NOT_FOUND.getStatusCode(), resp.getStatus(),
					"Foreign parentId must be rejected with 404");
			spaces.verify(() -> Spaces.getSubSpacesForJob(anyInt(), eq(false)), never());
		}
	}

	@Test
	public void jobSpaceServiceRejectsUnknownParentIdWithoutNpe() {
		try (MockedStatic<JobSecurity> jobSec = Mockito.mockStatic(JobSecurity.class);
				MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {
			jobSec.when(() -> JobSecurity.canUserSeeJob(100, 7)).thenReturn(new ValidatorStatusCode(true));
			spaces.when(() -> Spaces.getJobSpace(501)).thenReturn(null);

			Response resp = new JobSpaceService().getJobSpaces(501, 100, false, 7);
			assertEquals(Response.Status.NOT_FOUND.getStatusCode(), resp.getStatus());
			spaces.verify(() -> Spaces.getSubSpacesForJob(anyInt(), eq(false)), never());
		}
	}

	@Test
	public void jobSpaceServiceAllowsParentIdMatchingAuthorizedJob() {
		JobSpace ownedSpace = new JobSpace();
		ownedSpace.setId(502);
		ownedSpace.setJobId(100);
		JobSpace child = new JobSpace();
		child.setId(503);
		child.setJobId(100);
		child.setName("child");

		try (MockedStatic<JobSecurity> jobSec = Mockito.mockStatic(JobSecurity.class);
				MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {
			jobSec.when(() -> JobSecurity.canUserSeeJob(100, 7)).thenReturn(new ValidatorStatusCode(true));
			spaces.when(() -> Spaces.getJobSpace(502)).thenReturn(ownedSpace);
			spaces.when(() -> Spaces.getSubSpacesForJob(502, false)).thenReturn(List.of(child));

			Response resp = new JobSpaceService().getJobSpaces(502, 100, false, 7);
			assertEquals(Response.Status.OK.getStatusCode(), resp.getStatus());
			assertTrue(resp.getEntity().toString().contains("child"));
		}
	}

	// ------------------------------------------------------------ JobSecurity quick-job profile IDOR

	private static DefaultSettings profile(int id, SettingType type, int primId, List<Integer> benchIds) {
		DefaultSettings ds = mock(DefaultSettings.class);
		when(ds.getId()).thenReturn(id);
		when(ds.getType()).thenReturn(type);
		when(ds.getPrimId()).thenReturn(primId);
		when(ds.getBenchIds()).thenReturn(benchIds);
		return ds;
	}

	@Test
	public void quickJobRejectsOtherCommunityProfileAndOtherUserProfile() throws Exception {
		Permission addJobPerm = new Permission(true);
		DefaultSettings targetCommunityDefault = profile(10, SettingType.COMMUNITY, 2, List.of(100));
		DefaultSettings foreignCommunityProfile = profile(20, SettingType.COMMUNITY, 9, List.of(200));
		DefaultSettings foreignUserProfile = profile(30, SettingType.USER, 99, List.of(300));

		Benchmark bench = new Benchmark();
		bench.setId(200);

		try (MockedStatic<Permissions> perms = Mockito.mockStatic(Permissions.class);
				MockedStatic<Settings> settings = Mockito.mockStatic(Settings.class);
				MockedStatic<Communities> comms = Mockito.mockStatic(Communities.class);
				MockedStatic<Benchmarks> benches = Mockito.mockStatic(Benchmarks.class)) {
			perms.when(() -> Permissions.get(7, 50)).thenReturn(addJobPerm);
			perms.when(() -> Permissions.canUserSeeBench(anyInt(), eq(7))).thenReturn(true);
			comms.when(() -> Communities.getDefaultSettings(50)).thenReturn(targetCommunityDefault);
			settings.when(() -> Settings.getProfileById(20)).thenReturn(foreignCommunityProfile);
			settings.when(() -> Settings.getProfileById(30)).thenReturn(foreignUserProfile);
			benches.when(() -> Benchmarks.get(anyInt())).thenReturn(bench);

			assertFalse(JobSecurity.canCreateQuickJobWithCommunityDefaults(7, 50, 20).isSuccess(),
					"Must reject another community's settings profile");
			assertFalse(JobSecurity.canCreateQuickJobWithCommunityDefaults(7, 50, 30).isSuccess(),
					"Must reject another user's settings profile");
		}
	}

	@Test
	public void quickJobRejectsInvisibleBenchmarkAndAllowsValidCommunityOrOwnProfile() throws Exception {
		Permission addJobPerm = new Permission(true);
		DefaultSettings targetCommunityDefault = profile(10, SettingType.COMMUNITY, 2, List.of(100));
		DefaultSettings ownUserProfile = profile(31, SettingType.USER, 7, List.of(101));

		Benchmark b100 = new Benchmark();
		b100.setId(100);
		Benchmark b101 = new Benchmark();
		b101.setId(101);

		try (MockedStatic<Permissions> perms = Mockito.mockStatic(Permissions.class);
				MockedStatic<Settings> settings = Mockito.mockStatic(Settings.class);
				MockedStatic<Communities> comms = Mockito.mockStatic(Communities.class);
				MockedStatic<Benchmarks> benches = Mockito.mockStatic(Benchmarks.class)) {
			perms.when(() -> Permissions.get(7, 50)).thenReturn(addJobPerm);
			comms.when(() -> Communities.getDefaultSettings(50)).thenReturn(targetCommunityDefault);
			settings.when(() -> Settings.getProfileById(10)).thenReturn(targetCommunityDefault);
			settings.when(() -> Settings.getProfileById(31)).thenReturn(ownUserProfile);
			benches.when(() -> Benchmarks.get(100)).thenReturn(b100);
			benches.when(() -> Benchmarks.get(101)).thenReturn(b101);

			perms.when(() -> Permissions.canUserSeeBench(100, 7)).thenReturn(false);
			assertFalse(JobSecurity.canCreateQuickJobWithCommunityDefaults(7, 50, 10).isSuccess(),
					"Must reject profile referencing benchmark caller cannot see");

			perms.when(() -> Permissions.canUserSeeBench(100, 7)).thenReturn(true);
			perms.when(() -> Permissions.canUserSeeBench(101, 7)).thenReturn(true);
			assertTrue(JobSecurity.canCreateQuickJobWithCommunityDefaults(7, 50, 10).isSuccess(),
					"Must allow matching community default profile");
			assertTrue(JobSecurity.canCreateQuickJobWithCommunityDefaults(7, 50, 31).isSuccess(),
					"Must allow caller's own USER profile");
		}
	}

	// ------------------------------------------------------------ AddJobPairs solver IDOR

	@Test
	public void addJobPairsRejectsUnauthorizedSolverConfigBeforeMutatingJob() throws Exception {
		HttpServletRequest req = mock(HttpServletRequest.class);
		HttpServletResponse res = mock(HttpServletResponse.class);

		when(req.getParameter("jobId")).thenReturn("100");
		when(req.getParameterValues("addToAll")).thenReturn(new String[] { "900" });
		when(req.getParameterValues("addToPaired")).thenReturn(null);
		when(req.getParameterValues("configs")).thenReturn(new String[] { "9001" });

		Configuration secretConfig = new Configuration();
		secretConfig.setId(9001);
		secretConfig.setSolverId(900);

		try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
				MockedStatic<Users> users = Mockito.mockStatic(Users.class);
				MockedStatic<Jobs> jobs = Mockito.mockStatic(Jobs.class);
				MockedStatic<JobSecurity> jobSec = Mockito.mockStatic(JobSecurity.class);
				MockedStatic<Solvers> solvers = Mockito.mockStatic(Solvers.class);
				MockedStatic<Permissions> perms = Mockito.mockStatic(Permissions.class);
				var restConstruction = Mockito.mockConstruction(RESTServices.class, (mockRest, ctx) ->
						when(mockRest.getNumberOfPairsToBeAddedAndDeleted(any()))
								.thenReturn("{\"pairsToBeAdded\":1,\"pairsToBeDeleted\":0,\"remainingQuota\":100}"))) {
			sessionUtil.when(() -> SessionUtil.getUserId(req)).thenReturn(7);
			users.when(() -> Users.isDiskQuotaExceeded(7)).thenReturn(false);
			jobs.when(() -> Jobs.isJobPaused(100)).thenReturn(true);
			jobs.when(() -> Jobs.isReadOnly(100)).thenReturn(false);
			jobSec.when(() -> JobSecurity.canUserAddJobPairs(100, 7)).thenReturn(new ValidatorStatusCode(true));
			solvers.when(() -> Solvers.getConfigIdSetByJob(100)).thenReturn(Collections.singleton(5001));
			solvers.when(() -> Solvers.getConfiguration(9001)).thenReturn(secretConfig);
			perms.when(() -> Permissions.canUserSeeSolver(900, 7)).thenReturn(false);

			AddJobPairs servlet = new AddJobPairs();
			Method doPost = AddJobPairs.class.getDeclaredMethod("doPost", HttpServletRequest.class, HttpServletResponse.class);
			doPost.setAccessible(true);
			doPost.invoke(servlet, req, res);

			verify(res).sendError(eq(HttpServletResponse.SC_FORBIDDEN), anyString());
			jobs.verify(() -> Jobs.deleteJobPairsWithConfigurationsFromJob(anyInt(), anySet()), never());
			jobs.verify(() -> Jobs.addJobPairsFromConfigIdsForAllBenchmarks(anyInt(), anySet()), never());
			jobs.verify(() -> Jobs.addJobPairsFromConfigIdsForPairedBenchmarks(anyInt(), anySet()), never());
		}
	}
}
