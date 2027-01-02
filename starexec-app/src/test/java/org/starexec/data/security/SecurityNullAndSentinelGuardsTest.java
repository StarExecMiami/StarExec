package org.starexec.data.security;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.constants.R.DefaultSettingAttribute;
import org.starexec.data.database.Permissions;
import org.starexec.data.database.Settings;
import org.starexec.data.database.Uploads;
import org.starexec.data.database.Users;
import org.starexec.data.to.DefaultSettings;
import org.starexec.data.to.DefaultSettings.SettingType;
import org.starexec.data.to.Permission;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers null-safe upload status lookups and the documented -1 "no processor" sentinel in
 * settings validation.
 */
public class SecurityNullAndSentinelGuardsTest {

	@Test
	public void spaceXmlStatusLookupReturnsFalseWhenStatusDoesNotExist() {
		try (MockedStatic<GeneralSecurity> general = Mockito.mockStatic(GeneralSecurity.class);
			 MockedStatic<Uploads> uploads = Mockito.mockStatic(Uploads.class)) {
			general.when(() -> GeneralSecurity.hasAdminReadPrivileges(7)).thenReturn(false);
			uploads.when(() -> Uploads.getSpaceXMLStatus(999999)).thenReturn(null);

			assertFalse(SpaceSecurity.canUserSeeSpaceXMLStatus(999999, 7));
		}
	}

	@Test
	public void settingsUpdateAcceptsMinusOneAsClearSentinel() throws Exception {
		DefaultSettings ownedProfile = Mockito.mock(DefaultSettings.class);
		Mockito.when(ownedProfile.getType()).thenReturn(SettingType.USER);
		Mockito.when(ownedProfile.getPrimId()).thenReturn(7);

		try (MockedStatic<Settings> settings = Mockito.mockStatic(Settings.class);
			 MockedStatic<GeneralSecurity> general = Mockito.mockStatic(GeneralSecurity.class);
			 MockedStatic<Users> users = Mockito.mockStatic(Users.class);
			 MockedStatic<Permissions> perms = Mockito.mockStatic(Permissions.class)) {
			settings.when(() -> Settings.getProfileById(42)).thenReturn(ownedProfile);
			general.when(() -> GeneralSecurity.hasAdminWritePrivileges(7)).thenReturn(false);
			users.when(() -> Users.isPublicUser(7)).thenReturn(false);

			for (DefaultSettingAttribute attribute : new DefaultSettingAttribute[] {
					DefaultSettingAttribute.PostProcess,
					DefaultSettingAttribute.BenchProcess,
					DefaultSettingAttribute.PreProcess,
					DefaultSettingAttribute.defaultsolver
			}) {
				assertTrue(
						SettingSecurity.canUpdateSettings(42, attribute, "-1", 7).isSuccess(),
						"-1 must clear the selection for " + attribute
				);
			}
		}
	}

	@Test
	public void settingsUpdateRejectsMinusOneSentinelForUnauthorizedUser() throws Exception {
		DefaultSettings ownedByAnotherUser = Mockito.mock(DefaultSettings.class);
		Mockito.when(ownedByAnotherUser.getType()).thenReturn(SettingType.USER);
		Mockito.when(ownedByAnotherUser.getPrimId()).thenReturn(8);

		DefaultSettings communityProfile = Mockito.mock(DefaultSettings.class);
		Mockito.when(communityProfile.getType()).thenReturn(SettingType.COMMUNITY);
		Mockito.when(communityProfile.getPrimId()).thenReturn(99);

		try (MockedStatic<Settings> settings = Mockito.mockStatic(Settings.class);
			 MockedStatic<GeneralSecurity> general = Mockito.mockStatic(GeneralSecurity.class);
			 MockedStatic<Users> users = Mockito.mockStatic(Users.class);
			 MockedStatic<Permissions> perms = Mockito.mockStatic(Permissions.class)) {
			general.when(() -> GeneralSecurity.hasAdminWritePrivileges(7)).thenReturn(false);
			users.when(() -> Users.isPublicUser(7)).thenReturn(false);

			settings.when(() -> Settings.getProfileById(42)).thenReturn(ownedByAnotherUser);
			for (DefaultSettingAttribute attribute : new DefaultSettingAttribute[] {
					DefaultSettingAttribute.PostProcess,
					DefaultSettingAttribute.BenchProcess,
					DefaultSettingAttribute.PreProcess,
					DefaultSettingAttribute.defaultsolver
			}) {
				assertFalse(
						SettingSecurity.canUpdateSettings(42, attribute, "-1", 7).isSuccess(),
						"non-owner must not clear the selection for " + attribute
				);
			}

			settings.when(() -> Settings.getProfileById(43)).thenReturn(communityProfile);
			perms.when(() -> Permissions.get(7, 99)).thenReturn(new Permission(false));
			assertFalse(SettingSecurity.canUpdateSettings(43, DefaultSettingAttribute.PostProcess, "-1", 7)
					.isSuccess());
			assertFalse(SettingSecurity.canUpdateSettings(43, DefaultSettingAttribute.defaultsolver, "-1", 7)
					.isSuccess());
		}
	}

	@Test
	public void settingsUpdateStillRejectsOtherNegativeOrNonIntegerProcessorIds() throws Exception {
		assertFalse(SettingSecurity.canUpdateSettings(42, DefaultSettingAttribute.PostProcess, "-2", 7).isSuccess());
		assertFalse(SettingSecurity.canUpdateSettings(42, DefaultSettingAttribute.PostProcess, "0", 7).isSuccess());
		assertFalse(SettingSecurity.canUpdateSettings(42, DefaultSettingAttribute.PostProcess, "not-a-number", 7)
				.isSuccess());
		assertFalse(SettingSecurity.canUpdateSettings(42, DefaultSettingAttribute.PostProcess, null, 7).isSuccess());
		assertFalse(SettingSecurity.canUpdateSettings(42, DefaultSettingAttribute.defaultsolver, "-2", 7).isSuccess());
		assertFalse(SettingSecurity.canUpdateSettings(42, DefaultSettingAttribute.defaultsolver, "0", 7).isSuccess());
		assertFalse(SettingSecurity.canUpdateSettings(42, DefaultSettingAttribute.defaultsolver, "not-a-number", 7)
				.isSuccess());
	}

	@Test
	public void settingsUpdateRejectsNegativeDefaultBenchmarkAndSolverIds() throws Exception {
		assertFalse(SettingSecurity.canUpdateSettings(42, DefaultSettingAttribute.defaultbenchmark, "-1", 7)
				.isSuccess());
		assertFalse(SettingSecurity.canUpdateSettings(42, DefaultSettingAttribute.defaultbenchmark, "-5", 7)
				.isSuccess());
	}
}
