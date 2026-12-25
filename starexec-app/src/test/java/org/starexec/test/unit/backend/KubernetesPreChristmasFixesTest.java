package org.starexec.test.unit.backend;

import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.NodeList;
import io.fabric8.kubernetes.api.model.NodeListBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.PodListBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobList;
import io.fabric8.kubernetes.api.model.batch.v1.JobListBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.BatchAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.FilterWatchListDeletable;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.ScalableResource;
import io.fabric8.kubernetes.client.dsl.V1BatchAPIGroupDSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.backend.ExecutionRef;
import org.starexec.backend.KubernetesJobMonitor;
import org.starexec.backend.KubernetesNativeBackend;
import org.starexec.data.database.JobPairs;
import org.starexec.data.database.JobPairs.PairStatusLookupResult;
import org.starexec.data.database.JobPairs.PairStatusLookupState;
import org.starexec.data.database.StageStatusBatchResult;
import org.starexec.data.to.Status.StatusCode;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

/**
 * Unit tests for Kubernetes job-pod OOM env propagation, unrecoverable ingestion
 * slot-leak prevention, queue view strict-CPU filtering, jobscript error checks,
 * and job-entrypoint preprocessor stdout isolation.
 */
public class KubernetesPreChristmasFixesTest {

    @TempDir
    public Path tempDir;

    @Test
    public void buildKubernetesJobInjectsPairHasOwnCgroupTrue() throws Exception {
        KubernetesNativeBackend backend = new KubernetesNativeBackend();
        setField(backend, "jobImage", "ghcr.io/starexecmiami/starexec-job-runner@sha256:173bd9ffa9f01018621ae940dd949f3e4b1f2bdbe48d0167d5235b548b5421a7");
        setField(backend, "serviceAccountName", "starexec-job");
        setField(backend, "dataPvcName", "starexec-data-rwx");
        setField(backend, "memoryLimit", "1Gi");
        setField(backend, "cpuLimit", "1");
        setField(backend, "queueLabelKey", "starexec/queue");
        setField(backend, "workerNodeSelectorKey", "starexec.org/worker");
        setField(backend, "workerNodeSelectorValue", "true");
        Method build = KubernetesNativeBackend.class.getDeclaredMethod(
            "buildKubernetesJob",
            int.class, int.class, String.class, String.class, String.class, String.class, Integer.class
        );
        build.setAccessible(true);

        Job job = (Job) build.invoke(
            backend,
            42,
            7,
            "starexec-job-42-7",
            "/app/data/script.sh",
            "/app/work",
            "/app/data/output/42/42.txt",
            1
        );

        List<EnvVar> env = job.getSpec().getTemplate().getSpec().getContainers().get(0).getEnv();
        assertTrue(
            env.stream().anyMatch(e -> "STAREXEC_PAIR_HAS_OWN_CGROUP".equals(e.getName()) && "true".equals(e.getValue())),
            "Kubernetes job container must declare STAREXEC_PAIR_HAS_OWN_CGROUP=true so container OOM kills are detected"
        );
    }

    @Test
    public void nonTerminalFinalStatusReleasesAccountingAndStopsRetryLoop() throws Exception {
        Path out = Files.createTempDirectory(tempDir, "non-terminal");
        Files.writeString(out.resolve("status.json"),
            "{\"pairId\":501,\"stageNumber\":1,\"status\":" + StatusCode.STATUS_RUNNING.getVal() + "}");

        KubernetesNativeBackend backend = armedBackend(51, 501, "job-51", out);
        KubernetesJobMonitor.JobCompletionCallback callback = newCallback(backend);

        try (MockedStatic<JobPairs> jp = Mockito.mockStatic(JobPairs.class)) {
            jp.when(() -> JobPairs.getPairStatusLookup(501)).thenReturn(foundRunning());

            assertTrue(callback.onJobComplete(new ExecutionRef(51, "job-51", "uid-51")),
                "Non-terminal status after Job exit is unrecoverable and must return true to stop infinite retries");
            assertTrue(((Map<?, ?>) getField(backend, "execIdToJobName")).isEmpty(),
                "Accounting/tracking must be released so the worker slot does not leak");
            jp.verify(() -> JobPairs.setPairStatusPreciseResult(
                anyInt(), anyInt(), anyInt(), anyInt(), Mockito.anyBoolean()), never());
        }
    }

