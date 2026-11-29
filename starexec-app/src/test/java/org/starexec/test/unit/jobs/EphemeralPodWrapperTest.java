package org.starexec.test.unit.jobs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starexec.test.TemporaryFolders.newFolder;

/**
 * Verifies ephemeral Kubernetes pod optimizations in {@code functions.bash}:
 * skips redundant writes to {@code SOLVER_CACHE_PATH}, diagnostic directory
 * listings unless debug mode is enabled, and {@code cleanWorkspace 0} sweeps
 * while leaving SGE/Podman non-ephemeral behavior unchanged.
 */
public class EphemeralPodWrapperTest {

	private static final Path SGE_DIR =
		Path.of("src/main/java/org/starexec/config/sge").toAbsolutePath();

	@TempDir
	public File folder;

	private record BashResult(int exitCode, String output) {}

	private static String b64(String value) {
		return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
	}

	private BashResult runBash(String script, Map<String, String> extraEnv) throws Exception {
		ProcessBuilder builder = new ProcessBuilder(Bash.PATH, "-c", script);
		var env = builder.environment();
		env.put("SCRIPT_DIR", SGE_DIR.toString());
		env.putIfAbsent("PAIR_ID", "99");
		env.putIfAbsent("SHARED_DIR", folder.getAbsolutePath());
		env.putIfAbsent("WORKING_DIR_BASE", folder.getAbsolutePath());
		env.putIfAbsent("BENCH_PATH", b64(folder.getAbsolutePath() + "/bench.p"));
		env.putIfAbsent("PAIR_OUTPUT_DIRECTORY", b64(folder.getAbsolutePath() + "/out"));
		env.putAll(extraEnv);
		builder.redirectErrorStream(true);
		Process process = builder.start();
		try {
			byte[] raw = process.getInputStream().readAllBytes();
			assertTrue(process.waitFor(10, TimeUnit.SECONDS), "bash harness must complete");
			return new BashResult(process.exitValue(), new String(raw, StandardCharsets.UTF_8));
		} finally {
			process.destroyForcibly();
			process.waitFor(5, TimeUnit.SECONDS);
		}
	}

	@Test
	public void ephemeralPodSkipsSolverCacheCopyAndExitCleanup() throws Exception {
		Path root = newFolder(folder, "ephemeral").toPath();
		Path solverSrc = Files.createDirectory(root.resolve("solver_src"));
		Files.writeString(solverSrc.resolve("run.sh"), "#!/bin/bash\nexit 0\n");
		Path benchSrc = Files.writeString(root.resolve("bench.p"), "fof(a,axiom,a).\n");
		Path workingDir = Files.createDirectories(root.resolve("work/attempt"));
		Path localSolver = Files.createDirectories(workingDir.resolve("solver"));
		Path cacheDir = root.resolve("cache/solver1");
		Path localBench = workingDir.resolve("bench.p");
		Path scriptPath = Files.writeString(root.resolve("jobscript.sh"), "#!/bin/bash\n");
		Path sharedDir = Files.createDirectory(root.resolve("shared"));
		Path jobInDir = Files.createDirectory(sharedDir.resolve("jobin"));
		Path dependFile = Files.writeString(jobInDir.resolve("depend_99.txt"), "dep");

		String script =
			"source \"$SCRIPT_DIR/functions.bash\"; " +
			"log() { :; }; " +
			"cleanWorkspace 1 nobody; " +
			"copyDependencies; " +
			"cleanWorkspace 0 nobody; " +
			"removePrivateWorkspace";

		BashResult res = runBash(script, Map.ofEntries(
			Map.entry("STAREXEC_K8S_EPHEMERAL_POD", "1"),
			Map.entry("CONTAINER_MODE", "true"),
			Map.entry("BUILD_JOB", "false"),
			Map.entry("SOLVER_CACHED", "0"),
			Map.entry("SOLVER_PATH", solverSrc.toString()),
			Map.entry("LOCAL_SOLVER_DIR", localSolver.toString()),
			Map.entry("SOLVER_CACHE_PATH", cacheDir.toString()),
			Map.entry("BENCH_PATH", b64(benchSrc.toString())),
			Map.entry("PAIR_OUTPUT_DIRECTORY", b64(workingDir.resolve("pair_out").toString())),
			Map.entry("LOCAL_BENCH_PATH", localBench.toString()),
			Map.entry("PRE_PROCESSOR_PATH", ""),
			Map.entry("WORKING_DIR", workingDir.toString()),
			Map.entry("WORKING_DIR_BASE", root.resolve("work").toString()),
			Map.entry("SHARED_DIR", sharedDir.toString()),
			Map.entry("OUT_DIR", workingDir.resolve("out").toString()),
			Map.entry("LOCAL_TMP_DIR", workingDir.resolve("tmp").toString()),
			Map.entry("BENCH_INPUT_DIR", workingDir.resolve("inputs").toString()),
			Map.entry("LOCAL_BENCH_DIR", workingDir.resolve("bench").toString()),
			Map.entry("SAVED_OUTPUT_DIR", workingDir.resolve("saved").toString()),
			Map.entry("SCRIPT_PATH", scriptPath.toString()),
			Map.entry("PAIR_ID", "99"),
			Map.entry("SANDBOX", "0")
		));

		assertEquals(0, res.exitCode(), res.output());
		assertTrue(Files.exists(localSolver.resolve("run.sh")), "solver must still be staged locally");
		assertTrue(Files.exists(localBench), "benchmark must still be staged locally");
		assertFalse(Files.exists(cacheDir), "ephemeral pod must not write SOLVER_CACHE_PATH");
		assertTrue(Files.exists(scriptPath), "cleanWorkspace 0 should skip redundant cleanup in ephemeral pod");
		assertTrue(Files.exists(dependFile), "cleanWorkspace 0 should skip redundant cleanup in ephemeral pod");
		assertTrue(Files.exists(workingDir), "removePrivateWorkspace should skip emptyDir rm -rf in ephemeral pod");
	}

