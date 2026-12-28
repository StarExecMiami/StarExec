package org.starexec.jobs;

import org.apache.commons.codec.binary.Base64;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.starexec.backend.Backend;
import org.starexec.backend.BuildExecutionContext;
import org.starexec.backend.PairMountManifest;
import org.starexec.backend.exception.SubmissionDeferredException;
import org.starexec.config.EnvironmentConfig;
import org.starexec.constants.DB;
import org.starexec.constants.R;
import org.starexec.data.database.*;
import org.starexec.data.to.*;
import org.starexec.data.to.Queue;
import org.starexec.data.to.SolverBuildStatus.SolverBuildStatusCode;
import org.starexec.data.to.Status.StatusCode;
import org.starexec.data.to.enums.BenchmarkingFramework;
import org.starexec.data.to.pipelines.JoblineStage;
import org.starexec.data.to.pipelines.PipelineDependency;
import org.starexec.data.to.pipelines.PipelineDependency.PipelineInputType;
import org.starexec.data.to.pipelines.StageAttributes;
import org.starexec.data.to.pipelines.StageAttributes.SaveResultsOption;
import org.starexec.data.to.tuples.JobCount;
import org.starexec.exceptions.BenchmarkDependencyMissingException;
import org.starexec.exceptions.StarExecException;
import org.starexec.logger.StarLogger;
import org.starexec.servlets.UploadBenchmark;
import org.starexec.util.Timer;
import org.starexec.util.Util;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Handles all SGE interactions for job submission and maintenance
 *
 * @author Tyler Jensen
 */
public abstract class JobManager {
	private static final StarLogger log = StarLogger.getLogger(JobManager.class);

	private static String mainTemplate = null; // initialized below

	private static ConcurrentHashMap<Integer, LoadBalanceMonitor> queueToMonitor = new ConcurrentHashMap<>();

	/** The conditions that keep a queue from dispatching, so each is reported when it starts, not on every pass. */
	private static final QueueConditions queueConditions = new QueueConditions();

	/** Ends every report of a condition that lasts, so an operator knows when to expect the next one. */
	private static final String REPEATED = " Reported again every "
			+ TimeUnit.MILLISECONDS.toHours(QueueConditions.REPEAT_MILLIS)
			+ " hours while it lasts, and at INFO when it ends.";

	/**
	 * " (first seen N minutes ago)" for a condition reported again, nothing for one that starts.
	 * "First seen", not "for N minutes": the dispatcher looks only on its passes, and a deferral
	 * only while pairs wait.
	 */
	private static String lasting(long minutes) {
		return minutes > 0 ? " (first seen " + minutes + " minutes ago)" : "";
	}

	/**
	 * Returns the string representation of the LoadBalanceMonitor for the given
	 * queue.
	 *
	 * @param queueId
	 * @return The string. Note that it may be slightly out of date, as it is only
	 *         updated once per run of
	 *         JobManager.submitJobs.
	 */
	public static String getLoadRepresentationForQueue(int queueId) {
		log.debug("getLoadRepresentationForQueue", "retrieving load data for queue: " + queueId);
		LoadBalanceMonitor monitor = queueToMonitor.get(queueId);
		if (monitor != null) {
			return monitor.toString();
		}

		Queue queue = Queues.get(queueId);
		if (queue != null) {
			if (R.QUEUE_STATUS_ACTIVE.equals(queue.getStatus())) {
				LoadBalanceMonitor initializedMonitor = getMonitor(queueId);
				initializedMonitor.setUserLoadDataFormattedString();
				return initializedMonitor.toString();
			}
			return formatInactiveQueueLoadMessage(queue);
		}

		String knownQueues = queueToMonitor.keySet().toString();
		log.warn(
				"getLoadRepresentationForQueue",
				"queue not found: " + queueId
						+ "\n\tknown queues:" + knownQueues);
		return null;
	}

	private static String formatInactiveQueueLoadMessage(Queue queue) {
		String name = queue.getName() == null ? String.valueOf(queue.getId()) : queue.getName();
		return "Queue " + name + " is inactive (no active load data).\n";
	}

	/**
	 * Completely clears all load data from memory and also from the database.
	 * This function is synchronized to prevent concurrent modification
	 * of the queueToMonitor structure between this and the SubmitJobs
	 * function.
	 */
	public synchronized static void clearLoadBalanceMonitors() {
		log.debug("Clearing out all load balancing data");
		queueToMonitor = new ConcurrentHashMap<>();
		JobPairs.getAndClearTimeDeltas(-1);
	}

	public synchronized static void checkPendingJobs() {
		Timer timer = new Timer();
		try {
			Boolean devJobsOnly = false;
			log.debug("about to check if the system is paused");
			if (Jobs.isSystemPaused()) {
				if (Queues.developerJobsExist()) {
					log.info("Submitting only developer jobs");
					devJobsOnly = true;
				} else {
					log.info("Not adding more job pairs to any queues, as the system is paused");
					return;
				}
			}
			Common.logConnectionsOpen();
			log.debug("about to get all queues");

			List<Queue> queues = Queues.getAllActive();
			log.debug("found this many queues " + queues.size());
			for (Queue q : queues) {
				log.debug("about to submit to queue " + q.getId());
				int qId = q.getId();
				String qname = q.getName();
				int nodeCount = Queues.getNodes(qId).size();
				int queueSize = Queues.getSizeOfQueue(qId);
				log.debug("trying to submit on queue " + qId + " with " + nodeCount + " nodes and " + queueSize +
						" pairs");
				if (nodeCount > 0) {
					long withoutNodes = queueConditions.end(qId, QueueConditions.Kind.NO_NODES,
							System.currentTimeMillis());
					if (withoutNodes >= 0) {
						log.info("checkPendingJobs", "Queue " + qname + " has nodes again; it was first seen without"
								+ " nodes " + withoutNodes + " minute(s) ago");
					}
				}
				if (queueSize < R.NODE_MULTIPLIER * nodeCount) {
					List<Job> joblist;
					if (devJobsOnly) {
						joblist = Queues.getPendingDeveloperJobs(qId);
					} else {
						joblist = Queues.getPendingJobs(qId);
					}
					if (joblist != null && !joblist.isEmpty()) {
						log.debug("about to submit this many jobs " + joblist.size());
						submitJobs(joblist, q, queueSize, nodeCount);
					} else {
						// If we have no jobs to submit, reset the queue monitor
						// so that it is no longer tracking users. This strategy ensures
						// that it is always in the user's best interest to run job pairs.
						LoadBalanceMonitor m = queueToMonitor.get(q.getId());
						if (m != null) {
							log.info("No jobs to submit, resetting monitor for queue with id: " + q.getId());
							m.reset();
							m.setUserLoadDataFormattedString();
						}
					}
				} else if (nodeCount == 0) {
					// Distinct from "the queue is full", and it used to be reported as if
					// it were the same thing: the gate above is queueSize < MULTIPLIER *
					// nodeCount, so with no nodes it reads queueSize < 0 and is false
					// however empty the queue is. An idle queue would then log "which has
					// 0 pairs enqueued", saying nothing about the actual cause.
					//
					// Nothing else reports this either. Queue-level warnings live in
					// submitJobs, which is never reached from here, so a queue with no
					// nodes simply stopped dispatching in silence.
					logQueueHasNoNodes(q, queueSize, System.currentTimeMillis());
				} else {
					log.info("Not adding more job pairs to queue " + qname + ", which has " + queueSize +
							" pairs enqueued.");
				}
			}
		} catch (Exception e) {
			log.error("checkPendingJobs", e);
		} finally {
			log.info("checkPendingJobs", "Finished in " + timer.getTime() + " milliseconds");
		}
	}

	/**
	 * initialize mainTemplate, a string hold the jobscript customized for the
	 * current configuration (but not the current job or job pair), if it is
	 * not yet initialized.
	 *
	 * @author Aaron Stump
	 */
	protected static void initMainTemplateIf() {
		if (mainTemplate != null) {
			return;
		}
		// Read in the job script template and format it for this global configuration
		File f = new File(R.CONFIG_PATH, "sge/jobscript");
		final String loadedTemplate;
		try {
			loadedTemplate = FileUtils.readFileToString(f, StandardCharsets.UTF_8);
		} catch (IOException e) {
			log.error("Error reading the jobscript at " + f + " — job submission will be unavailable", e);
			throw new IllegalStateException("Jobscript template is unavailable at " + f, e);
		}
		mainTemplate = loadedTemplate.replace("$$DB_NAME$$", R.POSTGRES_DATABASE);

		// The generated jobscript is written world-readable into the shared data volume
		// (see writeJobScript below) and its exports are inherited by every child of the
		// shell that runs it -- including the solver, which is untrusted third-party code.
		// Under SGE the solver is launched through `sudo -u`, whose default env_reset
		// strips the environment; the container backends removed that boundary without
		// removing the export, so the migration silently widened the exposure.
		//
		// On the container backends these credentials are also dead weight: functions.bash
		// dbExec short-circuits under isContainerMode ("skipping DB query"), and the
		// job-runner image deliberately ships no postgresql client at all. So nothing is
		// lost by never substituting them, and the secret never reaches the file.
		// LocalBackend is included deliberately: it sets CONTAINER_MODE=true
		// unconditionally (LocalBackend.java:621-624, "always uses file-based status
		// reporting"), so its jobscripts never shell out to psql either and the
		// credentials are dead weight there too. Only the genuinely non-container
		// backends -- sge and oar, whose sendStatus path really does run
		// `psql ... CALL UpdatePairStatus` -- still need them substituted.
		boolean containerizedBackend =
			R.KUBERNETES_TYPE.equals(R.BACKEND_TYPE)
				|| R.K8S_TYPE.equals(R.BACKEND_TYPE)
				|| R.K8S_NATIVE_TYPE.equals(R.BACKEND_TYPE)
				|| R.PODMAN_TYPE.equals(R.BACKEND_TYPE)
				|| R.LOCAL_TYPE.equals(R.BACKEND_TYPE);
		if (containerizedBackend) {
			mainTemplate = mainTemplate.replace("$$DB_USER$$", "");
			mainTemplate = mainTemplate.replace("$$DB_PASS$$", "");
		} else {
			mainTemplate = mainTemplate.replace("$$DB_USER$$", R.COMPUTE_NODE_POSTGRES_USERNAME);
			mainTemplate = mainTemplate.replace("$$DB_PASS$$", R.COMPUTE_NODE_POSTGRES_PASSWORD);
		}
		
		// For containerized job execution, use the container-specific DB host
		// Job containers are separate from the app pod, so they can't use localhost
		String reportHost = EnvironmentConfig.getContainerDbHost();
		if (reportHost == null || reportHost.isEmpty()) {
			reportHost = R.REPORT_HOST; // Fall back to default
		}
		mainTemplate = mainTemplate.replace("$$REPORT_HOST$$", reportHost);
		
		mainTemplate = mainTemplate.replace("$$STAREXEC_DATA_DIR$$", R.STAREXEC_DATA_DIR);
		// Impose resource limits
		mainTemplate = mainTemplate.replace("$$MAX_WRITE$$", String.valueOf(R.MAX_PAIR_FILE_WRITE));
		mainTemplate = mainTemplate.replace("$$BENCH_NAME_LENGTH_MAX$$", String.valueOf(DB.BENCH_NAME_LEN));
		mainTemplate = mainTemplate.replace("$$RUNSOLVER_PATH$$", R.RUNSOLVER_PATH);
		mainTemplate = mainTemplate.replace("$$SANDBOX_USER_ONE$$", R.SANDBOX_USER_ONE);
		mainTemplate = mainTemplate.replace("$$SANDBOX_USER_TWO$$", R.SANDBOX_USER_TWO);
		mainTemplate = mainTemplate.replace("$$WORKING_DIR_BASE$$", R.BACKEND_WORKING_DIR);
		mainTemplate = mainTemplate.replace("$$SCRIPT_DIR$$", R.getScriptDir());
		mainTemplate = mainTemplate.replace("$$JOBPAR_EXECUTION_PREFIX$$", R.JOBPAIR_EXECUTION_PREFIX);
	}

