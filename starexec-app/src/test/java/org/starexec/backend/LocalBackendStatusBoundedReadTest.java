package org.starexec.backend;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@code LocalBackend#isJobReportedComplete} reads {@code status.json}
 * through {@link SafeArtifactFiles#readBoundedUtf8} (refusing symbolic links, non-regular
 * files, and payloads exceeding {@link SafeArtifactFiles#MAX_STATUS_JSON_BYTES}).
 */
public class LocalBackendStatusBoundedReadTest {

	private static boolean invokeIsJobReportedComplete(Path outputDir) throws Exception {
		LocalBackend backend = new LocalBackend();
		Class<?> localJobClass = Class.forName("org.starexec.backend.LocalBackend$LocalJob");
		Constructor<?> ctor = localJobClass.getDeclaredConstructor(
				int.class, int.class, String.class, String.class, String.class);
		ctor.setAccessible(true);
		Object job = ctor.newInstance(
				1,
				42,
				outputDir.resolve("job.sh").toString(),
				outputDir.toString(),
				outputDir.resolve("job.log").toString());

		Method method = LocalBackend.class.getDeclaredMethod("isJobReportedComplete", localJobClass);
		method.setAccessible(true);
		return (Boolean) method.invoke(backend, job);
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	public void refusesSymbolicLinkStatusFile(@TempDir Path tempDir) throws Exception {
		Path outputDir = Files.createDirectory(tempDir.resolve("out"));
		Path externalTarget = tempDir.resolve("external-status.json");
		Files.writeString(externalTarget, "{\"status\":7}", StandardCharsets.UTF_8);
		Files.createSymbolicLink(outputDir.resolve("status.json"), externalTarget);

		assertFalse(
				invokeIsJobReportedComplete(outputDir),
				"symbolic link status.json must be refused rather than followed");
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	public void refusesOversizedStatusFile(@TempDir Path tempDir) throws Exception {
		Path outputDir = Files.createDirectory(tempDir.resolve("out"));
		int paddingSize = (int) SafeArtifactFiles.MAX_STATUS_JSON_BYTES + 1024;
		String oversized = "{\"status\":7,\"pad\":\"" + "x".repeat(paddingSize) + "\"}";
		Files.writeString(outputDir.resolve("status.json"), oversized, StandardCharsets.UTF_8);

		assertFalse(
				invokeIsJobReportedComplete(outputDir),
				"status.json exceeding MAX_STATUS_JSON_BYTES must be refused");
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	public void refusesDeviceSymlinkStatusFileWithoutHanging(@TempDir Path tempDir) throws Exception {
		Path devZero = Path.of("/dev/zero");
		Assumptions.assumeTrue(Files.exists(devZero), "/dev/zero unavailable on host OS");
		Path outputDir = Files.createDirectory(tempDir.resolve("out"));
		Files.createSymbolicLink(outputDir.resolve("status.json"), devZero);

		assertFalse(
				invokeIsJobReportedComplete(outputDir),
				"symlink to unbounded device /dev/zero must be refused immediately");
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	public void acceptsValidTerminalStatusFileWithinCap(@TempDir Path tempDir) throws Exception {
		Path outputDir = Files.createDirectory(tempDir.resolve("out"));
		Files.writeString(outputDir.resolve("status.json"), "{\"status\":7,\"stageNumber\":1}", StandardCharsets.UTF_8);

		assertTrue(invokeIsJobReportedComplete(outputDir));
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	public void returnsFalseForNonTerminalOrMissingStatusFile(@TempDir Path tempDir) throws Exception {
		Path outputDir = Files.createDirectory(tempDir.resolve("out"));
		assertFalse(invokeIsJobReportedComplete(outputDir));

		Files.writeString(outputDir.resolve("status.json"), "{\"status\":2}", StandardCharsets.UTF_8);
		assertFalse(invokeIsJobReportedComplete(outputDir));
	}
}
