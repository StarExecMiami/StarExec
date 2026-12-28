package org.starexec.backend;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.*;
import org.starexec.data.database.JobPairs;
import org.starexec.data.to.Status.StatusCode;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.starexec.backend.exception.SubmissionDeferredException;
import org.starexec.config.EnvironmentConfig;
import org.starexec.constants.R;
import org.starexec.logger.StarLogger;

/**
 * Enhanced LocalBackend with concurrent job execution.
 *
 * <p>
 * This backend executes jobs locally on the host machine using a configurable
 * thread pool for concurrent execution. Unlike the original sequential
 * implementation,
 * this version can run multiple jobs simultaneously, making it suitable for:
 * <ul>
 * <li>Development and testing environments</li>
 * <li>Single-machine deployments</li>
 * <li>Stress testing and performance analysis</li>
 * </ul>
 *
 * <h2>Configuration</h2>
 * <p>
 * The backend is configured via environment variables:
 * </p>
 * <ul>
 * <li>{@code STAREXEC_LOCAL_CONCURRENCY} - Number of concurrent physical-core
 * leases (default: min(4, JVM available processors), then topology-validated)</li>
 * <li>{@code STAREXEC_LOCAL_CORE_LIST} - Ordered comma-separated logical CPU
 * leases. Every lease must be allowed and online; the validated length determines
 * concurrency.</li>
 * <li>{@code STAREXEC_LOCAL_ISOLATION_MODE} - CPU isolation profile: {@code permissive}
 * (default local dev/throughput via {@code taskset}, recorded as {@code UNQUALIFIED}) or
 * {@code strict} (fail-closed cgroups v2 {@code cpuset} {@code isolated} partition reserving
 * all SMT siblings)</li>
 * <li>{@code STAREXEC_LOCAL_JOB_TIMEOUT_SECONDS} - Per-job timeout in seconds
 * (default: 3600)</li>
 * <li>{@code STAREXEC_LOCAL_USE_RUNSOLVER} - Whether to wrap jobs with
 * runsolver (default: false)</li>
 * <li>{@code STAREXEC_LOCAL_GRACEFUL_SHUTDOWN_SECONDS} - Shutdown timeout
 * (default: 30)</li>
 * <li>{@code STAREXEC_LOCAL_FORCE_SANDBOX} - Retain the legacy two-slot sandbox
 * lock and workspace path in container mode (default: false)</li>
 * </ul>
 *
 * <h3>Configuration Guidance</h3>
 * <ul>
 * <li><strong>STAREXEC_LOCAL_CONCURRENCY</strong>: Set no higher than the
 * distinct physical-core count in this process's effective affinity. Startup
 * fails closed when sysfs topology cannot prove that many cores. Unset, it is
 * min(4, available processors), lowered to that count. Ignored when
 * {@code STAREXEC_LOCAL_CORE_LIST} is set.</li>
 * <li><strong>STAREXEC_LOCAL_CORE_LIST</strong>: Select one allowed logical CPU
 * per physical core. Startup rejects malformed or duplicate IDs, CPUs outside
 * the process affinity, and two leases that are SMT siblings.</li>
 * <li><strong>STAREXEC_LOCAL_JOB_TIMEOUT_SECONDS</strong>: Adjust based on
 * expected job duration.
 * Longer timeouts allow more complex jobs but increase resource usage for stuck
 * processes.</li>
 * <li><strong>STAREXEC_LOCAL_USE_RUNSOLVER</strong>: Enable for precise
 * resource monitoring and limiting.
 * Requires runsolver to be installed and configured.</li>
 * <li><strong>STAREXEC_LOCAL_GRACEFUL_SHUTDOWN_SECONDS</strong>: Increase for
 * systems with slow shutdown processes.</li>
 * <li><strong>STAREXEC_LOCAL_FORCE_SANDBOX</strong>: Set to true to use the
 * legacy two-slot sandbox lock and workspace path (limited to 2 concurrent
 * jobs). CPU affinity continues to come from the validated per-job core lease;
 * this option does not reserve SMT siblings or provide host-wide CPU isolation.</li>
 * </ul>
 *
 * <h2>Performance Considerations</h2>
 * <ul>
 * <li>Concurrent execution improves throughput but increases CPU and memory
 * usage</li>
 * <li>Thread pool uses a bounded queue (10,000 jobs) and defers submissions
 * when that queue is full</li>
 * <li>Monitor thread pool metrics (active threads, queue size) to tune
 * concurrency</li>
 * <li>Jobs are isolated in separate processes with proper cleanup on
 * termination</li>
 * <li>Resource usage scales with concurrency setting - monitor system load</li>
 * </ul>
 *
 * <h2>Architecture</h2>
 * <p>
 * Jobs are submitted to a bounded thread pool executor. Each job runs in its
 * own
 * thread with proper lifecycle management including:
 * </p>
 * <ul>
 * <li>Process spawning with configurable working directory and output
 * redirection</li>
 * <li>Timeout enforcement with graceful termination</li>
 * <li>Proper cleanup on cancellation or failure</li>
 * <li>Thread-safe tracking of active jobs</li>
 * </ul>
 *
 * <h2>Monitoring</h2>
 * <p>
 * The backend exposes metrics for monitoring:
 * </p>
 * <ul>
 * <li>Active job count and IDs</li>
 * <li>Queued job count</li>
 * <li>Completed job count (since startup)</li>
 * <li>Failed job count (since startup)</li>
 * <li>Thread pool statistics (active threads, pool size, queue size)</li>
 * </ul>
 *
 * @see Backend
 * @see EnvironmentConfig
 */
public class LocalBackend implements Backend {

    private static final StarLogger log = StarLogger.getLogger(
            LocalBackend.class);

    // Configuration constants with defaults
    /** Upper bound of the concurrency used when STAREXEC_LOCAL_CONCURRENCY is unset. */
    private static final int MAX_DEFAULT_CONCURRENCY = 4;
    private static final int DEFAULT_JOB_TIMEOUT_SECONDS = 3600; // 1 hour
    private static final int DEFAULT_GRACEFUL_SHUTDOWN_SECONDS = 30;
    private static final Path PROC_SELF_STATUS_PATH = Path.of("/proc/self/status");
    private static final Path SYSFS_CPU_PATH = Path.of("/sys/devices/system/cpu");
    private static final Path CPU_ONLINE_PATH = SYSFS_CPU_PATH.resolve("online");

    // Node and queue names
    private String nodeName = "local-node";
    private static final String QUEUE_NAME = R.DEFAULT_QUEUE_NAME;

    // Thread pool for concurrent job execution
    private ExecutorService executorService;
    private List<Integer> configuredCores = Collections.emptyList();
    private int maxConcurrency;
    private int jobTimeoutSeconds;
    private int gracefulShutdownSeconds;
    private boolean useRunsolver;
    private boolean forceSandbox;

    // Execution ID generator (thread-safe)
    private final AtomicInteger execIdGenerator = new AtomicInteger(1);

    // Thread-safe mapping of execution IDs to job futures and metadata
    private final ConcurrentHashMap<Integer, LocalJob> activeJobs = new ConcurrentHashMap<>();

    // Executions that have left activeJobs but whose pair still has a result waiting for
    // LocalJobMonitor to ingest (execId -> pairId). Reported by getActiveExecutionIds() so
    // the periodic broken-pair sweep does not declare a finished pair a submit failure while
    // the monitor still owns its result. Pruned lazily, when the monitor no longer holds it.
    private final ConcurrentHashMap<Integer, Integer> awaitingIngestion = new ConcurrentHashMap<>();

    /** A leased core withheld from the pool because part of its job's tree is still alive. */
    private static final class QuarantinedCore {
        final int core;
        final List<ProcessHandle> survivors;
        final LocalCpuExclusivity.SlotReservation slotReservation;
        final List<Integer> reservedSiblings;

        QuarantinedCore(
                int core,
                List<ProcessHandle> survivors,
                LocalCpuExclusivity.SlotReservation slotReservation,
                List<Integer> reservedSiblings) {
            this.core = core;
            this.survivors = survivors;
            this.slotReservation = slotReservation;
            this.reservedSiblings = reservedSiblings;
        }

        boolean anyAlive() {
            for (ProcessHandle handle : survivors) {
                if (handle.isAlive()) {
                    return true;
                }
            }
            return false;
        }
    }

    // execId -> core that must not be leased again until its job's tree has exited.
    private final ConcurrentHashMap<Integer, QuarantinedCore> quarantinedCores = new ConcurrentHashMap<>();

    // Bounded wait for each of the SIGTERM and SIGKILL phases of a tree kill.
    private volatile long treeKillWaitMillis = 5000L;

    // Metrics counters
    private final AtomicInteger completedJobCount = new AtomicInteger(0);
    private final AtomicInteger failedJobCount = new AtomicInteger(0);

    private static final int MAX_TRANSIENT_CPU_READ_RETRIES = 3;
    private static final long DEFAULT_RUNTIME_POLL_MILLIS = 2000L;
    private static final long DEFAULT_TRANSIENT_RETRY_DELAY_MILLIS = 50L;

    private final LocalCpuAttestation.CpuEnvironmentReader cpuEnvironmentReader;
    private final Supplier<Map<Integer, List<Integer>>> siblingTopologySupplier;
    private final LocalCpuExclusivity.IsolationMode configuredIsolationModeOverride;
    private final LocalCpuExclusivity.TopologyReader topologyReader;
    private final LocalCpuExclusivity.CgroupCpusetController cgroupController;
    private final LongSupplier nanoTime;
    private final long runtimePollMillis;
    private final long transientRetryDelayMillis;
    private final long processStartupGraceNanos;

    // Job completion monitor (reads status files and updates database)
    private LocalJobMonitor jobMonitor;

    // Cached node ID for database updates to avoid N+1 queries. Written by the worker
    // threads that look it up again while it is unknown (recordExecutionHost).
    private volatile int cachedNodeId = -1;

    // Core leasing and isolation mode for physical exclusivity
    private LocalCpuExclusivity.IsolationMode isolationMode =
            LocalCpuExclusivity.IsolationMode.PERMISSIVE;
    private Map<Integer, LocalCpuExclusivity.CoreTopology> coreTopologies = Collections.emptyMap();
    private LinkedBlockingQueue<Integer> availableCores;
    private final Set<Integer> invalidatedCores = ConcurrentHashMap.newKeySet();

    public LocalBackend() {
        this(
                LocalCpuAttestation.LinuxCpuEnvironmentReader.DEFAULT,
                () -> CpuPartitionManager.readThreadSiblings(SYSFS_CPU_PATH),
                null,
                LocalCpuExclusivity.LinuxTopologyReader.DEFAULT,
                LocalCpuExclusivity.LinuxCgroupCpusetController.DEFAULT,
                System::nanoTime,
                DEFAULT_RUNTIME_POLL_MILLIS,
                DEFAULT_TRANSIENT_RETRY_DELAY_MILLIS,
                LocalCpuAttestation.AttemptTracker.DEFAULT_PROCESS_STARTUP_GRACE_NANOS,
                null);
    }

    LocalBackend(
            LocalCpuAttestation.CpuEnvironmentReader cpuEnvironmentReader,
            Supplier<Map<Integer, List<Integer>>> siblingTopologySupplier,
            LongSupplier nanoTime,
            long runtimePollMillis,
            long transientRetryDelayMillis,
            long processStartupGraceNanos,
            LocalJobMonitor jobMonitor) {
        this(
                cpuEnvironmentReader,
                siblingTopologySupplier,
                null,
                LocalCpuExclusivity.LinuxTopologyReader.DEFAULT,
                LocalCpuExclusivity.LinuxCgroupCpusetController.DEFAULT,
                nanoTime,
                runtimePollMillis,
                transientRetryDelayMillis,
                processStartupGraceNanos,
                jobMonitor);
    }