	/**
	 * Gets the load balance monitor for a particular queue.
	 *
	 * @param queueId The ID of the queue to get the monitor for
	 * @return
	 */
	private static LoadBalanceMonitor getMonitor(int queueId) {
		if (!queueToMonitor.containsKey(queueId)) {
			queueToMonitor.put(queueId, new LoadBalanceMonitor());
		}
		return queueToMonitor.get(queueId);
	}

	// Builds a map from user to the SchedulingStates containing high priority jobs
	// in the schedule.
	private static void addToHighPriorityStateMap(SchedulingState state,
			Map<Integer, List<SchedulingState>> userToHighPriorityStates) {
		int userId = state.job.getUserId();
		// Add the state to the map for the user if the state represents a high priority
		// job.
		if (userToHighPriorityStates.containsKey(userId)) {
			userToHighPriorityStates.get(userId).add(state);
		} else {
			List<SchedulingState> highPriorityStatesForUser = new ArrayList<>();
			highPriorityStatesForUser.add(state);
			userToHighPriorityStates.put(userId, highPriorityStatesForUser);
		}
	}

	@SuppressWarnings("unused")
	private static void logSchedulingState(final String methodName, final SchedulingState s, final int tabLevel) {
		final StringBuilder logMessage = new StringBuilder();
		for (int i = 0; i < tabLevel; i++) {
			logMessage.append("\t");
		}

		logMessage.append("( jobId: ").append(s.job.getId()).append(", userId: ").append(s.job.getUserId())
				.append(", isHighPriority: ").append(s.job.isHighPriority()).append(", hasNext: ")
				.append(s.pairIter.hasNext()).append(" )");

		log.debug(methodName, logMessage.toString());
	}

	private static Map<Integer, JobCount> buildUserToJobCountMap(final List<Job> joblist) {
		final Map<Integer, JobCount> userToJobCountMap = new HashMap<>();
		for (final Job j : joblist) {
			final int userId = j.getUserId();
			if (!userToJobCountMap.containsKey(userId)) {
				userToJobCountMap.put(userId, new JobCount(0, 0));
			}

			JobCount jobCount = userToJobCountMap.get(userId);

			jobCount.all += 1;
			if (j.isHighPriority()) {
				jobCount.highPriority += 1;
			}
		}
		return userToJobCountMap;
	}

	private static void addToHighPriorityJobBalance(SchedulingState state,
			Map<Integer, Map<Integer, Integer>> balance) {
		final int userId = state.job.getUserId();
		if (!balance.containsKey(userId)) {
			balance.put(userId, new HashMap<>());
		}

		Map<Integer, Integer> jobIdToTimesSelected = balance.get(userId);
		jobIdToTimesSelected.put(state.job.getId(), 0);
	}

	/**
	 * Selects a high priority SchedulingState from the user's high priority states
	 * taking into consideration how many
	 * times those state have been selected previously
	 *
	 * @param userId                      the user that we need to pick a new state
	 *                                    for.
	 * @param usersHighPriorityStates     the high priority states owned by the
	 *                                    user.
	 * @param usersHighPriorityJobBalance a mapping from high priority state to the
	 *                                    number of times that state has
	 *                                    already been chosen for the user.
	 * @return
	 * @throws StarExecException
	 */
	private static SchedulingState selectHighPriorityJob(int userId, List<SchedulingState> usersHighPriorityStates,
			Map<Integer, Integer> usersHighPriorityJobBalance) throws StarExecException {
		if (usersHighPriorityStates == null || usersHighPriorityStates.isEmpty()) {
			throw new StarExecException("No active high priority states remain for userId=" + userId);
		}

		// Check if all the high priority jobs have been selected an equal number of
		// times.
		HashSet<Integer> valueSet = new HashSet<>(usersHighPriorityJobBalance.values());
		boolean allEquals = valueSet.size() == 1;

		if (allEquals) {
			// If all the high priority jobs have been selected an equal number of times,
			// randomly pick one to use.
			Random random = new Random();
			SchedulingState selectedState = usersHighPriorityStates.get(random.nextInt(usersHighPriorityStates.size()));
			int currentBalanceForState = usersHighPriorityJobBalance.getOrDefault(selectedState.job.getId(), 0);
			usersHighPriorityJobBalance.put(selectedState.job.getId(), currentBalanceForState + 1);
			return selectedState;
		}

		// Get and return the high priority job that has been selected the least number
		// of times.
		Map.Entry<Integer, Integer> minEntry = Collections.min(usersHighPriorityJobBalance.entrySet(),
				Comparator.comparing(Map.Entry::getValue));

		// Find the high priority state with the job id that has been selected the
		// minimum number of times.
		for (SchedulingState state : usersHighPriorityStates) {
			if (state.job.getId() == minEntry.getKey()) {
				usersHighPriorityJobBalance.put(state.job.getId(), minEntry.getValue() + 1);
				return state;
			}
		}

		throw new StarExecException(
				"The state with jobId=" + minEntry.getKey() + " was not in the high priority state list for" +
						"user with id=" + userId + " but it was in their high priority job balance.");

	}

	/**
	 * Submits a job to the grid engine
	 *
	 * @param joblist   The list of jobs for which we will be submitted new pairs
	 * @param q         The queue to submit on
	 * @param queueSize The number of job pairs enqueued in the given queue
	 * @param nodeCount The number of nodes in the given queue
	 */
	/**
	 * Reports a queue that has no nodes associated with it, and says which of the two
	 * causes it is.
	 *
	 * <p>The distinction is the useful part. {@code nodeCount} comes from
	 * {@code queue_assoc}, which is rebuilt each cycle from the backend's node/queue
	 * associations. If the backend also considers the queue undispatchable, the cluster
	 * genuinely has nothing for it — a drain, or a queue nothing is labelled for.
	 *
	 * <p>But if the backend reports the queue as dispatchable while StarExec counts zero
	 * nodes, the two disagree, and that disagreement has a specific cause worth naming:
	 * the node exists in the cluster but has no row in {@code nodes}, so associating it
	 * throws every cycle. That same state also makes any pair finishing on that node lose
	 * its runsolver measurements, because {@code UpdatePairRunSolverStats} resolves the
	 * node by name and raises when it is missing. Pointing at it here saves an operator
	 * from staring at a queue that mysteriously never moves.
	 *
	 * <p>Each cause is reported when it starts and again every
	 * {@link QueueConditions#REPEAT_MILLIS} while it lasts, not on every pass:
	 * {@code checkPendingJobs} logs the end, once, when the queue has nodes again.
	 */
	static void logQueueHasNoNodes(Queue q, int queueSize, long now) {
		String qname = q.getName();
		boolean backendThinksItCanRun;
		try {
			backendThinksItCanRun = R.BACKEND.isQueueDispatchable(qname);
		} catch (Exception e) {
			// Never let a diagnostic break dispatch for the other queues.
			long minutes = queueConditions.report(q.getId(), QueueConditions.Kind.NO_NODES, "no answer", now);
			if (minutes >= 0) {
				log.warn("logQueueHasNoNodes",
						"Could not ask the backend about queue " + qname + lasting(minutes) + "." + REPEATED, e);
			}
			return;
		}

		long minutes = queueConditions.report(q.getId(), QueueConditions.Kind.NO_NODES,
				backendThinksItCanRun ? "backend accepts work" : "backend refuses work", now);
		if (minutes < 0) {
			return;
		}
		String waiting = pairsWaiting(q.getId(), queueSize);
		if (backendThinksItCanRun) {
			log.error("logQueueHasNoNodes",
					"Queue " + qname + " has no nodes associated with it" + lasting(minutes) + " (" +
					waiting + "), yet the backend reports it can accept" +
					" work. StarExec's node table and the cluster disagree: most likely a node exists" +
					" in the cluster but was never registered here, so associating it fails every" +
					" cycle. Pairs finishing on such a node also lose their recorded" +
					" measurements. No pairs will be dispatched to this queue until it is fixed." +
					REPEATED);
		} else {
			log.warn("logQueueHasNoNodes",
					"Queue " + qname + " has no nodes available" + lasting(minutes) + " (" + waiting +
					"); the backend confirms it cannot accept work. No" +
					" pairs will be dispatched to this queue until a node is attached or comes back." +
					REPEATED);
		}
	}

	/**
	 * What waits for a queue that has no nodes, for its line:
	 * {@code "<n> pair(s) waiting to be submitted, <m> enqueued"}. {@code enqueued} is the count
	 * checkPendingJobs reads for its full-queue check, which only counts pairs already enqueued;
	 * a queue with no nodes never enqueues one, so the pairs that wait for it are the pending
	 * ones, counted here, only when a line is due.
	 */
	private static String pairsWaiting(int queueId, int enqueued) {
		int pending = Queues.countPendingPairs(queueId);
		return (pending < 0 ? "an unknown number of pairs" : pending + " pair(s)") +
				" waiting to be submitted, " + enqueued + " enqueued";
	}

