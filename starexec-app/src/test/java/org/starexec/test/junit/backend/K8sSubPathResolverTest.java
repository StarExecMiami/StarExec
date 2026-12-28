package org.starexec.test.junit.backend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.starexec.backend.K8sSubPathResolver;
import org.starexec.backend.K8sSubPathResolver.ResolvedMount;
import org.starexec.backend.K8sSubPathResolver.ResolvedMountPlan;
import org.starexec.backend.PairMountManifest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link K8sSubPathResolver}: path containment, symlink rejection,
 * 3-level benchmark dependency grouping, redundant child pruning, and zero RO/RW overlap.
 */
public class K8sSubPathResolverTest {

    private static final String CONTAINER_ROOT = "/app/data";

    @TempDir
    Path tempDir;

    private Path createDataTree() throws IOException {
        Path root = Files.createDirectory(tempDir.resolve("data"));
        Files.createDirectories(root.resolve("sge_scripts"));
        Files.writeString(root.resolve("sge_scripts/functions.bash"), "#!/bin/bash\n");
        Files.createDirectories(root.resolve("jobin"));
        Files.writeString(root.resolve("jobin/job_42"), "#!/bin/bash\n");
        Files.createDirectories(root.resolve("Solvers/5/solverA/bin"));
        Files.writeString(root.resolve("Solvers/5/solverA/bin/starexec_run_default"), "#!/bin/sh\n");
        Files.createDirectories(root.resolve("Benchmarks/5/20260101-upload/Problems"));
        Files.writeString(root.resolve("Benchmarks/5/20260101-upload/Problems/p1.p"), "cnf(a,axiom,p).\n");
        Files.createDirectories(root.resolve("processor_scripts/post/7"));
        Files.writeString(root.resolve("processor_scripts/post/7/process"), "#!/bin/sh\n");
        return root;
    }

    private PairMountManifest baseManifest(Path root, List<Path> secondaryDeps, Path dependFile) {
        return new PairMountManifest(
                42,
                root.resolve("jobin/job_42"),
                dependFile,
                root.resolve("sge_scripts"),
                List.of(root.resolve("Solvers/5/solverA")),
                root.resolve("Benchmarks/5/20260101-upload/Problems/p1.p"),
                secondaryDeps,
                List.of(root.resolve("processor_scripts/post/7")),
                root.resolve("logs/10/20/pair_42"),
                root.resolve("output/10/space/solverA/default/p1"),
                null);
    }

    @Test
    public void toRelativeSubPathRejectsRootTraversalAndOutsidePaths() throws IOException {
        Path root = createDataTree();
        assertEquals("Solvers/5/solverA",
                K8sSubPathResolver.toRelativeSubPath(root, root.resolve("Solvers/5/solverA")));

        assertThrows(IllegalArgumentException.class, () -> K8sSubPathResolver.toRelativeSubPath(root, root));
        assertThrows(IllegalArgumentException.class,
                () -> K8sSubPathResolver.toRelativeSubPath(root, root.resolve("../etc/passwd")));
        assertThrows(IllegalArgumentException.class,
                () -> K8sSubPathResolver.toRelativeSubPath(root, tempDir.resolve("outside.txt")));
        assertThrows(IllegalArgumentException.class,
                () -> K8sSubPathResolver.toRelativeSubPath(root, Path.of("relative/path")));
    }