    @Test
    public void malformedEarlierStageSnapshotIsHeldForRetryWithoutWritingDb() throws Exception {
        Path out = Files.createTempDirectory(tempDir, "bad-earlier");
        Files.writeString(out.resolve("status.json"),
            "{\"pairId\":502,\"stageNumber\":2,\"status\":" + StatusCode.STATUS_COMPLETE.getVal() + "}");
        Files.createDirectories(out.resolve("stage-status"));
        Files.writeString(out.resolve("stage-status/1.json"), "{not-valid-json");

        KubernetesNativeBackend backend = armedBackend(52, 502, "job-52", out);
        KubernetesJobMonitor.JobCompletionCallback callback = newCallback(backend);

        try (MockedStatic<JobPairs> jp = Mockito.mockStatic(JobPairs.class)) {
            jp.when(() -> JobPairs.getPairStatusLookup(502)).thenReturn(foundRunning());

            assertFalse(callback.onJobComplete(new ExecutionRef(52, "job-52", "uid-52")),
                "Untrusted malformed earlier-stage snapshots must report retry (false), not success");
            assertFalse(((Map<?, ?>) getField(backend, "execIdToJobName")).isEmpty());
            jp.verify(() -> JobPairs.setEarlierStageStatuses(anyInt(), anyMap()), never());
        }
    }