	/**
	 * Whether the backend can take pairs from queue {@code q} on this pass. A refusal is
	 * reported when it starts and again every {@link QueueConditions#REPEAT_MILLIS} while it
	 * lasts, and its end once at INFO: on every pass, a backend that stayed unable to run
	 * anything wrote an error_logs row every 20 seconds.
	 */
	static boolean queueAcceptsWork(Queue q, long now) {
		final String methodName = "submitJobs";
		if (R.BACKEND.isQueueDispatchable(q.getName())) {
			// The backend is asked only while pairs wait, so this counts from the first
			// refusal seen, not from when the backend recovered.
			long minutes = queueConditions.end(q.getId(), QueueConditions.Kind.CANNOT_ACCEPT_WORK, now);
			if (minutes >= 0) {
				log.info(methodName, "Queue " + q.getName() + " accepts work again; it was first seen refusing work "
						+ minutes + " minute(s) ago");
			}
			return true;
		}
		long minutes = queueConditions.report(q.getId(), QueueConditions.Kind.CANNOT_ACCEPT_WORK, "refused", now);
		if (minutes >= 0) {
			log.warn(methodName, "Queue " + q.getName() + " cannot accept work at the moment" + lasting(minutes) +
					"; deferring its pairs to a later pass rather than failing them." + REPEATED);
		}
		return false;
	}

	public static void submitJobs(final List<Job> joblist, final Queue q, int queueSize, final int nodeCount) {
		final String methodName = "submitJobs";
		final LoadBalanceMonitor monitor = getMonitor(q.getId());
		Timer timer = new Timer();

		try {
			log.entry(methodName);

			// Asked once per queue per pass, before any pair is touched. A queue that
			// cannot run anything right now -- every node drained or not ready -- is
			// skipped, leaving its pairs enqueued here for a later pass.
			//
			// This cannot be done inside submitScript. That returns an execution id or an
			// error, and the error branch below records a terminal ERROR_SGE_REJECT; there
			// is no value meaning "not now". Failing pairs through a brief drain would
			// destroy a benchmark run for a condition that resolves itself, so the
			// decision belongs here, where dispatch is decided, rather than there.
			//
			// A permanently unroutable queue is a different case and is still rejected at
			// submission: it will not fix itself and should be visible.
			if (!queueAcceptsWork(q, System.currentTimeMillis())) {
				return;
			}

			initMainTemplateIf();

			// updates user load values to take into account actual job pair runtimes.
			HashMap<Integer, Integer> timeDeltas = JobPairs.getAndClearTimeDeltas(q.getId());
			if (timeDeltas != null) {
				monitor.subtractTimeDeltas(timeDeltas);
			}

			final LinkedList<SchedulingState> schedule = buildSchedule(joblist, q, queueSize, nodeCount);

			// Map from (user id) -> ( (high priority job id) -> (# of times job been
			// selected) )
			// Balances out the number of times a high priority job can be selected.
			final Map<Integer, Map<Integer, Integer>> highPriorityJobBalance = new HashMap<>();

			// maps user IDs to the total 'load' that user is responsible for on the current
			// queue,
			// where load is the sum of wallclock timeouts of all active pairs on the queue
			final Map<Integer, Long> userToCurrentQueueLoad = new HashMap<>();

			// maps user IDs to the scheduling states containing high priority jobs that the
			// user owns.
			final Map<Integer, List<SchedulingState>> userToHighPriorityStates = new HashMap<>();

			// Build the highPriorityJobBlance, userToCurrentQueueLoad, and
			// userToHighPriorityStates maps.
			// We build them all in one loop for efficiency.
			populateCurrentQueueLoadAndHighPriorityMaps(schedule, q, highPriorityJobBalance, userToCurrentQueueLoad,
					userToHighPriorityStates);

			log.info("Beginning scheduling of " + schedule.size() + " jobs on queue " + q.getName());

			/*
			 * we are going to loop through the schedule adding a few job
			 * pairs at a time to SGE.
			 */

			// transient database errors can cause us to loop forever here, and we need to
			// make sure that does not
			// happen
			final int maxLoops = 500;
			int curLoops = 0;
			scheduling:
			while (!schedule.isEmpty()) {

				curLoops++;
				if (queueSize >= R.NODE_MULTIPLIER * nodeCount) {
					log.info("Breaking out of submitJobs, with queueSize " + queueSize);
					break; // out of while (!schedule.isEmpty())

				}
				if (curLoops > maxLoops) {
					log.warn("submitJobs",
							"forcibly breaking out of JobManager.submitJobs()-- max loops exceeded");
					break;
				}

				Iterator<SchedulingState> it = schedule.iterator();

				// add all of the users that still have pending entries to the list of users
				final Map<Integer, Long> pendingUsers = new HashMap<>();
				while (it.hasNext()) {
					final SchedulingState s = it.next();
					pendingUsers.put(s.job.getUserId(), userToCurrentQueueLoad.get(s.job.getUserId()));
				}

				monitor.setUsers(pendingUsers);
				monitor.setUserLoadDataFormattedString();
				it = schedule.iterator();

				while (it.hasNext()) {
					SchedulingState s = it.next();

					if (s.deferred || !s.pairIter.hasNext()) {
						// Remove exhausted jobs and jobs deferred for this scheduling pass.
						it.remove();
						continue;
					}

					final int currentStateUserId = s.job.getUserId();
					if (!s.job.isHighPriority() && userToHighPriorityStates.containsKey(currentStateUserId)) {
						List<SchedulingState> highPriorityStates = userToHighPriorityStates.get(currentStateUserId);

						// Deferred high-priority jobs must not displace runnable ordinary work.
							highPriorityStates = highPriorityStates.stream().filter(state -> !state.deferred && state.pairIter.hasNext())
								.collect(Collectors.toList());

						// Replace the high priority states with the filtered ones.
						userToHighPriorityStates.put(currentStateUserId, highPriorityStates);
						Map<Integer, Integer> balanceForUser = highPriorityJobBalance.get(currentStateUserId);
						if (balanceForUser != null) {
							Set<Integer> activeHighPriorityIds = highPriorityStates.stream()
									.map(state -> state.job.getId())
									.collect(Collectors.toSet());
							balanceForUser.keySet().retainAll(activeHighPriorityIds);
						}

						if (highPriorityStates.isEmpty()) {
							log.trace(methodName, "No high priority states with pairs left.");
							// Remove the user from the map if they don't have any high priority jobs left
							// to look at.
							userToHighPriorityStates.remove(currentStateUserId);
							highPriorityJobBalance.remove(currentStateUserId);

							// Leave the current scheduling state as is.
						} else {
							try {
								if (!highPriorityJobBalance.containsKey(s.job.getUserId())) {
									throw new StarExecException(
											"Being in this block means there must be a high priority job user with" +
													"id=" + s.job.getUserId() + " but there was not.");
								} else {
									Map<Integer, Integer> highPriorityJobBalanceForUser = highPriorityJobBalance
											.get(s.job.getUserId());

									if (highPriorityJobBalanceForUser.entrySet().isEmpty()) {
										throw new StarExecException(
												"There should be high priority jobs for this user in the high" +
														"priority job balance but there isn't!, userId="
														+ s.job.getUserId());
									} else {
										// Change the state to a high priority one
										s = selectHighPriorityJob(s.job
												.getUserId(), highPriorityStates, highPriorityJobBalanceForUser);
									}
								}
							} catch (StarExecException e) {
								log.error(methodName, e);
								// s will not have changed.
							}
						}
					}

					log.trace("About to submit " + R.NUM_JOB_PAIRS_AT_A_TIME + " pairs " + "for job " + s.job.getId() +
							", queue = " + q.getName() + ", user = " + s.job.getUserId());
					int i = 0;
					while (i < R.NUM_JOB_PAIRS_AT_A_TIME && s.pairIter.hasNext()) {
						// skip if this user has many more pairs than some other user
						if (monitor.skipUser(s.job.getUserId())) {
							log.debug("dampening work for user with the following id " +
									s.job.getUserId());
							Long min = monitor.getMin();
							if (min == null) {
								min = -1L;
							}
							log.debug("user had already submitted " + i + " pairs in this iteration. Load = " +
									monitor.getLoad(s.job.getUserId()) + " Min = " + min);
							i = R.NUM_JOB_PAIRS_AT_A_TIME - 1; // let them submit one pair at least
						}

						final JobPair pair = s.pairIter.next();

						if (isMissingSolverOrBenchmark(pair)) {
							// The solver or benchmark was deleted. Indicate that the pair's
							// submission failed and move on
							setStatusForExistingPair(
									pair.getId(),
									Status.StatusCode.ERROR_SUBMIT_FAIL.getVal(),
									"missing solver or benchmark"
							);
							continue;
						}

						// COALESCE(sge_id, 0) as loaded, before the claim: the identity a deferred
						// submission is returned to PENDING_SUBMIT against (a rerun pair keeps its
						// previous execution id, so this is not always 0).
						final int execIdAtClaim = pair.getBackendExecId();
						JobPairs.ConditionalPairUpdateResult claimResult = JobPairs.tryMarkPendingPairEnqueued(
								pair.getId());
						if (claimResult == JobPairs.ConditionalPairUpdateResult.STALE) {
							log.debug("Skipping stale pair " + pair.getId() + " during submission");
							continue;
						}
						if (claimResult == JobPairs.ConditionalPairUpdateResult.ERROR) {
							log.error("submitJobs", "Failed to claim pending pair " + pair.getId() + " for submission");
							setStatusForExistingPair(
									pair.getId(),
									StatusCode.ERROR_SUBMIT_FAIL.getVal(),
									"pair claim failure"
							);
							continue;
						}

						log.trace("Claimed pair " + pair.getId() + " for submission");
						// Check if the benchmark for this pair has any broken dependencies.
						int benchId = pair.getBench().getId();
						log.debug("Bench id for pair about to be submitted is: " + benchId);
						try {
							log.debug("Checking bench dependencies for bench with id: " + benchId);
							if (!pair.getBenchInputs().isEmpty()) {
								List<Benchmark> brokenDependencies = Benchmarks.getBrokenBenchDependencies(benchId);
								log.debug("Found " + brokenDependencies.size() + " missing dependencies.");
								if (!brokenDependencies.isEmpty()) {
									log.debug("Skipping pair with broken bench dependency...");
									setStatusForExistingPair(
											pair.getId(),
											StatusCode.ERROR_BENCH_DEPENDENCY_MISSING.getVal(),
											"broken dependency"
									);
									continue;
								}
							} else {
								log.debug("bench had no dependencies-- skipping check");
							}
						} catch (SQLException e) {
							log.error("submitJobs", "Database error while trying to get broken bench dependencies.", e);
							// submit the pair anyway, if there are broken bench dependencies then we will
							// get a
							// submit_failed status.
						}

						monitor.changeLoad(s.job.getUserId(), s.job.getWallclockTimeout());
						i++;
						log.trace("About to submit pair " + pair.getId());

						boolean preparingBuild = s.job.isBuildJob();
						try {
							BuildExecutionContext build = null;
							if (s.job.isBuildJob() && R.BACKEND.requiresLeasedBuildStaging()) {
								if (!R.BACKEND.supportsBuildStaging()) {
									throw new SubmissionDeferredException("Backend cannot accept dedicated build staging");
								}
								try {
									build = ExecutionStorageLeases.prepareRegistered(pair.getId(),List.of(
											Path.of(R.STAREXEC_DATA_DIR),Path.of(EnvironmentConfig.getJobOutputDirectory()),
											Path.of(EnvironmentConfig.getJobLogDirectory())));
									if (build == null) throw new SubmissionDeferredException("Dedicated build context is unavailable");
								} catch (SQLException | IOException unavailable) {
									log.warn("Dedicated build preparation unavailable for pair " + pair.getId(), unavailable);
									throw new SubmissionDeferredException("Dedicated build preparation unavailable; pair stays queued");
									}
							} else {
								requireLegacyBuildDispatch(s.job, pair);
							}
							preparingBuild = false;
							// Write the script that will run this individual pair
							final WrittenJobScript writtenScript = JobManager.writeJobScriptWithDetails(
									s.jobTemplate, s.job, pair, q);
							final String scriptPath = writtenScript.scriptPath();
							log.trace("About to get the log path from the database...");
							final String logPath = JobPairs.getLogFilePath(pair);
							log.trace("Just got the log path from the database.");
							if (build == null) {
								final File file = new File(logPath);
								file.getParentFile().mkdirs();
								if (file.exists()) {
									log.debug("Deleting old log file for " + pair.getId());
									file.delete();
								}
							}
							// Submit to the grid engine

							log.trace("About to submit pair " + pair.getId());

							// The queue is passed explicitly. SGE reads it from the "#$ -q"
							// line written into the script by buildSchedule, but that line
							// is an inert comment to a backend that places work itself, so
							// such a backend had no way to learn which queue a pair
							// belonged to and could run it anywhere.
							final PairMountManifest mountManifest = R.BACKEND.supportsIsolatedJobMounts()
									? buildPairMountManifest(pair, writtenScript, logPath, build)
									: null;
							int execId = mountManifest != null
									? R.BACKEND.submitScript(pair.getId(), scriptPath, R.BACKEND_WORKING_DIR,
											logPath, q.getName(), build, mountManifest)
									: (build == null
											? R.BACKEND.submitScript(pair.getId(), scriptPath, R.BACKEND_WORKING_DIR,
													logPath, q.getName())
											: R.BACKEND.submitScript(pair.getId(), scriptPath, R.BACKEND_WORKING_DIR,
													logPath, q.getName(), build));

							log.trace("Just submitted pair " + pair.getId());

							if (R.BACKEND.isError(execId)) {
								setStatusForExistingPair(
										pair.getId(),
										StatusCode.ERROR_SGE_REJECT.getVal(),
										"backend rejection"
								);
								queueSize++;
							} else {
								if (build != null) {
									// Managed admission owns the durable binding; a late update could overwrite a rerun.
									queueSize++;
									continue;
								}
								JobPairs.ConditionalPairUpdateResult execUpdateResult = JobPairs.tryUpdateBackendExecId(
										pair.getId(), execId);
								if (execUpdateResult == JobPairs.ConditionalPairUpdateResult.UPDATED) {
									queueSize++;
								} else if (execUpdateResult == JobPairs.ConditionalPairUpdateResult.STALE) {
									settleStaleSubmission(pair.getId(), execIdAtClaim, execId);
								} else {
									cleanupSubmittedBackendWork(
											pair.getId(),
											execId,
											"persisting the backend execution id failed"
									);
									setStatusForExistingPair(
											pair.getId(),
											StatusCode.ERROR_SUBMIT_FAIL.getVal(),
											"backend execution id persistence failure"
									);
								}
							}
						} catch (SubmissionDeferredException e) {
							// MUST precede the generic catch below. The backend did not
							// attempt this submission -- capacity changed between the
							// dispatchability check and the authoritative reservation --
							// so the pair is blameless and must simply stay queued for the
							// next pass. Falling through to ERROR_SUBMIT_FAIL, or letting
							// the backend return -1 into ERROR_SGE_REJECT above, would
							// terminally kill pairs that had nothing wrong with them, one
							// per pair per scheduling pass, for a condition that resolves
							// itself. This exception is unchecked, so this ordering is the
							// entire guarantee.
							//
							// Staying queued means going back to PENDING_SUBMIT: the pair was
							// claimed to ENQUEUED above, and an ENQUEUED pair with no execution
							// is never selected again yet still counts toward queueSize, so left
							// there it strands, fills the queue, and is finally errored by
							// FIND_BROKEN_JOB_PAIRS. The backend is at capacity (or its create
							// failed with nothing left behind), so every later pair in this pass
							// would be deferred too: end the pass instead of claiming and
							// returning each of them.
							monitor.changeLoad(s.job.getUserId(), -s.job.getWallclockTimeout());
							JobPairs.ConditionalPairUpdateResult returned =
									JobPairs.tryReturnDeferredPairToPending(pair.getId(), execIdAtClaim);
							if (returned == JobPairs.ConditionalPairUpdateResult.ERROR) {
								log.error("submitJobs", "could not return deferred pair " + pair.getId() +
										" to PENDING_SUBMIT; it stays ENQUEUED without an execution");
							}
							if (preparingBuild && returned != JobPairs.ConditionalPairUpdateResult.ERROR) {
								// Build storage and recovery can be unavailable while ordinary jobs remain runnable.
								s.deferred = true;
								log.info("submitJobs", "deferring build job " + s.job.getId() + " for this pass: " + e.getMessage());
								break;
							}
							log.info(
									"submitJobs",
									"deferring pair " + pair.getId() + " (" + returned + "): " + e.getMessage() +
											"; ending this pass on queue " + q.getName()
							);
							break scheduling;
						} catch (BenchmarkDependencyMissingException e) {
							log.error("submitJobs", "ERROR_BENCHMARK for pair: " + pair.getId(), e);
							setStatusForExistingPair(
									pair.getId(),
									StatusCode.ERROR_BENCHMARK.getVal(),
									"benchmark missing"
							);
						} catch (Exception e) {
							log.error("submitJobs", "ERROR_SUBMIT_FAIL for pair: " + pair.getId(), e);
							setStatusForExistingPair(
									pair.getId(),
									StatusCode.ERROR_SUBMIT_FAIL.getVal(),
									"submit failure"
							);
						}
					}
				} // end iterating once through the schedule
			} // end looping until schedule is empty or we have submitted enough job pairs

			log.info(methodName, "Finished in " + timer.getTime() + " milliseconds");

		} catch (Exception e) {
			log.error(methodName, "Running for" + timer.getTime() + " milliseconds", e);
		}

	} // end submitJobs()

