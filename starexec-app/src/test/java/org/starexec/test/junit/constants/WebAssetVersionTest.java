package org.starexec.test.junit.constants;

import org.junit.jupiter.api.Test;
import org.starexec.constants.Web;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebAssetVersionTest {
	@Test
	void assetVersionIsNonEmptyAndUrlSafe() {
		assertNotNull(Web.ASSET_VERSION);
		assertFalse(Web.ASSET_VERSION.isEmpty());
		assertTrue(Web.ASSET_VERSION.matches("[A-Za-z0-9._-]+"),
				"Expected URL-safe ASSET_VERSION, got: " + Web.ASSET_VERSION);
	}
}
