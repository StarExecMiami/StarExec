package org.starexec.test.junit.backend;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.PodListBuilder;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.BatchAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.FilterWatchListDeletable;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.ScalableResource;
import io.fabric8.kubernetes.client.dsl.V1BatchAPIGroupDSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.backend.BuildExecutionContext;
import org.starexec.backend.KubernetesNativeBackend;
import org.starexec.backend.PairMountManifest;
import org.starexec.backend.exception.SubmissionDeferredException;
import org.starexec.data.database.JobPairs;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link KubernetesNativeBackend} mount isolation under
 * {@code STAREXEC_K8S_ISOLATED_MOUNTS}, ThreadLocal pair-ID enforcement, and
 * full parity when the feature flag is disabled (default).
 */
public class KubernetesNativeBackendMountIsolationTest {

    @TempDir
    Path tempDir;

    private Path createDataTree() throws Exception {
        Path root = Files.createDirectory(tempDir.resolve("data"));
        Files.createDirectories(root.resolve("sge_scripts"));
        Files.writeString(root.resolve("sge_scripts/functions.bash"), "#!/bin/bash\n");
        Files.createDirectories(root.resolve("jobin"));
        Files.writeString(root.resolve("jobin/job_77"), "#!/bin/bash\n");
        Files.createDirectories(root.resolve("Solvers/5/solver1"));
        Files.createDirectories(root.resolve("Solvers/5/solver2"));
        Files.createDirectories(root.resolve("Solvers/5/solverBuild_src"));
        Files.createDirectories(root.resolve("Benchmarks/5/up1/Problems"));
        Files.writeString(root.resolve("Benchmarks/5/up1/Problems/b1.p"), "cnf(a,axiom,p).\n");
        Files.writeString(root.resolve("Benchmarks/5/up1/Problems/helper_build"), "#!/bin/sh\n");
        Files.createDirectories(root.resolve("processor_scripts/pre/3"));
        Files.createDirectories(root.resolve("processor_scripts/post/4"));
        return root;
    }