    @Test
    public void resolvesSingleStageWithExactDependenciesLevel1AndPreCreatesRwDirs() throws IOException {
        Path root = createDataTree();
        Path dep1 = root.resolve("Benchmarks/5/20260101-upload/Axioms/ax1.ax");
        Path dep2 = root.resolve("Benchmarks/5/20260101-upload/Axioms/ax2.ax");
        Files.createDirectories(dep1.getParent());
        Files.writeString(dep1, "ax1\n");
        Files.writeString(dep2, "ax2\n");
        Path dependFile = root.resolve("jobin/depend_42.txt");
        Files.writeString(dependFile, dep1 + ",,,Axioms/ax1.ax\n" + dep2 + ",,,Axioms/ax2.ax\n");

        PairMountManifest manifest = baseManifest(root, List.of(dep1, dep2), dependFile);
        ResolvedMountPlan plan = K8sSubPathResolver.resolve(root, CONTAINER_ROOT, manifest);

        assertNull(plan.stagedDepsDir(), "Level 1 (<=16 deps) must not create staged deps dir");
        assertTrue(Files.isDirectory(manifest.monitorDir()), "monitorDir must be pre-created");
        assertTrue(Files.isDirectory(manifest.pairOutputDir()), "pairOutputDir must be pre-created");

        // No full-volume /app/data mount.
        assertTrue(plan.mounts().stream().noneMatch(m -> m.subPath().isEmpty() || CONTAINER_ROOT.equals(m.mountPath())));

        // Exact file mounts for Level 1 dependencies, all read-only.
        Set<String> roSubPaths = plan.mounts().stream()
                .filter(ResolvedMount::readOnly)
                .map(ResolvedMount::subPath)
                .collect(Collectors.toSet());
        assertTrue(roSubPaths.contains("sge_scripts"));
        assertTrue(roSubPaths.contains("jobin/job_42"));
        assertTrue(roSubPaths.contains("jobin/depend_42.txt"));
        assertTrue(roSubPaths.contains("Solvers/5/solverA"));
        assertTrue(roSubPaths.contains("Benchmarks/5/20260101-upload/Problems/p1.p"));
        assertTrue(roSubPaths.contains("Benchmarks/5/20260101-upload/Axioms/ax1.ax"));
        assertTrue(roSubPaths.contains("Benchmarks/5/20260101-upload/Axioms/ax2.ax"));
        assertTrue(roSubPaths.contains("processor_scripts/post/7"));

        Set<String> rwSubPaths = plan.mounts().stream()
                .filter(m -> !m.readOnly())
                .map(ResolvedMount::subPath)
                .collect(Collectors.toSet());
        assertEquals(Set.of("logs/10/20/pair_42", "output/10/space/solverA/default/p1"), rwSubPaths);
    }

    @Test
    public void groupsLargeDependencyTailIntoParentUploadDirsLevel2AndPrunesRedundantChildren() throws IOException {
        Path root = createDataTree();
        List<Path> deps = new ArrayList<>();
        // 60 files across 3 directories under 2 different owners/uploads, including primary bench dir.
        Path dir1 = root.resolve("Benchmarks/5/20260101-upload/Problems"); // also contains primaryBenchPath!
        Path dir2 = root.resolve("Benchmarks/5/20260101-upload/Axioms/SET007");
        Path dir3 = root.resolve("Benchmarks/9/20260202-other/Axioms");
        Files.createDirectories(dir2);
        Files.createDirectories(dir3);
        for (int i = 0; i < 20; i++) {
            Path f1 = dir1.resolve("d_" + i + ".ax");
            Path f2 = dir2.resolve("s_" + i + ".ax");
            Path f3 = dir3.resolve("o_" + i + ".ax");
            Files.writeString(f1, "a\n");
            Files.writeString(f2, "b\n");
            Files.writeString(f3, "c\n");
            deps.add(f1);
            deps.add(f2);
            deps.add(f3);
        }
        Path dependFile = root.resolve("jobin/depend_42.txt");
        Files.writeString(dependFile, deps.get(0) + ",,,d_0.ax\n");

        ResolvedMountPlan plan = K8sSubPathResolver.resolve(root, CONTAINER_ROOT, baseManifest(root, deps, dependFile));
        assertNull(plan.stagedDepsDir(), "Level 2 (<=32 parent dirs) must not stage files");

        Set<String> benchRoMounts = plan.mounts().stream()
                .filter(m -> m.readOnly() && m.subPath().startsWith("Benchmarks/"))
                .map(ResolvedMount::subPath)
                .collect(Collectors.toSet());

        // Collapsed to the 3 distinct parent dirs; primary bench file inside dir1 is pruned as redundant child!
        assertEquals(Set.of(
                "Benchmarks/5/20260101-upload/Problems",
                "Benchmarks/5/20260101-upload/Axioms/SET007",
                "Benchmarks/9/20260202-other/Axioms"), benchRoMounts);

        // Must never broaden to Benchmarks/ or Benchmarks/<ownerId>
        for (String sub : benchRoMounts) {
            assertTrue(Path.of(sub).getNameCount() >= K8sSubPathResolver.MIN_BENCHMARK_GROUP_DEPTH,
                    "Mount path too broad: " + sub);
        }
    }