    @Test
    public void rejectedUnknownEarlierStageIsHeldForRetryWithoutWritingTerminalStatus() throws Exception {
        Path out = Files.createTempDirectory(tempDir, "unknown-stage");
        Files.writeString(out.resolve("status.json"),
            "{\"pairId\":503,\"stageNumber\":2,\"status\":" + StatusCode.STATUS_COMPLETE.getVal() + "}");
        Files.createDirectories(out.resolve("stage-status"));
        Files.writeString(out.resolve("stage-status/1.json"),
            "{\"pairId\":503,\"stageNumber\":1,\"status\":" + StatusCode.STATUS_COMPLETE.getVal() + "}");

        KubernetesNativeBackend backend = armedBackend(53, 503, "job-53", out);
        KubernetesJobMonitor.JobCompletionCallback callback = newCallback(backend);

        try (MockedStatic<JobPairs> jp = Mockito.mockStatic(JobPairs.class)) {
            jp.when(() -> JobPairs.getPairStatusLookup(503)).thenReturn(foundRunning());
            jp.when(() -> JobPairs.setEarlierStageStatuses(503, Map.of(1, StatusCode.STATUS_COMPLETE.getVal())))
                .thenReturn(StageStatusBatchResult.REJECTED_UNKNOWN_STAGE);

            assertFalse(callback.onJobComplete(new ExecutionRef(53, "job-53", "uid-53")),
                "REJECTED_UNKNOWN_STAGE must report retry (false) and leave terminal status unwritten");
            assertFalse(((Map<?, ?>) getField(backend, "execIdToJobName")).isEmpty());
            jp.verify(() -> JobPairs.setPairStatusPreciseResult(
                anyInt(), anyInt(), anyInt(), anyInt(), Mockito.anyBoolean()), never());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void refreshQueueViewFiltersOutNodesMissingStrictCpuLabel() throws Exception {
        KubernetesNativeBackend backend = new KubernetesNativeBackend();
        KubernetesClient client = mock(KubernetesClient.class);
        NonNamespaceOperation<Node, NodeList, Resource<Node>> nodesOp = mock(NonNamespaceOperation.class);
        FilterWatchListDeletable<Node, NodeList, Resource<Node>> filtered = mock(FilterWatchListDeletable.class);

        Node unqualified = new NodeBuilder()
            .withNewMetadata()
                .withName("n-unqualified")
                .addToLabels("starexec.org/worker", "true")
                .addToLabels("starexec/queue", "strict.q")
            .endMetadata()
            .withNewSpec()
                .withUnschedulable(false)
            .endSpec()
            .withNewStatus()
                .addNewCondition().withType("Ready").withStatus("True").endCondition()
            .endStatus()
            .build();
        Node qualified = new NodeBuilder()
            .withNewMetadata()
                .withName("n-qualified")
                .addToLabels("starexec.org/worker", "true")
                .addToLabels("starexec.org/cpu-manager", "static")
                .addToLabels("starexec/queue", "all.q")
            .endMetadata()
            .withNewSpec()
                .withUnschedulable(false)
            .endSpec()
            .withNewStatus()
                .addNewCondition().withType("Ready").withStatus("True").endCondition()
            .endStatus()
            .build();

        when(client.nodes()).thenReturn(nodesOp);
        when(nodesOp.withLabel("starexec.org/worker", "true")).thenReturn(filtered);
        when(filtered.list()).thenReturn(new NodeListBuilder().withItems(unqualified, qualified).build());

        setField(backend, "kubernetesClient", client);
        setField(backend, "queueLabelKey", "starexec/queue");
        setField(backend, "workerNodeSelectorKey", "starexec.org/worker");
        setField(backend, "workerNodeSelectorValue", "true");
        setField(backend, "strictOnePairPerCpu", true);
        setField(backend, "strictCpuNodeLabelKey", "starexec.org/cpu-manager");
        setField(backend, "strictCpuNodeLabelValue", "static");
        setField(backend, "queueViewRefreshedAt", 0L);

        Method refresh = KubernetesNativeBackend.class.getDeclaredMethod("refreshQueueViewIfStale");
        refresh.setAccessible(true);
        refresh.invoke(backend);

        Set<String> labelled = (Set<String>) getField(backend, "labelledQueues");
        Set<String> schedulable = (Set<String>) getField(backend, "schedulableQueues");
        assertTrue(labelled.contains("all.q"));
        assertTrue(schedulable.contains("all.q"));
        assertFalse(labelled.contains("strict.q"),
            "Node lacking strictCpuNodeLabel must not be counted in labelledQueues");
        assertFalse(schedulable.contains("strict.q"),
            "Node lacking strictCpuNodeLabel must not be counted in schedulableQueues");
    }

    @Test
    public void jobEntrypointRunPreprocessorReturnsCleanPathWithoutLogStdoutPollution() throws Exception {
        Path entrypoint = Path.of("../docker/job-entrypoint.sh").toAbsolutePath().normalize();
        Path bench = tempDir.resolve("input.p");
        Path outDir = tempDir.resolve("out");
        Files.writeString(bench, "fof(a,axiom,p).\n");
        Files.createDirectories(outDir);

        String cmd = "set -euo pipefail\n"
            + "export STAREXEC_OUTPUT_DIR=\"" + outDir + "\"\n"
            + "export STAREXEC_BENCHMARK_PATH=\"" + bench + "\"\n"
            + "export STAREXEC_PRE_PROCESSOR_PATH=\"" + tempDir.resolve("missing-preproc") + "\"\n"
            + "export STAREXEC_DEBUG=1\n"
            + "source <(sed '/^main \"\\$@\"$/d' \"" + entrypoint + "\")\n"
            + "p=$(run_preprocessor)\n"
            + "printf '%s' \"$p\"\n";

        Process p = new ProcessBuilder("/bin/bash", "-c", cmd).start();
        String stdout = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String stderr = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), "stderr=" + stderr);
        assertEquals(bench.toString(), stdout, "run_preprocessor stdout must contain only the path");
        assertTrue(stderr.contains("[JOB-LOG][INFO]"), "log_info must emit to stderr: " + stderr);
    }