	/** A registry read is a replay guard, never permission to launch a managed execution. */
	private static void requireLegacyBuildDispatch(Job job, JobPair pair) {
		if (!job.isBuildJob()) return;
		try {
			var artifact = SolverBuildArtifacts.findCurrent(pair.getId()).orElse(null);
			if (artifact != null && (artifact.executionToken() != null || artifact.stagingPath() != null
					|| artifact.engineIdentity() != null || artifact.stoppedAt() != null
					|| artifact.storageRoot() != null || artifact.solverPath() != null
					|| !"PLANNED".equals(artifact.state()))) {
				throw new SubmissionDeferredException("Registered build requires managed dispatch or recovery");
			}
			if (SolverBuildArtifacts.hasManagedHistory(pair.getId())) {
				throw new SubmissionDeferredException("Earlier managed build attempt requires reconciliation");
			}
		} catch (SQLException unavailable) {
			log.warn("Build registry unavailable before dispatch of pair " + pair.getId(), unavailable);
			throw new SubmissionDeferredException("Build registry unavailable; pair stays queued");
		}
	}

	private static void cleanupSubmittedBackendWork(int pairId, int execId, String reason) {
		log.warn(
				"Cleaning up backend work for pair " +
				pairId +
				" with execId " +
				execId +
				" because " +
				reason);
		try {
			R.BACKEND.killPair(execId);
		} catch (Exception killException) {
			log.warn("Failed to kill backend work for pair " + pairId, killException);
		}
		try {
			R.BACKEND.clearPairTracking(pairId);
		} catch (Exception clearException) {
			log.warn("Failed to clear backend tracking for pair " + pairId, clearException);
		}
	}

	/**
	 * Stops the execution of a pair that stopped being submit-eligible while the backend was
	 * starting it -- its job was killed, deleted or paused in between -- and records what became
	 * of the pair.
	 *
	 * <p>The stop goes through {@link Backend#killPairConfirmed}, whose default still kills,
	 * because the answer decides the pair's fate: {@link JobPairs#settleStaleSubmission} settles
	 * the pair only after a confirmed stop, and otherwise records the execution id so that
	 * {@code Jobs.kill} can confirm the stop later. Backend tracking is retired only after a
	 * confirmed stop, as {@code Jobs.kill} does: an execution that may still be running stays
	 * visible to its monitor and to the backend's concurrency accounting.
	 *
	 * <p>On Kubernetes the confirmation can wait up to STAREXEC_K8S_KILL_CONFIRM_SECONDS. That
	 * holds up this pass, but only for a pair whose job changed during its own submission: a
	 * pause, kill or deletion catches at most the one pair in flight.
	 */
	private static void settleStaleSubmission(int pairId, int execIdAtClaim, int execId) {
		log.warn("Stopping execution " + execId + " of pair " + pairId +
				" because the pair is no longer submit-eligible after backend submission");
		boolean stopped = false;
		try {
			stopped = R.BACKEND.killPairConfirmed(execId) == Backend.KillOutcome.CONFIRMED_SAFE;
		} catch (Exception e) {
			log.warn("Stopping execution " + execId + " of pair " + pairId + " threw; treating the stop as unproven", e);
		}
		if (stopped) {
			try {
				R.BACKEND.clearPairTracking(pairId);
			} catch (Exception e) {
				log.warn("Failed to clear backend tracking for pair " + pairId, e);
			}
		}
		JobPairs.StaleSubmissionOutcome outcome =
				JobPairs.settleStaleSubmission(pairId, execIdAtClaim, execId, stopped);
		if (outcome == JobPairs.StaleSubmissionOutcome.ERROR) {
			log.error("submitJobs", "could not settle pair " + pairId + " after its submission went stale;" +
					" it stays ENQUEUED without the id of execution " + execId);
		} else {
			log.info("submitJobs", "pair " + pairId + ": execution " + execId +
					(stopped ? " confirmed stopped" : " not confirmed stopped") + "; " + outcome);
		}
	}

	private static void setStatusForExistingPair(int pairId, int statusCode, String context) {
		JobPairs.PairStatusLookupResult lookup = JobPairs.getPairStatusLookup(pairId);
		if (lookup.isMissing()) {
			log.debug("Skipping " + context + " status update for stale pair " + pairId);
			return;
		}
		if (lookup.isError()) {
			log.warn(
					"Could not determine whether pair " +
					pairId +
					" still exists during " +
					context +
					"; leaving status unchanged");
			return;
		}
		JobPairs.setStatusForPairAndStages(pairId, statusCode);
	}