    @Test
    public void stagesIntoSiblingReadOnlyDirOutsideMonitorRwWhenParentDirsExceed32Level3() throws IOException {
        Path root = createDataTree();
        List<Path> deps = new ArrayList<>();
        StringBuilder dependText = new StringBuilder();
        for (int i = 0; i < 35; i++) {
            Path dep = root.resolve("Benchmarks/" + (100 + i) + "/upload-" + i + "/ax.p");
            Files.createDirectories(dep.getParent());
            Files.writeString(dep, "axiom-" + i + "\n", StandardCharsets.UTF_8);
            deps.add(dep);
            dependText.append(dep).append(",,,dir_").append(i).append("/ax.p\n");
        }
        Path dependFile = root.resolve("jobin/depend_42.txt");
        Files.writeString(dependFile, dependText.toString(), StandardCharsets.UTF_8);

        PairMountManifest manifest = baseManifest(root, deps, dependFile);
        ResolvedMountPlan plan = K8sSubPathResolver.resolve(root, CONTAINER_ROOT, manifest);

        assertNotNull(plan.stagedDepsDir(), "Level 3 (>32 parent dirs) must create sibling staged deps dir");
        assertNotNull(plan.stagedDependFile(), "Level 3 must write rewritten isolated depend file");
        assertTrue(Files.isDirectory(plan.stagedDepsDir()));
        assertTrue(Files.isRegularFile(plan.stagedDependFile()));

        // Staged deps dir MUST NOT live under monitorDir RW or pairOutputDir RW.
        assertFalse(plan.stagedDepsDir().startsWith(manifest.monitorDir()),
                "Staged deps dir must be outside monitorDir RW");
        assertFalse(plan.stagedDepsDir().startsWith(manifest.pairOutputDir()),
                "Staged deps dir must be outside pairOutputDir RW");

        // The staged deps dir is mounted RO, and depend_42.txt mountPath is backed by stagedDependFile RO.
        ResolvedMount stagedDirMount = plan.mounts().stream()
                .filter(m -> m.subPath().equals("jobin/deps_42"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing read-only mount for jobin/deps_42"));
        assertTrue(stagedDirMount.readOnly());

        ResolvedMount dependMount = plan.mounts().stream()
                .filter(m -> m.mountPath().equals(CONTAINER_ROOT + "/jobin/depend_42.txt"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing mount for /app/data/jobin/depend_42.txt"));
        assertTrue(dependMount.readOnly());
        assertEquals("jobin/depend_42.isolated.txt", dependMount.subPath());

        // Rewritten depend file points into /app/data/jobin/deps_42/... with unique names
        // even though all 35 source files shared the identical basename "ax.p".
        List<String> lines = Files.readAllLines(plan.stagedDependFile(), StandardCharsets.UTF_8);
        assertEquals(35, lines.size());
        assertTrue(lines.stream().allMatch(l -> l.startsWith(CONTAINER_ROOT + "/jobin/deps_42/")));
        long distinctStagedFiles = lines.stream().map(l -> l.substring(0, l.indexOf(",,,"))).distinct().count();
        assertEquals(35, distinctStagedFiles, "Identical basenames across uploads must never collide");
        long distinctMountPaths = plan.mounts().stream().map(ResolvedMount::mountPath).distinct().count();
        assertEquals(plan.mounts().size(), distinctMountPaths, "Every VolumeMount must have a unique mountPath");

        // Cleanup removes both staged dir and rewritten depend file.
        K8sSubPathResolver.cleanupStagedDependencies(root, 42);
        assertFalse(Files.exists(plan.stagedDepsDir()));
        assertFalse(Files.exists(plan.stagedDependFile()));
    }

    @Test
    public void failsClosedOnMissingMandatoryRoInputSymlinkOrRoRwOverlap() throws IOException {
        Path root = createDataTree();

        // Missing mandatory solver dir -> fail-closed (never create ghost subPath dir on NFS).
        PairMountManifest missingSolver = new PairMountManifest(
                42, root.resolve("jobin/job_42"), null, root.resolve("sge_scripts"),
                List.of(root.resolve("Solvers/5/does-not-exist")),
                root.resolve("Benchmarks/5/20260101-upload/Problems/p1.p"),
                List.of(), List.of(),
                root.resolve("logs/10/20/pair_42"),
                root.resolve("output/10/space/solverA/default/p1"),
                null);
        assertThrows(IOException.class, () -> K8sSubPathResolver.resolve(root, CONTAINER_ROOT, missingSolver));

        // Symlink as mandatory RO input -> fail-closed.
        Path external = Files.writeString(tempDir.resolve("secret.txt"), "secret");
        Path symlinkBench = root.resolve("Benchmarks/5/20260101-upload/Problems/link.p");
        Files.createSymbolicLink(symlinkBench, external);
        PairMountManifest symManifest = new PairMountManifest(
                42, root.resolve("jobin/job_42"), null, root.resolve("sge_scripts"),
                List.of(root.resolve("Solvers/5/solverA")), symlinkBench,
                List.of(), List.of(),
                root.resolve("logs/10/20/pair_42"),
                root.resolve("output/10/space/solverA/default/p1"),
                null);
        assertThrows(IOException.class, () -> K8sSubPathResolver.resolve(root, CONTAINER_ROOT, symManifest));

        // Symlink at RW dir target -> fail-closed.
        Path symMonitor = root.resolve("logs/10/20/pair_sym");
        Files.createDirectories(symMonitor.getParent());
        Files.createSymbolicLink(symMonitor, tempDir);
        PairMountManifest symRwManifest = new PairMountManifest(
                42, root.resolve("jobin/job_42"), null, root.resolve("sge_scripts"),
                List.of(root.resolve("Solvers/5/solverA")),
                root.resolve("Benchmarks/5/20260101-upload/Problems/p1.p"),
                List.of(), List.of(),
                symMonitor,
                root.resolve("output/10/space/solverA/default/p1"),
                null);
        assertThrows(IOException.class, () -> K8sSubPathResolver.resolve(root, CONTAINER_ROOT, symRwManifest));

        // RO/RW overlap (pairOutputDir collides with RO solverDir) -> fail-closed.
        PairMountManifest overlapManifest = new PairMountManifest(
                42, root.resolve("jobin/job_42"), null, root.resolve("sge_scripts"),
                List.of(root.resolve("Solvers/5/solverA")),
                root.resolve("Benchmarks/5/20260101-upload/Problems/p1.p"),
                List.of(), List.of(),
                root.resolve("logs/10/20/pair_42"),
                root.resolve("Solvers/5/solverA"),
                null);
        assertThrows(IllegalArgumentException.class,
                () -> K8sSubPathResolver.resolve(root, CONTAINER_ROOT, overlapManifest));

        // Top-level shared output/logs dirs must NEVER be mounted writable (depth < 2).
        PairMountManifest topOutputManifest = new PairMountManifest(
                42, root.resolve("jobin/job_42"), null, root.resolve("sge_scripts"),
                List.of(root.resolve("Solvers/5/solverA")),
                root.resolve("Benchmarks/5/20260101-upload/Problems/p1.p"),
                List.of(), List.of(),
                root.resolve("logs/10/20/pair_42"),
                root.resolve("output"),
                null);
        assertThrows(IllegalArgumentException.class,
                () -> K8sSubPathResolver.resolve(root, CONTAINER_ROOT, topOutputManifest));

        PairMountManifest topLogsManifest = new PairMountManifest(
                42, root.resolve("jobin/job_42"), null, root.resolve("sge_scripts"),
                List.of(root.resolve("Solvers/5/solverA")),
                root.resolve("Benchmarks/5/20260101-upload/Problems/p1.p"),
                List.of(), List.of(),
                root.resolve("logs"),
                root.resolve("output/10/space/solverA/default/p1"),
                null);
        assertThrows(IllegalArgumentException.class,
                () -> K8sSubPathResolver.resolve(root, CONTAINER_ROOT, topLogsManifest));
    }
}