    LocalBackend(
            LocalCpuAttestation.CpuEnvironmentReader cpuEnvironmentReader,
            Supplier<Map<Integer, List<Integer>>> siblingTopologySupplier,
            LocalCpuExclusivity.IsolationMode isolationModeOverride,
            LocalCpuExclusivity.TopologyReader topologyReader,
            LocalCpuExclusivity.CgroupCpusetController cgroupController,
            LongSupplier nanoTime,
            long runtimePollMillis,
            long transientRetryDelayMillis,
            long processStartupGraceNanos,
            LocalJobMonitor jobMonitor) {
        this.cpuEnvironmentReader = Objects.requireNonNull(
                cpuEnvironmentReader, "cpuEnvironmentReader");
        this.siblingTopologySupplier = Objects.requireNonNull(
                siblingTopologySupplier, "siblingTopologySupplier");
        this.configuredIsolationModeOverride = isolationModeOverride;
        this.topologyReader = Objects.requireNonNull(topologyReader, "topologyReader");
        this.cgroupController = Objects.requireNonNull(cgroupController, "cgroupController");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.runtimePollMillis = Math.max(10L, runtimePollMillis);
        this.transientRetryDelayMillis = Math.max(0L, transientRetryDelayMillis);
        this.processStartupGraceNanos = Math.max(0L, processStartupGraceNanos);
        this.jobMonitor = jobMonitor;
    }

    // Cached container detection result (null = not yet checked)
    private static volatile Boolean isRunningInContainer = null;
    private static final Object CONTAINER_CHECK_LOCK = new Object();

    /**
     * Represents a job being executed by this backend.
     */
    private static class LocalJob {

        final int execId;
        final int pairId;
        final String scriptPath;
        final String workingDirectoryPath;
        final String logPath;
        final long submittedAt;

        volatile Process process;
        volatile Future<?> future;
        volatile JobState state;
        volatile long startedAt;
        volatile long completedAt;
        volatile Integer coreId; // The leased CPU core ID
        volatile LocalCpuExclusivity.SlotReservation cpuSlotReservation;
        volatile LocalCpuAttestation.AttemptTracker cpuAttestation;
        /** The pair's attempt at submit (#185); null for maintenance jobs. */
        volatile Integer attemptNo;
        BuildExecutionContext buildContext;

        // Serialises tree kills for this job, and remembers every descendant observed so a
        // later kill can still find processes that were re-parented after an earlier one.
        final Object killLock = new Object();
        final Set<ProcessHandle> knownTree = ConcurrentHashMap.newKeySet();

        enum JobState {
            PENDING, // Submitted but not yet started
            RUNNING, // Currently executing
            COMPLETED, // Finished successfully
            FAILED, // Finished with error
            CANCELLED, // Cancelled by user
            TIMEOUT, // Killed due to timeout
        }

        LocalJob(
                int execId,
                int pairId,
                String scriptPath,
                String workingDirectoryPath,
                String logPath) {
            this.execId = execId;
            this.pairId = pairId;
            this.scriptPath = scriptPath;
            this.workingDirectoryPath = workingDirectoryPath;
            this.logPath = logPath;
            this.submittedAt = System.currentTimeMillis();
            this.state = JobState.PENDING;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append("LocalJob{");
            sb.append("execId=").append(execId);
            sb.append(", state=").append(state);
            sb.append(", script=").append(scriptPath);
            sb.append(", submittedAt=").append(submittedAt);
            if (state == JobState.RUNNING && startedAt > 0) {
                long runningSeconds = (System.currentTimeMillis() - startedAt) / 1000;
                sb.append(", running=").append(runningSeconds).append("s");
            }
            if (state == JobState.COMPLETED && completedAt > 0) {
                long totalSeconds = (completedAt - submittedAt) / 1000;
                sb.append(", duration=").append(totalSeconds).append("s");
            }
            sb.append("}");
            return sb.toString();
        }

        String getStatusLine() {
            StringBuilder sb = new StringBuilder();
            sb.append(execId).append("\t");
            sb.append(state.name()).append("\t");
            sb.append(new File(scriptPath).getName());
            if (state == JobState.RUNNING && startedAt > 0) {
                long runningSeconds = (System.currentTimeMillis() - startedAt) / 1000;
                sb.append("\t").append(runningSeconds).append("s");
            }
            return sb.toString();
        }
    }

    /**
     * Generates a unique execution ID.
     *
     * @return A positive integer execution ID
     */
    private int generateExecId() {
        int id;
        int retries = 0;
        final int MAX_RETRIES = 1000000; // Prevent infinite loop in edge case
        do {
            if (retries++ > MAX_RETRIES) {
                throw new RuntimeException(
                        "Unable to generate unique execution ID after " +
                                MAX_RETRIES +
                                " attempts");
            }
            id = execIdGenerator.getAndIncrement();
            if (id <= 0) {
                // Handle wraparound
                execIdGenerator.compareAndSet(id + 1, 1);
                id = execIdGenerator.getAndIncrement();
            }
        } while (activeJobs.containsKey(id));
        return id;
    }

    @Override
    public boolean isError(int execCode) {
        return execCode <= 0;
    }

    /**
     * Cleans up artifacts from previous runs in the output directory.
     * This prevents the LocalJobMonitor from detecting old status files
     * and marking the job as complete before it even starts.
     *
     * @param outputDir The directory containing job output
     */
    /**
     * Removes the previous attempt's results so this one cannot be judged on them.
     *
     * <p>Output directories are keyed by pair, not by attempt --
     * {@code new File(job.logPath).getParentFile()}, where {@code logPath} is the
     * {@code JobPairs.getLogFilePath(pair)} JobManager submits with -- so a rerun writes into
     * exactly the tree its predecessor left behind.
     *
     * @return true when nothing from a previous attempt can still be read
     */
    private boolean cleanupPreviousRunArtifacts(File outputDir) {
        if (outputDir == null || !outputDir.exists()) {
            return true;
        }
        // Checked here, not left to the per-artifact probes below: under a non-directory
        // ancestor, JDK 25 reports each probe as NoSuchFileException ("absent") while JDK 17
        // reports FileSystemException, so whether this attempt fails closed would depend on
        // the JVM.
        if (!outputDir.isDirectory()) {
            log.error(
                    "Output path " + outputDir.getAbsolutePath() + " exists but is not a" +
                            " directory; refusing to start this attempt, because its previous" +
                            " results cannot be shown to be gone");
            return false;
        }

        String[] artifacts = {
                "status.json",
                "stats.json",
                "var.out",
                "watcher.out",
                "attributes.txt",
                "stdout.txt",
                "stderr.txt"
        };

        boolean allRemoved = true;
        for (String artifact : artifacts) {
            File file = new File(outputDir, artifact);
            if (!deleteTree(file) || pathStillPresent(file)) {
                // Fail closed, not warn-and-continue. The monitor is registered immediately
                // after this returns, so a surviving status.json is read as THIS generation's
                // result before the new process has written anything -- the previous attempt's
                // outcome recorded against this one. The same reasoning covers stats.json,
                // var.out, watcher.out and attributes.txt: all are ingestion inputs.
                //
                // stdout.txt and stderr.txt are not on that list. They are the solver's own
                // output, copied back for the user rather than parsed for a status, so a
                // stale one is a cosmetic problem and blocking a run over it would be worse
                // than the fault. They are still cleared; they just do not gate the attempt.
                if (AUTHORITATIVE_INGESTION_INPUTS.contains(artifact)) {
                    allRemoved = false;
                    log.error(
                            "Stale " + artifact + " from a previous attempt survives in " +
                                    outputDir.getAbsolutePath() +
                                    "; refusing to start this attempt, because it would be" +
                                    " read as this attempt's result");
                } else {
                    log.warn("Failed to delete previous run artifact: " + file.getAbsolutePath());
                }
            }
        }

        // The per-stage snapshots, which the list above predates. They were not read by
        // anything until stage-history ingestion existed, so leaving them was harmless;
        // now they are authoritative input, and a surviving directory would let this
        // attempt be recorded with its predecessor's stage history.
        //
        // Reported rather than merely logged, unlike the files above: a stale status.json
        // is overwritten by this run, whereas a stale stage-status/2.json for a run that
        // only reaches stage 1 is never overwritten by anything.
        File staleSnapshots = new File(outputDir, STAGE_STATUS_DIRECTORY);
        boolean snapshotsRemoved = deleteTree(staleSnapshots);
        if (!snapshotsRemoved || pathStillPresent(staleSnapshots)) {
            log.error(
                    "Stale stage-status snapshots from a previous attempt survive in " +
                            outputDir.getAbsolutePath() +
                            "; refusing to start this attempt, because they would be read" +
                            " as its stage history");
            return false;
        }

        // The per-stage attributes, for the same reason and with the same consequence. The
        // directory is also the marker that this attempt's helper speaks the per-stage
        // protocol, so a survivor would both supply a previous attempt's attributes -- a
        // stage 2 file for an attempt that dies in stage 1 -- and hide an older helper's
        // legacy attributes.txt.
        File staleAttributes = new File(outputDir, STAGE_ATTRIBUTES_DIRECTORY);
        boolean attributesRemoved = deleteTree(staleAttributes);
        if (!attributesRemoved || pathStillPresent(staleAttributes)) {
            log.error(
                    "Stale stage-attributes from a previous attempt survive in " +
                            outputDir.getAbsolutePath() +
                            "; refusing to start this attempt, because they would be read" +
                            " as its attributes");
            return false;
        }

        // The per-stage measurements, likewise: a stage-stats/2.json from an attempt that reached
        // stage 2 would be recorded as the measurements of one that did not.
        File staleStats = new File(outputDir, STAGE_STATS_DIRECTORY);
        boolean statsRemoved = deleteTree(staleStats);
        if (!statsRemoved || pathStillPresent(staleStats)) {
            log.error(
                    "Stale stage-stats from a previous attempt survive in " +
                            outputDir.getAbsolutePath() +
                            "; refusing to start this attempt, because they would be read" +
                            " as its measurements");
            return false;
        }
        return allRemoved;
    }

    /** Fixed, application-defined name. Never derived from anything a job supplies. */
    private static final String STAGE_STATUS_DIRECTORY = "stage-status";

    /** Fixed, application-defined name; see {@link StageAttributeFiles}. */
    private static final String STAGE_ATTRIBUTES_DIRECTORY = StageAttributeFiles.DIRECTORY;

    /** Fixed, application-defined name; see {@link StageStatsFiles}. */
    private static final String STAGE_STATS_DIRECTORY = StageStatsFiles.DIRECTORY;

    /**
     * Artifacts a later attempt would READ as its own result, so a stale one is a wrong
     * measurement rather than untidiness. Deleting any of these must succeed before a new
     * attempt may start.
     */
    private static final java.util.Set<String> AUTHORITATIVE_INGESTION_INPUTS =
            java.util.Set.of(
                    "status.json",
                    "stats.json",
                    "var.out",
                    "watcher.out",
                    "attributes.txt");

