package org.starexec.data.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.data.database.Communities;
import org.starexec.data.database.Permissions;
import org.starexec.data.database.Spaces;
import org.starexec.data.to.Permission;
import org.starexec.data.to.Space;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * Verifies space rename guards enforce {@code Validator.isValidSpaceName}
 * across both admin and leader branches of {@code SpaceSecurity#canUpdateSettings}
 * and {@code SpaceSecurity#canUpdateProperties}.
 */
public class SpaceSecurityNameValidationTest {

	private static Space space(int id, String name) {
		Space s = new Space();
		s.setId(id);
		s.setName(name);
		return s;
	}

	private static Permission leaderPermission() {
		Permission p = new Permission(true);
		p.setLeader(true);
		return p;
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"../../outside",
		"../sibling",
		"sub/dir",
		"sub\\dir",
		"..",
		".",
		"",
		"bad\u0000name",
		"bad\nname",
		"bad\rname",
		"trailing\n"
	})
	public void canUpdateSettingsRejectsTraversalAndInvalidSpaceNamesForLeaderAndAdmin(String badName) {
		try (MockedStatic<GeneralSecurity> general = Mockito.mockStatic(GeneralSecurity.class);
			 MockedStatic<Permissions> perms = Mockito.mockStatic(Permissions.class);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {

			spaces.when(() -> Spaces.get(42)).thenReturn(space(42, "ExistingSpace"));
			spaces.when(() -> Spaces.getParentSpace(42)).thenReturn(1);
			spaces.when(() -> Spaces.notUniquePrimitiveName(anyString(), anyInt())).thenReturn(false);

			// Leader branch
			general.when(() -> GeneralSecurity.hasAdminWritePrivileges(7)).thenReturn(false);
			perms.when(() -> Permissions.get(7, 42)).thenReturn(leaderPermission());
			ValidatorStatusCode leaderRes = SpaceSecurity.canUpdateSettings(42, "name", badName, 7);
			assertFalse(leaderRes.isSuccess(), "leader rename must reject invalid space name: " + badName);
			assertTrue(leaderRes.getMessage().contains("valid format"), "unexpected leader rejection reason: " + leaderRes.getMessage());

			// Admin branch
			general.when(() -> GeneralSecurity.hasAdminWritePrivileges(1)).thenReturn(true);
			ValidatorStatusCode adminRes = SpaceSecurity.canUpdateSettings(42, "name", badName, 1);
			assertFalse(adminRes.isSuccess(), "admin rename must reject invalid space name: " + badName);
			assertTrue(adminRes.getMessage().contains("valid format"), "unexpected admin rejection reason: " + adminRes.getMessage());
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"../../outside",
		"../sibling",
		"sub/dir",
		"sub\\dir",
		"..",
		".",
		"",
		"bad\u0000name"
	})
	public void canUpdatePropertiesRejectsTraversalAndInvalidSpaceNamesForLeaderAndAdmin(String badName) {
		try (MockedStatic<GeneralSecurity> general = Mockito.mockStatic(GeneralSecurity.class);
			 MockedStatic<Permissions> perms = Mockito.mockStatic(Permissions.class);
			 MockedStatic<Communities> comms = Mockito.mockStatic(Communities.class);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {

			comms.when(() -> Communities.isCommunity(42)).thenReturn(false);
			spaces.when(() -> Spaces.get(42)).thenReturn(space(42, "ExistingSpace"));
			spaces.when(() -> Spaces.getParentSpace(42)).thenReturn(1);
			spaces.when(() -> Spaces.notUniquePrimitiveName(anyString(), anyInt())).thenReturn(false);

			// Leader branch
			general.when(() -> GeneralSecurity.hasAdminWritePrivileges(7)).thenReturn(false);
			perms.when(() -> Permissions.get(7, 42)).thenReturn(leaderPermission());
			ValidatorStatusCode leaderRes = SpaceSecurity.canUpdateProperties(42, 7, badName, false);
			assertFalse(leaderRes.isSuccess(), "leader property update must reject invalid space name: " + badName);
			assertTrue(leaderRes.getMessage().contains("valid format"), "unexpected leader rejection reason: " + leaderRes.getMessage());

			// Admin branch
			general.when(() -> GeneralSecurity.hasAdminWritePrivileges(1)).thenReturn(true);
			ValidatorStatusCode adminRes = SpaceSecurity.canUpdateProperties(42, 1, badName, false);
			assertFalse(adminRes.isSuccess(), "admin property update must reject invalid space name: " + badName);
			assertTrue(adminRes.getMessage().contains("valid format"), "unexpected admin rejection reason: " + adminRes.getMessage());
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"SMT-COMP 2026", "QF_LIA+1.0", "Bench_Set-v2, test"})
	public void validSpaceNamesRemainAccepted(String validName) {
		try (MockedStatic<GeneralSecurity> general = Mockito.mockStatic(GeneralSecurity.class);
			 MockedStatic<Permissions> perms = Mockito.mockStatic(Permissions.class);
			 MockedStatic<Communities> comms = Mockito.mockStatic(Communities.class);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {

			comms.when(() -> Communities.isCommunity(42)).thenReturn(false);
			spaces.when(() -> Spaces.get(42)).thenReturn(space(42, "ExistingSpace"));
			spaces.when(() -> Spaces.getParentSpace(42)).thenReturn(1);
			spaces.when(() -> Spaces.notUniquePrimitiveName(validName, 1)).thenReturn(false);

			general.when(() -> GeneralSecurity.hasAdminWritePrivileges(7)).thenReturn(false);
			perms.when(() -> Permissions.get(7, 42)).thenReturn(leaderPermission());

			assertTrue(SpaceSecurity.canUpdateSettings(42, "name", validName, 7).isSuccess());
			assertTrue(SpaceSecurity.canUpdateProperties(42, 7, validName, false).isSuccess());

			general.when(() -> GeneralSecurity.hasAdminWritePrivileges(1)).thenReturn(true);
			assertTrue(SpaceSecurity.canUpdateSettings(42, "name", validName, 1).isSuccess());
			assertTrue(SpaceSecurity.canUpdateProperties(42, 1, validName, false).isSuccess());
		}
	}

	@Test
	public void nullSpaceNameIsRejectedSafely() {
		try (MockedStatic<GeneralSecurity> general = Mockito.mockStatic(GeneralSecurity.class);
			 MockedStatic<Permissions> perms = Mockito.mockStatic(Permissions.class);
			 MockedStatic<Communities> comms = Mockito.mockStatic(Communities.class);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {

			comms.when(() -> Communities.isCommunity(42)).thenReturn(false);
			spaces.when(() -> Spaces.get(42)).thenReturn(space(42, "ExistingSpace"));
			general.when(() -> GeneralSecurity.hasAdminWritePrivileges(1)).thenReturn(true);
			perms.when(() -> Permissions.get(1, 42)).thenReturn(leaderPermission());

			assertFalse(SpaceSecurity.canUpdateSettings(42, "name", null, 1).isSuccess());
			assertFalse(SpaceSecurity.canUpdateProperties(42, 1, null, false).isSuccess());
		}
	}

	@Test
	public void canUpdateSettingsRejectsDuplicateSiblingNameInParentSpace() {
		try (MockedStatic<GeneralSecurity> general = Mockito.mockStatic(GeneralSecurity.class);
			 MockedStatic<Permissions> perms = Mockito.mockStatic(Permissions.class);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {

			spaces.when(() -> Spaces.get(42)).thenReturn(space(42, "ExistingSpace"));
			spaces.when(() -> Spaces.getParentSpace(42)).thenReturn(1);
			spaces.when(() -> Spaces.notUniquePrimitiveName("DuplicateSibling", 1)).thenReturn(true);
			general.when(() -> GeneralSecurity.hasAdminWritePrivileges(7)).thenReturn(false);
			perms.when(() -> Permissions.get(7, 42)).thenReturn(leaderPermission());

			ValidatorStatusCode res = SpaceSecurity.canUpdateSettings(42, "name", "DuplicateSibling", 7);
			assertFalse(res.isSuccess());
			assertTrue(res.getMessage().contains("unique"), "expected uniqueness failure, got: " + res.getMessage());
		}
	}
}