	protected static String base64encode(String s) {
		return new String(Base64.encodeBase64(s.getBytes()));
	}

	public static String addParametersToJobscript(String jobScript, Map<String, String> replacements) {
		String[] current = new String[replacements.size()];
		String[] replace = new String[replacements.size()];
		int index = 0;
		for (String s : replacements.keySet()) {
			current[index] = s;
			replace[index] = replacements.get(s);
			index += 1;
		}
		return StringUtils.replaceEach(jobScript, current, replace);
	}

	/**
	 * Helper method that populates the highPriorityJobBalance,
	 * userToCurrentQueueLoad, and userToHighPriorityStates
	 * maps.
	 */
	private static void populateCurrentQueueLoadAndHighPriorityMaps(List<SchedulingState> schedule, Queue q,
			final Map<Integer, Map<Integer, Integer>> highPriorityJobBalance,
			final Map<Integer, Long> userToCurrentQueueLoad,
			final Map<Integer, List<SchedulingState>> userToHighPriorityStates) {
		for (SchedulingState s : schedule) {
			// Add all high priority states to the user to high priority states map.
			if (s.job.isHighPriority()) {
				addToHighPriorityStateMap(s, userToHighPriorityStates);
				addToHighPriorityJobBalance(s, highPriorityJobBalance);
			}

			if (!userToCurrentQueueLoad.containsKey(s.job.getUserId())) {
				userToCurrentQueueLoad.put(s.job.getUserId(), Queues.getUserLoadOnQueue(q.getId(), s.job.getUserId()));
			}
		}

	}

	private static Map<Integer, Boolean> getQuotaExceededMapAsync(final List<Job> jobs) {
		final Set<Integer> userIds = jobs.stream().map(Job::getUserId).collect(Collectors.toSet());
		final Map<Integer, Boolean> result = new java.util.concurrent.ConcurrentHashMap<>();
		final List<java.util.concurrent.Future<?>> futures = new ArrayList<>();
		final java.util.concurrent.ExecutorService exec = java.util.concurrent.Executors.newFixedThreadPool(
				Math.min(userIds.size(), R.MAX_THREADS));
		for (final Integer userId : userIds) {
			futures.add(exec.submit(() -> {
				// contains users that we have identified as exceeding their quota. These users
				// will be skipped
				result.put(userId, Users.isDiskQuotaExceeded(userId));
				if (result.get(userId)) {
					Jobs.pauseAllUserJobs(userId);
				}
			}));
		}
		exec.shutdown();
		for (final java.util.concurrent.Future<?> f : futures) {
			try {
				f.get();
			} catch (Exception e) {
				log.error("getQuotaExceededMapAsync", e);
			}
		}
		return result;
	}

	/**
	 * Helper method that builds the schedule to be used for scheduling.
	 */
	private static LinkedList<SchedulingState> buildSchedule(final List<Job> joblist, final Queue q, int queueSize,
			final int nodeCount) {

		Map<Integer, JobCount> userToJobCountMap = buildUserToJobCountMap(joblist);
		final LinkedList<SchedulingState> schedule = new LinkedList<>();
		// Precompute quota exceeded map in parallel to speed up scheduling.
		final Map<Integer, Boolean> quotaExceededUsers = getQuotaExceededMapAsync(joblist);
		// add all the jobs in jobList to a SchedulingState in the schedule.

		for (final Job job : joblist) {
			String jobTemplate = mainTemplate.replace("$$QUEUE$$", q.getName());
			// If we have already determined that this user has exceeded their quota, skip
			// them.
			if (Boolean.TRUE.equals(quotaExceededUsers.get(job.getUserId()))) {
				continue;
			}
			// By default we split the memory
			final String queueSlots = Jobs.getSlotsInJobQueue(job);
			// jobTemplate is a version of mainTemplate customized for this job

			jobTemplate = jobTemplate.replace("$$NUM_SLOTS$$", queueSlots);

			jobTemplate = jobTemplate.replace("$$RANDSEED$$", "" + job.getSeed());
			jobTemplate = jobTemplate.replace("$$USERID$$", "" + job.getUserId());
			jobTemplate = jobTemplate.replace("$$DISK_QUOTA$$", "" + job.getUser().getDiskQuota());
			// for every job, retrieve no more than the number of pairs that would fill the
			// queue.
			// retrieving more than this is wasteful.
			int limit = Math.max(R.NUM_JOB_PAIRS_AT_A_TIME, (nodeCount * R.NODE_MULTIPLIER) - queueSize);
			log.trace("calling Jobs.getPendingPairsDetailed for job " + job.getId() + " with limit=" + limit +
					"and queueSize=" + queueSize + " and nodeCount=" + nodeCount);
			if (job.isHighPriority()) {
				JobCount jobCount = userToJobCountMap.get(job.getUserId());
				// Assuming only high priority jobs will be scheduled this makes it so a user
				// will have just as many
				// pairs scheduled as if they had pairs scheduled from all jobs.
				limit = (limit * jobCount.all) / jobCount.highPriority;
			}
			final List<JobPair> pairs = Jobs.getPendingPairsDetailed(job, limit);
			log.trace("finished call to getPendingPairsDetailed");

			if (pairs != null && !pairs.isEmpty()) {
				final Iterator<JobPair> pairIter = pairs.iterator();
				final SchedulingState s = new SchedulingState(job, jobTemplate, pairIter);
				schedule.add(s);
			} else {
				log.trace("not adding any pairs from job " + job.getId());
			}

		}
		return schedule;
	}

	private record WrittenJobScript(
			String scriptPath,
			Path dependFilePath,
			Path pairOutputDir,
			List<Path> solverDirs,
			List<Path> processorDirs,
			List<Path> secondaryBenchPaths) {}

	private static PairMountManifest buildPairMountManifest(
			JobPair pair, WrittenJobScript written, String logPath, BuildExecutionContext build) {
		Path monitorDir = (logPath == null || logPath.trim().isEmpty())
				? Path.of(R.JOB_OUTPUT_DIRECTORY)
				: Path.of(logPath).getParent();
		if (monitorDir == null) {
			monitorDir = Path.of(R.JOB_OUTPUT_DIRECTORY);
		}
		return new PairMountManifest(
				pair.getId(),
				Path.of(written.scriptPath()),
				written.dependFilePath(),
				Path.of(R.getScriptDir()),
				written.solverDirs(),
				Path.of(pair.getBench().getPath()),
				written.secondaryBenchPaths(),
				written.processorDirs(),
				monitorDir,
				written.pairOutputDir(),
				build == null ? null : build.staging());
	}

	/**
	 * Creates a new job script file based on the given job and job pair.
	 *
	 * @param template The template to base the new script off of
	 * @param job      The job to tailor the script for
	 * @param pair     The job pair to tailor the script for
	 * @return The absolute path to the newly written script
	 */
	private static String writeJobScript(String template, Job job, JobPair pair, Queue queue) throws Exception {
		return writeJobScriptWithDetails(template, job, pair, queue).scriptPath();
	}

