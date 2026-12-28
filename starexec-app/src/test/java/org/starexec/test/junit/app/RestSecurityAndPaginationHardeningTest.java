package org.starexec.test.junit.app;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.app.RESTHelpers;
import org.starexec.app.RESTServices;
import org.starexec.constants.R;
import org.starexec.data.database.Benchmarks;
import org.starexec.data.database.Communities;
import org.starexec.data.database.Jobs;
import org.starexec.data.database.Spaces;
import org.starexec.data.database.Users;
import org.starexec.data.database.Websites;
import org.starexec.data.security.BenchmarkSecurity;
import org.starexec.data.security.JobSecurity;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.Benchmark;
import org.starexec.data.to.JobSpace;
import org.starexec.data.to.Permission;
import org.starexec.data.to.Space;
import org.starexec.data.to.SolverStats;
import org.starexec.data.to.User;
import org.starexec.data.to.Website;
import org.starexec.data.to.enums.Primitive;
import org.starexec.exceptions.RESTException;
import org.starexec.util.SessionUtil;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

/**
 * Regression tests for RESTHelpers/RESTServices job-space parentId ownership,
 * community details authentication and user DTO minimization, benchmark metadata
 * owner DTO minimization, POST-only recompile CSRF protection, and DataTables sEcho echo.
 */
public class RestSecurityAndPaginationHardeningTest {

	private static User sensitiveUser(int id, String email) {
		User u = new User();
		u.setId(id);
		u.setFirstName("Alice");
		u.setLastName("Researcher");
		u.setInstitution("UM");
		u.setEmail(email);
		u.setPassword("$2a$12$redactedhash");
		u.setRole("user");
		u.setDiskQuota(10_000_000L);
		u.setDiskUsage(500_000L);
		u.setPairQuota(999);
		u.setSubscribedToReports(true);
		return u;
	}

	// ------------------------------------------------------------ JobSpace parentId ownership check

