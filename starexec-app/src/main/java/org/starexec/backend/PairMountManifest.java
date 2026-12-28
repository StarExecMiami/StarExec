package org.starexec.backend;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Immutable per-pair filesystem mount manifest passed from {@code JobManager} to
 * {@link KubernetesNativeBackend} when {@code STAREXEC_K8S_ISOLATED_MOUNTS=true}.
 *
 * <p>Carries the exact pair ID so {@code buildKubernetesJob} can verify the
 * {@code ThreadLocal} binding belongs to the pair being constructed and fail closed
 * on any mismatch.</p>
 */
public record PairMountManifest(
        int pairId,
        Path scriptPath,
        Path dependFilePath,
        Path sgeScriptsDir,
        List<Path> solverDirs,
        Path primaryBenchPath,
        List<Path> secondaryBenchPaths,
        List<Path> processorDirs,
        Path monitorDir,
        Path pairOutputDir,
        Path buildStagingDir) {

    public PairMountManifest {
        if (pairId <= 0) {
            throw new IllegalArgumentException("pairId must be positive: " + pairId);
        }
        Objects.requireNonNull(scriptPath, "scriptPath");
        Objects.requireNonNull(sgeScriptsDir, "sgeScriptsDir");
        Objects.requireNonNull(primaryBenchPath, "primaryBenchPath");
        Objects.requireNonNull(monitorDir, "monitorDir");
        Objects.requireNonNull(pairOutputDir, "pairOutputDir");
        solverDirs = solverDirs == null ? List.of() : List.copyOf(solverDirs);
        secondaryBenchPaths = secondaryBenchPaths == null ? List.of() : List.copyOf(secondaryBenchPaths);
        processorDirs = processorDirs == null ? List.of() : List.copyOf(processorDirs);
    }

    /** Verifies this manifest belongs to {@code expectedPairId} before creating any Job. */
    public void requireMatchesPair(int expectedPairId) {
        if (this.pairId != expectedPairId) {
            throw new IllegalArgumentException(
                    "Mount manifest pairId=" + this.pairId
                            + " does not match submitted pairId=" + expectedPairId);
        }
    }
}