	private static WrittenJobScript writeJobScriptWithDetails(String template, Job job, JobPair pair, Queue queue)
			throws Exception {
		String jobScript = template;

		// all of these arrays are for containing individual attributes ordered by state
		// number for all the stages in
		// the pair.
		List<Integer> stageCpuTimeouts = new ArrayList<>();
		List<Integer> stageWallclockTimeouts = new ArrayList<>();
		List<Integer> stageNumbers = new ArrayList<>();
		List<Long> stageMemLimits = new ArrayList<>();
		List<Integer> solverIds = new ArrayList<>();
		List<String> solverNames = new ArrayList<>();
		List<String> configNames = new ArrayList<>();
		List<String> solverTimestamps = new ArrayList<>();
		List<String> solverPaths = new ArrayList<>();
		List<String> postProcessorPaths = new ArrayList<>();
		List<String> postProcessorTimeLimits = new ArrayList<>();
		List<String> preProcessorPaths = new ArrayList<>();
		List<String> preProcessorTimeLimits = new ArrayList<>();
		List<Integer> spaceIds = new ArrayList<>();
		List<String> benchInputPaths = new ArrayList<>();
		List<String> argStrings = new ArrayList<>();
		List<String> benchSuffixes = new ArrayList<>();
		List<Integer> resultsIntervals = new ArrayList<>();
		List<Integer> stdoutSaveOptions = new ArrayList<>();
		List<Integer> extraSaveOptions = new ArrayList<>();
		for (String path : pair.getBenchInputPaths()) {
			log.debug("adding the following path to benchInputPaths ");
			log.debug(path);
			benchInputPaths.add(path);
		}
		benchInputPaths
				.add(""); // just terminating this array with a blank string so the Bash array will always
							// have some
		// element
		String primaryPreprocessorPath = "";
		boolean stdOutSaveOrExtraSaveEnabled = false;
		for (JoblineStage stage : pair.getStages()) {
			int stageNumber = stage.getStageNumber();
			stageNumbers.add(stageNumber);
			StageAttributes attrs = job.getStageAttributesByStageNumber(stageNumber);
			stageCpuTimeouts.add(attrs.getCpuTimeout());
			benchSuffixes.add(attrs.getBenchSuffix());
			stageWallclockTimeouts.add(attrs.getWallclockTimeout());
			stageMemLimits.add(Util.bytesToMegabytes(attrs.getMaxMemory()));
			solverIds.add(stage.getSolver().getId());
			solverNames.add(stage.getSolver().getName());
			configNames.add(stage.getConfiguration().getName());
			solverTimestamps.add(stage.getSolver().getMostRecentUpdate());
			solverPaths.add(stage.getSolver().getPath());
			argStrings.add(JobManager.pipelineDependenciesToArgumentString(stage.getDependencies()));
			resultsIntervals.add(attrs.getResultsInterval());

			// Check if we're going to need to create a benchmark directory.
			SaveResultsOption stdoutSave = attrs.getStdoutSaveOption();
			SaveResultsOption extraSave = attrs.getExtraOutputSaveOption();
			stdOutSaveOrExtraSaveEnabled = stdoutSave == SaveResultsOption.CREATE_BENCH
					|| extraSave == SaveResultsOption.CREATE_BENCH ||
					stdOutSaveOrExtraSaveEnabled;

			stdoutSaveOptions.add(stdoutSave.getVal());
			extraSaveOptions.add(extraSave.getVal());

			if (attrs.getSpaceId() == null) {
				spaceIds.add(null);
			} else {
				Integer spaceId = Spaces.getSubSpaceIDByPath(attrs.getSpaceId(), pair.getPath());
				if (spaceId == null || spaceId == -1) {
					spaceIds.add(null);
				} else {
					spaceIds.add(spaceId);
				}
			}

			// for processors, we still need one entry per stage even though not all stages
			// have processors
			// in the Bash scripts, an empty string will be interpreted as "no processor"
			Processor p = attrs.getPostProcessor();
			if (p == null) {
				postProcessorTimeLimits.add("");
				postProcessorPaths.add("");
			} else {
				postProcessorTimeLimits.add(String.valueOf(p.getTimeLimit()));
				postProcessorPaths.add(p.getFilePath());
			}
			p = attrs.getPreProcessor();
			if (p == null) {
				preProcessorTimeLimits.add("");
				preProcessorPaths.add("");
			} else {
				preProcessorTimeLimits.add(String.valueOf(p.getTimeLimit()));
				preProcessorPaths.add(p.getFilePath());
				if (Objects.equals(stage.getStageNumber(), pair.getPrimaryStageNumber())) {
					primaryPreprocessorPath = p.getFilePath();
				}
			}
		}

		String stdoutPath = JobPairs.getPairStdout(pair);
		if (stdoutPath == null) {
			throw new StarExecException("JobPairs.getPairStdout returned null for pair " + pair.getId());
		}
		File outputFile = new File(stdoutPath);

		// if there is exactly 1 stage, we use the old output format
		if (stageNumbers.size() == 1) {
			outputFile = outputFile.getParentFile();
		}

		// maps from strings in the jobscript to the strings that should be filled in
		Map<String, String> replacements = new HashMap<>();

		// Create a new bench directory and add it to the template if this job has the
		// stdOutOption or extraSaveOption
		// enabled.
		if (stdOutSaveOrExtraSaveEnabled) {
			log.debug("Pair with id=" + pair.getId() +
					" had stdout save option or extra save option enabled. Creating benchmark directory.");
			try {
				String benchDirPath;
				if (job.getOutputBenchmarksPath() != null) {
					// Get the directory that has already been created for this job if it exists.
					benchDirPath = job.getOutputBenchmarksPath();
				} else {
					// If the bench directory was only updated this job scheduling cycle it won't in
					// the Job object
					// so we check the DB directly.
					Optional<String> benchDir = Jobs.getOutputBenchmarksPath(job.getId());
					if (benchDir.isPresent()) {
						benchDirPath = benchDir.get();
					} else {
						// Make a new directory for this job if it hasn't been done yet.
						benchDirPath = UploadBenchmark.getDirectoryForBenchmarkUpload(job.getUserId(), null)
								.getAbsolutePath();
						Jobs.setOutputBenchmarksPath(job.getId(), benchDirPath);
					}
				}
				replacements.put("$$BENCH_SAVE_PATH$$", benchDirPath);
			} catch (IOException e) {
				log.error("Could not get unique benchmark directory.", e);
			}
		} else {
			log.debug(
					"Pair with id=" + pair.getId() + " did not have stdout save option or extra save option enabled.");
		}

		// Dependencies
		Path dependFilePath = null;
		List<Path> secondaryBenchPaths = new ArrayList<>();
		for (String inputPath : benchInputPaths) {
			if (inputPath != null && !inputPath.isEmpty()) {
				secondaryBenchPaths.add(Path.of(inputPath));
			}
		}
		if (pair.getBench().getUsesDependencies()) {
			int pairBenchId = pair.getBench().getId();
			/*
			 * log.debug("Benchmark has broken deps:"+
			 * Benchmarks.benchHasBrokenDependencies(pairBenchId));
			 * if(Benchmarks.benchHasBrokenDependencies(pairBenchId)) {
			 * throw new BenchmarkDependencyMissingException(pairBenchId);
			 * }
			 */
			replacements.put("$$HAS_DEPENDS$$", "1");
			log.trace("About to get bench dependencies and then write dependency file");
			List<BenchmarkDependency> dependencies = Benchmarks.getBenchDependencies(pairBenchId);
			writeDependencyFile(pair.getId(), dependencies);
			dependFilePath = Path.of(String.format("%s/%s", R.getJobInboxDir(),
					String.format(R.DEPENDFILE_FORMAT, pair.getId())));
			if (dependencies != null) {
				for (BenchmarkDependency bd : dependencies) {
					if (bd != null && bd.getSecondaryBench() != null && bd.getSecondaryBench().getPath() != null) {
						secondaryBenchPaths.add(Path.of(bd.getSecondaryBench().getPath()));
					}
				}
			}
		} else {
			replacements.put("$$HAS_DEPENDS$$", "0");
		}
		replacements.put("$$BENCH$$", base64encode(pair.getBench().getPath()));
		replacements.put("$$PAIRID$$", "" + pair.getId());
		replacements.put("$$SPACE_PATH$$", pair.getPath());
		replacements.put("$$PRIMARY_PREPROCESSOR_PATH$$", primaryPreprocessorPath);
		replacements.put("$$PAIR_OUTPUT_DIRECTORY$$", base64encode(outputFile.getAbsolutePath()));
		replacements.put("$$MAX_RUNTIME$$", "" + Util.clamp(1, queue.getWallTimeout(), job.getWallclockTimeout()));
		replacements.put("$$MAX_CPUTIME$$", "" + Util.clamp(1, queue.getCpuTimeout(), job.getCpuTimeout()));
		replacements.put("$$MAX_MEM$$", "" + Util.bytesToMegabytes(job.getMaxMemory()));
		replacements.put("$$BENCH_ID$$", "" + pair.getBench().getId());
		replacements.put("$$SOFT_TIME_LIMIT$$", "" + job.getSoftTimeLimit());
		replacements.put("$$KILL_DELAY$$", "" + job.getKillDelay());

		replacements.put("$$BENCHMARKING_FRAMEWORK$$", job.getBenchmarkingFramework().toString());

		if (job.isBuildJob()) {
			replacements.put("$$BUILD_JOB$$", "true");
		} else {
			replacements.put("$$BUILD_JOB$$", "false");
		}

		// all arrays from above. Note that we are base64 encoding some for safety
		replacements.put("$$CPU_TIMEOUT_ARRAY$$", numsToBashArray("STAGE_CPU_TIMEOUTS", stageCpuTimeouts));
		replacements.put("$$CLOCK_TIMEOUT_ARRAY$$", numsToBashArray("STAGE_CLOCK_TIMEOUTS", stageWallclockTimeouts));
		replacements.put("$$MEM_LIMIT_ARRAY$$", numsToBashArray("STAGE_MEM_LIMITS", stageMemLimits));
		replacements.put("$$STAGE_NUMBER_ARRAY$$", numsToBashArray("STAGE_NUMBERS", stageNumbers));
		replacements.put("$$SOLVER_ID_ARRAY$$", numsToBashArray("SOLVER_IDS", solverIds));
		replacements.put("$$SOLVER_TIMESTAMP_ARRAY$$", toBashArray("SOLVER_TIMESTAMPS", solverTimestamps, false));
		// base64, like SOLVER_NAMES/SOLVER_PATHS/BENCH_INPUT_PATHS below. toBashArray with
		// base64=false writes NAME[i]="<raw>", so any quote in the value closes the string
		// and the remainder is parsed as script. Configuration names are validated at
		// creation now (Solvers.findConfigs), but encoding is what actually makes the
		// generated script independent of the value's contents -- and it also stops a name
		// containing $VAR from being expanded inside those double quotes.
		// Decoded by decodePathArrays in functions.bash.
		replacements.put("$$CONFIG_NAME_ARRAY$$", toBashArray("CONFIG_NAMES", configNames, true));
		replacements.put("$$PRE_PROCESSOR_PATH_ARRAY$$", toBashArray("PRE_PROCESSOR_PATHS", preProcessorPaths, false));
		replacements.put("$$PRE_PROCESSOR_TIME_LIMIT_ARRAY$$",
				toBashArray("PRE_PROCESSOR_TIME_LIMITS", preProcessorTimeLimits, false));
		replacements.put("$$POST_PROCESSOR_PATH_ARRAY$$",
				toBashArray("POST_PROCESSOR_PATHS", postProcessorPaths, false));
		replacements.put("$$POST_PROCESSOR_TIME_LIMIT_ARRAY$$",
				toBashArray("POST_PROCESSOR_TIME_LIMITS", postProcessorTimeLimits, false));
		replacements.put("$$SPACE_ID_ARRAY$$", numsToBashArray("SPACE_IDS", spaceIds));
		replacements.put("$$SOLVER_NAME_ARRAY$$", toBashArray("SOLVER_NAMES", solverNames, true));
		replacements.put("$$SOLVER_PATH_ARRAY$$", toBashArray("SOLVER_PATHS", solverPaths, true));
		replacements.put("$$BENCH_INPUT_ARRAY$$", toBashArray("BENCH_INPUT_PATHS", benchInputPaths, true));
		replacements.put("$$STAGE_DEPENDENCY_ARRAY$$", toBashArray("STAGE_DEPENDENCIES", argStrings, false));
		replacements.put("$$BENCH_SUFFIX_ARRAY$$", toBashArray("BENCH_SUFFIXES", benchSuffixes, true));
		replacements.put("$$RESULTS_INTERVAL_ARRAY$$", numsToBashArray("RESULTS_INTERVALS", resultsIntervals));
		replacements.put("$$STDOUT_SAVE_OPTION_ARRAY$$", numsToBashArray("STDOUT_SAVE_OPTIONS", stdoutSaveOptions));
		replacements.put("$$EXTRA_SAVE_OPTION_ARRAY$$", numsToBashArray("EXTRA_SAVE_OPTIONS", extraSaveOptions));

		String scriptPath = String.format("%s/%s", R.getJobInboxDir(), String.format(R.JOBFILE_FORMAT, pair.getId()));
		replacements.put("$$SCRIPT_PATH$$", scriptPath);
		replacements.put("$$SUPPRESS_TIMESTAMP_OPTION$$", String.valueOf(job.timestampIsSuppressed()));
		File f = new File(scriptPath);
		log.trace("Adding parameters to jobscript for pair " + pair.getId());
		jobScript = addParametersToJobscript(jobScript, replacements);

		f.delete();
		f.getParentFile().mkdirs();
		f.createNewFile();

		if (!f.setExecutable(true, false) || !f.setReadable(true, false)) {
			log.error(
					"Can't change owner permissions on jobscript file. This will prevent the grid engine from being " +
							"able to open the file. Script path: " + scriptPath);
			return new WrittenJobScript("", null, outputFile.toPath(), List.of(), List.of(), List.of());
		}

	try (FileWriter out = new FileWriter(f)) {
		out.write(jobScript);
	}

	List<Path> solverDirPaths = solverPaths.stream()
			.filter(p -> p != null && !p.isEmpty())
			.map(Path::of)
			.toList();
	List<Path> processorDirPaths = new ArrayList<>();
	if (primaryPreprocessorPath != null && !primaryPreprocessorPath.isEmpty()) {
		processorDirPaths.add(Path.of(primaryPreprocessorPath));
	}
	for (String p : preProcessorPaths) {
		if (p != null && !p.isEmpty()) {
			processorDirPaths.add(Path.of(p));
		}
	}
	for (String p : postProcessorPaths) {
		if (p != null && !p.isEmpty()) {
			processorDirPaths.add(Path.of(p));
		}
	}

	log.trace("writeJobScript finishes for pair " + pair.getId());
		return new WrittenJobScript(
				scriptPath,
				dependFilePath,
				outputFile.toPath(),
				solverDirPaths,
				processorDirPaths,
				secondaryBenchPaths);
	}