    /** Existence of the entry itself, following no links, treating doubt as presence. */
    private boolean pathStillPresent(File path) {
        try {
            java.nio.file.Files.readAttributes(
                    path.toPath(),
                    java.nio.file.attribute.BasicFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return true;
        } catch (java.nio.file.NoSuchFileException absent) {
            return false;
        } catch (Exception e) {
            log.warn("Could not establish whether " + path + " exists; treating as present", e);
            return true;
        }
    }

    /**
     * Removes a tree without ever following a symbolic link out of it.
     *
     * <p>This matters because the tree being removed is solver-writable. A previous attempt's
     * solver can leave {@code stage-status/link -> /anywhere}, and a traversal that follows it
     * would have the next attempt's cleanup delete somebody else's files. {@code File.listFiles}
     * and {@code File.delete} establish no link boundary at all, which is what the first
     * version of this used.
     *
     * <p>{@code walkFileTree} without {@code FOLLOW_LINKS} visits a symbolic link as a file --
     * so the link itself is deleted and its target is never entered, whether the link is inside
     * the tree or is the root of it. A broken link is likewise just a file to unlink.
     *
     * @return true when nothing of the tree remains
     */
    private boolean deleteTree(File target) {
        java.nio.file.Path root = target.toPath();
        // No existence check via File.exists(): that follows links, so a dangling link would
        // report absent and be left in place. readAttributes with NOFOLLOW_LINKS asks about
        // the entry itself.
        try {
            java.nio.file.Files.readAttributes(
                    root,
                    java.nio.file.attribute.BasicFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
        } catch (java.nio.file.NoSuchFileException absent) {
            return true;
        } catch (Exception e) {
            log.error("Could not determine whether " + root + " exists", e);
            return false;
        }

        try {
            java.nio.file.Files.walkFileTree(
                    root,
                    java.util.EnumSet.noneOf(java.nio.file.FileVisitOption.class),
                    Integer.MAX_VALUE,
                    new java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                        @Override
                        public java.nio.file.FileVisitResult visitFile(
                                java.nio.file.Path file,
                                java.nio.file.attribute.BasicFileAttributes attrs)
                                throws java.io.IOException {
                            // Symbolic links arrive here rather than in preVisitDirectory,
                            // because FOLLOW_LINKS is absent. Deleting one unlinks it.
                            java.nio.file.Files.delete(file);
                            return java.nio.file.FileVisitResult.CONTINUE;
                        }

                        @Override
                        public java.nio.file.FileVisitResult postVisitDirectory(
                                java.nio.file.Path dir, java.io.IOException failure)
                                throws java.io.IOException {
                            if (failure != null) {
                                throw failure;
                            }
                            java.nio.file.Files.delete(dir);
                            return java.nio.file.FileVisitResult.CONTINUE;
                        }
                    });
            return true;
        } catch (Exception e) {
            // Reported, not swallowed. Inferring success from the root having disappeared
            // would call a partial deletion clean.
            log.error("Could not remove " + root, e);
            return false;
        }
    }

    /**
     * Executes a job. This method is called in a worker thread from the executor.
     *
     * @param job The job to execute
     */
    private void executeJob(LocalJob job) {
        job.state = LocalJob.JobState.RUNNING;
        job.startedAt = System.currentTimeMillis();

        int pairId = job.pairId;

        // CLEANUP: Delete artifacts from previous runs BEFORE registering with monitor
        // This prevents the race condition where monitor sees old status.json
        File outputDir = new File(job.logPath).getParentFile();
        if (!cleanupPreviousRunArtifacts(outputDir)) {
            // Fail closed at the attempt boundary. Starting anyway would let this run be
            // recorded with the previous attempt's stage history, which is a wrong
            // measurement -- worse than a job that visibly did not start.
            job.state = LocalJob.JobState.FAILED;
            failedJobCount.incrementAndGet();
            log.error(
                    "Refusing to execute pair " + pairId + " (execId " + job.execId +
                            "): a previous attempt's stage snapshots could not be removed." +
                            " The pair remains unresolved; no solver result or stage was" +
                            " invented from this cleanup failure.");
            job.completedAt = System.currentTimeMillis();
            activeJobs.remove(job.execId, job);
            return;
        }

        // NOTE: This thread will block for the entire duration of job execution.
        // For very long-running jobs (hours), this ties up a worker thread.
        // Monitor thread pool exhaustion via getStats() if experiencing throughput
        // issues.
        // Future optimization: Use ProcessHandle.onExit() for async job completion.

        // Register with monitor immediately after cleanup so any pre-launch backend failure
        // leaves the pair tracked/unresolved, then bind the validated CPU tracker before start.
        long monitorGeneration = -1L;
        if (pairId > 0 && jobMonitor != null) {
            monitorGeneration = jobMonitor.registerJob(
                    outputDir.getAbsolutePath(), pairId, job.attemptNo, null);
            log.info(
                    "Registered job with monitor: execId=" +
                            job.execId +
                            ", pairId=" +
                            pairId +
                            ", logDir=" +
                            outputDir.getAbsolutePath());
        } else if (pairId <= 0) {
            log.warn("Could not extract pairId from logPath: " + job.logPath);
        }

        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(jobTimeoutSeconds);

        LocalCpuAttestation.AttemptTracker tracker = null;
        try {
            // Lease a validated core for physical isolation and bind runtime/ingestion
            // CPU attestation before starting the solver process (#295, #291).
            LeasedCpuSlot leasedSlot = acquireValidLease(job, deadlineNanos);
            job.coreId = leasedSlot.core;
            LocalCpuExclusivity.CoreTopology topology = coreTopologies.get(leasedSlot.core);
            LocalCpuExclusivity.SlotReservation slotReservation = null;
            LocalCpuExclusivity.SlotCgroupState initialSlotState = null;
            if (isolationMode == LocalCpuExclusivity.IsolationMode.STRICT) {
                slotReservation = cgroupController.acquireSlot(job.execId, pairId, topology);
                job.cpuSlotReservation = slotReservation;
                try {
                    initialSlotState = cgroupController.readSlotState(slotReservation);
                } catch (LocalCpuAttestation.CpuStateReadException e) {
                    throw new IOException(
                            "Failed to verify initial strict cgroup slot state for CPU "
                                    + leasedSlot.core
                                    + ": "
                                    + e.getMessage(),
                            e);
                }
            }
            tracker = new LocalCpuAttestation.AttemptTracker(
                    pairId,
                    job.attemptNo,
                    nodeName,
                    isolationMode,
                    leasedSlot.core,
                    leasedSlot.snapshot,
                    topology,
                    slotReservation,
                    initialSlotState,
                    cgroupController,
                    cpuEnvironmentReader,
                    nanoTime,
                    processStartupGraceNanos);
            job.cpuAttestation = tracker;

            if (pairId > 0 && jobMonitor != null && monitorGeneration > 0) {
                jobMonitor.bindCpuAttestation(pairId, monitorGeneration, tracker);
            }

            log.info(
                    "DEBUG_TRACE: Starting job execution: execId=" +
                            job.execId +
                            ", pairId=" +
                            pairId +
                            ", mode=" +
                            isolationMode.getValue() +
                            ", script=" +
                            job.scriptPath +
                            ", workingDir=" +
                            job.workingDirectoryPath +
                            ", core=" +
                            job.coreId +
                            (slotReservation != null
                                    ? ", reservedSiblings=" + slotReservation.getReservedSiblingCpus()
                                    : "") +
                            ", timeout=" +
                            jobTimeoutSeconds +
                            "s");

            // Start the job process
            job.process = startJobProcess(job);
            long childPid = job.process != null ? job.process.pid() : -1L;
            if (slotReservation != null && childPid > 0) {
                try {
                    cgroupController.assignPid(slotReservation, childPid);
                } catch (IOException e) {
                    tracker.latchFailure(
                            "Failed to place child PID "
                                    + childPid
                                    + " into isolated slot cgroup: "
                                    + e.getMessage());
                    killTree(job);
                    throw e;
                }
            }
            tracker.verifyRuntime(childPid);

            // Record when the pair started. Outside container mode the job script does it
            // through SetPairStartTime; in container mode it cannot reach the database and
            // leaves the stamp to the host, as PodmanBackend and KubernetesNativeBackend do.
            // setStartTime only fills an empty start_time, and a rerun clears it.
            if (pairId > 0) {
                org.starexec.data.database.JobPairs.setStartTime(pairId);
            }

            // Update execution host mapping now that the process is alive
            if (job.process != null && job.process.isAlive() && pairId > 0) {
                recordExecutionHost(pairId);
            }

            // Wait for completion with timeout, runtime CPU attestation, and zombie detection
            boolean finished = false;
            boolean abortedForCpuViolation = false;

            while (!tracker.isViolated()) {
                long remainingMillis = TimeUnit.NANOSECONDS.toMillis(
                        deadlineNanos - System.nanoTime());
                if (remainingMillis <= 0) {
                    break;
                }
                long waitMillis = Math.min(runtimePollMillis, remainingMillis);
                if (job.process.waitFor(waitMillis, TimeUnit.MILLISECONDS)) {
                    finished = true;
                    break;
                }
                // Keep a record of the tree while the wrapper is alive: once it exits its
                // children are re-parented and can no longer be found from it.
                recordDescendants(job);
                tracker.verifyRuntime(childPid);
                if (tracker.isViolated()) {
                    abortedForCpuViolation = true;
                    log.error("Job " + job.execId + " (pairId=" + pairId
                            + ") violated its CPU allocation invariant during execution; "
                            + "killing process tree and blocking result ingestion.");
                    killTree(job);
                    finished = !job.process.isAlive();
                    break;
                }

                // Check if the job reported completion status >= 7 (Complete/Error) via file
                // This handles "zombie" processes that write status but don't exit
                if (isJobReportedComplete(job)) {
                    log.warn("Job " + job.execId
                            + " reported complete via status file but process is still running. Killing zombie process.");
                    killTree(job);
                    finished = !job.process.isAlive();
                    break;
                }
            }

            tracker.verifyRuntime(childPid);
            if (!abortedForCpuViolation && tracker.isViolated()) {
                abortedForCpuViolation = true;
                log.error("Job " + job.execId + " (pairId=" + pairId
                        + ") violated its CPU allocation invariant; result ingestion will be blocked.");
            }

            if (abortedForCpuViolation) {
                if (job.process != null && job.process.isAlive()) {
                    killTree(job);
                }
                job.state = LocalJob.JobState.FAILED;
                failedJobCount.incrementAndGet();
            } else if (!finished) {
                // Timeout - kill the process
                log.error(
                        "Job " +
                                job.execId +
                                " (pairId=" +
                                pairId +
                                " reported=" + isJobReportedComplete(job) +
                                ") exceeded timeout of " +
                                jobTimeoutSeconds +
                                " seconds, killing process");
                killTree(job);
                job.state = LocalJob.JobState.TIMEOUT;
                failedJobCount.incrementAndGet();
            } else {
                int exitCode = job.process.exitValue();
                if (exitCode == 0) {
                    job.state = LocalJob.JobState.COMPLETED;
                    completedJobCount.incrementAndGet();
                    log.info(
                            "Job " +
                                    job.execId +
                                    " (pairId=" +
                                    pairId +
                                    ") completed successfully with exit code " +
                                    exitCode);
                    // Process exit is lifecycle information, not terminal solver evidence.
                    // Keep the monitor registration so late evidence can still be ingested;
                    // without status.json the scientific result remains unresolved.
                    if (pairId > 0 && jobMonitor != null) {
                        File statusFile = new File(new File(job.logPath).getParent(), "status.json");
                        if (!statusFile.exists()) {
                            log.error(
                                    "Job " + job.execId + " (pairId=" + pairId +
                                    ") exited 0 but produced no status.json at " +
                                    statusFile.getAbsolutePath() +
                                    ". The pair remains unresolved and tracked; no solver" +
                                    " result or stage was invented from the process exit.");
                        }
                    }
                } else {
                    job.state = LocalJob.JobState.FAILED;
                    failedJobCount.incrementAndGet();
                    log.error(
                            "Job " +
                                    job.execId +
                                    " (pairId=" +
                                    pairId +
                                    ") failed with exit code: " +
                                    exitCode +
                                    ". Check " +
                                    job.logPath +
                                    " for details");
                    if (pairId > 0) {
                        log.error(
                                "Pair " + pairId + " remains unresolved and tracked: process" +
                                " exit code " + exitCode + " is not terminal solver evidence.");
                    }
                }
            }
        } catch (InterruptedException e) {
            // Job was cancelled - restore interrupt flag
            log.warn(
                    "Job " +
                            job.execId +
                            " (pairId=" +
                            pairId +
                            ") was interrupted/cancelled");
            job.state = LocalJob.JobState.CANCELLED;
            killTree(job);
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // Process creation failed - likely a user/system error
            log.error(
                    "Failed to start job " +
                            job.execId +
                            " (pairId=" +
                            pairId +
                            "): " +
                            e.getMessage() +
                            " (check script path and permissions). " +
                            "Script: " +
                            job.scriptPath +
                            ", WorkDir: " +
                            job.workingDirectoryPath,
                    e);
            job.state = LocalJob.JobState.FAILED;
            failedJobCount.incrementAndGet();
            if (pairId > 0) {
                log.error(
                        "Pair " + pairId + " remains unresolved and tracked: failure to" +
                        " start its process is not terminal solver evidence.");
            }
        } catch (Exception e) {
            // Other unexpected errors
            log.error(
                    "Unexpected error executing job " +
                            job.execId +
                            ": " +
                            e.getClass().getSimpleName() +
                            ": " +
                            e.getMessage(),
                    e);
            job.state = LocalJob.JobState.FAILED;
            failedJobCount.incrementAndGet();
            killTree(job);
            if (pairId > 0) {
                log.error(
                        "Pair " + pairId + " remains unresolved and tracked: an unexpected" +
                        " backend failure is not terminal solver evidence.");
            }
        } finally {
            if (tracker != null) {
                tracker.verifyBeforeSlotRelease();
            }
            releaseCore(job);
            job.completedAt = System.currentTimeMillis();
            // Remove from active jobs immediately, after recording that the monitor may
            // still owe this pair an ingestion (see getActiveExecutionIds).
            retainForIngestion(job);
            activeJobs.remove(job.execId, job);
        }
    }

    /**
     * Records that this pair runs on this host, which is what lists it in the cluster page's
     * node view while it runs.
     *
     * <p>The node id is looked up again while it is unknown. {@link #initialize} looks it up
     * once, but on a fresh database or a new host name the node is only registered by the first
     * cluster refresh, which runs after initialization; caching that miss left every pair of
     * the lifetime without an execution host until its statistics were written.
     */
    private void recordExecutionHost(int pairId) {
        int nodeId = cachedNodeId;
        if (nodeId <= 0) {
            nodeId = org.starexec.data.database.Cluster.getNodeIdByName(nodeName);
            if (nodeId <= 0) {
                log.warn("Could not find nodeId for " + nodeName + ". Pair " + pairId
                        + " has no execution host until its statistics are recorded; the lookup"
                        + " is retried when the next pair starts.");
                return;
            }
            cachedNodeId = nodeId;
        }
        try {
            org.starexec.data.database.JobPairs.updatePairExecutionHost(pairId, nodeId);
        } catch (Exception e) {
            log.error("Failed to update pair execution host for pair " + pairId, e);
        }
    }

    /** Remembers an execution whose pair may still have a result awaiting ingestion. */
    private void retainForIngestion(LocalJob job) {
        if (job.pairId > 0 && jobMonitor != null) {
            awaitingIngestion.put(job.execId, job.pairId);
        }
    }

    /**
     * Builds and starts the process for a job.
     *
     * @param job The job to start
     * @return The started process
     * @throws IOException If process creation fails (file not found, no
     *                     permissions, etc.)
     */
    private Process startJobProcess(LocalJob job) throws IOException {
        // Validate output directory exists and is writable
        File outputDir = new File(job.logPath).getParentFile();
        if (!outputDir.exists()) {
            if (!outputDir.mkdirs()) {
                throw new IOException(
                        "Cannot create output directory: " +
                                outputDir.getAbsolutePath());
            }
            log.info(
                    "Created output directory: " + outputDir.getAbsolutePath());
        }

        if (!outputDir.isDirectory()) {
            throw new IOException(
                    "Output path is not a directory: " + outputDir.getAbsolutePath());
        }

        if (!outputDir.canWrite()) {
            throw new IOException(
                    "Output directory is not writable: " +
                            outputDir.getAbsolutePath() +
                            " (check permissions, disk space)");
        }

        ProcessBuilder builder = new ProcessBuilder();

        List<String> command = new ArrayList<>();
        Path cgroupProcs =
                job.cpuSlotReservation != null ? job.cpuSlotReservation.getCgroupProcsPath() : null;
        if (cgroupProcs != null && Files.isWritable(cgroupProcs)) {
            // Enter the isolated cgroup before exec'ing taskset/solver so short-lived
            // attempts never execute outside their reserved sibling partition.
            command.add("/bin/sh");
            command.add("-c");
            command.add("printf '%s\\n' \"$$\" >> \"$1\" && shift && exec \"$@\"");
            command.add("starexec-cgroup-enter");
            command.add(cgroupProcs.toString());
        }
        command.add("taskset");
        command.add("-c");
        command.add(String.valueOf(job.coreId));

        if (useRunsolver &&
                R.RUNSOLVER_PATH != null &&
                Files.exists(Path.of(R.RUNSOLVER_PATH))) {
            // Wrap with runsolver for resource limiting
            command.add(R.RUNSOLVER_PATH);
            command.add("-w");
            command.add(job.logPath + ".watcher");
            command.add("-v");
            command.add(job.logPath + ".var");
            command.add("-W");
            command.add(String.valueOf(jobTimeoutSeconds));
            command.add("--");
            command.add(job.scriptPath);
        } else {
            // Direct execution
            if (useRunsolver) {
                log.warn(
                        "Runsolver requested but not available (path: " +
                                R.RUNSOLVER_PATH +
                                "), falling back to direct execution without resource limits");
            }
            command.add("/bin/bash");
            command.add(job.scriptPath);
        }

        builder.command(command);

        builder.directory(new File(job.workingDirectoryPath));
        builder.redirectErrorStream(true);
        builder.redirectOutput(new File(job.logPath));

        // Set environment variables for the job
        Map<String, String> env = builder.environment();
        env.put("STAREXEC_JOB_ID", String.valueOf(job.execId));
        env.put("STAREXEC_WORKING_DIR", job.workingDirectoryPath);

        // LocalBackend always uses file-based status reporting (CONTAINER_MODE)
        // Jobs write status.json instead of directly calling database functions
        // The LocalJobMonitor will read these files and update the database
        env.put("CONTAINER_MODE", "true");
        env.remove(BuildExecutionContext.OUTPUT_VARIABLE);
        if (job.buildContext != null) env.putAll(job.buildContext.environment());
        if (forceSandbox) {
            env.put("STAREXEC_FORCE_SANDBOX", "true");
        }
        env.put("STAREXEC_OUTPUT_DIR", new File(job.logPath).getParent());

        log.debug(
                "Environment for job " +
                        job.execId +
                        ": CONTAINER_MODE=true, " +
                        (forceSandbox ? "STAREXEC_FORCE_SANDBOX=true, " : "") +
                        "STAREXEC_OUTPUT_DIR=" +
                        new File(job.logPath).getParent());

        if (isRunningInContainer()) {
            log.debug(
                    "Running in container environment - CONTAINER_MODE enabled for job " +
                            job.execId);
        } else {
            log.debug(
                    "LocalBackend using file-based status reporting for job " +
                            job.execId);
        }

        // NOTE: Process is created without explicit resource limits.
        // If running untrusted code, STAREXEC_LOCAL_USE_RUNSOLVER must be enabled.
        if (job.buildContext != null) return startAdmittedBuild(builder, job);
        return builder.start();
    }

    private Process startAdmittedBuild(ProcessBuilder builder, LocalJob job) throws IOException {
        List<String> command = new ArrayList<>(List.of("/bin/bash", "-c",
                "IFS= read -r admission && [ \"$admission\" = start ] && exec \"$@\"",
                "starexec-build-admission"));
        command.addAll(builder.command());
        Process process = builder.command(command).start();
        job.process = process;
        try {
            String started = process.info().startInstant()
                    .orElseThrow(() -> new IOException("Local build process start identity is unavailable")).toString();
            String identity = "local:" + job.execId + ":" + process.pid() + ":" + started;
            if (!org.starexec.data.database.SolverBuildArtifacts.admitExecution(job.buildContext, identity)) {
                throw new IOException("Local build execution admission was refused");
            }
            try (var permission = process.getOutputStream()) {
                permission.write("start\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                permission.flush();
            }
            return process;
        } catch (IOException | java.sql.SQLException | RuntimeException failure) {
            try { process.getOutputStream().close(); }
            catch (IOException close) { failure.addSuppressed(close); }
            killTree(job);
            throw new IOException("Local build could not pass execution admission", failure);
        }
    }

    /**
     * Has the job script already reported a result the pair may be left holding?
     *
     * <p>A true answer kills the process on the caller's next statement, so a false positive is
     * a live solver truncated mid-run, not a tidy-up. Both halves of the test are therefore the
     * shared ones rather than local approximations of them.
     *
     * <p>Parsed with Gson because {@code status.json} is: it is written in place by the job
     * script and a read can land mid-write, so the failure that matters is a partial document,
     * and a regex answers that by matching whatever prefix happens to be there. Gson refuses it
     * instead, and a refusal here means "not terminal yet", which is the safe direction.
     *
     * <p>Terminality is {@link StatusCode#isTerminalExecutionResult()} rather than a numeric
     * {@code >= 7}. The two disagree on {@code STATUS_PROCESSING_RESULTS(19)},
     * {@code STATUS_PAUSED(20)}, {@code STATUS_PROCESSING(22)} and every code above the highest
     * defined one -- all of which mean work is still owed. The job script does not currently
     * emit any of them, so this changes no behaviour today; it stops the safety of this path
     * depending on that remaining true, which nothing tests and no comment recorded. An
     * unrecognised code resolves to {@code STATUS_UNKNOWN(0)}, which is not terminal, so the
     * process is left alone and the existing timeout path handles it.
     */
    private boolean isJobReportedComplete(LocalJob job) {
        try {
            File logDir = new File(job.logPath).getParentFile();
            if (logDir == null) {
                return false;
            }
            Path statusPath = logDir.toPath().resolve("status.json");
            if (Files.exists(statusPath, LinkOption.NOFOLLOW_LINKS)) {
                // Bounded, NOFOLLOW_LINKS read: refuses symlinks, non-regular files, and oversized payloads.
                String content = SafeArtifactFiles.readBoundedUtf8(
                        statusPath, SafeArtifactFiles.MAX_STATUS_JSON_BYTES);
                com.google.gson.JsonObject record =
                        com.google.gson.JsonParser.parseString(content).getAsJsonObject();
                if (record.has("status") && !record.get("status").isJsonNull()) {
                    int status = record.get("status").getAsInt();
                    return StatusCode.toStatusCode(status).isTerminalExecutionResult();
                }
            }
        } catch (SafeArtifactFiles.UnsafeArtifactException e) {
            log.warn("Refused unsafe status.json for zombie detection (execId=" + job.execId
                    + ", pairId=" + job.pairId + "): " + e.getMessage());
        } catch (NoSuchFileException e) {
            log.debug("Status file disappeared during zombie detection: " + e.getMessage());
        } catch (Exception e) {
            // Includes JsonSyntaxException and IllegalStateException from a document that is
            // still being written. Kept broad, and kept answering false: this method's only
            // caller reads a false as "keep waiting", which is what a half-written file means.
            log.debug("Error checking status file for zombie detection: " + e.getMessage());
        }
        return false;
    }

    /**
     * Kills a job's whole process tree and reports whether every member has exited.
     *
     * <p>The tree is bash -> runsolver -> solver. Signalling the bash wrapper alone leaves
     * the rest alive, reparented to PID 1, still burning the leased core. The descendants
     * are therefore snapshotted <em>before</em> the wrapper is signalled (afterwards they
     * are no longer its children and cannot be found), each is sent SIGTERM, and survivors
     * are sent SIGKILL after a bounded wait.
     *
     * <p>This deliberately signals individual processes, never a process group
     * ({@code kill -- -pgid}). The commented-out group kill it replaces was disabled because
     * a group signal can reach the JVM's own group and take the test runner or the
     * application down. A {@link ProcessHandle} can only name processes that were observed
     * as descendants of the job, and never the JVM itself.
     *
     * <p>Safe to call concurrently and repeatedly: calls for one job serialise, and a later
     * call finds the tree already gone. A process that re-parents itself away from the
     * wrapper before a snapshot (a double fork) is not reachable this way.
     *
     * @return true only if the wrapper and every recorded descendant have exited
     */
    private boolean killTree(LocalJob job) {
        Process process = job.process;
        if (process == null) {
            return true;
        }
        synchronized (job.killLock) {
            try {
                recordDescendants(job);
                List<ProcessHandle> tree = treeOf(job);
                for (ProcessHandle handle : tree) {
                    if (handle.isAlive()) {
                        handle.destroy();
                    }
                }
                if (!awaitExit(tree, treeKillWaitMillis)) {
                    // A member may have forked between the snapshot and the signal.
                    for (ProcessHandle handle : tree) {
                        if (handle.isAlive()) {
                            handle.descendants().forEach(job.knownTree::add);
                        }
                    }
                    tree = treeOf(job);
                    for (ProcessHandle handle : tree) {
                        if (handle.isAlive()) {
                            handle.destroyForcibly();
                        }
                    }
                    if (!awaitExit(tree, treeKillWaitMillis)) {
                        log.warn("Process tree of job " + job.execId + " did not exit after"
                                + " SIGKILL; its CPU core stays out of service until it does");
                        return false;
                    }
                }
                return true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                for (ProcessHandle handle : treeOf(job)) {
                    if (handle.isAlive()) {
                        handle.destroyForcibly();
                    }
                }
                return !isTreeAlive(job);
            }
        }
    }

    /** Adds the wrapper's current descendants to the job's recorded tree. */
    private void recordDescendants(LocalJob job) {
        Process process = job.process;
        if (process != null) {
            process.descendants().forEach(job.knownTree::add);
        }
    }

    private List<ProcessHandle> treeOf(LocalJob job) {
        List<ProcessHandle> tree = new ArrayList<>(job.knownTree);
        if (job.process != null) {
            tree.add(job.process.toHandle());
        }
        return tree;
    }

    private boolean isTreeAlive(LocalJob job) {
        for (ProcessHandle handle : treeOf(job)) {
            if (handle.isAlive()) {
                return true;
            }
        }
        return false;
    }

    private static boolean awaitExit(List<ProcessHandle> handles, long millis)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (ProcessHandle handle : handles) {
            if (!handle.isAlive()) {
                continue;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            try {
                handle.onExit().get(remaining, TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                return false;
            } catch (ExecutionException e) {
                // onExit does not complete exceptionally in practice; liveness is re-checked.
            }
            if (handle.isAlive()) {
                return false;
            }
        }
        return true;
    }

    /** Returns the validated lease and baseline global snapshot captured at launch (#295). */
    private static final class LeasedCpuSlot {
        final int core;
        final LocalCpuAttestation.SystemSnapshot snapshot;

        LeasedCpuSlot(int core, LocalCpuAttestation.SystemSnapshot snapshot) {
            this.core = core;
            this.snapshot = snapshot;
        }
    }

    /**
     * Acquires a valid CPU lease within {@code deadlineNanos}, failing over if a specific
     * lease became invalid while leaving capacity untouched on transient read failures (#295).
     */
    private LeasedCpuSlot acquireValidLease(LocalJob job, long deadlineNanos)
            throws IOException, InterruptedException {
        while (true) {
            long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMillis <= 0) {
                throw new IOException("Timeout waiting for an available valid CPU core");
            }
            long waitSlice = Math.min(runtimePollMillis, remainingMillis);
            Integer leasedCore = availableCores.poll(waitSlice, TimeUnit.MILLISECONDS);
            if (leasedCore == null) {
                if (invalidatedCores.size() >= configuredCores.size()
                        && quarantinedCores.isEmpty()) {
                    throw new IOException(
                            "No valid CPU leases remain; invalidated cores=" + invalidatedCores);
                }
                continue;
            }

            LocalCpuAttestation.SystemSnapshot snapshot;
            try {
                snapshot = readSystemSnapshotWithBoundedRetry(deadlineNanos);
            } catch (LocalCpuAttestation.CpuStateReadException e) {
                // Transient read error: return the core untouched so capacity is never lost.
                availableCores.offer(leasedCore);
                throw new IOException(
                        "Transient failure verifying CPU state before launching job "
                                + job.execId + " (pairId=" + job.pairId + "): " + e.getMessage(),
                        e);
            }

            boolean validForMode = snapshot.isCpuValid(leasedCore);
            if (validForMode && isolationMode == LocalCpuExclusivity.IsolationMode.STRICT) {
                LocalCpuExclusivity.CoreTopology topology = coreTopologies.get(leasedCore);
                if (topology == null || !topology.isCompleteStrictTopology()) {
                    validForMode = false;
                } else {
                    for (int sibling : topology.getSiblingCpus()) {
                        if (!snapshot.getOnlineCpus().contains(sibling)) {
                            validForMode = false;
                            break;
                        }
                    }
                }
            }
            if (validForMode) {
                return new LeasedCpuSlot(leasedCore, snapshot);
            }

            invalidatedCores.add(leasedCore);
            log.warn("Retiring invalidated CPU lease " + leasedCore
                    + " before launching pairId=" + job.pairId
                    + " (online=" + snapshot.getOnlineStr()
                    + ", affinity=" + snapshot.getEffectiveAffinityStr() + "); "
                    + "checking remaining valid leases.");
            if (availableCores.isEmpty()
                    && invalidatedCores.size() >= configuredCores.size()
                    && quarantinedCores.isEmpty()) {
                throw new IOException(
                        "No valid CPU leases remain after retiring CPU " + leasedCore
                                + "; invalidated cores=" + invalidatedCores);
            }
        }
    }

    private LocalCpuAttestation.SystemSnapshot readSystemSnapshotWithBoundedRetry(long deadlineNanos)
            throws LocalCpuAttestation.CpuStateReadException, InterruptedException {
        LocalCpuAttestation.CpuStateReadException lastError = null;
        for (int attempt = 1; attempt <= MAX_TRANSIENT_CPU_READ_RETRIES; attempt++) {
            try {
                return cpuEnvironmentReader.readSystemSnapshot();
            } catch (LocalCpuAttestation.CpuStateReadException e) {
                lastError = e;
                log.warn("Transient CPU state read failure (attempt " + attempt + "/"
                        + MAX_TRANSIENT_CPU_READ_RETRIES + "): " + e.getMessage());
                if (attempt < MAX_TRANSIENT_CPU_READ_RETRIES && transientRetryDelayMillis > 0) {
                    long remainingMillis = TimeUnit.NANOSECONDS.toMillis(
                            deadlineNanos - System.nanoTime());
                    if (remainingMillis <= 0) {
                        break;
                    }
                    Thread.sleep(Math.min(transientRetryDelayMillis, remainingMillis));
                }
            }
        }
        throw lastError;
    }

    /**
     * Returns the job's core to the pool only once its whole tree has exited and the core is
     * not specifically invalidated in the host environment. A tree that outlives the kill keeps
     * its core out of service: leasing it to the next pair would put two solvers on one core,
     * which the benchmark isolation policy forbids.
     */
    private void releaseCore(LocalJob job) {
        Integer core = job.coreId;
        LocalCpuExclusivity.SlotReservation slotReservation = job.cpuSlotReservation;
        job.cpuSlotReservation = null;
        if (core == null) {
            if (slotReservation != null) {
                cgroupController.releaseSlot(slotReservation);
            }
            return;
        }
        job.coreId = null;
        LocalCpuAttestation.AttemptTracker tracker = job.cpuAttestation;
        if (isTreeAlive(job) && !killTree(job)) {
            List<ProcessHandle> survivors = new ArrayList<>();
            for (ProcessHandle handle : treeOf(job)) {
                if (handle.isAlive()) {
                    survivors.add(handle);
                }
            }
            List<Integer> reservedSiblings =
                    slotReservation != null
                            ? slotReservation.getReservedCpuList()
                            : Collections.emptyList();
            quarantinedCores.put(
                    job.execId,
                    new QuarantinedCore(core, survivors, slotReservation, reservedSiblings));
            log.error("Core " + core + " of job " + job.execId + " is quarantined: "
                    + survivors.size() + " process(es) of its tree are still alive");
            for (ProcessHandle handle : survivors) {
                handle.onExit().thenRun(this::reclaimQuarantinedCores);
            }
            reclaimQuarantinedCores();
            return;
        }
        if (slotReservation != null) {
            cgroupController.releaseSlot(slotReservation);
        }
        if (tracker != null && !tracker.isLeasedCoreGloballyValidOnRelease()) {
            invalidatedCores.add(core);
            log.warn("Withholding invalidated CPU lease " + core + " after job " + job.execId
                    + " (pairId=" + job.pairId + ")");
            return;
        }
        availableCores.offer(core);
    }

    /** Returns quarantined cores whose processes have all exited to the pool. */
    private void reclaimQuarantinedCores() {
        for (Map.Entry<Integer, QuarantinedCore> entry : quarantinedCores.entrySet()) {
            QuarantinedCore quarantined = entry.getValue();
            if (!quarantined.anyAlive() && quarantinedCores.remove(entry.getKey(), quarantined)) {
                if (quarantined.slotReservation != null) {
                    cgroupController.releaseSlot(quarantined.slotReservation);
                }
                boolean valid = true;
                try {
                    LocalCpuAttestation.SystemSnapshot snapshot =
                            cpuEnvironmentReader.readSystemSnapshot();
                    valid = snapshot.isCpuValid(quarantined.core);
                    if (valid && isolationMode == LocalCpuExclusivity.IsolationMode.STRICT) {
                        for (int sibling : quarantined.reservedSiblings) {
                            if (!snapshot.getOnlineCpus().contains(sibling)) {
                                valid = false;
                                break;
                            }
                        }
                    }
                } catch (LocalCpuAttestation.CpuStateReadException e) {
                    log.warn("Transient error reading CPU state reclaiming quarantined core "
                            + quarantined.core + "; retaining capacity: " + e.getMessage());
                }
                if (valid) {
                    availableCores.offer(quarantined.core);
                    log.info("Core " + quarantined.core + " reclaimed after job " + entry.getKey()
                            + " tree exited");
                } else {
                    invalidatedCores.add(quarantined.core);
                    log.warn("Withholding invalidated quarantined CPU " + quarantined.core
                            + " after job " + entry.getKey() + " tree exited");
                }
            }
        }
    }

    /**
     * Submits a job script for execution.
     *
     * <p>
     * <strong>IMPORTANT:</strong> Jobs are queued in memory and will be lost if the
     * application restarts or crashes. For critical workloads requiring durability,
     * consider using PodmanBackend with database-backed job persistence instead.
     *
     * <p>
     * <strong>Concurrency Note:</strong> This method blocks the calling thread only
     * during
     * queue insertion. Job execution happens asynchronously in the thread pool.
     * If the bounded queue is full, a job-pair submission is deferred; a non-pair
     * maintenance submission returns {@code -1}. The job is never run on the
     * submitting thread.
     *
     * @param scriptPath           Path to the executable job script
     * @param workingDirectoryPath Working directory for job execution
     * @param logPath              Path where job output/logs should be written
     * @return Execution ID for tracking the job, or -1 on error
     * @throws SubmissionDeferredException if a job pair reaches a full or shutting-down
     *                                     executor and should remain queued
     */
    @Override
    public synchronized int submitScript(
            int pairId,
            String scriptPath,
            String workingDirectoryPath,
            String logPath) {
        return submitScriptInternal(pairId, scriptPath, workingDirectoryPath, logPath, null);
    }

    @Override
    public boolean supportsBuildStaging() { return true; }

    @Override
    public synchronized int submitScript(int pairId, String scriptPath, String workingDirectoryPath,
                                          String logPath, String queueName, BuildExecutionContext build) {
        return submitScriptInternal(pairId, scriptPath, workingDirectoryPath, logPath, build);
    }

    private int submitScriptInternal(int pairId, String scriptPath, String workingDirectoryPath,
                                     String logPath, BuildExecutionContext build) {
        if (executorService == null) {
            log.error("Cannot submit job: executor service is not available");
            return -1;
        }
        if (executorService.isShutdown()) {
            log.warn("Cannot submit job: executor service is shutting down");
            if (pairId > 0) {
                throw new SubmissionDeferredException(
                        "Local executor is shutting down; pair " + pairId + " stays queued");
            }
            return -1;
        }

        try {
            // Validate inputs
            File script = new File(scriptPath);
            if (!script.exists()) {
                log.error("Script file does not exist: " + scriptPath);
                return -1;
            }
            if (!script.canExecute()) {
                // Try to make it executable
                if (!script.setExecutable(true)) {
                    log.warn(
                            "Could not set execute permission on: " + scriptPath);
                }
            }

            File workDir = new File(workingDirectoryPath);
            if (!workDir.exists()) {
                if (!workDir.mkdirs()) {
                    log.error(
                            "Could not create working directory: " +
                                    workingDirectoryPath);
                    return -1;
                }
            }

            // Capture the attempt this execution belongs to (#185). Read here, after
            // JobManager has claimed the pair (and so after any rerun reset), so every result
            // write can be fenced on it and a superseded execution cannot overwrite the
            // rerun. A failed read is not guessed at -- running the pair unfenced could let a
            // superseded execution overwrite the rerun -- and it is not the pair's fault
            // either, so it defers: returning -1 would become a terminal ERROR_SGE_REJECT for
            // a healthy pair. Nothing is reserved yet (activeJobs is only written below), so
            // there is no slot to release. Maintenance jobs (pairId <= 0) carry no attempt.
            Integer attemptNo = null;
            if (pairId > 0) {
                try {
                    attemptNo = JobPairs.getCurrentAttemptNo(pairId);
                } catch (java.sql.SQLException e) {
                    log.warn("Cannot read attempt for pair " + pairId + ": " + e.getMessage(), e);
                    throw new SubmissionDeferredException(
                            "Could not read the current attempt of pair " + pairId +
                                    " (" + e.getMessage() + "); pair stays queued");
                }
            }

            if (build != null) build.requireMatches(pairId, attemptNo);

            // Create the job
            int execId = generateExecId();
            LocalJob job = new LocalJob(
                    execId,
                    pairId,
                    scriptPath,
                    workingDirectoryPath,
                    logPath);
            job.attemptNo = attemptNo;
            job.buildContext = build;

            // Publish all cancellation state before a worker can observe the job. This
            // also makes a custom caller-run handler safe: a synchronously completed job
            // removes the entry that is already present instead of being reinserted here.
            FutureTask<Void> future = new FutureTask<>(() -> {
                executeJob(job);
                return null;
            });
            job.future = future;
            activeJobs.put(execId, job);

            try {
                executorService.execute(future);
            } catch (RejectedExecutionException e) {
                future.cancel(false);
                job.state = LocalJob.JobState.CANCELLED;
                job.completedAt = System.currentTimeMillis();
                activeJobs.remove(execId, job);
                log.warn(
                        "Cannot submit job " + execId +
                                ": local executor queue is full or shutting down");
                if (pairId > 0) {
                    throw new SubmissionDeferredException(
                            "Local executor queue is full or shutting down; pair " + pairId +
                                    " stays queued");
                }
                return -1;
            } catch (RuntimeException e) {
                // Any other hand-off failure must not strand the entry registered above;
                // the outer handler reports it and returns -1.
                future.cancel(false);
                job.state = LocalJob.JobState.FAILED;
                job.completedAt = System.currentTimeMillis();
                activeJobs.remove(execId, job);
                throw e;
            }

            log.debug(
                    "Job submitted: execId=" +
                            execId +
                            ", script=" +
                            scriptPath +
                            ", activeJobs=" +
                            activeJobs.size());

            return execId;
        } catch (SubmissionDeferredException e) {
            throw e;
        } catch (Exception e) {
            log.error("Error submitting job: " + e.getMessage(), e);
            return -1;
        }
    }

    @Override
    public synchronized boolean killPair(int execId) {
        return killPairOutcome(execId) != null;
    }

    /**
     * Unlike the default, does not claim safety it has not seen: a job whose process tree
     * still has a live member (or whose core is quarantined for that reason) is UNPROVEN.
     * An execution this backend never held, or whose tree is gone, is CONFIRMED_SAFE.
     */
    @Override
    public synchronized KillOutcome killPairConfirmed(int execId) {
        KillOutcome outcome = killPairOutcome(execId);
        if (outcome != null) {
            return outcome;
        }
        QuarantinedCore quarantined = quarantinedCores.get(execId);
        return quarantined != null && quarantined.anyAlive()
                ? KillOutcome.UNPROVEN
                : KillOutcome.CONFIRMED_SAFE;
    }

    /** @return null if the execution is not held here, otherwise whether its tree is gone */
    private KillOutcome killPairOutcome(int execId) {
        LocalJob job = activeJobs.get(execId);
        if (job == null) {
            log.debug("Cannot kill job " + execId + ": not found");
            return null;
        }

        try {
            log.info("Killing job: " + execId);

            // Cancel the future (interrupts if running)
            if (job.future != null) {
                job.future.cancel(true);
            }

            // Kill the whole process tree, not only the bash wrapper
            boolean treeGone = killTree(job);

            job.state = LocalJob.JobState.CANCELLED;
            retainForIngestion(job);
            activeJobs.remove(execId, job);

            return treeGone ? KillOutcome.CONFIRMED_SAFE : KillOutcome.UNPROVEN;
        } catch (Exception e) {
            log.error("Error killing job " + execId + ": " + e.getMessage(), e);
            return null;
        }
    }

    @Override
    public synchronized boolean killAll() {
        log.info("Killing all jobs (" + activeJobs.size() + " active)");

        boolean allKilled = true;
        for (Integer execId : new ArrayList<>(activeJobs.keySet())) {
            if (!killPair(execId)) {
                allKilled = false;
            }
        }

        return allKilled;
    }

    @Override
    public synchronized String getRunningJobsStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("LocalBackend Status\n");
        sb.append("==================\n");
        sb.append("Max Concurrency: ").append(maxConcurrency).append("\n");
        sb.append("Active Jobs: ").append(getActiveJobCount()).append("\n");
        sb.append("Queued Jobs: ").append(getQueuedJobCount()).append("\n");
        sb
                .append("Completed Jobs: ")
                .append(completedJobCount.get())
                .append("\n");
        sb.append("Failed Jobs: ").append(failedJobCount.get()).append("\n");
        sb.append("\nActive Job Details:\n");
        sb.append("ID\tSTATUS\tSCRIPT\tRUNTIME\n");
        sb.append("--\t------\t------\t-------\n");

        int count = 0;
        final int MAX_DISPLAY = 100;
        for (LocalJob job : activeJobs.values()) {
            if (count++ >= MAX_DISPLAY) {
                sb
                        .append("... (showing first ")
                        .append(MAX_DISPLAY)
                        .append(" jobs)\n");
                break;
            }
            sb.append(job.getStatusLine()).append("\n");
        }

        return sb.toString();
    }

    /**
     * Executions this backend still answers for: those running or queued, plus those that
     * have exited but whose terminal result the monitor has not yet recorded (or has held
     * for intervention). Without the second group, {@code Jobs.setBrokenPairsToErrorStatus}
     * records a finished pair as {@code ERROR_SUBMIT_FAIL} in the window between process
     * exit and ingestion, and the real result is then refused as a conflicting terminal
     * status. An exited execution with no terminal {@code status.json} is not reported:
     * nothing will complete it, so it is a genuine orphan.
     */
    @Override
    public Set<Integer> getActiveExecutionIds() throws IOException {
        Set<Integer> ids = new HashSet<>(activeJobs.keySet());
        LocalJobMonitor monitor = jobMonitor;
        for (Map.Entry<Integer, Integer> entry : awaitingIngestion.entrySet()) {
            if (monitor != null && monitor.holdsUningestedResult(entry.getValue())) {
                ids.add(entry.getKey());
            } else {
                awaitingIngestion.remove(entry.getKey(), entry.getValue());
            }
        }
        return ids;
    }

    /**
     * Returns the number of currently active (running or pending) jobs.
     *
     * @return Active job count
     */
    public int getActiveJobCount() {
        return (int) activeJobs
                .values()
                .stream()
                .filter(
                        j -> j.state == LocalJob.JobState.RUNNING ||
                                j.state == LocalJob.JobState.PENDING)
                .count();
    }

    /**
     * Returns the number of jobs waiting in the queue.
     *
     * @return Queued job count
     */
    public int getQueuedJobCount() {
        return (int) activeJobs
                .values()
                .stream()
                .filter(j -> j.state == LocalJob.JobState.PENDING)
                .count();
    }

    /**
     * Returns the number of jobs currently running.
     *
     * @return Running job count
     */
    public int getRunningJobCount() {
        return (int) activeJobs
                .values()
                .stream()
                .filter(j -> j.state == LocalJob.JobState.RUNNING)
                .count();
    }

    @Override
    public String[] getWorkerNodes() {
        return new String[] { nodeName };
    }

    @Override
    public String[] getQueues() {
        return new String[] { QUEUE_NAME };
    }

    @Override
    public Map<String, String> getNodeQueueAssociations() {
        HashMap<String, String> mapping = new HashMap<>();
        mapping.put(nodeName, QUEUE_NAME);
        return mapping;
    }

    @Override
    public boolean clearNodeErrorStates() {
        return true;
    }

    // Queue management is not applicable for local backend
    @Override
    public void deleteQueue(String queueName) {
    }

    @Override
    public boolean createQueue(
            String newQueueName,
            String[] nodeNames,
            String[] sourceQueueNames) {
        return false;
    }

    @Override
    public boolean createQueueWithSlots(
            String newQueueName,
            String[] nodeNames,
            String[] sourceQueueNames,
            Integer slots) {
        return false;
    }

    @Override
    public void moveNodes(
            String destQueueName,
            String[] nodeNames,
            String[] sourceQueueNames) {
    }

    @Override
    public void moveNode(String nodeName, String queueName) {
    }

    @Override
    public void clearPairTracking(int pairId) {
        if (jobMonitor != null) {
            jobMonitor.clearPairTracking(pairId);
        }
    }

    @Override
    public void destroyIf() {
        log.info("Shutting down LocalBackend");

        // Stop the job monitor first
        if (jobMonitor != null) {
            jobMonitor.stop();
        }

        if (executorService != null) {
            executorService.shutdown();
            try {
                if (!executorService.awaitTermination(
                        gracefulShutdownSeconds,
                        TimeUnit.SECONDS)) {
                    log.warn(
                            "Forcing shutdown after " +
                                    gracefulShutdownSeconds +
                                    " seconds");
                    executorService.shutdownNow();
                    executorService.awaitTermination(10, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                log.error("Shutdown interrupted, forcing immediate shutdown");
                executorService.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        // Kill any remaining processes
        for (LocalJob job : activeJobs.values()) {
            if (job.process != null && isTreeAlive(job)) {
                killTree(job);
            }
        }
        activeJobs.clear();

        log.info("LocalBackend shutdown complete");
    }

    /**
     * Detects if the application is running inside a container (Docker, Podman,
     * Kubernetes).
     *
     * Detection methods (in order):
     * 1. Check for /.dockerenv file (Docker)
     * 2. Check for /run/.containerenv file (Podman)
     * 3. Check if /proc/1/cgroup contains "docker" or "kubepods" or "containerd"
     *
     * The result is cached since the container status won't change at runtime.
     *
     * @return true if running inside a container, false otherwise
     */
    private static boolean isRunningInContainer() {
        if (isRunningInContainer != null) {
            return isRunningInContainer;
        }

        synchronized (CONTAINER_CHECK_LOCK) {
            if (isRunningInContainer != null) {
                return isRunningInContainer;
            }

            // Check for Docker
            if (Files.exists(Path.of("/.dockerenv"))) {
                log.info("Container detected: /.dockerenv exists (Docker)");
                isRunningInContainer = true;
                return true;
            }

            // Check for Podman
            if (Files.exists(Path.of("/run/.containerenv"))) {
                log.info(
                        "Container detected: /run/.containerenv exists (Podman)");
                isRunningInContainer = true;
                return true;
            }

            // Check cgroup for container indicators
            try {
                Path cgroupPath = Path.of("/proc/1/cgroup");
                if (Files.exists(cgroupPath)) {
                    try (
                            BufferedReader reader = new BufferedReader(
                                    new FileReader(cgroupPath.toFile()))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            String lowerLine = line.toLowerCase();
                            if (lowerLine.contains("docker") ||
                                    lowerLine.contains("kubepods") ||
                                    lowerLine.contains("containerd") ||
                                    lowerLine.contains("lxc")) {
                                log.info(
                                        "Container detected via /proc/1/cgroup: " +
                                                line.trim());
                                isRunningInContainer = true;
                                return true;
                            }
                        }
                    }
                }
            } catch (IOException e) {
                log.debug(
                        "Could not read /proc/1/cgroup for container detection: " +
                                e.getMessage());
            }

            // Also check /proc/self/cgroup as a fallback
            try {
                Path selfCgroupPath = Path.of("/proc/self/cgroup");
                if (Files.exists(selfCgroupPath)) {
                    try (
                            BufferedReader reader = new BufferedReader(
                                    new FileReader(selfCgroupPath.toFile()))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            String lowerLine = line.toLowerCase();
                            if (lowerLine.contains("docker") ||
                                    lowerLine.contains("kubepods") ||
                                    lowerLine.contains("containerd") ||
                                    lowerLine.contains("lxc")) {
                                log.info(
                                        "Container detected via /proc/self/cgroup: " +
                                                line.trim());
                                isRunningInContainer = true;
                                return true;
                            }
                        }
                    }
                }
            } catch (IOException e) {
                log.debug(
                        "Could not read /proc/self/cgroup for container detection: " +
                                e.getMessage());
            }

            log.info(
                    "No container environment detected - running on bare metal/VM");
            isRunningInContainer = false;
            return false;
        }
    }

    /**
     * Loads configuration from environment variables.
     */
    private void loadConfiguration() {
        // Isolation mode and core pinning configuration
        isolationMode =
                configuredIsolationModeOverride != null
                        ? configuredIsolationModeOverride
                        : LocalCpuExclusivity.IsolationMode.parse(
                                EnvironmentConfig.getLocalIsolationMode());

        String coreList = EnvironmentConfig.getLocalCoreList();
        List<Integer> effectiveAffinity;
        List<Integer> onlineCpus;
        try {
            effectiveAffinity = cpuEnvironmentReader.readEffectiveAffinity();
            onlineCpus = cpuEnvironmentReader.readOnlineCpus();
        } catch (LocalCpuAttestation.CpuStateReadException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        if (coreList != null && !coreList.trim().isEmpty()) {
            List<Integer> parsedCores = parseConfiguredCoreList(coreList);
            configuredCores = validateConfiguredCoreList(
                    parsedCores,
                    effectiveAffinity,
                    onlineCpus,
                    siblingTopologySupplier.get());
            // Concurrency is derived only after the complete lease list is valid.
            maxConcurrency = configuredCores.size();
            log.info(
                    "Using validated core list for CPU pinning: " + configuredCores +
                            " (Concurrency: " + maxConcurrency + ")");
        } else {
            Map<Integer, List<Integer>> siblingTopology = siblingTopologySupplier.get();
            OptionalInt configuredConcurrency = getEnvOptionalInt(
                    "STAREXEC_LOCAL_CONCURRENCY");
            if (configuredConcurrency.isPresent() && configuredConcurrency.getAsInt() >= 1) {
                maxConcurrency = configuredConcurrency.getAsInt();
            } else {
                // Computed only without a valid value, so an explicit one never depends on
                // the topology that a larger default would need.
                maxConcurrency = defaultConcurrency(
                        Runtime.getRuntime().availableProcessors(),
                        effectiveAffinity,
                        onlineCpus,
                        siblingTopology);
                if (configuredConcurrency.isPresent()) {
                    log.warn(
                            "Invalid concurrency " +
                                    configuredConcurrency.getAsInt() +
                                    ", using default: " +
                                    maxConcurrency);
                }
            }
            configuredCores = selectDefaultCoreList(
                    maxConcurrency,
                    effectiveAffinity,
                    onlineCpus,
                    siblingTopology);
            log.info(
                    "STAREXEC_LOCAL_CORE_LIST not set. Using one allowed logical CPU " +
                            "from each of " + maxConcurrency + " physical cores: " +
                            configuredCores);
        }

        coreTopologies =
                LocalCpuExclusivity.readTopologies(
                        configuredCores, topologyReader, isolationMode);
        if (isolationMode == LocalCpuExclusivity.IsolationMode.STRICT) {
            LocalCpuExclusivity.validateAndPrepareStrictMode(
                    configuredCores,
                    coreTopologies,
                    effectiveAffinity,
                    onlineCpus,
                    cgroupController);
        } else {
            log.info(
                    "LocalBackend isolation mode is 'permissive' (taskset pinning without "
                            + "cpuset isolated partitions; scientific physical exclusivity will "
                            + "be marked UNQUALIFIED)");
        }

        // Job timeout
        jobTimeoutSeconds = getEnvInt(
                "STAREXEC_LOCAL_JOB_TIMEOUT_SECONDS",
                DEFAULT_JOB_TIMEOUT_SECONDS);
        if (jobTimeoutSeconds < 1) {
            jobTimeoutSeconds = DEFAULT_JOB_TIMEOUT_SECONDS;
        }

        // Graceful shutdown timeout
        gracefulShutdownSeconds = getEnvInt(
                "STAREXEC_LOCAL_GRACEFUL_SHUTDOWN_SECONDS",
                DEFAULT_GRACEFUL_SHUTDOWN_SECONDS);

        // Use runsolver - MANDATORY for running untrusted code
        useRunsolver = getEnvBoolean("STAREXEC_LOCAL_USE_RUNSOLVER", false);

        // Force sandbox usage even in container mode
        forceSandbox = getEnvBoolean("STAREXEC_LOCAL_FORCE_SANDBOX", false);

        // CRITICAL SAFETY CHECK: Enforce resource limits if executing untrusted jobs
        String runUntrusted = System.getenv(
                "STAREXEC_LOCAL_RUN_UNTRUSTED_JOBS");
        if ("true".equalsIgnoreCase(runUntrusted) && !useRunsolver) {
            log.warn(
                    "⚠️  CRITICAL SAFETY WARNING: Running untrusted jobs without resource limits! " +
                            "Set STAREXEC_LOCAL_USE_RUNSOLVER=true or disable untrusted job execution.");
        }
    }

    /**
     * Parses the operator-provided lease list without reordering it.
     *
     * <p>Each entry is one worker lease, so accepting a duplicate would let two jobs run on
     * the same logical CPU while the executor reports two independent slots.</p>
     */
    static List<Integer> parseConfiguredCoreList(String rawCoreList) {
        if (rawCoreList == null || rawCoreList.trim().isEmpty()) {
            throw new IllegalArgumentException(
                    "STAREXEC_LOCAL_CORE_LIST must contain at least one CPU ID");
        }

        String[] tokens = rawCoreList.split(",", -1);
        List<Integer> cores = new ArrayList<>(tokens.length);
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < tokens.length; i++) {
            String token = tokens[i].trim();
            if (token.isEmpty()) {
                throw new IllegalArgumentException(
                        "STAREXEC_LOCAL_CORE_LIST token " + (i + 1) +
                                " is empty; provide comma-separated integer CPU IDs");
            }

            final int cpu;
            try {
                cpu = Integer.parseInt(token);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "STAREXEC_LOCAL_CORE_LIST token " + (i + 1) + " ('" + token +
                                "') is not an integer CPU ID",
                        e);
            }
            if (cpu < 0) {
                throw new IllegalArgumentException(
                        "STAREXEC_LOCAL_CORE_LIST CPU IDs must be non-negative; token " +
                                (i + 1) + " was " + cpu);
            }
            if (!seen.add(cpu)) {
                throw new IllegalArgumentException(
                        "STAREXEC_LOCAL_CORE_LIST contains duplicate CPU ID " + cpu +
                                "; each logical CPU can back only one concurrent job");
            }
            cores.add(cpu);
        }
        return Collections.unmodifiableList(cores);
    }

    /**
     * Checks leases against the kernel affinity, online mask, and physical-core topology.
     */
    static List<Integer> validateConfiguredCoreList(
            List<Integer> cores,
            List<Integer> effectiveAffinity,
            List<Integer> onlineCpus,
            Map<Integer, List<Integer>> siblingTopology) {
        if (cores == null || cores.isEmpty()) {
            throw new IllegalArgumentException(
                    "STAREXEC_LOCAL_CORE_LIST must contain at least one CPU ID");
        }
        if (effectiveAffinity == null || effectiveAffinity.isEmpty()) {
            throw new IllegalStateException(
                    "Cannot validate STAREXEC_LOCAL_CORE_LIST: effective CPU affinity is empty");
        }
        if (onlineCpus == null || onlineCpus.isEmpty()) {
            throw new IllegalStateException(
                    "Cannot validate STAREXEC_LOCAL_CORE_LIST: online CPU list is empty");
        }

        Set<Integer> allowed = new HashSet<>(effectiveAffinity);
        Set<Integer> online = new HashSet<>(onlineCpus);
        for (int cpu : cores) {
            if (!allowed.contains(cpu)) {
                throw new IllegalArgumentException(
                        "STAREXEC_LOCAL_CORE_LIST CPU " + cpu +
                                " is outside this process's effective affinity " +
                                CpuPartitionManager.compressCpuset(effectiveAffinity));
            }
            if (!online.contains(cpu)) {
                throw new IllegalArgumentException(
                        "STAREXEC_LOCAL_CORE_LIST CPU " + cpu +
                                " is offline; online CPUs: " +
                                CpuPartitionManager.compressCpuset(onlineCpus));
            }
        }

        if (cores.size() > 1) {
            Map<Integer, List<Integer>> topology = siblingTopology == null
                    ? Collections.emptyMap()
                    : siblingTopology;
            Set<Integer> selected = new HashSet<>(cores);
            for (int cpu : cores) {
                List<Integer> siblings = topology.get(cpu);
                if (siblings == null || siblings.isEmpty()) {
                    throw new IllegalStateException(
                            "Cannot validate STAREXEC_LOCAL_CORE_LIST CPU " + cpu +
                                    ": sysfs thread_siblings_list topology is unavailable; " +
                                    "refusing multiple scientific CPU leases");
                }
                for (int sibling : siblings) {
                    if (sibling != cpu && selected.contains(sibling)) {
                        throw new IllegalArgumentException(
                                "STAREXEC_LOCAL_CORE_LIST CPUs " + cpu + " and " + sibling +
                                        " are SMT siblings on the same physical core; select " +
                                        "at most one logical CPU per physical core");
                    }
                }
            }
        }

        return Collections.unmodifiableList(new ArrayList<>(cores));
    }

    /**
     * The concurrency used when STAREXEC_LOCAL_CONCURRENCY is unset: the largest value up to
     * {@code min(4, availableProcessors)} for which {@link #selectDefaultCoreList} finds that
     * many distinct physical cores. The JVM counts logical CPUs, so on an SMT host with fewer
     * than four physical cores in the affinity (GitHub's runner: two cores, four threads) that
     * bound alone asked for more cores than exist, and startup failed with nothing configured.
     * Topology that cannot be read, or is inconsistent, still fails closed for more than one
     * lease, as it does for an explicit value.
     */
    static int defaultConcurrency(
            int availableProcessors,
            List<Integer> effectiveAffinity,
            List<Integer> onlineCpus,
            Map<Integer, List<Integer>> siblingTopology) {
        for (int concurrency = Math.min(MAX_DEFAULT_CONCURRENCY, availableProcessors);
                concurrency > 1;
                concurrency--) {
            try {
                selectDefaultCoreList(concurrency, effectiveAffinity, onlineCpus, siblingTopology);
                return concurrency;
            } catch (IllegalArgumentException fewerCoresThanRequested) {
                // selectDefaultCoreList reports only a shortfall this way; ask for one fewer.
            }
        }
        return 1;
    }

    /**
     * Selects one allowed, online logical CPU per physical core without expanding the
     * affinity inherited by this JVM.
     */
    static List<Integer> selectDefaultCoreList(
            int concurrency,
            List<Integer> effectiveAffinity,
            List<Integer> onlineCpus,
            Map<Integer, List<Integer>> siblingTopology) {
        if (concurrency < 1) {
            throw new IllegalArgumentException(
                    "STAREXEC_LOCAL_CONCURRENCY must be at least 1, but was " + concurrency);
        }
        if (effectiveAffinity == null || effectiveAffinity.isEmpty()) {
            throw new IllegalStateException(
                    "Cannot select LocalBackend CPU leases: effective CPU affinity is empty");
        }

        Set<Integer> uniqueAllowedCpus = new HashSet<>();
        for (Integer cpu : effectiveAffinity) {
            if (cpu == null || cpu < 0) {
                throw new IllegalStateException(
                        "Cannot select LocalBackend CPU leases: effective affinity contains " +
                                "an invalid CPU ID: " + cpu);
            }
            if (!uniqueAllowedCpus.add(cpu)) {
                throw new IllegalStateException(
                        "Cannot select LocalBackend CPU leases: effective affinity contains " +
                                "duplicate CPU ID " + cpu);
            }
        }
        if (concurrency > effectiveAffinity.size()) {
            throw new IllegalArgumentException(
                    "STAREXEC_LOCAL_CONCURRENCY requests " + concurrency +
                            " CPU leases, but effective affinity " +
                            CpuPartitionManager.compressCpuset(effectiveAffinity) +
                            " has an allowed CPU count of " + effectiveAffinity.size());
        }

        if (onlineCpus == null || onlineCpus.isEmpty()) {
            throw new IllegalStateException(
                    "Cannot select LocalBackend CPU leases: online CPU list is empty");
        }
        Set<Integer> online = new HashSet<>();
        for (Integer cpu : onlineCpus) {
            if (cpu == null || cpu < 0) {
                throw new IllegalStateException(
                        "Cannot select LocalBackend CPU leases: online CPU list contains " +
                                "an invalid CPU ID: " + cpu);
            }
            if (!online.add(cpu)) {
                throw new IllegalStateException(
                        "Cannot select LocalBackend CPU leases: online CPU list contains " +
                                "duplicate CPU ID " + cpu);
            }
        }

        List<Integer> schedulableCpus = new ArrayList<>();
        for (int cpu : effectiveAffinity) {
            if (online.contains(cpu)) {
                schedulableCpus.add(cpu);
            }
        }
        if (schedulableCpus.isEmpty()) {
            throw new IllegalStateException(
                    "Cannot select LocalBackend CPU leases: effective affinity " +
                            CpuPartitionManager.compressCpuset(effectiveAffinity) +
                            " contains no online CPUs");
        }
        if (concurrency > schedulableCpus.size()) {
            throw new IllegalArgumentException(
                    "STAREXEC_LOCAL_CONCURRENCY requests " + concurrency +
                            " CPU leases, but effective/online CPU intersection " +
                            CpuPartitionManager.compressCpuset(schedulableCpus) +
                            " has a schedulable CPU count of " + schedulableCpus.size());
        }

        if (concurrency == 1) {
            return Collections.singletonList(schedulableCpus.get(0));
        }

        Map<Integer, List<Integer>> topology = siblingTopology == null
                ? Collections.emptyMap()
                : siblingTopology;
        if (topology.isEmpty()) {
            throw new IllegalStateException(
                    "Cannot select multiple LocalBackend CPU leases: sysfs " +
                            "thread_siblings_list topology is unavailable");
        }

        Map<Integer, Set<Integer>> normalizedGroups = new HashMap<>();
        for (int cpu : schedulableCpus) {
            Set<Integer> group = normalizedSiblingGroup(cpu, topology, normalizedGroups);
            for (int sibling : group) {
                Set<Integer> reciprocal = normalizedSiblingGroup(
                        sibling,
                        topology,
                        normalizedGroups);
                if (!group.equals(reciprocal)) {
                    throw new IllegalStateException(
                            "Cannot select multiple LocalBackend CPU leases from asymmetric " +
                                    "thread_siblings_list topology: CPU " + cpu + " reports " +
                                    group + ", but CPU " + sibling + " reports " + reciprocal);
                }
            }
        }

        List<Integer> physicalCoreRepresentatives = new ArrayList<>();
        Set<Set<Integer>> seenPhysicalCores = new HashSet<>();
        for (int cpu : schedulableCpus) {
            Set<Integer> group = normalizedGroups.get(cpu);
            if (seenPhysicalCores.add(group)) {
                physicalCoreRepresentatives.add(cpu);
            }
        }
        if (concurrency > physicalCoreRepresentatives.size()) {
            throw new IllegalArgumentException(
                    "STAREXEC_LOCAL_CONCURRENCY requests " + concurrency +
                            " physical-core leases, but effective/online CPU intersection " +
                            CpuPartitionManager.compressCpuset(schedulableCpus) +
                            " provides only " + physicalCoreRepresentatives.size() +
                            " distinct physical core" +
                            (physicalCoreRepresentatives.size() == 1 ? "" : "s"));
        }
        return Collections.unmodifiableList(
                new ArrayList<>(physicalCoreRepresentatives.subList(0, concurrency)));
    }

    private static Set<Integer> normalizedSiblingGroup(
            int cpu,
            Map<Integer, List<Integer>> topology,
            Map<Integer, Set<Integer>> normalizedGroups) {
        Set<Integer> cached = normalizedGroups.get(cpu);
        if (cached != null) {
            return cached;
        }

        List<Integer> siblings = topology.get(cpu);
        if (siblings == null || siblings.isEmpty()) {
            throw new IllegalStateException(
                    "Cannot select multiple LocalBackend CPU leases: sysfs " +
                            "thread_siblings_list topology is unavailable for CPU " + cpu);
        }

        Set<Integer> group = new LinkedHashSet<>();
        for (Integer sibling : siblings) {
            if (sibling == null || sibling < 0) {
                throw new IllegalStateException(
                        "Malformed thread_siblings_list for CPU " + cpu +
                                ": invalid sibling CPU ID " + sibling);
            }
            if (!group.add(sibling)) {
                throw new IllegalStateException(
                        "Malformed thread_siblings_list for CPU " + cpu +
                                ": duplicate sibling CPU ID " + sibling);
            }
        }
        if (!group.contains(cpu)) {
            throw new IllegalStateException(
                    "Malformed thread_siblings_list for CPU " + cpu +
                            ": thread_siblings_list for CPU " + cpu +
                            " does not include CPU " + cpu + " itself");
        }

        Set<Integer> normalized = Collections.unmodifiableSet(group);
        normalizedGroups.put(cpu, normalized);
        return normalized;
    }

    /**
     * Reads the kernel's effective scheduler affinity for this process.
     */
    static List<Integer> readEffectiveCpuAffinity(Path statusPath) {
        final String field = "Cpus_allowed_list:";
        try (BufferedReader reader = Files.newBufferedReader(statusPath)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith(field)) {
                    String cpuset = line.substring(field.length()).trim();
                    return Collections.unmodifiableList(
                            CpuPartitionManager.expandCpuset(cpuset));
                }
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException(
                    "Cannot read LocalBackend effective CPU affinity from " + statusPath,
                    e);
        }
        throw new IllegalStateException(
                "Cannot read LocalBackend effective CPU affinity: " + statusPath +
                        " does not contain Cpus_allowed_list");
    }

    /**
     * Reads the CPUs on which Linux can currently schedule work.
     */
    static List<Integer> readOnlineCpuList(Path onlinePath) {
        if (onlinePath == null) {
            throw new IllegalStateException("Cannot read online CPU list: path is null");
        }
        try {
            String cpuset = Files.readString(onlinePath).trim();
            return Collections.unmodifiableList(
                    CpuPartitionManager.expandCpuset(cpuset));
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException(
                    "Cannot read online CPU list from " + onlinePath,
                    e);
        }
    }

    private int getEnvInt(String key, int defaultValue) {
        return getEnvOptionalInt(key).orElse(defaultValue);
    }

    /**
     * The variable's value as an integer; empty when it is unset or empty, or when it is
     * not an integer, which is logged.
     */
    private OptionalInt getEnvOptionalInt(String key) {
        String value = System.getenv(key);
        if (value != null && !value.isEmpty()) {
            try {
                return OptionalInt.of(Integer.parseInt(value.trim()));
            } catch (NumberFormatException e) {
                log.warn("Invalid integer for " + key + ": " + value);
            }
        }
        return OptionalInt.empty();
    }

    private boolean getEnvBoolean(String key, boolean defaultValue) {
        String value = System.getenv(key);
        if (value != null && !value.isEmpty()) {
            return Boolean.parseBoolean(value.trim());
        }
        return defaultValue;
    }

    /**
     * Initializes the backend.
     *
     * <p>
     * Creates the thread pool executor and sets up the node name based on the
     * hostname.
     * </p>
     *
     * @param backendRoot Not used for LocalBackend, but required by interface
     */
    @Override
    public void initialize(String backendRoot) {
        log.info("Initializing LocalBackend (concurrent mode)");

        // Load configuration
        loadConfiguration();

        // Set node name to hostname
        try {
            nodeName = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            log.warn(
                    "Could not determine hostname, using default: " + nodeName);
        }

        // Initialize available cores for CPU pinning
        invalidatedCores.clear();
        availableCores = new LinkedBlockingQueue<>();
        availableCores.addAll(configuredCores);

        // Create thread pool with custom thread factory for better naming
        ThreadFactory threadFactory = new ThreadFactory() {
            private final AtomicInteger counter = new AtomicInteger(1);

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(
                        r,
                        "LocalBackend-Worker-" + counter.getAndIncrement());
                t.setDaemon(false); // Don't die silently
                return t;
            }
        };

        // Create bounded thread pool with configurable queue size
        int queueSize = getEnvInt("STAREXEC_LOCAL_QUEUE_SIZE", 10000);
        if (queueSize < 10) {
            log.warn("Queue size too small, setting to minimum of 10");
            queueSize = 10;
        }

        executorService = new ThreadPoolExecutor(
                maxConcurrency, // Core pool size
                maxConcurrency, // Maximum pool size
                60L,
                TimeUnit.SECONDS, // Keep-alive time for idle threads
                new LinkedBlockingQueue<>(queueSize), // Work queue with bounded capacity
                threadFactory,
                new ThreadPoolExecutor.AbortPolicy()
        );

        // Create and start job completion monitor
        if (jobMonitor == null) {
            jobMonitor = new LocalJobMonitor();
        }
        jobMonitor.start();

        // Cache the node ID to avoid database queries during job submission
        cachedNodeId = org.starexec.data.database.Cluster.getNodeIdByName(nodeName);
        if (cachedNodeId <= 0) {
            log.warn("Could not find nodeId for " + nodeName + " during initialization. Pair host mapping may be delayed.");
        }

        log.info("LocalBackend initialized successfully");
        log.info("  Node name: " + nodeName);
        log.info("  Isolation mode: " + isolationMode.getValue());
        log.info("  Max concurrency: " + maxConcurrency);
        log.info("  Job timeout: " + jobTimeoutSeconds + " seconds");
        log.info("  Use runsolver: " + useRunsolver);
        log.info("  Queue size: " + queueSize);
        log.info(
                "  Graceful shutdown: " + gracefulShutdownSeconds + " seconds");

        if (!useRunsolver) {
            log.warn(
                    "⚠️  LocalBackend running WITHOUT runsolver resource limits. " +
                            "Jobs can consume unlimited CPU, memory, and I/O. " +
                            "This is acceptable ONLY for trusted code. " +
                            "For untrusted code, set STAREXEC_LOCAL_USE_RUNSOLVER=true.");
        }
    }

    /**
     * Returns backend statistics as a map for monitoring/metrics.
     *
     * @return Map of metric name to value
     */
    public Map<String, Object> getStats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("nodeName", nodeName);
        stats.put("maxConcurrency", maxConcurrency);
        stats.put("activeJobs", getActiveJobCount());
        stats.put("runningJobs", getRunningJobCount());
        stats.put("queuedJobs", getQueuedJobCount());
        stats.put("completedJobs", completedJobCount.get());
        stats.put("failedJobs", failedJobCount.get());
        stats.put("jobTimeoutSeconds", jobTimeoutSeconds);
        stats.put("useRunsolver", useRunsolver);

        // Thread pool metrics
        if (executorService instanceof ThreadPoolExecutor) {
            ThreadPoolExecutor tpe = (ThreadPoolExecutor) executorService;
            stats.put("threadPoolActiveThreads", tpe.getActiveCount());
            stats.put("threadPoolPoolSize", tpe.getPoolSize());
            stats.put("threadPoolQueueSize", tpe.getQueue().size());
            stats.put("threadPoolLargestPoolSize", tpe.getLargestPoolSize());
        }

        return stats;
    }
}