	@Test
	public void nonEphemeralModeStillPopulatesSolverCache() throws Exception {
		Path root = newFolder(folder, "non-ephemeral").toPath();
		Path solverSrc = Files.createDirectory(root.resolve("solver_src"));
		Files.writeString(solverSrc.resolve("run.sh"), "#!/bin/bash\nexit 0\n");
		Path benchSrc = Files.writeString(root.resolve("bench.p"), "fof(a,axiom,a).\n");
		Path workingDir = Files.createDirectories(root.resolve("work/attempt"));
		Path localSolver = Files.createDirectories(workingDir.resolve("solver"));
		Path cacheDir = root.resolve("cache/solver1");
		Path localBench = workingDir.resolve("bench.p");

		String script =
			"source \"$SCRIPT_DIR/functions.bash\"; " +
			"log() { :; }; " +
			"ls() { if [[ \"$*\" == *\"/usr/local/bin/runsolver\"* ]]; then return 0; fi; command ls \"$@\"; }; " +
			"copyDependencies";

		BashResult res = runBash(script, Map.ofEntries(
			Map.entry("STAREXEC_K8S_EPHEMERAL_POD", "0"),
			Map.entry("CONTAINER_MODE", "true"),
			Map.entry("BUILD_JOB", "false"),
			Map.entry("SOLVER_CACHED", "0"),
			Map.entry("SOLVER_PATH", solverSrc.toString()),
			Map.entry("LOCAL_SOLVER_DIR", localSolver.toString()),
			Map.entry("SOLVER_CACHE_PATH", cacheDir.toString()),
			Map.entry("BENCH_PATH", b64(benchSrc.toString())),
			Map.entry("PAIR_OUTPUT_DIRECTORY", b64(workingDir.resolve("pair_out").toString())),
			Map.entry("LOCAL_BENCH_PATH", localBench.toString()),
			Map.entry("PRE_PROCESSOR_PATH", ""),
			Map.entry("PAIR_ID", "99")
		));

		assertEquals(0, res.exitCode(), res.output());
		assertTrue(Files.exists(cacheDir.resolve("run.sh")), "non-ephemeral mode must keep SOLVER_CACHE_PATH");
		assertTrue(Files.isDirectory(cacheDir.resolve("finished.lock")));
	}

	@Test
	public void diagnosticListingRespectsDebugOverride() throws Exception {
		BashResult suppressed = runBash(
			"source \"$SCRIPT_DIR/functions.bash\"; shouldLogDiagnosticListings",
			Map.of("STAREXEC_K8S_EPHEMERAL_POD", "1")
		);
		assertEquals(1, suppressed.exitCode(), suppressed.output());

		BashResult forcedDebug = runBash(
			"source \"$SCRIPT_DIR/functions.bash\"; shouldLogDiagnosticListings",
			Map.of("STAREXEC_K8S_EPHEMERAL_POD", "1", "STAREXEC_JOBSCRIPT_DEBUG", "1")
		);
		assertEquals(0, forcedDebug.exitCode(), forcedDebug.output());

		BashResult nonEphemeral = runBash(
			"source \"$SCRIPT_DIR/functions.bash\"; shouldLogDiagnosticListings",
			Map.of()
		);
		assertEquals(0, nonEphemeral.exitCode(), nonEphemeral.output());
	}
}