	/**
	 * Given a list of pipeline dependencies, this creates a single string
	 * containing all of the relevant arguments
	 * so that all the dependencies can be passed to the configuration.
	 *
	 * @param deps The dependencies. Must be ordered by input number to get the
	 *             correct order
	 * @return The argument string.
	 */
	public static String pipelineDependenciesToArgumentString(List<PipelineDependency> deps) {
		if (deps == null || deps.isEmpty()) {
			return "";
		}
		log.debug("creating a dependency argument string with this many deps = " + deps.size());
		StringBuilder sb = new StringBuilder();
		for (PipelineDependency dep : deps) {
			// SAVED_OUTPUT_DIR and BENCH_INPUT_DIR are variables defined in the jobscript
			if (dep.getType() == PipelineInputType.ARTIFACT) {
				sb.append("\"$SAVED_OUTPUT_DIR/");
				sb.append(dep.getDependencyId());
				sb.append("\" ");

			} else if (dep.getType() == PipelineInputType.BENCHMARK) {
				sb.append("\"$BENCH_INPUT_DIR/");
				sb.append(dep.getDependencyId());
				sb.append("\" ");
			}
		}

		return sb.toString();
	}

	/**
	 * Given the name of an array and a list of strings to put into the array,
	 * creates a string that generates the array that can be embedded into a bash
	 * script.
	 * If strs is empty, returns an empty string. Array is 0 indexed.
	 *
	 * @param arrayName The name to give the array
	 * @param strs      The strings to include, in order.
	 * @param base64    True to base64 encode all the strings and false otherwise
	 * @return The array as a String that can be embedded directly into the
	 *         jobscript.
	 */
	public static String toBashArray(String arrayName, List<String> strs, boolean base64) {
		if (strs.isEmpty()) {
			return "";
		}
		int index = 0;
		StringBuilder sb = new StringBuilder();
		for (String s : strs) {
			if (s == null) {
				s = "";
			}
			sb.append(arrayName);
			sb.append("[");
			sb.append(index);
			sb.append("]=\"");
			if (base64) {
				sb.append(base64encode(s));

			} else {
				sb.append(s);

			}
			sb.append("\"\n");
			index = index + 1;
		}
		return sb.toString();
	}

	/**
	 * Creates a String that can be inserted into a Bash script as an array where
	 * all the given numbers
	 * are in the array starting from index 0. Null is encoded as a blank string in
	 * the array
	 *
	 * @param arrayName The name of the variable holding the array in Bash
	 * @param nums      The numbers to insert into the array
	 * @return The string to insert
	 */
	public static <T extends Number> String numsToBashArray(String arrayName, List<T> nums) {
		List<String> strs = new ArrayList<>();
		for (T num : nums) {
			if (num != null) {
				strs.add(num.toString());

			} else {
				strs.add("");
			}
		}
		return toBashArray(arrayName, strs, false);
	}

	/**
	 * Writes a file containing benchmark dependencies ( note: these are NOT related
	 * to any of the pipeline
	 * dependencies)
	 * to the jobin directory for the given pair and benchmark.
	 *
	 * @param pairId
	 * @param dependencies
	 * @throws Exception
	 */
	public static void writeDependencyFile(Integer pairId, List<BenchmarkDependency> dependencies) throws Exception {
		StringBuilder sb = new StringBuilder();
		String separator = ",,,";
		log.trace("writeDependencyFile begins");
		for (BenchmarkDependency bd : dependencies) {
			sb.append(bd.getSecondaryBench().getPath());
			sb.append(separator);
			sb.append(bd.getDependencyPath());
			sb.append("\n");
		}

		String dependFilePath = String.format("%s/%s", R.getJobInboxDir(), String.format(R.DEPENDFILE_FORMAT, pairId));
		File f = new File(dependFilePath);
		// Ensure the parent directory exists (fix for Permission denied errors on fresh restore volumes)
		File parent = f.getParentFile();
		if (!parent.exists() && !parent.mkdirs()) {
			log.error("Critical Failure: Could not create job inbox directory at " + parent.getAbsolutePath());
			throw new IOException("Failed to initialize job workspace.");
		}
		f.createNewFile();

		if (!f.setExecutable(true, false) || !f.setReadable(true, false)) {
			log.error(
					"Can't change owner permissions on job dependencies file. This will prevent the grid engine from" +
							" " +
							"being able to open the file. File path: " + dependFilePath);
			return;
		}
	log.debug("dependencies file = " + sb.toString());
	try (FileWriter out = new FileWriter(f)) {
		out.write(sb.toString());
	}
	log.debug("done writing dependency file");
	}

	/**
	 * Sets up the basic information for a job, including the user who created it,
	 * its name and description, the pre- and post-processors, and the queue.
	 * <p>
	 * This does NOT add any job pairs to the job.
	 *
	 * @param userId          the id of the user who created the job
	 * @param name            the name of the job
	 * @param description     the description of the job
	 * @param preProcessorId  the id of the pre-processor for the job
	 * @param postProcessorId the id of the post-processor for the job
	 * @param queueId         the id of the queue for the job
	 * @param randomSeed      a seed to pass into preprocessors
	 * @return the new job object with the specified properties
	 */
	public static Job setupJob(int userId, String name, String description, int preProcessorId, int postProcessorId,
			int queueId, long randomSeed, int cpuLimit, int wallclockLimit, long memLimit,
			boolean suppressTimestamp, int resultsInterval, SaveResultsOption otherOutputOption,
			BenchmarkingFramework framework) {
		log.debug("Setting up job " + name);
		Job j = new Job();

		// Set the job's name, submitter user id and description
		j.setUserId(userId);
		j.setName(name);
		j.setSeed(randomSeed);
		j.setCpuTimeout(cpuLimit);
		j.setWallclockTimeout(wallclockLimit);
		j.setMaxMemory(memLimit);
		if (description != null) {
			j.setDescription(description);
		}

		j.setBenchmarkingFramework(framework);
		// Get queue and processor information from the database and put it in the job
		j.setQueue(Queues.get(queueId));
		StageAttributes attrs = new StageAttributes();
		attrs.setCpuTimeout(cpuLimit);
		attrs.setWallclockTimeout(wallclockLimit);
		attrs.setMaxMemory(memLimit);
		attrs.setStageNumber(1);
		attrs.setSpaceId(null);
		attrs.setResultsInterval(resultsInterval);
		attrs.setExtraOutputSaveOption(otherOutputOption);
		if (preProcessorId > 0) {
			attrs.setPreProcessor(Processors.get(preProcessorId));
		} else {
			attrs.setPreProcessor(null);
		}
		if (postProcessorId > 0) {
			attrs.setPostProcessor(Processors.get(postProcessorId));
		} else {
			attrs.setPostProcessor(null);
		}
		j.addStageAttributes(attrs);
		j.setSuppressTimestamp(suppressTimestamp);

		log.debug("Successfully set up job " + name);
		return j;
	}

	/**
	 * Whether a pending pair has lost an input and must not be submitted.
	 *
	 * <p>A deleted benchmark keeps its row while a pair still refers to it, so the pending
	 * pairs query returns it as an object with {@code deleted} set, never as null. Its file is
	 * gone: submitting the pair would start a worker only for the job script to fail on the
	 * copy and report a run script error.
	 *
	 * @param pair a pending pair as loaded for scheduling
	 * @return true if the pair has no primary solver, no benchmark, or a deleted benchmark
	 */
	static boolean isMissingSolverOrBenchmark(JobPair pair) {
		return pair.getPrimarySolver() == null || pair.getBench() == null || pair.getBench().isDeleted();
	}

	/**
	 * Adds to a job object the job pairs given by the selection we made (this will
	 * build it from the "choose"
	 * selection on job creation)
	 *
	 * @param j            the job to add job pairs to
	 * @param benchmarkIds A list of benchmarks to use in this job
	 * @param configIds    A list of configurations (that match in order with
	 *                     solvers) to use for the specified solvers
	 * @param spaceId      the id of the space we are adding from
	 */
	public static void buildJob(Job j, List<Integer> benchmarkIds, List<Integer> configIds, Integer spaceId) {
		// Retrieve all the benchmarks included in this job
		List<Benchmark> benchmarks = Benchmarks.get(benchmarkIds);

		// Retrieve all the solvers included in this job
		List<Solver> solvers = Solvers.getWithConfig(configIds);
		String spaceName = "job space";
		String sm = Spaces.getName(spaceId);
		if (sm != null) {
			spaceName = sm;
		}
		// The space is the same for every pair: one lookup, not one per pair.
		Space space = (benchmarks.isEmpty() || solvers.isEmpty()) ? null : Spaces.get(spaceId);
		// Pair up the solvers and benchmarks
		for (Benchmark bench : benchmarks) {
			for (Solver solver : solvers) {
				JobPair pair = new JobPair();
				pair.setBench(bench);
				JoblineStage stage = new JoblineStage();
				stage.setStageNumber(1);
				pair.setPrimaryStageNumber(1);
				stage.setNoOp(false);

				stage.setSolver(solver);
				stage.setConfiguration(solver.getConfigurations().get(0));
				pair.addStage(stage);

				pair.setSpace(space);
				pair.setPath(spaceName);
				j.addJobPair(pair);

			}
		}
	}

