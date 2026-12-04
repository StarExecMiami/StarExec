package org.starexec.test.unit.jobs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Work an ephemeral pod does for every pair without anything reading the result.
 *
 * <p>A pair's pod listed the solver directory on shared storage twice before starting, and
 * after its last stage prepared a working directory for a stage that never runs, although the
 * directory is discarded with the pod. The worker is not free for the next pair until the pod
 * exits. These tests run the shipped helper with bash.
 */
public class EphemeralPodFixedOverheadTest {

	private static final Path SGE = Path.of("src/main/java/org/starexec/config/sge");

	@TempDir
	public File folder;

	@Test
	public void anEphemeralPodDoesNotListTheSolverDirectory() throws Exception {
		assertEquals("", listings("export STAREXEC_K8S_EPHEMERAL_POD=1\n"));
	}

	@Test
	public void anEphemeralPodListsTheSolverDirectoryWhenDebugging() throws Exception {
		String listed = listings("export STAREXEC_K8S_EPHEMERAL_POD=1\nexport STAREXEC_JOBSCRIPT_DEBUG=1\n");
		assertEquals(2, listed.lines().count(), listed);
	}

	@Test
	public void aPersistentHostStillListsTheSolverDirectory() throws Exception {
		String listed = listings("");
		assertEquals(2, listed.lines().count(), listed);
	}

	@Test
	public void finalStageCleanupIsSkippedOnlyInAnOrdinaryEphemeralPod() throws Exception {
		assertEquals("skip", finalCleanup("export STAREXEC_K8S_EPHEMERAL_POD=1\n"));
		assertEquals("clean", finalCleanup(""));
		assertEquals("clean", finalCleanup("export STAREXEC_K8S_EPHEMERAL_POD=0\n"));
		assertEquals("clean",
				finalCleanup("export STAREXEC_K8S_EPHEMERAL_POD=1\nexport STAREXEC_JOB_PRIVATE_MOUNTS=1\n"));
		assertEquals("clean",
				finalCleanup("export STAREXEC_K8S_EPHEMERAL_POD=1\nexport STAREXEC_BUILD_PRIVATE_MOUNTS=1\n"));
	}

	/**
	 * The stage loop asks before the between-stage cleanup, and only once the last stage is over:
	 * a stage that is followed by another always needs its directory prepared.
	 */
	@Test
	public void theStageLoopSkipsCleanupOnlyAfterTheLastStage() throws Exception {
		String jobscript = Files.readString(SGE.resolve("jobscript"));
		String guard = "\tif ((STAGE_INDEX == NUM_STAGES - 1)) && shouldSkipFinalStageCleanup; then\n";
		int guardAt = jobscript.indexOf(guard);
		assertTrue(guardAt >= 0, "the final-stage guard must be in the stage loop");
		String rest = jobscript.substring(guardAt + guard.length());
		assertTrue(rest.startsWith("\t\tlog \"skipping cleanup after the final stage in ephemeral pod\"\n"
				+ "\telse\n\t\tcleanForNextStage\n\tfi\n"), "the cleanup must be the guard's other branch");
		// The failed-stage branch keeps its own call: it leaves the loop before reaching the guard.
		assertEquals(2, count(jobscript, "\n\t\tcleanForNextStage\n"),
				"the guarded call and the failed-stage one");
		assertFalse(jobscript.contains("\n\tcleanForNextStage\n"), "no unguarded call in the stage loop");
		assertTrue(jobscript.indexOf("\t\tclaimResult\n") < guardAt,
				"the pair's result is claimed before any cleanup is decided");
	}

	private String listings(String environment) throws Exception {
		Path root = Files.createTempDirectory(folder.toPath(), "listing");
		Path solver = root.resolve("solver");
		Files.createDirectories(solver.resolve("bin"));
		Path listed = root.resolve("listed.txt");
		Files.writeString(listed, "");
		String script = preamble(root, environment)
				+ "SOLVER_PATHS=(\"$(printf '%s' '" + solver + "' | base64 -w0)\")\n"
				+ ". \"$SCRIPT_DIR/functions.bash\"\n"
				+ "function ls { printf '%s\\n' \"$*\" >> '" + listed + "'; }\n"
				+ "adjustForK8s\n";
		Result run = run(root, script);
		assertEquals(0, run.exit, run.output);
		assertTrue(run.output.contains("adjustForK8s called"), "the function must have run:\n" + run.output);
		return Files.readString(listed);
	}

	private String finalCleanup(String environment) throws Exception {
		Path root = Files.createTempDirectory(folder.toPath(), "cleanup");
		String script = preamble(root, environment)
				+ "SOLVER_PATHS=()\n"
				+ ". \"$SCRIPT_DIR/functions.bash\"\n"
				+ "if shouldSkipFinalStageCleanup; then echo VERDICT=skip; else echo VERDICT=clean; fi\n";
		Result run = run(root, script);
		assertEquals(0, run.exit, run.output);
		if (run.output.contains("VERDICT=skip")) {
			return "skip";
		}
		assertTrue(run.output.contains("VERDICT=clean"), run.output);
		return "clean";
	}

	private static String preamble(Path root, String environment) throws Exception {
		Path sge = root.resolve("sge");
		Files.createDirectories(sge);
		for (String name : new String[] {"functions.bash", "status_codes.bash"}) {
			Files.copy(SGE.resolve(name), sge.resolve(name));
		}
		return "unset STAREXEC_K8S_EPHEMERAL_POD STAREXEC_JOBSCRIPT_DEBUG"
				+ " STAREXEC_JOB_PRIVATE_MOUNTS STAREXEC_BUILD_PRIVATE_MOUNTS\n"
				+ "export SCRIPT_DIR='" + sge + "'\n"
				+ "export STAREXEC_OUTPUT_DIR='" + root + "/evidence'\n"
				+ "export CONTAINER_MODE=true\n"
				+ "export PAIR_ID=145\n"
				+ "export SHARED_DIR='" + root + "/shared'\n"
				+ "export WORKING_DIR_BASE='" + root + "/work-base'\n"
				+ "export BENCH_PATH=\"$(printf '/bench/primary.p' | base64 -w0)\"\n"
				+ "export PAIR_OUTPUT_DIRECTORY=\"$(printf '/out/pair' | base64 -w0)\"\n"
				+ environment;
	}

	private static Result run(Path root, String script) throws Exception {
		File file = root.resolve("run.sh").toFile();
		Files.writeString(file.toPath(), script);
		Result parse = exec(Bash.PATH, "-n", file.getAbsolutePath());
		assertEquals(0, parse.exit, "generated script must parse:\n" + parse.output);
		return exec(Bash.PATH, file.getAbsolutePath());
	}

	private static int count(String text, String part) {
		int count = 0;
		for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1)) {
			count++;
		}
		return count;
	}

	private static Result exec(String... command) throws Exception {
		ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
		Process process = builder.start();
		String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		assertTrue(process.waitFor(60, TimeUnit.SECONDS), "command must not hang");
		return new Result(process.exitValue(), output);
	}

	private static final class Result {
		final int exit;
		final String output;

		Result(int exit, String output) {
			this.exit = exit;
			this.output = output;
		}
	}
}