    @Test
    public void jobscriptWatcherCommandLineDoesNotTriggerJobErrorAndGenericFailureWritesTerminalStatus() throws Exception {
        Path sge = Path.of("src/main/java/org/starexec/config/sge").toAbsolutePath().normalize();
        String scriptText = Files.readString(sge.resolve("jobscript"));
        int start = scriptText.indexOf("ERROR_DETECTED=false");
        int end = scriptText.indexOf("if [ \"$ERROR_DETECTED\" = false ] && ((DISK_QUOTA_EXCEEDED == 1)); then");
        assertTrue(start > 0 && end > start, "Expected error-check block in jobscript");
        String checkBlock = scriptText.substring(start, end);

        Path watch = tempDir.resolve("watcher.out");
        Files.writeString(watch,
            "runsolver version 3.4.1\n"
                + "Command line: /app/work/solver /app/work/job error: dir/bench.p\n"
                + "The end\n");
        Path var = tempDir.resolve("var.out");
        Files.writeString(var, "WCTIME=0.1\nCPUTIME=0.1\nTIMEOUT=false\nMEMOUT=false\n");
        Path outDir = tempDir.resolve("pair_out");
        Files.createDirectories(outDir);

        String baseEnv = "set -euo pipefail\n"
            + "export SCRIPT_DIR=\"" + sge + "\"\n"
            + "export STAREXEC_OUTPUT_DIR=\"" + outDir + "\"\n"
            + "export CONTAINER_MODE=true\n"
            + "export PAIR_ID=777\n"
            + "export STAREXEC_JOB_ID=7\n"
            + "export WORKING_DIR_BASE=\"" + tempDir.resolve("work") + "\"\n"
            + "export SHARED_DIR=\"" + tempDir.resolve("shared") + "\"\n"
            + "export REPORT_HOST=localhost\n"
            + "export BUILD_JOB=false\n"
            + "export MAX_MEM=1000000000\n"
            + "export NODE_MEM=8000000000\n"
            + "export SANDBOX_USER_ONE=sandbox\n"
            + "export SANDBOX_USER_TWO=sandbox2\n"
            + "export HOSTNAME=testhost\n"
            + "export SCRIPT_PATH=\"" + tempDir.resolve("script.bash") + "\"\n"
            + "export BENCH_PATH=\"$(printf '/bench/p' | base64 -w0)\"\n"
            + "export PAIR_OUTPUT_DIRECTORY=\"$(printf '/out/p' | base64 -w0)\"\n"
            + "SOLVER_PATHS=()\n"
            + "STAGE_NUMBERS=(1)\n"
            + "STAGE_INDEX=0\n"
            + "CURRENT_STAGE_NUMBER=1\n"
            + "CURRENT_STAGE_MEMORY=1024\n"
            + "JOB_PAIR_DEADLOCKED=false\n"
            + "OOM_KILLS_BEFORE_SOLVER=''\n"
            + "OOM_KILLS_AFTER_SOLVER=''\n"
            + "BENCHEXEC='BENCHEXEC'\n"
            + "RUNSOLVER='RUNSOLVER'\n"
            + ". \"$SCRIPT_DIR/functions.bash\"\n"
            + "initSandbox\n"
            + "initWorkspaceVariables\n"
            + "WATCHFILE=\"" + watch + "\"\n"
            + "VARFILE=\"" + var + "\"\n";

        // 1. Runsolver watcher.out with "job error:" inside Command line and no SGE_STDOUT_PATH -> false
        Process p1 = new ProcessBuilder("/bin/bash", "-c",
            baseEnv + "BENCHMARKING_FRAMEWORK=$RUNSOLVER\nunset SGE_STDOUT_PATH\n"
                + checkBlock + "\necho \"DETECTED=$ERROR_DETECTED\"\n")
            .redirectErrorStream(true).start();
        String out1 = new String(p1.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p1.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p1.exitValue(), out1);
        assertTrue(out1.contains("DETECTED=false"), "Command line path must not trigger job error:\n" + out1);

        // 2. BenchExec generic terminationreason -> writes terminal ERROR_GENERAL (20) status.json
        Files.writeString(var, "terminationreason=unexpected\n");
        Process p2 = new ProcessBuilder("/bin/bash", "-c",
            baseEnv + "BENCHMARKING_FRAMEWORK=$BENCHEXEC\n"
                + checkBlock + "\necho \"DETECTED=$ERROR_DETECTED\"\n")
            .redirectErrorStream(true).start();
        String out2 = new String(p2.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p2.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p2.exitValue(), out2);
        assertTrue(out2.contains("DETECTED=true"), out2);
        String statusJson = Files.readString(outDir.resolve("status.json"));
        int expectedError = StatusCode.ERROR_GENERAL.getVal();
        assertTrue(
            statusJson.contains("\"status\": " + expectedError)
                || statusJson.contains("\"status\":" + expectedError),
            "Generic failure must write terminal ERROR_GENERAL (" + expectedError + ") status.json: " + statusJson);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static KubernetesNativeBackend armedBackend(int execId, int pairId, String jobName, Path out)
            throws Exception {
        KubernetesNativeBackend backend = new KubernetesNativeBackend();
        ((Map<Integer, String>) getField(backend, "execIdToJobName")).put(execId, jobName);
        ((Map<Integer, Integer>) getField(backend, "execIdToPairId")).put(execId, pairId);
        ((Map<Integer, Path>) getField(backend, "execIdToOutputDir")).put(execId, out);

        KubernetesClient client = mock(KubernetesClient.class);
        BatchAPIGroupDSL batch = mock(BatchAPIGroupDSL.class);
        V1BatchAPIGroupDSL v1 = mock(V1BatchAPIGroupDSL.class);
        MixedOperation<Job, JobList, ScalableResource<Job>> jobs = mock(MixedOperation.class);
        NonNamespaceOperation<Job, JobList, ScalableResource<Job>> nsJobs = mock(NonNamespaceOperation.class);
        FilterWatchListDeletable<Job, JobList, ScalableResource<Job>> labelledJobs = mock(FilterWatchListDeletable.class);
        when(client.batch()).thenReturn(batch);
        when(batch.v1()).thenReturn(v1);
        when(v1.jobs()).thenReturn(jobs);
        when(jobs.inNamespace(Mockito.any())).thenReturn(nsJobs);
        when(nsJobs.withLabels(Mockito.anyMap())).thenReturn(labelledJobs);
        when(labelledJobs.list()).thenReturn(new JobListBuilder().build());

        MixedOperation<Pod, PodList, PodResource> pods = mock(MixedOperation.class);
        NonNamespaceOperation<Pod, PodList, PodResource> nsPods = mock(NonNamespaceOperation.class);
        FilterWatchListDeletable<Pod, PodList, PodResource> labelledPods = mock(FilterWatchListDeletable.class);
        when(client.pods()).thenReturn(pods);
        when(pods.inNamespace(Mockito.any())).thenReturn(nsPods);
        when(nsPods.withLabels(Mockito.anyMap())).thenReturn(labelledPods);
        when(labelledPods.list()).thenReturn(new PodListBuilder().build());

        setField(backend, "kubernetesClient", client);
        setField(backend, "namespace", "starexec");
        return backend;
    }

    private static KubernetesJobMonitor.JobCompletionCallback newCallback(KubernetesNativeBackend backend)
            throws Exception {
        Class<?> type = Class.forName(
            "org.starexec.backend.KubernetesNativeBackend$KubernetesJobCompletionCallback");
        Constructor<?> ctor = type.getDeclaredConstructor(KubernetesNativeBackend.class);
        ctor.setAccessible(true);
        return (KubernetesJobMonitor.JobCompletionCallback) ctor.newInstance(backend);
    }

    private static PairStatusLookupResult foundRunning() throws Exception {
        Constructor<PairStatusLookupResult> ctor = PairStatusLookupResult.class.getDeclaredConstructor(
            PairStatusLookupState.class, int.class);
        ctor.setAccessible(true);
        return ctor.newInstance(PairStatusLookupState.FOUND, StatusCode.STATUS_RUNNING.getVal());
    }

    private static Object getField(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