	/**
	 * Gets all the solvers/configs and benchmarks from a space, pairs them up, and
	 * then adds the
	 * resulting job pairs to a given job object. Accessed from running the space /
	 * keep hierarchy
	 * structure in job creation.
	 *
	 * @param spaceId the id of the space to build the job pairs from
	 * @param path    The space path to give to every job pair created by this
	 *                function
	 * @return an error message if there was a problem, and null otherwise.
	 */
	public static List<JobPair> addJobPairsFromSpace(int spaceId, String path) {
		Space space = Spaces.get(spaceId);
		// log.debug("calling addJobPairsFrom space on space ID = "+spaceId);
		// log.debug("the path for the pairs will be ");
		// log.debug(path);
		List<JobPair> pairs = new ArrayList<>();
		// Get the benchmarks and solvers from this space
		List<Benchmark> benchmarks = Benchmarks.getBySpace(spaceId);
		if (benchmarks == null) {
			return null;
		}
		// log.debug("found this many benchmarks in the space = "+benchmarks.size());
		List<Solver> solvers = Solvers.getBySpace(spaceId);
		for (Solver s : solvers) {
			List<Configuration> configs = Solvers.getConfigsForSolver(s.getId());
			for (Configuration c : configs) {
				s.addConfiguration(c);
			}

		}
		JobPair pair;
		for (Benchmark b : benchmarks) {
			for (Solver s : solvers) {
				// Get the configurations for the current solver
				for (Configuration c : s.getConfigurations()) {

					Solver clone = JobManager.cloneSolver(s);
					// Now we're going to work with this solver with this configuration
					clone.addConfiguration(c);

					pair = new JobPair();
					pair.setBench(b);
					JoblineStage stage = new JoblineStage();
					stage.setStageNumber(1);
					stage.setSolver(clone);
					stage.setConfiguration(c);
					pair.addStage(stage);

					pair.setPrimaryStageNumber(1);
					stage.setNoOp(false);

					pair.setSpace(space);
					// we are running pairs in a single space, so the path is flat
					pair.setPath(path);
					pairs.add(pair);

				}
			}
		}
		return pairs;
	}

	/**
	 * This method creates and adds the build job that compiles the solver on the
	 * woker nodes
	 *
	 * @param solverId the id of the unbuilt solver
	 * @param spaceId  the space where the solver is, at this point also the space
	 *                 where the job is added
	 * @return int jobId of the job that has been added, or -1 if failed to add job.
	 * @author Andrew Lubinus
	 */

	public static int addBuildJob(Integer solverId, Integer spaceId) {
		Solver s = Solvers.get(solverId);
		log.info("Adding build job for solver " + s.getName() + " in space: " + spaceId);
		// A queue the solver's owner can use and that is scheduled, rather than all.q whatever its
		// state; the build job's limits are that queue's (#204).
		int queueId = Queues.getQueueForSystemJob(s.getUserId());
		if (queueId < 0) {
			log.error("No active queue is available to user " + s.getUserId() + " for the build job of solver "
					+ solverId);
			return -1;
		}
		Queue q = Queues.get(queueId);
		Job j = JobManager.setupJob(s.getUserId(),
				s.getName() + " Build",
				s.getName() + " Build Job", -1, -1, queueId,
				0, q.getCpuTimeout(), q
						.getWallTimeout(),
				R.DEFAULT_PAIR_VMEM, false, 15, SaveResultsOption.SAVE, R.DEFAULT_BENCHMARKING_FRAMEWORK);

		j.setBuildJob(true);
		String spaceName = "job space";
		String sm = Spaces.getName(spaceId);
		if (sm != null) {
			spaceName = sm;
		}
		Configuration c = new Configuration();
		c.setName("starexec_build");
		c.setSolverId(solverId);
		c.setDescription("Build Configuration for solver: " + solverId);
		JobPair pair = new JobPair();
		JoblineStage stage = new JoblineStage();
		stage.setStageNumber(1);
		pair.setPrimaryStageNumber(1);
		stage.setNoOp(false);
		stage.setSolver(s);
		stage.setConfiguration(c);
		// SolverBuildRecorder finds the build job's helper benchmark by this name.
		Integer bench = UploadBenchmark.addBenchmarkFromText("dummy benchmark", R.SOLVER_BUILD_SCRIPT, s.getUserId(),
				R.NO_TYPE_PROC_ID, true);
		if (bench == null || bench <= 0) {
			Solvers.setSolverBuildStatus(s, SolverBuildStatusCode.BUILD_FAILED.getVal());
			return -1;
		}
		pair.addStage(stage);
		pair.setBench(Benchmarks.get(bench)); // This hard coded value should be changed before feature is used.
		pair.setSpace(Spaces.get(spaceId));
		pair.setPath(spaceName);
		j.addJobPair(pair);
		boolean submitSuccess = Jobs.add(j, spaceId);
		if (submitSuccess) {
			return j.getId();
		} else {
			int status = SolverBuildStatusCode.BUILD_FAILED.getVal();
			Solvers.setSolverBuildStatus(s, status);
			return -1; // error
		}
	}

	/**
	 * With the given solvers and configurations, will find all benchmarks in the
	 * current space hierarchy
	 * and create job pairs from the result. Will then return those job pairs
	 *
	 * @param spaceId   the id of the space we start in
	 * @param configIds a list of configurations to use
	 * @param path      The path to use for each job pair created.
	 * @return A HashMap that maps space IDs to all the job pairs in that space.
	 *         These can then be added to a job in
	 *         any
	 *         desirable order
	 */
	public static List<JobPair> addJobPairsFromSpace(int spaceId, String path, List<Integer> configIds) {
		try {
			List<Solver> solvers = Solvers.getWithConfig(configIds);
			List<Benchmark> benchmarks = Benchmarks.getBySpace(spaceId);

			// The space is the same for every pair: one lookup, not one per pair.
			Space space = (benchmarks.isEmpty() || solvers.isEmpty()) ? null : Spaces.get(spaceId);
			// Pair up the solvers and benchmarks
			List<JobPair> curPairs = new ArrayList<>();
			for (Benchmark bench : benchmarks) {
				for (Solver solver : solvers) {
					JobPair pair = new JobPair();
					pair.setBench(bench);
					JoblineStage stage = new JoblineStage();
					stage.setStageNumber(1);
					pair.setPrimaryStageNumber(1);
					stage.setNoOp(false);

					stage.setSolver(solver);
					stage.setConfiguration(solver.getConfigurations().get(0));
					pair.addStage(stage);

					pair.setPath(path);
					pair.setSpace(space);
					curPairs.add(pair);

				}
			}
			return curPairs;
		} catch (Exception e) {
			log.error("addJobPairsFromSpace", e);
		}
		return null;

	}

	/**
	 * Adds job pairs to a job object in a depth-first manner. All pairs from space1
	 * are added,
	 * then all pairs from space2, and so on
	 *
	 * @param j            The job object to add the job pairs to
	 * @param spaceToPairs A mapping from spaces to lists of job pairs in that space
	 */
	public static void addJobPairsDepthFirst(Job j, Map<Integer, List<JobPair>> spaceToPairs) {
		for (Integer spaceId : spaceToPairs.keySet()) {
			log.debug("adding this many pairs from space id = " + spaceId + " " + spaceToPairs.get(spaceId).size());
			j.addJobPairs(spaceToPairs.get(spaceId));
		}
	}

	/**
	 * Adds job pairs to a job object in a breadth-first manner. One pair from
	 * space1 is added,
	 * then one pairs from space2, and so on until every pair from every space has
	 * been added.
	 *
	 * @param j            The job object to add the job pairs to
	 * @param spaceToPairs A mapping from spaces to lists of job pairs in that space
	 */
	public static void addJobPairsRoundRobin(Job j, Map<Integer, List<JobPair>> spaceToPairs) {
		try {
			int index = 0;
			while (!spaceToPairs.isEmpty()) {
				Set<Integer> keys = spaceToPairs.keySet();
				Set<Integer> keysToRemove = new HashSet<>();
				for (Integer spaceId : keys) {
					// if there is at least one pair left in this space
					if (spaceToPairs.get(spaceId).size() > index) {
						log.debug("adding a round robin job pair");
						j.addJobPair(spaceToPairs.get(spaceId).get(index));
					} else {
						// otherwise, the space is done, and we should remove it from the hashmap of
						// spaces
						keysToRemove.add(spaceId);
					}
				}
				for (Integer i : keysToRemove) {
					keys.remove(i);
				}
				index++;
			}
		} catch (Exception e) {
			log.error("addJobPairsRoundRobin", e);
		}

	}

	/**
	 * With the given solvers and configurations, will find all benchmarks in the
	 * current space hierarchy
	 * and create job pairs from the result. Will then return those job pairs
	 *
	 * @param spaceId   the id of the space we start in
	 * @param userId    the id of the user creating the job
	 * @param configIds a list of configurations to use
	 * @param SP        A mapping from space IDs to the path of the space rooted at
	 *                  "spaceId"
	 * @return A HashMap that maps space IDs to all the job pairs in that space.
	 *         These can then be added to a job in
	 *         any
	 *         desirable order
	 */
	public static Map<Integer, List<JobPair>> addBenchmarksFromHierarchy(int spaceId, int userId,
			List<Integer> configIds, HashMap<Integer, String> SP) {
		try {
			Map<Integer, List<JobPair>> spaceToPairs = new HashMap<>();
			List<Solver> solvers = Solvers.getWithConfig(configIds);
			List<Space> spaces = Spaces.trimSubSpaces(userId, Spaces.getSubSpaceHierarchy(spaceId, userId));
			spaces.add(Spaces.get(spaceId));

			// Pair up the solvers and benchmarks
			for (Space s : spaces) {
				List<Benchmark> benchmarks = Benchmarks.getBySpace(s.getId());
				log.debug("found this many benchmarks for space id = " + s.getId() + " " + benchmarks.size());
				List<JobPair> curPairs = new ArrayList<>();
				// One lookup per space, not one per pair. The hierarchy entry is not reused:
				// the pair keeps the same fully loaded space it received before.
				Space pairSpace = (benchmarks.isEmpty() || solvers.isEmpty()) ? null : Spaces.get(s.getId());
				for (Benchmark bench : benchmarks) {
					for (Solver solver : solvers) {
						JobPair pair = new JobPair();
						pair.setBench(bench);
						JoblineStage stage = new JoblineStage();
						stage.setStageNumber(1);
						stage.setSolver(solver);
						stage.setConfiguration(solver.getConfigurations().get(0));
						pair.setPrimaryStageNumber(1);
						stage.setNoOp(false);

						pair.addStage(stage);
						pair.setPath(SP.get(s.getId()));
						pair.setSpace(pairSpace);
						curPairs.add(pair);
					}
				}
				spaceToPairs.put(s.getId(), curPairs);
			}
			return spaceToPairs;
		} catch (Exception e) {
			log.error("addBenchmarksFromHierarchy", e);
		}
		return null;
	}

	/**
	 * Creates a copy of a given solver; the copy will have the same id,
	 * description,
	 * name, and filepath as the original
	 *
	 * @param s the solver to copy
	 * @return a copy of the given solver
	 */
	public static Solver cloneSolver(Solver s) {
		Solver clone = new Solver();

		clone.setId(s.getId());
		clone.setDescription(s.getDescription());
		clone.setName(s.getName());
		clone.setPath(s.getPath());

		return clone;
	}

	static class SchedulingState {
		final Job job;
		final String jobTemplate;
		final Iterator<JobPair> pairIter;
		boolean deferred;

		SchedulingState(Job _job, String _jobTemplate, Iterator<JobPair> _pairIter) {
			job = _job;
			jobTemplate = _jobTemplate;
			pairIter = _pairIter;
		}
	}

}