    private KubernetesNativeBackend createBackend(boolean isolatedMounts, Path dataRoot) throws Exception {
        KubernetesNativeBackend backend = new KubernetesNativeBackend();
        setField(backend, "namespace", "starexec");
        setField(backend, "jobImage", "ghcr.io/starexecmiami/starexec-job-runner:latest");
        setField(backend, "dataPvcName", "starexec-data");
        setField(backend, "dataPvcAccessMode", "ReadWriteMany");
        setField(backend, "serviceAccountName", "starexec-job");
        setField(backend, "memoryLimit", "2Gi");
        setField(backend, "cpuLimit", "1");
        setField(backend, "strictOnePairPerCpu", true);
        setField(backend, "isolatedMounts", isolatedMounts);
        setField(backend, "dataDirRoot", dataRoot);
        return backend;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = KubernetesNativeBackend.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    @SuppressWarnings("unchecked")
    private static <T> ThreadLocal<T> getThreadLocal(Object target, String name) throws Exception {
        Field f = KubernetesNativeBackend.class.getDeclaredField(name);
        f.setAccessible(true);
        return (ThreadLocal<T>) f.get(target);
    }

    private Job invokeBuildJob(KubernetesNativeBackend backend, int pairId, Path scriptPath, Path logPath)
            throws Exception {
        Method m = KubernetesNativeBackend.class.getDeclaredMethod(
                "buildKubernetesJob", int.class, int.class, String.class,
                String.class, String.class, String.class, Integer.class);
        m.setAccessible(true);
        try {
            return (Job) m.invoke(backend, pairId, 1001, "starexec-job-1001",
                    scriptPath.toString(), "/app/work", logPath.toString(), 1);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            if (e.getCause() instanceof Exception ex) {
                throw ex;
            }
            throw e;
        }
    }

    @Test
    public void flagDisabledPreservesLegacySharedDataMount() throws Exception {
        Path root = createDataTree();
        KubernetesNativeBackend backend = createBackend(false, root);
        assertFalse(backend.supportsIsolatedJobMounts(),
                "Flag disabled must report supportsIsolatedJobMounts() == false");

        Job job = invokeBuildJob(backend, 77, root.resolve("jobin/job_77"),
                root.resolve("logs/10/20/pair_77/77.txt"));
        Container c = job.getSpec().getTemplate().getSpec().getContainers().get(0);
        List<VolumeMount> dataMounts = c.getVolumeMounts().stream()
                .filter(vm -> "starexec-data".equals(vm.getName()))
                .toList();

        assertEquals(1, dataMounts.size());
        assertEquals("/app/data", dataMounts.get(0).getMountPath());
        assertNull(dataMounts.get(0).getSubPath());
        assertFalse(Boolean.TRUE.equals(dataMounts.get(0).getReadOnly()));
    }

    @Test
    public void flagEnabledEmitsScopedSubPathMountsForMultiStageAndBuildJobs() throws Exception {
        Path root = createDataTree();
        KubernetesNativeBackend backend = createBackend(true, root);
        assertTrue(backend.supportsIsolatedJobMounts());

        // Multi-stage ordinary job with duplicate solver across stages and pre/post processors.
        PairMountManifest ordinary = new PairMountManifest(
                77,
                root.resolve("jobin/job_77"),
                null,
                root.resolve("sge_scripts"),
                List.of(root.resolve("Solvers/5/solver1"), root.resolve("Solvers/5/solver2"),
                        root.resolve("Solvers/5/solver1")),
                root.resolve("Benchmarks/5/up1/Problems/b1.p"),
                List.of(),
                List.of(root.resolve("processor_scripts/pre/3"), root.resolve("processor_scripts/post/4")),
                root.resolve("logs/10/20/pair_77"),
                root.resolve("output/10/s/solver1/cfg/b1"),
                null);

        ThreadLocal<PairMountManifest> manifestTl = getThreadLocal(backend, "pendingMountManifest");
        manifestTl.set(ordinary);
        Job job;
        try {
            job = invokeBuildJob(backend, 77, root.resolve("jobin/job_77"),
                    root.resolve("logs/10/20/pair_77/77.txt"));
        } finally {
            manifestTl.remove();
        }

        List<VolumeMount> dataMounts = job.getSpec().getTemplate().getSpec().getContainers().get(0)
                .getVolumeMounts().stream()
                .filter(vm -> "starexec-data".equals(vm.getName()))
                .toList();

        // Must NEVER mount /app/data root without subPath.
        assertTrue(dataMounts.stream().noneMatch(vm -> "/app/data".equals(vm.getMountPath())));
        assertTrue(dataMounts.stream().allMatch(vm -> vm.getSubPath() != null && !vm.getSubPath().isEmpty()));

        // Every input/control mount is readOnly == true; only monitorDir & pairOutputDir are writable.
        List<VolumeMount> rwMounts = dataMounts.stream()
                .filter(vm -> !Boolean.TRUE.equals(vm.getReadOnly()))
                .toList();
        assertEquals(2, rwMounts.size());
        assertTrue(rwMounts.stream().anyMatch(vm -> "logs/10/20/pair_77".equals(vm.getSubPath())));
        assertTrue(rwMounts.stream().anyMatch(vm -> "output/10/s/solver1/cfg/b1".equals(vm.getSubPath())));

        // Duplicate solver1 was deduplicated (no duplicate mountPath).
        long distinctMountPaths = dataMounts.stream().map(VolumeMount::getMountPath).distinct().count();
        assertEquals(dataMounts.size(), distinctMountPaths, "Kubernetes forbids duplicate mountPaths");

        // Build job includes buildStagingDir RW and keeps source solver RO.
        Path buildStaging = root.resolve("build_staging/attempt_1");
        BuildExecutionContext buildCtx = new BuildExecutionContext(
                9L, 77, 1, UUID.randomUUID(), root.resolve("Solvers/5/solverBuild_src"), buildStaging);
        PairMountManifest buildManifest = new PairMountManifest(
                77,
                root.resolve("jobin/job_77"),
                null,
                root.resolve("sge_scripts"),
                List.of(root.resolve("Solvers/5/solverBuild_src")),
                root.resolve("Benchmarks/5/up1/Problems/helper_build"),
                List.of(),
                List.of(),
                root.resolve("logs/10/20/pair_77"),
                root.resolve("output/10/s/solverBuild/default/helper"),
                buildStaging);

        ThreadLocal<BuildExecutionContext> buildTl = getThreadLocal(backend, "pendingBuildContext");
        buildTl.set(buildCtx);
        manifestTl.set(buildManifest);
        Job buildJob;
        try {
            buildJob = invokeBuildJob(backend, 77, root.resolve("jobin/job_77"),
                    root.resolve("logs/10/20/pair_77/77.txt"));
        } finally {
            buildTl.remove();
            manifestTl.remove();
        }

        List<VolumeMount> buildDataMounts = buildJob.getSpec().getTemplate().getSpec().getContainers().get(0)
                .getVolumeMounts().stream()
                .filter(vm -> "starexec-data".equals(vm.getName()))
                .toList();
        assertTrue(buildDataMounts.stream().anyMatch(
                vm -> "build_staging/attempt_1".equals(vm.getSubPath()) && !Boolean.TRUE.equals(vm.getReadOnly())));
        assertTrue(buildDataMounts.stream().anyMatch(
                vm -> "Solvers/5/solverBuild_src".equals(vm.getSubPath()) && Boolean.TRUE.equals(vm.getReadOnly())));
    }

    @Test
    public void flagEnabledFailsClosedWhenManifestMissingOrPairIdMismatches() throws Exception {
        Path root = createDataTree();
        KubernetesNativeBackend backend = createBackend(true, root);

        // Missing manifest -> fail-closed (never silently fall back to full /app/data RW mount).
        assertThrows(IllegalStateException.class, () -> invokeBuildJob(
                backend, 77, root.resolve("jobin/job_77"), root.resolve("logs/10/20/pair_77/77.txt")));

        // Mismatched pairId in ThreadLocal -> fail-closed.
        PairMountManifest wrongPair = new PairMountManifest(
                999,
                root.resolve("jobin/job_77"),
                null,
                root.resolve("sge_scripts"),
                List.of(root.resolve("Solvers/5/solver1")),
                root.resolve("Benchmarks/5/up1/Problems/b1.p"),
                List.of(), List.of(),
                root.resolve("logs/10/20/pair_77"),
                root.resolve("output/10/s/solver1/cfg/b1"),
                null);
        ThreadLocal<PairMountManifest> manifestTl = getThreadLocal(backend, "pendingMountManifest");
        manifestTl.set(wrongPair);
        try {
            assertThrows(IllegalArgumentException.class, () -> invokeBuildJob(
                    backend, 77, root.resolve("jobin/job_77"), root.resolve("logs/10/20/pair_77/77.txt")));
        } finally {
            manifestTl.remove();
        }
    }

    @Test
    public void submitScriptClearsMountManifestThreadLocalEvenOnError() throws Exception {
        Path root = createDataTree();
        KubernetesNativeBackend backend = createBackend(true, root);
        // initialized == false causes submitScript to return -1 immediately.
        PairMountManifest manifest = new PairMountManifest(
                77, root.resolve("jobin/job_77"), null, root.resolve("sge_scripts"),
                List.of(root.resolve("Solvers/5/solver1")),
                root.resolve("Benchmarks/5/up1/Problems/b1.p"),
                List.of(), List.of(),
                root.resolve("logs/10/20/pair_77"),
                root.resolve("output/10/s/solver1/cfg/b1"),
                null);

        int rc = backend.submitScript(77, root.resolve("jobin/job_77").toString(), "/app/work",
                root.resolve("logs/10/20/pair_77/77.txt").toString(), "all.q", null, manifest);
        assertEquals(-1, rc);
        assertNull(getThreadLocal(backend, "pendingMountManifest").get(),
                "pendingMountManifest ThreadLocal must always be cleared in finally");
    }

    @Test
    public void functionsBashSkipsSaveFileAsBenchmarkInContainerMode() throws Exception {
        Path functionsBash = Path.of("src/main/java/org/starexec/config/sge/functions.bash");
        String content = Files.readString(functionsBash, StandardCharsets.UTF_8);
        int fnIdx = content.indexOf("function saveFileAsBenchmark {");
        assertTrue(fnIdx >= 0, "saveFileAsBenchmark function must exist");
        int createDirIdx = content.indexOf("createDir $CURRENT_BENCH_PATH", fnIdx);
        assertTrue(createDirIdx > fnIdx);
        String prelude = content.substring(fnIdx, createDirIdx);
        assertTrue(prelude.contains("isContainerMode"),
                "saveFileAsBenchmark must return early under isContainerMode before createDir on read-only rootfs");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void cleansUpLevel3StagedDependenciesWhenJobCreateFails() throws Exception {
        Path root = createDataTree();
        List<Path> deps = new ArrayList<>();
        StringBuilder dependText = new StringBuilder();
        for (int i = 0; i < 35; i++) {
            Path dep = root.resolve("Benchmarks/" + (200 + i) + "/upload-" + i + "/ax.p");
            Files.createDirectories(dep.getParent());
            Files.writeString(dep, "axiom-" + i + "\n", StandardCharsets.UTF_8);
            deps.add(dep);
            dependText.append(dep).append(",,,d_").append(i).append("/ax.p\n");
        }
        Path dependFile = root.resolve("jobin/depend_77.txt");
        Files.writeString(dependFile, dependText.toString(), StandardCharsets.UTF_8);

        KubernetesNativeBackend backend = createBackend(true, root);
        setField(backend, "initialized", true);
        setField(backend, "maxConcurrentJobs", 10);

        KubernetesClient client = Mockito.mock(KubernetesClient.class);
        BatchAPIGroupDSL batch = Mockito.mock(BatchAPIGroupDSL.class);
        V1BatchAPIGroupDSL v1 = Mockito.mock(V1BatchAPIGroupDSL.class);
        MixedOperation<Job, JobList, ScalableResource<Job>> jobs = Mockito.mock(MixedOperation.class);
        NonNamespaceOperation<Job, JobList, ScalableResource<Job>> inNs = Mockito.mock(NonNamespaceOperation.class);
        ScalableResource<Job> resource = Mockito.mock(ScalableResource.class);
        ScalableResource<Job> named = Mockito.mock(ScalableResource.class);

        Mockito.when(client.batch()).thenReturn(batch);
        Mockito.when(batch.v1()).thenReturn(v1);
        Mockito.when(v1.jobs()).thenReturn(jobs);
        Mockito.when(jobs.inNamespace("starexec")).thenReturn(inNs);
        Mockito.when(inNs.resource(Mockito.any(Job.class))).thenReturn(resource);
        Mockito.when(resource.create()).thenThrow(new RuntimeException("simulated API failure"));
        Mockito.when(inNs.withName(Mockito.anyString())).thenReturn(named);
        Mockito.when(named.get()).thenReturn(null);

        MixedOperation<Pod, PodList, PodResource> pods = Mockito.mock(MixedOperation.class);
        NonNamespaceOperation<Pod, PodList, PodResource> podsInNs = Mockito.mock(NonNamespaceOperation.class);
        FilterWatchListDeletable<Pod, PodList, PodResource> podsFiltered = Mockito.mock(FilterWatchListDeletable.class);
        Mockito.when(client.pods()).thenReturn(pods);
        Mockito.when(pods.inNamespace("starexec")).thenReturn(podsInNs);
        Mockito.when(podsInNs.withLabels(Mockito.anyMap())).thenReturn(podsFiltered);
        Mockito.when(podsFiltered.list()).thenReturn(new PodListBuilder().build());
        setField(backend, "kubernetesClient", client);

        PairMountManifest manifest = new PairMountManifest(
                77,
                root.resolve("jobin/job_77"),
                dependFile,
                root.resolve("sge_scripts"),
                List.of(root.resolve("Solvers/5/solver1")),
                root.resolve("Benchmarks/5/up1/Problems/b1.p"),
                deps,
                List.of(),
                root.resolve("logs/10/20/pair_77"),
                root.resolve("output/10/s/solver1/cfg/b1"),
                null);

        try (MockedStatic<JobPairs> jobPairs = Mockito.mockStatic(JobPairs.class)) {
            jobPairs.when(() -> JobPairs.getCurrentAttemptNo(77)).thenReturn(1);
            assertThrows(SubmissionDeferredException.class, () -> backend.submitScript(
                    77,
                    root.resolve("jobin/job_77").toString(),
                    "/app/work",
                    root.resolve("logs/10/20/pair_77/77.txt").toString(),
                    "all.q",
                    null,
                    manifest));
        }

        assertFalse(Files.exists(root.resolve("jobin/deps_77")),
                "Level 3 staged dependency directory must be cleaned up when jobs().create() fails");
        assertFalse(Files.exists(root.resolve("jobin/depend_77.isolated.txt")),
                "Level 3 rewritten depend file must be cleaned up when jobs().create() fails");
        assertNull(getThreadLocal(backend, "pendingMountManifest").get(),
                "ThreadLocal must be cleared after failed submission");
    }
}