	@Test
	public void getJobSpacesJsonRejectsForeignParentIdAndNullParent() throws Exception {
		JobSpace foreign = new JobSpace();
		foreign.setId(500);
		foreign.setJobId(999);

		Method m = RESTHelpers.class.getDeclaredMethod("getJobSpacesJson", int.class, int.class, boolean.class);
		m.setAccessible(true);

		try (MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {
			spaces.when(() -> Spaces.getJobSpace(500)).thenReturn(foreign);
			spaces.when(() -> Spaces.getJobSpace(501)).thenReturn(null);

			String foreignJson = (String) m.invoke(null, 500, 100, false);
			String missingJson = (String) m.invoke(null, 501, 100, false);

			assertEquals("[]", foreignJson, "Foreign parentId must return empty list");
			assertEquals("[]", missingJson, "Unknown parentId must return empty list without NPE");
			spaces.verify(() -> Spaces.getSubSpacesForJob(anyInt(), eq(false)), never());
		}
	}

	// ------------------------------------------------------------ /communities/details/{id} auth & minimal DTO

	@Test
	public void getCommunityDetailsRejectsUnauthenticatedAndPublicUser() {
		HttpServletRequest req = mock(HttpServletRequest.class);
		try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
				MockedStatic<Communities> comms = Mockito.mockStatic(Communities.class);
				MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {
			sessionUtil.when(() -> SessionUtil.getUserId(req)).thenReturn(R.PUBLIC_USER_ID);
			assertThrows(RESTException.class, () -> new RESTServices().getCommunityDetails(2, req),
					"Public/anonymous caller must not access community member details");

			sessionUtil.when(() -> SessionUtil.getUserId(req)).thenReturn(-1);
			assertThrows(RESTException.class, () -> new RESTServices().getCommunityDetails(2, req),
					"Unauthenticated caller must not access community member details");

			spaces.verify(() -> Spaces.getUsers(anyInt()), never());
		}
	}

	@Test
	public void getCommunityDetailsMinimizesUserFieldsForAuthenticatedCaller() {
		HttpServletRequest req = mock(HttpServletRequest.class);
		Space community = new Space();
		community.setId(2);
		community.setName("SMT");
		community.setDescription("SMT community");
		User member = sensitiveUser(10, "member@example.invalid");
		User leader = sensitiveUser(11, "leader@example.invalid");

		try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
				MockedStatic<Communities> comms = Mockito.mockStatic(Communities.class);
				MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class);
				MockedStatic<Websites> websites = Mockito.mockStatic(Websites.class);
				MockedStatic<Users> users = Mockito.mockStatic(Users.class)) {
			sessionUtil.when(() -> SessionUtil.getUserId(req)).thenReturn(10);
			sessionUtil.when(() -> SessionUtil.getPermission(req, 2)).thenReturn(new Permission(true));
			comms.when(() -> Communities.getDetails(2)).thenReturn(community);
			spaces.when(() -> Spaces.getUsers(2)).thenReturn(List.of(member));
			spaces.when(() -> Spaces.getLeaders(2)).thenReturn(List.of(leader));
			websites.when(() -> Websites.getAllForJavascript(eq(2), any(Website.WebsiteType.class)))
					.thenReturn(Collections.emptyList());
			users.when(() -> Users.isMemberOfCommunity(10, 2)).thenReturn(true);

			String json = new RESTServices().getCommunityDetails(2, req);
			JsonObject root = JsonParser.parseString(json).getAsJsonObject();
			JsonArray usersArr = root.getAsJsonObject("space").getAsJsonArray("users");
			JsonArray leadersArr = root.getAsJsonArray("leaders");
			assertEquals(1, usersArr.size());
			assertEquals(1, leadersArr.size());

			JsonObject uObj = usersArr.get(0).getAsJsonObject();
			assertEquals(10, uObj.get("id").getAsInt());
			assertEquals("Alice", uObj.get("firstName").getAsString());
			assertEquals("Researcher", uObj.get("lastName").getAsString());
			assertEquals("UM", uObj.get("institution").getAsString());
			assertEquals("member@example.invalid", uObj.get("email").getAsString());
			assertTrue(uObj.has("isPublic"));

			for (String forbidden : List.of("password", "diskQuota", "diskUsage", "role", "pairQuota", "subscribedToReports")) {
				assertFalse(uObj.has(forbidden), "Community member DTO must not expose " + forbidden);
				assertFalse(leadersArr.get(0).getAsJsonObject().has(forbidden),
						"Community leader DTO must not expose " + forbidden);
			}
		}
	}

	// ------------------------------------------------------------ /benchmarks/{id}/metadata minimal owner DTO

	@Test
	public void getBenchmarkMetadataMinimizesOwnerObject() {
		HttpServletRequest req = mock(HttpServletRequest.class);
		Benchmark bench = new Benchmark();
		bench.setId(42);
		bench.setName("test.smt2");
		bench.setUserId(10);
		User owner = sensitiveUser(10, "private-owner@example.invalid");

		try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
				MockedStatic<BenchmarkSecurity> bSec = Mockito.mockStatic(BenchmarkSecurity.class);
				MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class);
				MockedStatic<Users> users = Mockito.mockStatic(Users.class)) {
			sessionUtil.when(() -> SessionUtil.getUserId(req)).thenReturn(R.PUBLIC_USER_ID);
			bSec.when(() -> BenchmarkSecurity.canUserSeeBenchmarkContents(42, R.PUBLIC_USER_ID))
					.thenReturn(new ValidatorStatusCode(true));
			benchmarks.when(() -> Benchmarks.get(42)).thenReturn(bench);
			benchmarks.when(() -> Benchmarks.getSortedAttributes(42)).thenReturn(new TreeMap<>());
			benchmarks.when(() -> Benchmarks.getBenchDependencies(42)).thenReturn(Collections.emptyList());
			benchmarks.when(() -> Benchmarks.getContents(bench, 100)).thenReturn(Optional.of("(check-sat)"));
			users.when(() -> Users.get(10)).thenReturn(owner);

			String json = new RESTServices().getBenchmarkMetadata(42, 100, req);
			JsonObject ownerObj = JsonParser.parseString(json).getAsJsonObject().getAsJsonObject("owner");
			assertNotNull(ownerObj);
			assertEquals(10, ownerObj.get("id").getAsInt());
			assertEquals("Alice", ownerObj.get("firstName").getAsString());
			assertEquals("Researcher", ownerObj.get("lastName").getAsString());
			assertEquals("UM", ownerObj.get("institution").getAsString());

			for (String forbidden : List.of("email", "password", "diskQuota", "diskUsage", "role", "pairQuota", "subscribedToReports")) {
				assertFalse(ownerObj.has(forbidden), "Benchmark metadata owner DTO must not expose " + forbidden);
			}
		}
	}

	// ------------------------------------------------------------ POST /recompile/{jobid} CSRF protection

	@Test
	public void recompileJobSpacesRequiresHttpPostNotGet() throws Exception {
		Method m = RESTServices.class.getMethod("recompileJobSpaces", int.class, HttpServletRequest.class);
		assertNotNull(m.getAnnotation(POST.class), "recompileJobSpaces must require @POST for CsrfFilter protection");
		assertNull(m.getAnnotation(GET.class), "recompileJobSpaces must not allow state-mutating @GET");
	}

	// ------------------------------------------------------------ RESTHelpers:450 sEcho echo

	@Test
	public void getJobStatsPaginatedEchoesClientSEcho() {
		HttpServletRequest req = mock(HttpServletRequest.class);
		when(req.getParameter("sEcho")).thenReturn("4");
		JobSpace space = new JobSpace();
		space.setId(12);
		space.setJobId(34);

		try (MockedStatic<SessionUtil> sessionUtil = Mockito.mockStatic(SessionUtil.class);
				MockedStatic<JobSecurity> jobSec = Mockito.mockStatic(JobSecurity.class);
				MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class);
				MockedStatic<Jobs> jobs = Mockito.mockStatic(Jobs.class)) {
			sessionUtil.when(() -> SessionUtil.getUserId(req)).thenReturn(7);
			jobSec.when(() -> JobSecurity.canUserSeeJobSpace(12, 7)).thenReturn(new ValidatorStatusCode(true));
			spaces.when(() -> Spaces.getJobSpace(12)).thenReturn(space);
			jobs.when(() -> Jobs.getAllJobStatsInJobSpaceHierarchyIncludeDeletedConfigs(
					eq(space), eq(1), any(), eq(false)))
					.thenReturn(Collections.<SolverStats>emptyList());

			String json = new RESTServices().getJobStatsPaginated(1, 12, false, true, false, req);
			JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
			assertEquals(4, obj.get("sEcho").getAsInt(),
					"getJobStatsPaginated must echo client sEcho=4 so DataTables does not drop draws >= 2");
		}
	}
}
