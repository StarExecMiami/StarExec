#!/bin/bash

# /////////////////////////////////////////////
# NAME:
# StarExec Function Script
#
# AUTHOR:
# Tyler Jensen
#
# DESCRIPTION:
# This is a script containing common functions used by the jobscript
#
# /////////////////////////////////////////////

# Include the predefined status codes and functions
. "$SCRIPT_DIR/status_codes.bash"

# Strict mode: exit on command failure, unset variable use, and pipe failures.
# Ensures staging failures (e.g. cp) terminate the script and the EXIT trap can send status.
set -euo pipefail

# Idempotency flag for EXIT trap: when true, trap must not send status again (e.g. after verifyWorkspace or SIGTERM).
STATUS_SENT=false
STAREXEC_BUILD_STAGING_PROTOCOL=1
STAREXEC_BUILD_PRIVATE_PROTOCOL=1
STAREXEC_JOB_PRIVATE_PROTOCOL=1

#################################################################################
# Container Mode Support
# When CONTAINER_MODE=true, write status/stats to files instead of database
#################################################################################

# Output directory for container mode (ContainerJobMonitor reads from here)
# The stage loop in jobscript owns STAGE_INDEX, but sendNode reads
# STAGE_NUMBERS[STAGE_INDEX] from initSandbox, before that loop runs. adjustForK8s used to
# leave a value behind by accident -- the last stage index, which is why the pair's initial
# status named the wrong stage -- and it no longer does.
#
# Defaulting it here rather than relying on jobscript alone is what makes this helper safe
# with an OLDER generated jobscript. The two files reach a running pair by different routes:
# the template is baked into the application image, while this file is persisted in the data
# volume and only copied when absent. So a deployment can legitimately pair a new helper with
# an old template, and without this line every such pair would die on an unbound variable
# under `set -u` before its solver ever ran. 0 is the index the stage loop itself starts from.
: "${STAGE_INDEX:=0}"

CONTAINER_STATUS_FILE="${STAREXEC_OUTPUT_DIR:-/starexec/output}/status.json"
CONTAINER_STAGE_STATUS_DIR="${STAREXEC_OUTPUT_DIR:-/starexec/output}/stage-status"
CONTAINER_STATS_FILE="${STAREXEC_OUTPUT_DIR:-/starexec/output}/stats.json"
CONTAINER_STAGE_ATTRS_DIR="${STAREXEC_OUTPUT_DIR:-/starexec/output}/stage-attributes"
CONTAINER_STAGE_STATS_DIR="${STAREXEC_OUTPUT_DIR:-/starexec/output}/stage-stats"
CONTAINER_CPU_TOPOLOGY_FILE="${STAREXEC_OUTPUT_DIR:-/starexec/output}/cpu-topology.json"
CONTAINER_LOG_FILE="${STAREXEC_OUTPUT_DIR:-/starexec/output}/${PAIR_ID}.txt"
# Whether the job script's stdout already is that file. On the local backend it is: LocalBackend
# redirects the script's output to the pair log, and STAREXEC_OUTPUT_DIR is the log's directory.
# Kubernetes and Podman send stdout to the container runtime instead. Checked once, here: the
# jobscript sources this file at its top level, where stdout is the script's own.
if [ /dev/stdout -ef "$CONTAINER_LOG_FILE" ]; then
	STDOUT_IS_CONTAINER_LOG=true
else
	STDOUT_IS_CONTAINER_LOG=false
fi

# Write status update for container mode
function containerWriteStatus {
	local STATUS=$1
	local STAGE_NUMBER=${2:-0}
	local WRITE_PAIR_STATUS=${3:-true}
	local TIMESTAMP=$(date +%s)
	local RECORD="{\"pairId\":$PAIR_ID,\"status\":$STATUS,\"stageNumber\":$STAGE_NUMBER,\"timestamp\":$TIMESTAMP}"
	mkdir -p "$(dirname "$CONTAINER_STATUS_FILE")"
	if [[ "$WRITE_PAIR_STATUS" == true ]]; then
		echo "$RECORD" > "$CONTAINER_STATUS_FILE"
	fi

	# status.json is one slot for the whole pair and this write truncates it, so in a
	# multi-stage pair each stage erased the previous stage's result and only the last
	# one ever reached the database. Pair notifications still write it, including the
	# stage number needed by older monitors. Stage-only success notifications suppress
	# that write; their snapshot must not announce completion of the entire pair.
	#
	# Stage 0 is the pair-level channel: it owns no jobpair_stage_data row, so it gets
	# no snapshot. The pattern also rejects anything that is not a plain positive
	# integer, which keeps a caller from naming a file outside this directory.
	# Bounded to the same width the monitor accepts, so this cannot emit a name the
	# reader will silently discard.
	if [[ "$STAGE_NUMBER" =~ ^[1-9][0-9]{0,8}$ ]]; then
		local SNAPSHOT="$CONTAINER_STAGE_STATUS_DIR/$STAGE_NUMBER.json"
		# Written beside the target and renamed, so the monitor -- which reads this tree
		# once the container has exited -- never sees a half-written record. The suffix
		# keeps the temporary file out of the <n>.json name the monitor accepts, so even
		# an interrupted write cannot be mistaken for a snapshot.
		#
		# Tested as a condition rather than left bare: these commands run under
		# `set -e`, so a full disk would otherwise abort a pair whose solver had already
		# finished, and the EXIT trap would file that as ERROR_BENCHMARK -- a benchmark
		# result for what is a storage failure. This record is required for multi-stage
		# correctness, so the failure is real and the pair does stop; it just stops
		# saying what actually happened.
		if ! { mkdir -p "$CONTAINER_STAGE_STATUS_DIR" \
				&& echo "$RECORD" > "$SNAPSHOT.tmp" \
				&& mv -f "$SNAPSHOT.tmp" "$SNAPSHOT"; }; then
			log "job error: could not record the status of stage $STAGE_NUMBER at $SNAPSHOT"
			STATUS_SENT=true
			# Do not call sendStatus here: it re-enters this same failed snapshot
			# write. Report the pair failure directly, retaining its precise stage.
			printf '{"pairId":%s,"status":%s,"stageNumber":%s,"timestamp":%s}\n' \
				"$PAIR_ID" "$ERROR_GENERAL" "$STAGE_NUMBER" "$TIMESTAMP" > "$CONTAINER_STATUS_FILE"
			exit 1
		fi
	fi
	log "Container mode: wrote status $STATUS for stage $STAGE_NUMBER"
}

# Write stats update for container mode
function containerWriteStats {
	local WALLCLOCK=$1
	local CPU=$2
	local USER=$3
	local SYSTEM=$4
	local MAXVM=$5
	local MAXRSS=$6
	local STAGE=$7
	local DISKSIZE=$8
	# The node this pair ran on, which the database resolves by name.
	#
	# Under Kubernetes $(hostname) is the POD name, not the node: nothing in the Job spec
	# sets spec.hostname or hostNetwork, so a pod is named after itself. Sending that to
	# UpdatePairRunSolverStats made it raise P0002 -- no such node -- and abort the entire
	# stats write, losing every measurement for the pair while the pair still looked
	# successful. STAREXEC_NODE_NAME comes from the downward API (spec.nodeName) and is
	# exactly the string stored in nodes.name.
	#
	# The fallback keeps every other backend working untouched: Podman sets the container
	# hostname to the worker node name deliberately, and on SGE the hostname is the host.
	local NODE_NAME="${STAREXEC_NODE_NAME:-$(hostname)}"
	mkdir -p "$(dirname "$CONTAINER_STATS_FILE")"
	# Written beside the target and renamed, as the stage-status snapshots are. A Local
	# monitor polls this file while the pair runs, and `cat >` truncates it before writing:
	# a poll inside that window read an empty stats.json.
	cat > "$CONTAINER_STATS_FILE.tmp" <<EOF
{
  "pairId": $PAIR_ID,
  "stageNumber": $STAGE,
  "wallclockTime": $WALLCLOCK,
  "cpuTime": $CPU,
  "userTime": $USER,
  "systemTime": $SYSTEM,
  "maxVirtualMemory": $MAXVM,
  "maxResidentSetSize": $MAXRSS,
  "diskSize": $DISKSIZE,
  "hostname": "$NODE_NAME"
}
EOF
	mv -f "$CONTAINER_STATS_FILE.tmp" "$CONTAINER_STATS_FILE"
	containerWriteStageStats "$STAGE" "$CONTAINER_STATS_FILE"
	log "Container mode: wrote stats for stage $STAGE"
}

function _containerJsonEscape {
	local val="$1"
	val="${val//\\/\\\\}"
	val="${val//\"/\\\"}"
	val="${val//$'\n'/}"
	val="${val//$'\r'/}"
	printf '%s' "$val"
}

function _containerExpandCpuset {
	local spec="${1//[[:space:]]/}"
	local -a result=()
	local part start end cur
	if [ -z "$spec" ]; then
		return 0
	fi
	IFS=',' read -r -a _parts <<< "$spec"
	for part in "${_parts[@]}"; do
		if [[ "$part" == *-* ]]; then
			start="${part%%-*}"
			end="${part#*-}"
			if [[ "$start" =~ ^[0-9]+$ && "$end" =~ ^[0-9]+$ && "$start" -le "$end" ]]; then
				cur="$start"
				while [ "$cur" -le "$end" ]; do
					result+=("$cur")
					cur=$(( cur + 1 ))
				done
			fi
		elif [[ "$part" =~ ^[0-9]+$ ]]; then
			result+=("$part")
		fi
	done
	if [ "${#result[@]}" -gt 0 ]; then
		printf '%s\n' "${result[@]}" | sort -n -u
	fi
}

# Writes effective container CPU affinity, cgroup cpuset, and sysfs CPU/SMT/NUMA
# topology to $CONTAINER_CPU_TOPOLOGY_FILE for Kubernetes/container attestation (#286).
function containerWriteCpuTopology {
	local target_file="${1:-$CONTAINER_CPU_TOPOLOGY_FILE}"
	local proc_status="${STAREXEC_TOPOLOGY_PROC_STATUS:-/proc/self/status}"
	local proc_cgroup="${STAREXEC_TOPOLOGY_PROC_CGROUP:-/proc/self/cgroup}"
	local cgroup_root="${STAREXEC_TOPOLOGY_CGROUP_ROOT:-/sys/fs/cgroup}"
	local sysfs_cpu_root="${STAREXEC_TOPOLOGY_SYSFS_CPU_ROOT:-/sys/devices/system/cpu}"
	local node_name="${STAREXEC_NODE_NAME:-$(hostname)}"

	local cpus_allowed=""
	if [ -r "$proc_status" ]; then
		cpus_allowed="$(awk '/^Cpus_allowed_list:/ { print $2; exit }' "$proc_status" 2>/dev/null || true)"
	fi

	local online_cpus=""
	if [ -r "$sysfs_cpu_root/online" ]; then
		online_cpus="$(tr -d '[:space:]' < "$sysfs_cpu_root/online" 2>/dev/null || true)"
	fi

	local cgroup_hierarchy="unknown"
	local cgroup_effective=""
	if [ -f "$cgroup_root/cgroup.controllers" ]; then
		cgroup_hierarchy="v2"
		local rel_v2=""
		if [ -r "$proc_cgroup" ]; then
			rel_v2="$(awk -F: '$1 == "0" && $2 == "" { print $3; exit }' "$proc_cgroup" 2>/dev/null || true)"
		fi
		if [ -n "$rel_v2" ] && [ "$rel_v2" != "/" ] && [ -r "$cgroup_root${rel_v2}/cpuset.cpus.effective" ]; then
			cgroup_effective="$(tr -d '[:space:]' < "$cgroup_root${rel_v2}/cpuset.cpus.effective" 2>/dev/null || true)"
		elif [ -r "$cgroup_root/cpuset.cpus.effective" ]; then
			cgroup_effective="$(tr -d '[:space:]' < "$cgroup_root/cpuset.cpus.effective" 2>/dev/null || true)"
		fi
	elif [ -d "$cgroup_root/cpuset" ]; then
		cgroup_hierarchy="v1"
		local rel_v1=""
		if [ -r "$proc_cgroup" ]; then
			rel_v1="$(awk -F: '$2 ~ /(^|,)cpuset(,|$)/ { print $3; exit }' "$proc_cgroup" 2>/dev/null || true)"
		fi
		local v1_dir="$cgroup_root/cpuset"
		if [ -n "$rel_v1" ] && [ "$rel_v1" != "/" ] && [ -d "$cgroup_root/cpuset${rel_v1}" ]; then
			v1_dir="$cgroup_root/cpuset${rel_v1}"
		fi
		if [ -r "$v1_dir/cpuset.effective_cpus" ]; then
			cgroup_effective="$(tr -d '[:space:]' < "$v1_dir/cpuset.effective_cpus" 2>/dev/null || true)"
		elif [ -r "$v1_dir/cpuset.cpus" ]; then
			cgroup_effective="$(tr -d '[:space:]' < "$v1_dir/cpuset.cpus" 2>/dev/null || true)"
		fi
	fi

	local inspect_spec="$cpus_allowed"
	if [ -z "$inspect_spec" ]; then
		inspect_spec="$cgroup_effective"
	elif [ -n "$cgroup_effective" ] && [ "$cgroup_effective" != "$cpus_allowed" ]; then
		inspect_spec="${cpus_allowed},${cgroup_effective}"
	fi

	local -a expanded_cpus=()
	while IFS= read -r _cpu; do
		if [ -n "$_cpu" ]; then
			expanded_cpus+=("$_cpu")
		fi
	done < <(_containerExpandCpuset "$inspect_spec")

	local -a numa_seen=()
	local cpu_entries=""
	local first_entry=true
	local cpu topo_dir core_id pkg_id sib_list numa_id numa_dir numa_json core_json pkg_json sib_json
	for cpu in "${expanded_cpus[@]}"; do
		topo_dir="$sysfs_cpu_root/cpu${cpu}/topology"
		core_id=""
		pkg_id=""
		sib_list=""
		numa_id=""
		if [ -r "$topo_dir/core_id" ]; then
			core_id="$(tr -d '[:space:]' < "$topo_dir/core_id" 2>/dev/null || true)"
		fi
		if [ -r "$topo_dir/physical_package_id" ]; then
			pkg_id="$(tr -d '[:space:]' < "$topo_dir/physical_package_id" 2>/dev/null || true)"
		fi
		if [ -r "$topo_dir/thread_siblings_list" ]; then
			sib_list="$(tr -d '[:space:]' < "$topo_dir/thread_siblings_list" 2>/dev/null || true)"
		fi
		for numa_dir in "$sysfs_cpu_root/cpu${cpu}/node"[0-9]*; do
			if [ -d "$numa_dir" ]; then
				numa_id="${numa_dir##*/node}"
				if [[ "$numa_id" =~ ^[0-9]+$ ]]; then
					numa_seen+=("$numa_id")
					break
				else
					numa_id=""
				fi
			fi
		done

		[[ "$core_id" =~ ^[0-9]+$ ]] && core_json="$core_id" || core_json="null"
		[[ "$pkg_id" =~ ^[0-9]+$ ]] && pkg_json="$pkg_id" || pkg_json="null"
		[[ "$numa_id" =~ ^[0-9]+$ ]] && numa_json="$numa_id" || numa_json="null"
		if [ -n "$sib_list" ]; then
			sib_json="\"$(_containerJsonEscape "$sib_list")\""
		else
			sib_json="null"
		fi

		if [ "$first_entry" = true ]; then
			first_entry=false
		else
			cpu_entries="${cpu_entries},"
		fi
		cpu_entries="${cpu_entries}{\"cpu\":${cpu},\"coreId\":${core_json},\"packageId\":${pkg_json},\"numaNode\":${numa_json},\"threadSiblings\":${sib_json}}"
	done

	local numa_nodes=""
	if [ "${#numa_seen[@]}" -gt 0 ]; then
		numa_nodes="$(printf '%s\n' "${numa_seen[@]}" | sort -n -u | paste -sd ',' -)"
	fi

	mkdir -p "$(dirname "$target_file")" 2>/dev/null || return 0
	local cgroup_eff_json="null"
	[ -n "$cgroup_effective" ] && cgroup_eff_json="\"$(_containerJsonEscape "$cgroup_effective")\""
	local online_json="null"
	[ -n "$online_cpus" ] && online_json="\"$(_containerJsonEscape "$online_cpus")\""
	local numa_nodes_json="null"
	[ -n "$numa_nodes" ] && numa_nodes_json="\"$(_containerJsonEscape "$numa_nodes")\""

	if printf '{"pairId":%s,"nodeName":"%s","cpusAllowedList":"%s","cgroupEffectiveCpuset":%s,"cgroupHierarchy":"%s","onlineCpus":%s,"numaNodes":%s,"cpus":[%s]}\n' \
		"${PAIR_ID:-0}" \
		"$(_containerJsonEscape "$node_name")" \
		"$(_containerJsonEscape "$cpus_allowed")" \
		"$cgroup_eff_json" \
		"$(_containerJsonEscape "$cgroup_hierarchy")" \
		"$online_json" \
		"$numa_nodes_json" \
		"$cpu_entries" > "${target_file}.tmp" 2>/dev/null; then
		mv -f "${target_file}.tmp" "$target_file" 2>/dev/null || rm -f "${target_file}.tmp" 2>/dev/null || true
	fi
}

# Declares that this pair publishes its attributes per stage (see containerWriteStageAttributes).
function containerDeclareStageAttributes {
	containerDeclareStageDirectory "$CONTAINER_STAGE_ATTRS_DIR" txt
}

# Declares that this pair publishes its measurements per stage (see containerWriteStageStats).
# A marker of its own, not stage-attributes/: a helper can speak one protocol and not the other.
function containerDeclareStageStats {
	containerDeclareStageDirectory "$CONTAINER_STAGE_STATS_DIR" json
}

# Creates a per-stage directory, empty of any previous attempt's files.
#
# Called once, when the pair starts and before any stage runs, because the monitors read the
# directory's existence as the protocol marker: present, they use only the per-stage files and
# never the pair-wide file; absent, the pair came from a helper that predates them. A marker
# created only when the first stage published would leave a window in which a pair polled
# mid-stage-1 looked like the old protocol. Created here, in the same file as the writer, so a
# deployment can never ship one without the other.
#
# Also where a previous attempt's files are removed. A rerun runs in the same output directory,
# and PodmanBackend clears nothing there first, so a rerun whose stage N ended without publishing
# (its post-processor failed, say) left the monitor to read the replaced attempt's file for N and
# record it against a stage that failed. LocalBackend and KubernetesNativeBackend already remove
# the directory before submitting, so on those this finds nothing to do. The directory itself
# stays: it is the marker.
#
# Creating the marker is not fatal: without it the monitor falls back to the legacy rules, which
# never record a pair-wide file against a guessed stage, and the stage writer creates the
# directory again -- failing the pair if it still cannot. Failing to clear is: a surviving file is
# the wrong attribution being removed, and LocalBackend and KubernetesNativeBackend refuse to start
# an attempt over one for the same reason. It is reported the way initSandbox reports a workspace
# it could not empty, at the pair level: no stage has run, and a stage-level failure would have
# the monitor read that stage's surviving file.
# $1 the directory
# $2 the extension of the files it holds
function containerDeclareStageDirectory {
	local DIR=$1
	local EXTENSION=$2
	# A link where the marker belongs is removed, never followed: clearing through it would
	# delete files outside this pair's output.
	if [ -L "$DIR" ]; then
		if ! rm -f "$DIR"; then
			containerFailStageClear "could not remove the link at $DIR"
		fi
	fi
	if ! mkdir -p "$DIR"; then
		log "warning: could not create $DIR when the pair started"
		return 0
	fi
	local STALE
	for STALE in "$DIR"/*."$EXTENSION" "$DIR"/*."$EXTENSION".tmp; do
		# An unmatched pattern stays literal; -L also catches a dangling link, which -e does not.
		if [ -e "$STALE" ] || [ -L "$STALE" ]; then
			# The result is not trusted: whether anything survived is checked next.
			rm -rf -- "$STALE" || true
		fi
	done
	for STALE in "$DIR"/*."$EXTENSION" "$DIR"/*."$EXTENSION".tmp; do
		if [ -e "$STALE" ] || [ -L "$STALE" ]; then
			containerFailStageClear "a previous attempt's $STALE could not be removed"
		fi
	done
}

# Fails the pair when the start of an attempt cannot be made clean of a previous one's files.
# $1 what could not be done
function containerFailStageClear {
	log "job error: $1"
	STATUS_SENT=true
	sendStatus $ERROR_RUNSCRIPT
	# 0, as in initSandbox: the status has been reported, and LocalBackend replaces the status of
	# a script that exits non-zero with ERROR_GENERAL.
	exit 0
}

# Publishes one stage's post-processor output as stage-attributes/<n>.txt.
#
# attributes.txt beside it holds only the latest stage and says nothing about which one, so the
# monitors filed a two-stage pair's final result under stage 1 and lost stage 1's own. This copy is
# the same bytes, named for the stage that produced them.
#
# Written beside the target and renamed, and tested as a condition for the reason
# containerWriteStatus gives: a bare failure under `set -e` would be filed as ERROR_BENCHMARK.
# The stage's attributes are part of its result, so failing to record them fails the stage.
# $1 the stage number
# $2 the post-processor output to publish
function containerWriteStageAttributes {
	local STAGE_NUMBER=$1
	local SOURCE=$2
	# The same bound the stage-status snapshot and the monitor use, and it keeps a caller from
	# naming a file outside this directory.
	if [[ ! "$STAGE_NUMBER" =~ ^[1-9][0-9]{0,8}$ ]]; then
		log "job error: not recording attributes for invalid stage number '$STAGE_NUMBER'"
		return 0
	fi
	local TARGET="$CONTAINER_STAGE_ATTRS_DIR/$STAGE_NUMBER.txt"
	if ! { mkdir -p "$CONTAINER_STAGE_ATTRS_DIR" \
			&& cp "$SOURCE" "$TARGET.tmp" \
			&& mv -f "$TARGET.tmp" "$TARGET"; }; then
		log "job error: could not record the attributes of stage $STAGE_NUMBER at $TARGET"
		STATUS_SENT=true
		sendStatus "$ERROR_GENERAL" "$STAGE_NUMBER"
		exit 1
	fi
}

# Publishes one stage's measurements as stage-stats/<n>.json.
#
# stats.json beside it holds only the latest stage, so the monitors kept a multi-stage pair's final
# stage alone, and gave a final stage that never reached copyOutput the previous stage's numbers.
# This copy is the same bytes, named for the stage that produced them.
#
# Written beside the target and renamed, and tested as a condition, as containerWriteStageAttributes
# is. Fatal for the same reason: with the marker present the monitors read nothing else, so a
# failure that only warned would be the silent loss of the stage's measurements.
# $1 the stage number
# $2 the stats file to publish
function containerWriteStageStats {
	local STAGE_NUMBER=$1
	local SOURCE=$2
	if [[ ! "$STAGE_NUMBER" =~ ^[1-9][0-9]{0,8}$ ]]; then
		log "job error: not recording measurements for invalid stage number '$STAGE_NUMBER'"
		return 0
	fi
	local TARGET="$CONTAINER_STAGE_STATS_DIR/$STAGE_NUMBER.json"
	if ! { mkdir -p "$CONTAINER_STAGE_STATS_DIR" \
			&& cp "$SOURCE" "$TARGET.tmp" \
			&& mv -f "$TARGET.tmp" "$TARGET"; }; then
		log "job error: could not record the measurements of stage $STAGE_NUMBER at $TARGET"
		STATUS_SENT=true
		sendStatus "$ERROR_GENERAL" "$STAGE_NUMBER"
		exit 1
	fi
}

# Check if running in container mode
function isContainerMode {
	[[ "${CONTAINER_MODE:-false}" == "true" ]]
}

# Finds and returns the path to the processor script
function getProcessorScript {
	if [ -d "./process" ] && [ -f "./process/process" ]; then
		echo "./process/process"
	elif [ -f "./process" ]; then
		echo "./process"
	elif [ -f "./run.sh" ]; then
		echo "./run.sh"
	elif [ -f "./starexec_run" ]; then
		echo "./starexec_run"
	elif [ -f "./run" ]; then
		echo "./run"
	else
		echo ""
	fi
}

#################################################################################
# base64 decode some names which could otherwise have nasty characters in them
#################################################################################

# will do a base 64 decode on all solver_names, all solver_paths, and the bench path
#
# Two loops because the arrays have two different cardinalities. JobManager fills the
# per-stage arrays inside its `for (JoblineStage stage : pair.getStages())` loop, but fills
# BENCH_INPUT_PATHS before it, from pair.getBenchInputPaths() -- the benchmark inputs belong
# to the pair, and every stage draws from that one pool by ordinal. The two counts are
# unrelated: a pipeline may declare more inputs than it has stages, or none at all.
#
# Decoding the inputs on the stage loop was wrong in both directions. With more stages than
# inputs -- two stages and no inputs being the common case -- it read past the end of the
# array, which `set -u` turns into a fatal `unbound variable` before any stage runs. With
# more inputs than stages it left the later entries encoded, and copyBenchmarkDependencies
# below then cp'd base64 text as if it were a path.
function decodePathArrays {
	log "decoding all base 64 encoded strings"

	#decode every solver name, solver path, and benchmark suffix in the arrays
	for (( i = 0; i < NUM_STAGES; ++i )); do
		SOLVER_NAMES[i]=$(   base64 -d <<< "${SOLVER_NAMES[i]}")
		SOLVER_PATHS[i]=$(   base64 -d <<< "${SOLVER_PATHS[i]}")
		BENCH_SUFFIXES[i]=$( base64 -d <<< "${BENCH_SUFFIXES[i]}")
		# CONFIG_NAMES joined this list when JobManager began base64-encoding it. It was
		# the one per-stage name still emitted raw, and it is derived from a filename
		# inside a user-uploaded archive.
		CONFIG_NAMES[i]=$(   base64 -d <<< "${CONFIG_NAMES[i]}")
	done

	# NUM_BENCH_INPUTS is the producer's own count of real inputs. The array carries one
	# extra element -- the empty string JobManager appends so it is never undeclared -- and
	# that sentinel is not an input, so this stops before it, exactly as the consumer in
	# copyBenchmarkDependencies does.
	for (( i = 0; i < NUM_BENCH_INPUTS; ++i )); do
		BENCH_INPUT_PATHS[i]=$(base64 -d <<< "${BENCH_INPUT_PATHS[i]}")
		log "decoded the benchmark input ${BENCH_INPUT_PATHS[i]}"
	done
}

# One build artifact has one source and helper; refuse inputs this layout cannot expose.
function configurePrivateBuildStagePaths {
	if [[ "${STAREXEC_BUILD_PRIVATE_MOUNTS:-}" != "1" || "${CONTAINER_MODE:-false}" != "true" \
		|| "${BUILD_JOB:-false}" != "true" || "${STAREXEC_BUILD_SOURCE_DIR:-}" != /starexec/inputs/source_src \
		|| "$NUM_STAGES" != 1 || "$NUM_BENCH_INPUTS" != 0 || "$HAS_DEPENDS" != 0 \
		|| ${#SOLVER_IDS[@]} != 1 || ${#SOLVER_PATHS[@]} != 1 \
		|| ${#PRE_PROCESSOR_PATHS[@]} != 1 || ${#POST_PROCESSOR_PATHS[@]} != 1 \
		|| ${#STDOUT_SAVE_OPTIONS[@]} != 1 || ${#EXTRA_SAVE_OPTIONS[@]} != 1 \
		|| -n "${PRIMARY_PREPROCESSOR_PATH:-}" || -n "${PRE_PROCESSOR_PATHS[0]:-}" \
		|| -n "${POST_PROCESSOR_PATHS[0]:-}" \
		|| ! "${STDOUT_SAVE_OPTIONS[0]:-}" =~ ^[12]$ || ! "${EXTRA_SAVE_OPTIONS[0]:-}" =~ ^[12]$ ]]; then
		printf '%s\n' 'Private build stage requires exactly its exported source and helper' >&2
		return 1
	fi
	SOLVER_PATHS[0]=$(printf '%s' "$STAREXEC_BUILD_SOURCE_DIR" | base64 -w0)
}

function decodeBenchmarkName {
	BENCH_PATH=$(base64 -d <<< "$BENCH_PATH")
	PAIR_OUTPUT_DIRECTORY=$(base64 -d <<< "$PAIR_OUTPUT_DIRECTORY")
	if [[ -n "${STAREXEC_BUILD_OUTPUT_DIR:-}" ]]; then
		STAREXEC_BUILD_OUTPUT_DIR=$(base64 -d <<< "$STAREXEC_BUILD_OUTPUT_DIR")
	fi
}

#need to make sure benchmark name is decoded in every file
decodeBenchmarkName

#################################################################################

#lock files that indicate a particular sandbox is in use
SANDBOX_LOCK_DIR=$WORKING_DIR_BASE'/sandboxlock.lock'
SANDBOX2_LOCK_DIR=$WORKING_DIR_BASE'/sandbox2lock.lock'

#files that indicate that lock files are currently being modified
SANDBOX_LOCK_USED=$WORKING_DIR_BASE'/sandboxlock.active'
SANDBOX2_LOCK_USED=$WORKING_DIR_BASE'/sandbox2lock.active'

# Path to local workspace for each node in cluster.

# Path to the job input directory
JOB_IN_DIR="$SHARED_DIR/jobin"

# Path to the job output directory
JOB_OUT_DIR="$SHARED_DIR/joboutput"



#######################################################################
# when running StarExec in k8s (kubernetes),                          #
# the jobscript is run on the head node (local backend)               #
# which then will run a run_image_k8s.py script which will            #
# run a k8s job on the cluster.                                       #
#						                      #
# In order for this to work, some global variables need to be changed.#
#######################################################################
function adjustForK8s {
    if [[ "${STAREXEC_BUILD_PRIVATE_MOUNTS:-}" == "1" || "${STAREXEC_JOB_PRIVATE_MOUNTS:-}" == "1" ]]; then return 0; fi
    log "adjustForK8s called"
    # A local iterator, deliberately not the global STAGE_INDEX the stage loop owns.
    # This function runs before any stage starts, and `for STAGE_INDEX in ...` left the
    # global at its final value -- so sendNode, reached from initSandbox further down
    # jobscript, reported the pair's initial RUNNING status against the LAST stage
    # instead of the first one that actually runs.
    local K8S_STAGE_INDEX
    # Loop through SOLVER_PATHS to check for the specific Python script
    for K8S_STAGE_INDEX in "${!SOLVER_PATHS[@]}"; do
        log "adjustForK8s stage Index: $K8S_STAGE_INDEX"

        # Decode the base64 encoded path
        DECODED_PATH=$(echo "${SOLVER_PATHS[$K8S_STAGE_INDEX]}" | base64 -d)

        # Log directory contents for debugging. The solver path is on shared storage, so an
        # ephemeral pod lists it only when asked to.
        if shouldLogDiagnosticListings; then
            log "Listing contents of: $DECODED_PATH"
            ls -al "$DECODED_PATH"
            ls -al "$DECODED_PATH/bin/"
        fi

        # Check if the run_image_k8s.py script exists in the decoded path's bin directory
        if [[ -f "$DECODED_PATH/bin/run_image_k8s.py" ]]; then
            log "run_image_k8s.py found at $DECODED_PATH/bin/"
            # Redefine WORKING_DIR_BASE to the new path
            WORKING_DIR_BASE="$SHARED_DIR/k8sSandboxes/$PAIR_ID"

            # Redefine lock files and active lock indicators based on the new WORKING_DIR_BASE
            SANDBOX_LOCK_DIR=$WORKING_DIR_BASE'/sandboxlock.lock'
            SANDBOX2_LOCK_DIR=$WORKING_DIR_BASE'/sandbox2lock.lock'
            SANDBOX_LOCK_USED=$WORKING_DIR_BASE'/sandboxlock.active'
            SANDBOX2_LOCK_USED=$WORKING_DIR_BASE'/sandbox2lock.active'

            # Create the k8sSandboxes directory if it does not exist
            mkdir -p "$WORKING_DIR_BASE"

            log "Adjusted WORKING_DIR_BASE to $WORKING_DIR_BASE and directory ensured"
            break
        else
            log "run_image_k8s.py not found at $DECODED_PATH/bin/"
        fi
    done
}












######################################################################

# setup the memory limit for this stage
function limitMem {
	# Determine node memory in KiB using /proc/meminfo first.
	# BusyBox/Alpine formatting for vmstat is not stable enough to parse reliably.
	local NODE_MEM_KB=""
	local SLOT_COUNT="${NUM_SLOTS:-1}"

	if [ -r /proc/meminfo ]; then
		NODE_MEM_KB=$(awk '/^MemTotal:/ { print $2; exit }' /proc/meminfo)
	fi

	if ! isInteger "${NODE_MEM_KB:-}"; then
		NODE_MEM_KB=$(vmstat -s 2>/dev/null | awk '/total memory$/ { print $1; exit }')
	fi

	if ! isInteger "${NODE_MEM_KB:-}"; then
		log "could not determine node memory; leaving requested max memory unchanged at $MAX_MEM"
		return
	fi

	if ! isInteger "$SLOT_COUNT" || [ "$SLOT_COUNT" -le 0 ]; then
		SLOT_COUNT=1
	fi

	local NODE_MEM=$(( NODE_MEM_KB / 1024 ))
	log "node memory in megabytes = $NODE_MEM"

	NODE_MEM=$(( NODE_MEM / SLOT_COUNT ))
	log "node memory after accounting for pairs allowed to run on node = $NODE_MEM"

	if [ "$NODE_MEM" -le 0 ]; then
		log "calculated node memory is non-positive; leaving requested max memory unchanged at $MAX_MEM"
		return
	fi

	if ((MAX_MEM > NODE_MEM)); then
		log "truncating max memory from requested $MAX_MEM to $NODE_MEM"
		export MAX_MEM=$NODE_MEM
	fi
}

# initializes all workspace variables based on the value of the SANDBOX variable,
# which should already be set either by calling initSandbox
function initWorkspaceVariables {
	LOCAL_TMP_DIR="$WORKING_DIR/tmp"

	# Path to where the solver will be copied
	LOCAL_SOLVER_DIR="$WORKING_DIR/solver"

	# Path to where the benchmark will be copied
	LOCAL_BENCH_DIR="$WORKING_DIR/benchmark"

	BENCH_INPUT_DIR="$WORKING_DIR/benchinputs"

	# The benchmark's name
	BENCH_NAME="${BENCH_PATH##*/}"

	BENCH_FILE_EXTENSION="${BENCH_NAME##*.}"

	if [ "$BENCH_FILE_EXTENSION" == "$BENCH_NAME" ]; then
		# this means that there is no file extension in $BENCH_NAME
		LOCAL_BENCH_NAME="theBenchmark"
	else
		LOCAL_BENCH_NAME="theBenchmark.$BENCH_FILE_EXTENSION"
	fi

	# The path to the benchmark on the execution host
	LOCAL_BENCH_PATH="$LOCAL_BENCH_DIR/$LOCAL_BENCH_NAME"

	# Path to where the solver will be copied
	LOCAL_SOLVER_DIR="$WORKING_DIR/solver"

	# Path to where the pre-processor will be copied
	LOCAL_PREPROCESSOR_DIR="$WORKING_DIR/preprocessor"

	# The path to the bin directory of the solver on the execution host
	if [ $BUILD_JOB == "true" ]; then
		LOCAL_RUNSOLVER_PATH="$LOCAL_SOLVER_DIR/runsolver"
	else
		LOCAL_RUNSOLVER_PATH="$LOCAL_SOLVER_DIR/bin/runsolver"
	fi

	OUT_DIR="$WORKING_DIR/output"
	WATCHFILE="$OUT_DIR/watcher.out"
	VARFILE="$OUT_DIR/var.out"
	STDOUT_FILE="$OUT_DIR/stdout.txt"

	# The path to the benchmark on the execution host
	PROCESSED_BENCH_PATH="$OUT_DIR/procBenchmark"

	SAVED_OUTPUT_DIR="$WORKING_DIR/savedoutput"

	limitMem
}

function createLocalTmpDirectory {
	mkdir -p "$LOCAL_TMP_DIR"

	# Check the directory actually does exist
	if [ ! -d "$LOCAL_TMP_DIR" ]; then
		mkdir "$LOCAL_TMP_DIR"
		log "job error: cannot create sandbox tmp directory '$LOCAL_TMP_DIR'"
	fi
}

#checks to see whether the first argument is a valid integer
function isInteger {
	local re='^[0-9]+$'
	if ! [[ $1 =~ $re ]] ; then
		return 1
	fi
	return 0
}

# checks to see whether the pair with the given PID is actually running
function isPairRunning {
	log "isPairRunning called on pair pid = $1"

	if ! (isInteger $1); then
		log "$1 is not a valid integer, so no pair is running"
		return 1
	fi
	output=$(cat "$LOCK_DIR/$1")
	if [ -z "${output// }" ]; then
		log "no process output was saved in the lock file, so assuming pair was deleted"
		# the job is not still running
		return 1
	fi

	log "$output"
	currentOutput=$(ps -p $1 -o pid,cmd | awk 'NR>1')
	log "$currentOutput"
	#check to make sure the output of ps from when the lock was written is equivalent to what we see now
	if [[ $currentOutput == *$output* ]]; then
		log "process is still running, so the sandbox is still in use"
		return 0
	fi
	#otherwise, the job is not still running
	return 1
}

# Makes a lock file in for a single sandbox
# $1 The sandbox to use
function makeLockFile {
	log "able to get sandbox $1!"
	# make a file that is named with the current PID so we know which pair should be running here
	touch "$LOCK_DIR/$$"
	processString=$(ps -p $$ -o pid,cmd | awk 'NR>1')
	log "Found data for this process $processString"
	echo $processString > "$LOCK_DIR/$$"
	log "putting this job into sandbox $1 $$"
}

#first argument is the sandbox (1 or 2) and second argument is the pair ID
function trySandbox {

	if (($1 == 1)); then
		LOCK_DIR="$SANDBOX_LOCK_DIR"
		LOCK_USED="$SANDBOX_LOCK_USED"
	else
		LOCK_DIR="$SANDBOX2_LOCK_DIR"
		LOCK_USED="$SANDBOX2_LOCK_USED"
	fi
	#force script to wait until it can get the outer lock file to do the block in parens
	#timeout is 4 seconds-- we give up if we aren't able to get the lock in that amount of time

	if (
		flock -x -w 4 200 || return 1
		#we have exclusive rights to work on the lock for this sandbox within this block

		log "got the right to use the lock for sandbox $1"
		#check to see if we can make the lock directory-- if so, we can run in sandbox
		if mkdir "$LOCK_DIR" ; then
			makeLockFile $1
			return 0
		fi
		#if we couldnt get the sandbox directory, there are 2 possibilites. Either it is occupied,
		#or a previous job did not clean up the lock correctly. To check, we see if the pair given
		#in the directory is still running

		pairPID=$(ls "$LOCK_DIR")
		log "found the pairID = $pairPID"


		if ! isPairRunning $pairPID ; then
			#this means the sandbox is NOT actually in use, and that the old pair just did not clean up
			log "found that the pair is not running in sandbox $1"
			safeRmLock "$LOCK_DIR"

			#try again to get the sandbox1 directory-- we still may fail if another pair is doing this at the same time
			if mkdir "$LOCK_DIR" ; then
				makeLockFile $1
				return 0
			fi
		else
			log "found that pair $pairPID is running in sandbox $1"
		fi
		#could not get the sandbox
		return 1

	#End of Flock command. We return from trySandbox whatever flock returns
	)200>"$LOCK_USED" ; then
		return 0
	else
		return 1
	fi

}


# UM edit: more robust approach to getting machine core numbers
# figures out which sandbox the given job pair should run in.
# If no sandbox can be secured, terminate this jobpair
function initSandbox {
	local containerCores=""
	if [ "$CONTAINER_MODE" = "true" ]; then
		# Use the kernel's effective affinity for every container-mode job, including
		# forced sandbox mode. LocalBackend starts each job under its validated CPU lease;
		# lscpu describes host topology and can make runexec widen that lease.
		if ! containerCores="$(awk '/^Cpus_allowed_list:/ { print $2; exit }' /proc/self/status 2>/dev/null)" \
				|| [[ ! "$containerCores" =~ ^[0-9]+(-[0-9]+)?(,[0-9]+(-[0-9]+)?)*$ ]]; then
			log "job error: cannot determine the allowed CPU list from /proc/self/status"
			STATUS_SENT=true
			sendStatus "$ERROR_RUNSCRIPT"
			sendStatusToLaterStages "$ERROR_RUNSCRIPT" 0
			exit 0
		fi
		containerWriteCpuTopology || true
	fi
	if [ "$CONTAINER_MODE" = "true" ] && [ "${STAREXEC_FORCE_SANDBOX:-false}" != "true" ]; then
		log "Container mode detected - using container as sandbox (no locking needed)"
		SANDBOX=1
		SANDBOX_PARAM=$SANDBOX_USER_ONE
		CORES="$containerCores"
		# One workspace per execution attempt.
		#
		# initWorkspaceVariables derives every execution path from WORKING_DIR -- solver,
		# benchmark, tmp, preprocessor, savedoutput, and the whole of OUT_DIR: stdout.txt,
		# var.out, watcher.out, procBenchmark, output_files, attributes.txt. So this one
		# name decides whether two concurrent pairs share a workspace, and it used to be
		# the same directory for all of them.
		#
		# The comment above is right about containers and was wrong about `local`. Podman
		# and Kubernetes run one pair per container and mount only the data volume, so
		# /app/work really is private there. LocalBackend runs every pair as a process
		# inside ONE container, so they shared /app/work/sandbox: they overwrote each
		# other's stdout while running, and copyOutput then copied whatever was in the
		# shared output directory into each pair's own results.
		#
		# solvercache lives beside sandbox rather than inside it, so it stays shared and no
		# pair re-extracts a solver another pair had already cached. Staying shared is the
		# intent; it is not a claim that the cache is safe from cross-pair damage, which it
		# is not -- verifyWorkspace can evict an entry another pair is copying from.
		#
		# STAREXEC_JOB_ID is the backend execution id. LocalBackend allocates it so that no
		# two RUNNING jobs hold the same one, which is the property concurrency needs.
		# It is not unique for all time: the counter restarts with the JVM and an id is
		# reusable once its job leaves activeJobs, which is why the directory is emptied
		# below rather than merely created. Backends that do not set it are
		# one-pair-per-container already, where the fallback is unique by construction.
		if [ -z "${WORKING_DIR_BASE:-}" ]; then
			# Guarded because a workspace path is removed below: an empty base would make
			# that a removal at the filesystem root.
			log "job error: WORKING_DIR_BASE is empty, so no private workspace can be located"
			STATUS_SENT=true
			sendStatus $ERROR_RUNSCRIPT
			# 0, not 1, and for the same reason as the "unable to secure any sandbox" branch
			# below: the pair's status has already been reported, and LocalBackend replaces
			# the status of any pair whose script exits non-zero with ERROR_GENERAL. Exiting
			# 1 here would race the monitor for which of the two the pair ends up with.
			exit 0
		fi
		WORKING_DIR="$WORKING_DIR_BASE/sandbox/pair_${PAIR_ID}_exec_${STAREXEC_JOB_ID:-0}"

		# A directory of this name can only be the residue of an attempt that is no longer
		# running: a pair does not execute twice at once, and a rerun requires the previous
		# execution to be confirmed stopped. Removing it keeps a recycled execution id from
		# handing a new attempt the last one's solver, benchmark or output.
		rm -rf "$WORKING_DIR" 2>/dev/null || true
		if ! mkdir -p "$WORKING_DIR"; then
			# Fail closed. Continuing without a private workspace would put this pair back
			# in a shared one, which is the condition being removed.
			log "job error: could not create the private execution workspace '$WORKING_DIR'"
			STATUS_SENT=true
			sendStatus $ERROR_RUNSCRIPT
			exit 0
		fi
		# The removal above is deliberately tolerant -- it must not abort the script under
		# set -e -- so whether it actually worked is checked here rather than assumed. A
		# workspace that still holds a previous attempt's files is exactly the contamination
		# this directory exists to prevent, and reporting a runscript error is better than
		# attributing a dead attempt's solver, benchmark or output to this run.
		if [ -n "$(ls -A "$WORKING_DIR" 2>/dev/null)" ]; then
			log "job error: the private execution workspace '$WORKING_DIR' is not empty; a previous attempt's files could not be removed"
			STATUS_SENT=true
			sendStatus $ERROR_RUNSCRIPT
			exit 0
		fi
		log "Container mode: private execution workspace $WORKING_DIR"

		sendNode "$HOSTNAME" "$SANDBOX"
		return
	fi

	# Check number of cores available:
	coresPerSocket="$(lscpu | grep -E "^ *Core" | sed -e "s/^.* \([0-9][0-9]*\)/\1/")"

	# Second sandbox should only be available if there are 2 (or more) sockets.
	numSockets="$(lscpu | grep -E "^ *Socket" | sed -e "s/^.* \([0-9][0-9]*\)/\1/")"

	if (trySandbox 1); then
		SANDBOX=1
		SANDBOX_PARAM=$SANDBOX_USER_ONE
		core0_start=0
		core0_end=$(($coresPerSocket-1))
		CORES="$core0_start-$core0_end"
		WORKING_DIR=$WORKING_DIR_BASE'/sandbox'

	elif (( numSockets > 1 )) && trySandbox 2; then # if trySandbox 2 AND there are 2 or more sockets
		SANDBOX=2
		SANDBOX_PARAM=$SANDBOX_USER_TWO
		core1_start=$coresPerSocket
		core1_end=$(($coresPerSocket * 2 - 1))
		CORES="$core1_start-$core1_end"
		WORKING_DIR=$WORKING_DIR_BASE'/sandbox2'

	else #failed to get either sandbox
		log "unable to secure any sandbox for this job!"
		sendNode "$HOSTNAME" "0"
		sendStatus "$ERROR_RUNSCRIPT"
		sendStatusToLaterStages "$ERROR_RUNSCRIPT" 0
		exit 0
	fi
	if [ "$CONTAINER_MODE" = "true" ]; then
		# Forced sandbox mode keeps its legacy lock/workspace selection, but never
		# replaces the per-job container affinity with a host-derived CPU range.
		CORES="$containerCores"
	fi

	sendNode "$HOSTNAME" "$SANDBOX"
}

function log {
	local MESSAGE="$(date +'%D %r %Z'): $1"
	echo "$MESSAGE"
	# When stdout is the log, the echo above has already written the line there. Appending it too
	# would write through a second descriptor, while the stdout one, opened without O_APPEND, keeps
	# its own offset: the copy would land past it, and the script's next output would overwrite it.
	if isContainerMode && [ "$STDOUT_IS_CONTAINER_LOG" != true ]; then
		mkdir -p "$(dirname "$CONTAINER_LOG_FILE")"
		echo "$MESSAGE" >> "$CONTAINER_LOG_FILE"
	fi
}

function safeRmLock {
	if [ "$1" == "" ] ; then
		log "Unsafe rm all detected for lock"
	else
		log "doing rm all on  $1"
		rm -rf "$1"
	fi
}

#call "safeCp description source destination" to do cp -r source destination,
#unless source is empty, in which case an error message is printed
function safeCpAll {
	if [ "$2" == "" ]; then
		log "$1: Unsafe cp -r $2/* $3"
	else
		log "$1: Doing safeCpAll on $2 to $3"
		cp -r "$2"/* "$3"
	fi
}

# call "safeRm description dirname" to do an "rm -r dirname/*" except if
# dirname is the empty string, in which case an error message is printed.
function safeRm {
	if [ "$2" == "" ] ; then
		log "Unsafe rm all detected for $1"
	else
		log "Doing rm all on $2 ($1)"
		rm -rf "$2"
		mkdir "$2"
		chmod gu+rwx "$2"
	fi
}

#cleans up files to prepare for the next stage of the job
function cleanForNextStage {
	cd $WORKING_DIR
	# In container mode, we don't need sudo since we're already the correct user
	# Check both CONTAINER_MODE variable and direct detection for robustness
	if ! isContainerMode && [ ! -f /.dockerenv ] && [ ! -f /run/.containerenv ] && ! grep -q 'docker\|kubepods\|containerd' /proc/1/cgroup 2>/dev/null; then
		sudo chown -R $(whoami) $WORKING_DIR 2>/dev/null || true
	fi
	chmod -R gu+rxw $WORKING_DIR

	# Clear the output directory
	safeRm output-directory "$OUT_DIR"

	# Clear the local solver directory
	safeRm local-solver-directory "$LOCAL_SOLVER_DIR"

	# Clear the local benchmark, as it will be replaced by the output of this stage
	rm -f "$LOCAL_BENCH_PATH"
}

# Where killDeadlockedJobPair records that it fired. In the pair's working directory, which
# container mode creates empty for each execution; the jobscript also removes the file before
# arming each stage's watchdog, so it can only have been left by the current stage's.
#
# A function rather than a variable: the watchdog computes the path inside a command
# substitution, so even a missing WORKING_DIR (set -u) fails only that write, never the kill.
function deadlockWatchdogFiredFile {
	echo "$WORKING_DIR/deadlock-watchdog-fired"
}

# Whether the current stage's watchdog has fired. Read from the record it leaves, not from
# whether it is still running: a watchdog can end without firing -- killed by the kernel or a
# stray signal, or ended by an error of its own -- and one that has fired may still be killing.
function deadlockWatchdogFired {
	[ -e "$(deadlockWatchdogFiredFile)" ]
}

# Kills all of a sandboxes processes if their job pair becomes deadlocked
# and time out. When it fires, it leaves deadlockWatchdogFiredFile behind.
# Input:
#    $1 - The timeout of the jobpair, currently the wallclock
#    $2 - The extra time we give to the jobpair after the wallclock timeout
#    $3 - The user to kill all processes for, should be sandbox or sandbox2
# author: Albert Giegerch
function killDeadlockedJobPair {
	TIMEOUT=$1
	EXTRA=$2
	# Defaulted: under set -u a missing user would end this watchdog before it slept, and
	# container mode reaps by process tree, never by user.
	CURRENT_USER=${3:-}

	# Every log line here is non-fatal: in container mode log() appends to the output
	# volume, and under set -e a full disk or an NFS outage there would end this watchdog
	# before it kills anything.
	log "Combined watchdog sleep budget for current jobpair (pre-processor + wallclock + post-processor, B7) = $TIMEOUT" || true
	log "Extra time given to jobpair on top of wallclock timeout before we kill it = $EXTRA" || true
	log "User whose job will be killed if it exceeds it's runtime = $CURRENT_USER" || true

	# Backgrounded and waited on, rather than run in the foreground, so the TERM that
	# stopDeadlockWatchdog sends at the end of the stage can take it down too. A foreground
	# sleep outlived the watchdog it belonged to: it was reparented and sat idle until its
	# own timer ran out, one per stage on Local, where the jobscript is not in a container
	# that takes them with it.
	#
	# The trap goes in before the sleep is started, not after: a TERM landing between the two
	# would leak exactly the orphan this avoids. ${WATCHDOG_SLEEP_PID:-} is empty until the
	# assignment runs, and `kill ""` is refused harmlessly.
	#
	# It is removed as soon as the sleep is over, so the reap below starts from a default TERM
	# disposition and reapJobPairProcessTree's own `trap '' TERM` window is exactly what it was.
	trap 'kill "${WATCHDOG_SLEEP_PID:-}" 2>/dev/null || true; exit 0' TERM
	sleep $(( TIMEOUT + EXTRA )) &
	WATCHDOG_SLEEP_PID=$!
	wait "$WATCHDOG_SLEEP_PID" || true
	trap - TERM

	# Recorded before anything is killed: the reap below ends the solver, and the jobscript's
	# check after the solver must find the record by then. Not fatal, like the log lines: a
	# failed write must not stop the kill. The stage is then judged on its own output, which
	# after a reap is usually missing, so it ends as ERROR_RUNSCRIPT.
	{ : > "$(deadlockWatchdogFiredFile)"; } 2>/dev/null || log "killDeadlockedJobPair: could not record that it fired" || true

	log "killDeadlockedJobPair: About to kill jobpair run by $CURRENT_USER because it has exceeded it's total allotted runtime." || true

	# Container mode (#254): nothing runs as the sandbox user here -- Podman runs the pair as
	# root, Kubernetes as runAsUser, Local as Tomcat's own user -- and busybox killall has no
	# --user anyway, so "kill by user" killed nothing (or, on Local, would kill Tomcat).
	# Reap this jobscript's own process tree instead. Done before the cd below, which only
	# the build-job cleanup needs, so a vanished working directory cannot prevent it.
	if isContainerMode; then
		reapJobPairProcessTree
	else
		sudo -u $CURRENT_USER killall -SIGKILL --user $CURRENT_USER
	fi

	cd $WORKING_DIR
	if [ $BUILD_JOB == "true" ]; then
		cleanUpAfterKilledBuildJob
	fi
}

# Echoes the PIDs of every live descendant of $1, one per line, skipping $2 and its whole
# subtree. Read from /proc so it does not depend on which ps/pkill an image ships.
function descendantPids {
	local root=$1 prune=$2 dir stat rest ppid pid child
	local -A children=()
	for dir in /proc/[0-9]*; do
		# The process may exit between the glob and the read. `read`, not $(<file): under
		# set -e, bash 5.2 (the job image's) exits the whole shell when $(<file) names a
		# missing file, even inside `|| continue`.
		{ read -r stat < "$dir/stat"; } 2>/dev/null || continue
		# comm (field 2) may contain spaces and parentheses; ppid follows the LAST ')'.
		rest=${stat##*) }
		read -r _ ppid _ <<< "$rest"
		[[ $ppid =~ ^[0-9]+$ ]] || continue
		children[$ppid]+="${dir#/proc/} "
	done
	local -a queue=("$root")
	while ((${#queue[@]} > 0)); do
		pid=${queue[0]}
		queue=("${queue[@]:1}")
		for child in ${children[$pid]:-}; do
			[[ $child == "$prune" ]] && continue
			echo "$child"
			queue+=("$child")
		done
	done
}

# Called by the watchdog when the pair has overrun its budget (#254). SIGKILLs every
# descendant of this jobscript ($$) except this watchdog's own subtree and the jobscript's
# bash subshells (e.g. the incremental output copier), recognisable because a subshell keeps
# the script's exact command line; the children of those subshells ARE reaped. Tomcat
# (Local) and PID 1 are ancestors, never descendants, so they cannot be reached. The tree is
# frozen with SIGSTOP and re-scanned until it stops growing, so a process forked mid-kill
# cannot escape. The copier itself usually ends too, because its reaped child fails under
# set -e; the jobscript stops it after the solver regardless, and the final copyOutput
# supersedes any incremental copy the reap interrupted.
function reapJobPairProcessTree {
	local self=$BASHPID pid grew
	local -A frozen=()
	# stopDeadlockWatchdog ends this watchdog with SIGTERM when the stage finishes. Landing
	# between the first SIGSTOP and the SIGKILLs, it would leave the frozen tree stopped for
	# good, so TERM is ignored for exactly that span. The caller never waits on this process,
	# and the span is at most five /proc scans and one kill per frozen process.
	trap '' TERM
	for _ in 1 2 3 4 5; do
		grew=false
		for pid in $(descendantPids "$$" "$self"); do
			[[ -n ${frozen[$pid]:-} ]] && continue
			if cmp -s "/proc/$$/cmdline" "/proc/$pid/cmdline" 2>/dev/null; then
				continue
			fi
			kill -STOP "$pid" 2>/dev/null || continue
			frozen[$pid]=1
			grew=true
		done
		[[ $grew == true ]] || break
	done
	# Nothing that can fail may run between freezing and killing: a watchdog that died here
	# would leave the whole tree stopped for good. So kill first, and log afterwards.
	for pid in "${!frozen[@]}"; do
		kill -KILL "$pid" 2>/dev/null || true
	done
	trap - TERM
	log "killDeadlockedJobPair: reaped ${#frozen[@]} process(es) of job pair $PAIR_ID: ${!frozen[*]}" || true
}

# Stops the current stage's defensive killDeadlockedJobPair watchdog (B7), if one is
# still running. Safe to call before the first watchdog of the script's life has
# started (KILL_DEADLOCKED_JOB_PAIR_PID unset). The PID is cleared after it is
# signaled, so the second call on a pair's last stage (explicit call after
# copyOutput, then again from the EXIT trap via exitJobscript) is a no-op instead
# of re-signaling a PID the OS may already have handed to an unrelated process.
#
# Deliberately does NOT verify the PID's identity before signaling it (e.g. by
# matching `ps -o cmd=` the way isPairRunning above matches a sandbox PID): tested
# directly against a real script-file invocation (not `bash -c`), a backgrounded
# function's subshell reports its OWN script's invocation line as its `cmd`
# ("bash /path/to/jobscript"), never the function's name, so a cmd-text match can
# never succeed here and would silently turn this into a permanent no-op -- worse
# than the PID-reuse window it would have tried to close, since a watchdog that is
# never actually stopped survives to `killall` a later, unrelated, still-running
# stage. The PID-reuse window this call is exposed to is unchanged from what
# COPY_OUTPUT_INCREMENTALLY_PID (jobscript, unrelated to B7) already accepts.
#
# Then waits for the watchdog to exit. A watchdog already reaping ignores TERM until the
# tree is killed (reapJobPairProcessTree), and until it exits it keeps rescanning this
# script's descendants, so work started after this returns -- the next stage's solver,
# copyOutput, the next watchdog -- would be frozen and killed with it. A sleeping watchdog
# dies on the TERM itself, so the common case returns on the first poll.
#
# Bounded, because a wedged watchdog (a log append hanging on a dead NFS mount) must not
# hold the pair. The cap, 30 s, is about 34 times a measured 880 ms reap of a 200-process
# tree. Past it the watchdog is SIGKILLed; anything it had frozen then stays stopped, the
# pre-fix leak, accepted because only a watchdog that is itself stuck gets there.
function stopDeadlockWatchdog {
	local pid=${KILL_DEADLOCKED_JOB_PAIR_PID:-} polls=0
	local cap=${DEADLOCK_WATCHDOG_STOP_CAP_TENTHS:-300}
	if [ -n "$pid" ]; then
		kill "$pid" 2>/dev/null || true
		KILL_DEADLOCKED_JOB_PAIR_PID=
		while isOwnLiveChild "$pid"; do
			if ((polls >= cap)); then
				kill -KILL "$pid" 2>/dev/null || true
				log "stopDeadlockWatchdog: watchdog $pid did not exit within $((cap / 10)) s of TERM; killed it" || true
				break
			fi
			sleep 0.1 || true
			polls=$((polls + 1))
		done
	fi
}

# Whether $1 is a running child of this script. A zombie is not running, and a PID whose
# parent is someone else has been reused, so neither is waited on or killed. Not `wait`:
# it has no timeout.
function isOwnLiveChild {
	local stat rest state ppid
	# `read`, not $(<file): see descendantPids. The PID's /proc entry vanishes once it is reaped.
	{ read -r stat < "/proc/$1/stat"; } 2>/dev/null || return 1
	# comm (field 2) may contain spaces and parentheses; state and ppid follow the LAST ')'.
	rest=${stat##*) }
	read -r state ppid _ <<< "$rest"
	[[ $state != Z && $ppid == "$$" ]]
}

# Calls copyOutput at an increment specified. Should be killed
# when the incremental copy is no longer needed.
# $1 Increment, in seconds, at which to copy back output
# $2 Maximum amount of time to run, in seconds. Should be the timeout for the pair
# $3 Current stage number
# $4 the stdout copy option (1 means don't save, otherwise save)
# $5 the other output copy option (same as above)
function copyOutputIncrementally {
	PERIOD=$1
	TIMEOUT=$2
	while ((TIMEOUT > 0)); do
		sleep "$PERIOD"
		# The solver is still running and holds $OUT_DIR/output_files, so this snapshot
		# must only copy from it (#159). A failed snapshot is logged and retried at the
		# next interval; it must not end this loop, which runs under set -e.
		if ! OUTPUT_FILES_TRANSFER="cp" copyOutputNoStats "$3" "$4" "$5"; then
			log "incremental output copy failed; will retry at the next interval"
		fi

		if ((DISK_QUOTA_EXCEEDED == 1)); then
			break
		fi
		TIMEOUT=$(( TIMEOUT - PERIOD ))
	done
	log "done copying incremental output: the pair's timeout has been reached"
}

# $1 0 if we are done with the job and 1 otherwise. Used to decide whether to clean up scripts and locks
# $2 The name of the user that executed this job. Used to clear out the /tmp directory. Only used if we are done with the job
function isEphemeralPod {
	[ "${STAREXEC_K8S_EPHEMERAL_POD:-0}" = "1" ]
}

function shouldLogDiagnosticListings {
	! isEphemeralPod || [ "${STAREXEC_JOBSCRIPT_DEBUG:-0}" = "1" ]
}

# Whether the between-stage cleanup can be skipped once the last stage has finished.
#
# An ephemeral pod's working directory is an emptyDir discarded with the pod, and
# cleanWorkspace 0 already leaves it alone there. Preparing it for a stage that will never run
# only delays the pod's exit, and with it the moment the worker is free for the next pair.
# Private-mount executions keep the cleanup: their workspace is settled by a separate trusted
# step that this must not second-guess.
function shouldSkipFinalStageCleanup {
	if [[ "${STAREXEC_BUILD_PRIVATE_MOUNTS:-}" == "1" || "${STAREXEC_JOB_PRIVATE_MOUNTS:-}" == "1" ]]; then
		return 1
	fi
	isEphemeralPod
}

function cleanWorkspace {
	if [[ ( "${STAREXEC_BUILD_PRIVATE_MOUNTS:-}" == "1" || "${STAREXEC_JOB_PRIVATE_MOUNTS:-}" == "1" ) && "$1" == 0 ]]; then
		log "private execution cleanup is reserved for trusted stopped-resource settlement"
		return 0
	fi
	if (( $1 == 0 )) && isEphemeralPod; then
		log "skipping exit workspace cleanup in ephemeral pod"
		return 0
	fi
	log "cleaning execution host workspace..."

	# Create the working directory first if it doesn't exist
	mkdir -p $WORKING_DIR

	cd $WORKING_DIR
	# change ownership and permissions to make sure we can clean everything up
	# In container mode, we don't need sudo since we're already the correct user
	# Check both CONTAINER_MODE variable and direct detection for robustness
	if ! isContainerMode && [ ! -f /.dockerenv ] && [ ! -f /run/.containerenv ] && ! grep -q 'docker\|kubepods\|containerd' /proc/1/cgroup 2>/dev/null; then
		sudo chown -R $(whoami) $WORKING_DIR 2>/dev/null || true
	fi

	chmod 770 $WORKING_DIR
	chmod g+s $WORKING_DIR
	log "WORKING_DIR is $WORKING_DIR"

	chmod -R gu+rxw $WORKING_DIR

	# Clear the output directory
	safeRm output-directory "$OUT_DIR"

	# Clear the local solver directory
	safeRm local-solver-directory "$LOCAL_SOLVER_DIR"

	safeRm local-tmp-directory "$LOCAL_TMP_DIR"

	safeRm bench-inputs "$BENCH_INPUT_DIR"

	# Clear the local benchmark directory
	safeRm local-benchmark-directory "$LOCAL_BENCH_DIR"

	safeRm saved-output-dir "$SAVED_OUTPUT_DIR"

	#only delete the job script / lock files if we are done with the job
	log "about to check whether to delete lock files given $1"
	if (($1 == 0)); then
		log "cleaning up scripts and lock files"
		rm -f "$SCRIPT_PATH"
		rm -f "$JOB_IN_DIR/depend_$PAIR_ID.txt"
		# remove all /tmp files owned by the user that executed this job
		cd /tmp
		# In container mode, we don't need sudo since we're already root
		if isContainerMode; then
			find /tmp/* -user $2 -exec rm -fr {} \; 2>/dev/null || true
		else
			sudo -u $2 find /tmp/* -user $2 -exec rm -fr {} \; 2>/dev/null
		fi
		cd $WORKING_DIR

		if ((SANDBOX == 1)); then
			safeRmLock "$SANDBOX_LOCK_DIR"
		elif ((SANDBOX == 2)); then
			safeRmLock "$SANDBOX2_LOCK_DIR"
		fi
	fi
	log "execution host $HOSTNAME cleaned"
}

function dbExec {
	# In container mode, log the query but don't execute (no psql available)
	if isContainerMode; then
		log "Container mode: skipping DB query: $1"
		return 0
	fi

	local ATTEMPT=2
	while
		((ATTEMPT != 0)) &&
		! (PGPASSWORD="$DB_PASS" psql -h "$REPORT_HOST" -U "$DB_USER" -d "$DB_NAME" -q -v ON_ERROR_STOP=1 -c "$1")
	do
		log "Unable to connect to database."
		sleep 20
		# Using $((  )) not (( --ATTEMPT )) to avoid set -e aborting when ATTEMPT reaches 0
		ATTEMPT=$(( ATTEMPT - 1 ))
	done
	# Report exhaustion after the loop; a bare failure in its body aborts the
	# jobscript under set -e before the next database attempt can run.
	return $(( ATTEMPT == 0 ))
}

# Will strip quotes from arguments passed
function dbEscape {
	echo ${@//[\'\"]/}
}

function sendStageStatus {
	local STAGE_NUMBER=$(($2))
	local STATUS=$(($1))
	log "sending status for stage number $STAGE_NUMBER"
	if isContainerMode; then
		# A successful intermediate stage is not a completed pair. The jobscript
		# explicitly calls sendStatus after its final stage; publishing COMPLETE
		# here lets a live monitor retire the pair before later stages execute.
		# Keep failure publication: a failed stage ends the pair, and sendStageFailure
		# writes this record alone, so it is the pair's result as well as the stage's.
		# There is no longer a preceding pair-level (stage 0) notification for it to
		# attach a stage to.
		local WRITE_PAIR_STATUS=true
		if [[ "$STATUS" == "$STATUS_COMPLETE" ]]; then
			WRITE_PAIR_STATUS=false
		fi
		containerWriteStatus "$STATUS" "$STAGE_NUMBER" "$WRITE_PAIR_STATUS"
	else
		dbExec "CALL UpdatePairStageStatus($PAIR_ID, $STAGE_NUMBER, $STATUS)"
	fi
}

function sendStatusToLaterStages {
	local STAGE_NUMBER=$(($2))
	local STATUS=$(($1))
	log "sending status for stage numbers greater than $STAGE_NUMBER"
	if isContainerMode; then
		# Container mode: status.json is a single file — writing NOT_REACHED here
		# would overwrite the terminal status (e.g. EXCEED_RUNTIME) just recorded
		# for the current stage. The jobscript loop breaks immediately after this
		# call, so no later stage will write a competing status.json. LocalJobMonitor
		# reads the stageNumber from status.json and calls UpdatePairStatusPrecise
		# to atomically mark subsequent stages as STATUS_NOT_REACHED in the DB.
		log "Container mode: later-stage status marking delegated to LocalJobMonitor"
	else
		dbExec "CALL UpdateLaterStageStatuses($PAIR_ID, $STAGE_NUMBER, $STATUS)"
	fi
}

function setRunStatsToZeroForLaterStages {
	local STAGE=$(($1))
	log "setting all stats to 0 for stages greater than $STAGE"
	if ! isContainerMode; then
		dbExec "CALL SetRunStatsForLaterStagesToZero($PAIR_ID, $STAGE)"
	fi
}

function sendStatus {
	local STATUS=$(($1))
	local STAGE_NUM=${2:-0}
	log "sending job status $STATUS"
	if isContainerMode; then
		containerWriteStatus "$STATUS" "$STAGE_NUM"
	else
		dbExec "CALL UpdatePairStatus($PAIR_ID, $STATUS)"
	fi
}

# Reports the failure of a stage: the pair's status and the stage it belongs to.
# $1 the status, $2 the stage number
function sendStageFailure {
	if isContainerMode; then
		# One stage-level record: status.json and this stage's snapshot. Writing the
		# pair-level record first (as sendStatus with no stage does) published a terminal
		# pair status while this stage's snapshot still read RUNNING; for a pair-level
		# result the monitor validates every snapshot, and a Local monitor polling between
		# the two writes held a finished pair for intervention for good. The stage-level
		# record alone ends exactly where the two writes ended, and the monitor does not
		# validate the snapshot of the stage a result names.
		sendStageStatus "$1" "$2"
	else
		sendStatus "$1"
		sendStageStatus "$1" "$2"
	fi
	# The failure is the pair's result: the stage loop ends on it, and only cleanup follows.
	claimResult
}

# Marks the pair's result as recorded, so the EXIT trap's fail-closed fallback leaves it alone,
# as limitExceeded does for its own.
#
# Called once the result is written: under set -e a cleanup command that fails afterwards (an
# rm -rf racing the solver a breach just killed) ends the script, and the fallback then replaced
# the recorded result with ERROR_RUNSCRIPT. A write that fails ends the script before this is
# reached, so the fallback still covers a result that was never recorded.
function claimResult {
	STATUS_SENT=true
}

function sendWallclockExceededStatus {
	log "epilog detects wall clock time exceeded"
	sendStageFailure $EXCEED_RUNTIME "${STAGE_NUMBERS[STAGE_INDEX]}"
}

function sendCpuExceededStatus {
	log "epilog detects cpu time exceeded"
	sendStageFailure $EXCEED_CPU "${STAGE_NUMBERS[STAGE_INDEX]}"
}

function sendExceedMemStatus {
	log "epilog detects max virtual memory exceeded"
	sendStageFailure $EXCEED_MEM "${STAGE_NUMBERS[STAGE_INDEX]}"
}

# Records a memory breach the kernel enforced: while the solver ran, the kernel's OOM killer stopped one
# of the pair's processes, normally because the pair's container reached its memory limit.
#
# runsolver enforces only the stage's own memory limit. When the container's limit is lower, the kernel
# acts first: runsolver then reports a solver ended by a signal and no limit of its own exceeded, and
# without this the pair was recorded as complete.
function sendContainerOomStatus {
	local limit
	limit=$(pairCgroupMemoryLimitMib)
	if [ -n "$limit" ]; then
		limit="$limit MiB"
	else
		limit="unknown"
	fi
	log "epilog detects that the kernel's OOM killer stopped a process of this pair while the solver ran: the container's memory limit is $limit, and this stage's memory limit is $CURRENT_STAGE_MEMORY MiB"
	sendStageFailure $EXCEED_MEM "${STAGE_NUMBERS[STAGE_INDEX]}"
}

# Prints how many of this pair's processes the kernel's OOM killer has stopped, or nothing when that
# cannot be known.
#
# Only a pair with a cgroup of its own has such a count. The Podman backend runs each pair in a container
# of its own and says so with STAREXEC_PAIR_HAS_OWN_CGROUP; the container's private cgroup namespace makes
# its cgroup the root of /sys/fs/cgroup. The local backend runs every pair inside the application's cgroup,
# where a kill cannot be attributed to one pair, so it does not set the flag.
#
# cgroup v2 keeps the count in memory.events, v1 (Linux 4.13 and later) in memory.oom_control. The pair's
# processes live in that cgroup, or on v2 possibly below it, where memory.events counts them too. Never
# fails: callers run under set -e.
function pairCgroupOomKills {
	[ "${STAREXEC_PAIR_HAS_OWN_CGROUP:-}" = true ] || return 0
	local root="${STAREXEC_CGROUP_ROOT:-/sys/fs/cgroup}"
	local file
	for file in "$root/memory.events" "$root/memory/memory.oom_control"; do
		if [ -r "$file" ]; then
			awk '$1 == "oom_kill" && $2 ~ /^[0-9]+$/ { print $2; exit }' "$file" 2>/dev/null || true
			return 0
		fi
	done
	return 0
}

# Prints the memory limit of this pair's cgroup in MiB, or nothing when it has none or it cannot be read.
# Never fails, like pairCgroupOomKills.
function pairCgroupMemoryLimitMib {
	[ "${STAREXEC_PAIR_HAS_OWN_CGROUP:-}" = true ] || return 0
	local root="${STAREXEC_CGROUP_ROOT:-/sys/fs/cgroup}"
	local bytes=""
	if [ -r "$root/memory.max" ]; then
		bytes=$(cat "$root/memory.max" 2>/dev/null || true)
	elif [ -r "$root/memory/memory.limit_in_bytes" ]; then
		bytes=$(cat "$root/memory/memory.limit_in_bytes" 2>/dev/null || true)
	fi
	# No limit reads "max" on v2 and 9223372036854771712 on v1. No real limit has 19 digits (10^18 bytes).
	if [[ $bytes =~ ^[0-9]+$ ]] && ((${#bytes} < 19)); then
		echo $((bytes / 1048576))
	fi
	return 0
}

# True when two counts from pairCgroupOomKills, taken before and after the solver ran, show a kill. A
# missing count is no evidence of anything, so it never is.
function oomKillsRose {
	isInteger "${1:-}" && isInteger "${2:-}" && (($2 > $1))
}

function setStartTime {
	log "sending start time for pair id = $PAIR_ID"
	if isContainerMode; then
		# In container mode, the start time is tracked by the host
		log "Container mode: start time tracked by host"
	else
		dbExec "CALL SetPairStartTime($PAIR_ID)"
	fi
}

function setEndTime {
	log "sending end time for pair id = $PAIR_ID"
	if isContainerMode; then
		# In container mode, the end time is tracked by the host
		log "Container mode: end time tracked by host"
	else
		dbExec "
			CALL SetPairEndTime($PAIR_ID);
			CALL AddToEventOccurrencesNotRelatedToQueue('job pairs run', 1);
			CALL AddToEventOccurrencesForJobPairsQueue('job pairs run', 1, $PAIR_ID);
		"
	fi
}

function sendNode {
	local NODE=$(dbEscape $1)
	local SANDBOX=$(($2))
	log "sending Node Id $NODE to $REPORT_HOST in sandbox $SANDBOX"
	if isContainerMode; then
		containerDeclareStageAttributes
		containerDeclareStageStats
	fi
	sendStatus $STATUS_RUNNING
	sendStageStatus $STATUS_RUNNING ${STAGE_NUMBERS[STAGE_INDEX]}
	if ! isContainerMode; then
		dbExec "
			CALL UpdateNodeId($PAIR_ID, '$NODE', $SANDBOX);
		"
	fi
}

function limitExceeded {
	log "job error: $1 limit exceeded, job terminated"
	# Claimed before exiting so the EXIT trap leaves this status alone. Without it the
	# trap's fail-closed ERROR_BENCHMARK overwrote the limit that was actually breached,
	# reporting a file-write limit as a missing benchmark.
	STATUS_SENT=true
	# limitExceeded fires while the solver runs, so the breach belongs to that stage (#145).
	sendStatus $2 "${CURRENT_STAGE_NUMBER:-0}"
	exit 1
}

# processes the attributes for a pair. Takes a file produced by a post processor as the first argument
# and a stage number as the second argument
# Ben McCune
function processAttributes {
	local STAGE=$(($2))
	if [ -z $1 ]; then
		log "No argument passed to processAttributes"
		exit 1
	fi

	a=0
	local QUERY=""
	while read line; do
		if [[ -z $line ]]; then
			continue # line is empty, can be skipped
		fi
		a=$(( a + 1 ))
		key=${line%=*}   # everything before '='
		value=${line#*=} # everything after  '='
		# Only process if key and value are both non-null strings
		if [[ -n $key && -n $value ]]; then
			key=$(dbEscape $key)
			# value=$(dbEscape $value)
			log "processing attribute $a (pair=$PAIR_ID, key='$key', value='$value' stage='$STAGE')"
			if isContainerMode; then
				# Nothing to write here. copyOutput publishes the post-processor's file whole,
				# by rename, once this loop is done. This used to append each line to that same
				# published file first, so a polling monitor could read the previous stage's
				# attributes with this stage's keys mixed in; the copy then replaced every byte.
				:
			else
				QUERY+="CALL AddJobAttr($PAIR_ID, '$key', '$value', $STAGE);"
			fi
		else
			log "bad post processing - cannot process attribute $a"
		fi
	done < $1

	if [[ -n $QUERY ]] && ! isContainerMode; then
		log "saving attributes to database"
		dbExec "$QUERY"
	fi
}

# updates stats for the pair - parameters are var.out ($1) and watcher.out ($2) from runsolver
# Ben McCune
# $1 the varfile
# $2 the watchfile
# $3 The option on how to copy back stdout
# $4 The option on how to copy back the other output fiels
# $5 The benchmarking framework
function updateStats {
	if [ "$5" == "$BENCHEXEC" ]; then
		WALLCLOCK_TIME=$(sed -n 's/^{\?walltime=\([0-9\.]*\)s}\?$/\1/p' $1)
		CPU_TIME=$(sed -n 's/^{\?cputime=\([0-9\.]*\)s}\?$/\1/p' $1)
		CPU_USER_TIME=0
		SYSTEM_TIME=0
		MAX_VIRTUAL_MEMORY=$(sed -n 's/^{\?memory=\([0-9\.]*\)}\?$/\1/p' $1)

		MAX_RESIDENT_SET_SIZE=0
		PAGE_RECLAIMS=0
		PAGE_FAULTS=0
		BLOCK_INPUT=0
		BLOCK_OUTPUT=0
		VOL_CONTEXT_SWITCHES=0
		INVOL_CONTEXT_SWITCHES=0
	else
		# runsolver keeps its times as floats and prints them in the stream's default
		# format (RunSolverSource/Watcher.hh:453-463), which is exponent form below 1e-4 s
		# and from 1e6 s: WCTIME=9.90467e-05. Read as digits and dots only, such a time
		# was empty, stats.json was not valid JSON, and the stage lost all its
		# measurements. A time is now read only as digits with an optional fraction and
		# an optional exponent, the form in which that format prints a non-negative
		# number; JSON and SQL both accept it (JSON would refuse an integer part such as
		# 007, which the format never prints). Anything else is read as empty. MAXVM is
		# an integer (KiB).
		local RUNSOLVER_TIME='[0-9]+(\.[0-9]+)?([eE][-+]?[0-9]+)?'
		WALLCLOCK_TIME=$(sed -n -E "s/^WCTIME=($RUNSOLVER_TIME)\$/\1/p" $1)
		CPU_TIME=$(sed -n -E "s/^CPUTIME=($RUNSOLVER_TIME)\$/\1/p" $1)
		CPU_USER_TIME=$(sed -n -E "s/^USERTIME=($RUNSOLVER_TIME)\$/\1/p" $1)
		SYSTEM_TIME=$(sed -n -E "s/^SYSTEMTIME=($RUNSOLVER_TIME)\$/\1/p" $1)
		MAX_VIRTUAL_MEMORY=$(sed -n 's/^MAXVM=\([0-9\.]*\)$/\1/p' $1)

		log "the max virtual memory was $MAX_VIRTUAL_MEMORY"
		log "the var file was"
		cat $1
		log "end varfile"

		SOLVER_STATUS_CODE=$(awk '/Child status/ { print $3 }' $2)

		log "the solver exit code was $SOLVER_STATUS_CODE"

		MAX_RESIDENT_SET_SIZE=$(awk '/maximum resident set size/ { print $5 }' $2)
		PAGE_RECLAIMS=$(awk '/page reclaims/ { print $3 }' $2)
		PAGE_FAULTS=$(awk '/page faults/ { print $3 }' $2)
		BLOCK_INPUT=$(awk '/block input/ { print $4 }' $2)
		BLOCK_OUTPUT=$(awk '/block output/ { print $4 }' $2)
		VOL_CONTEXT_SWITCHES=$(awk '/^voluntary context switches/ { print $4 }' $2)
		INVOL_CONTEXT_SWITCHES=$(awk '/involuntary context switches/ { print $4 }' $2)

		# just sanitize these latter to avoid db errors, since fishing things out of the watchfile is more error-prone apparently.
		if [[ ! ( "$MAX_RESIDENT_SET_SIZE" =~ ^[0-9\.]+$ ) ]] ; then MAX_RESIDENT_SET_SIZE=0 ; fi
		if [[ ! ( "$PAGE_RECLAIMS" =~ ^[0-9\.]+$ ) ]] ; then PAGE_RECLAIMS=0 ; fi
		if [[ ! ( "$PAGE_FAULTS" =~ ^[0-9\.]+$ ) ]] ; then PAGE_FAULTS=0 ; fi
		if [[ ! ( "$BLOCK_INPUT" =~ ^[0-9\.]+$ ) ]] ; then BLOCK_INPUT=0 ; fi
		if [[ ! ( "$BLOCK_OUTPUT" =~ ^[0-9\.]+$ ) ]] ; then BLOCK_OUTPUT=0 ; fi
		if [[ ! ( "$VOL_CONTEXT_SWITCHES" =~ ^[0-9\.]+$ ) ]] ; then VOL_CONTEXT_SWITCHES=0 ; fi
		if [[ ! ( "$INVOL_CONTEXT_SWITCHES" =~ ^[0-9\.]+$ ) ]] ; then INVOL_CONTEXT_SWITCHES=0 ; fi
	fi

	ROUNDED_WALLCLOCK_TIME=$( printf "%.0f" $WALLCLOCK_TIME )
	ROUNDED_CPU_TIME=$( printf "%.0f" $CPU_TIME )

	# Using $((  )) not (( )) to avoid set -e aborting when remaining time reaches 0
	STAREXEC_WALLCLOCK_LIMIT=$(( STAREXEC_WALLCLOCK_LIMIT - ROUNDED_WALLCLOCK_TIME ))
	STAREXEC_CPU_LIMIT=$(( STAREXEC_CPU_LIMIT - ROUNDED_CPU_TIME ))

	EXEC_HOST=$(hostname)
	getTotalOutputSizeToCopy $3 $4
	log "sending Pair Stats"

	if isContainerMode; then
		# Write stats to file for ContainerJobMonitor to read
		containerWriteStats "$WALLCLOCK_TIME" "$CPU_TIME" "$CPU_USER_TIME" "$SYSTEM_TIME" "$MAX_VIRTUAL_MEMORY" "$((MAX_RESIDENT_SET_SIZE))" "$((CURRENT_STAGE_NUMBER))" "$((DISK_SIZE))"
	elif ! (dbExec "CALL UpdatePairRunSolverStats($PAIR_ID, '$EXEC_HOST', $WALLCLOCK_TIME, $CPU_TIME, $CPU_USER_TIME, $SYSTEM_TIME, $MAX_VIRTUAL_MEMORY, $((MAX_RESIDENT_SET_SIZE)), $((CURRENT_STAGE_NUMBER)), $((DISK_SIZE)))") ; then
		log "Error copying stats from watchfile into database. Copying varfile to log {"
		cat $1
		log "} End varfile."
		log "Copying watchfile to log {"
		cat $2
		log "} End watchfile."
	fi

	log "sent job stats to $REPORT_HOST"

	log "cpu usage = $CPU_TIME"
	log "wallclock time = $WALLCLOCK_TIME"
}

function createDir {
	mkdir -p "$1"

	# Check the directory actually does exist
	if [ ! -d "$1" ]; then
		mkdir "$1"
		log "job error: cannot create directory '$1' this jobs output cannot be saved"
	fi
}

# Replaces $2 with a copy of directory $1 without ever touching $1. The copy is built next
# to $2 and swapped in, so the previous snapshot survives until the new one is complete.
# Never fatal: the source is live and may change or vanish mid-copy, so a failure is logged
# and the caller keeps its previous snapshot.
# $1 Source directory (may be held open by a running solver)
# $2 Destination directory
function snapshotOutputFiles {
	local TMP_SNAPSHOT="$2.incremental.tmp"
	if [ ! -d "$1" ]; then
		log "incremental output: source '$1' does not exist; keeping the previous snapshot"
		return 0
	fi
	rm -rf "$TMP_SNAPSHOT"
	log "cp -r $1 $2 (snapshot)"
	if cp -r -- "$1" "$TMP_SNAPSHOT"; then
		rm -rf "$2"
		mv -- "$TMP_SNAPSHOT" "$2" || log "incremental output: could not publish snapshot '$2'"
	else
		log "incremental output: copy of '$1' failed; keeping the previous snapshot"
		rm -rf "$TMP_SNAPSHOT"
	fi
	return 0
}

# copys output without doing post-processing or updating the database stats
# $1 The current stage number
# $2 the stdout copy option (1 means don't save, otherwise save)
# $3 the other output copy option (same as above)
function copyOutputNoStats {
	setDiskQuotaExceeded $2 $3
	if ((DISK_QUOTA_EXCEEDED == 1)); then
		log "not saving output: user disk quota exceeded"
		return
	fi
	createDir "$PAIR_OUTPUT_DIRECTORY"
	createDir "$SAVED_OUTPUT_DIR"
	OUTPUT_SUFFIX="_output"
	if ((NUM_STAGES == 1)); then
		PAIR_OUTPUT_PATH="$PAIR_OUTPUT_DIRECTORY/$PAIR_ID.txt"
		PAIR_OTHER_OUTPUT_PATH="$PAIR_OUTPUT_DIRECTORY/$PAIR_ID$OUTPUT_SUFFIX"
	else
		PAIR_OUTPUT_PATH="$PAIR_OUTPUT_DIRECTORY/$1.txt"
		PAIR_OTHER_OUTPUT_PATH="$PAIR_OUTPUT_DIRECTORY/$1$OUTPUT_SUFFIX"
	fi

	if (($2 != 1)); then
 		log "cp \"$STDOUT_FILE\" \"$PAIR_OUTPUT_PATH\""
		cp "$STDOUT_FILE" "$PAIR_OUTPUT_PATH"
	fi

	# OUTPUT_FILES_TRANSFER is "mv" (the default) once the solver has exited, and "cp" for
	# incremental snapshots taken while it is still running: the live directory is then never
	# removed, renamed or moved (#159). The incremental copier is the only caller that sets it.
	local TRANSFER="${OUTPUT_FILES_TRANSFER:-mv}"

	if (($3 != 1)); then
		if [[ "$TRANSFER" == cp ]]; then
			snapshotOutputFiles "$OUT_DIR/output_files" "$PAIR_OTHER_OUTPUT_PATH"
		else
			log "mv $OUT_DIR/output_files/ $PAIR_OTHER_OUTPUT_PATH"
			rm -rf "$PAIR_OTHER_OUTPUT_PATH"
			mv "$OUT_DIR/output_files/" "$PAIR_OTHER_OUTPUT_PATH"
		fi
	fi
	SAVED_PAIR_OUTPUT_PATH="$SAVED_OUTPUT_DIR/$1"
	SAVED_PAIR_OTHER_OUTPUT_PATH=$SAVED_OUTPUT_DIR"/"$1"_output"

	cp "$STDOUT_FILE" "$SAVED_PAIR_OUTPUT_PATH"
	if [[ "$TRANSFER" == cp ]]; then
		# Copy from the snapshot just taken when there is one, so both destinations agree.
		if (($3 != 1)); then
			snapshotOutputFiles "$PAIR_OTHER_OUTPUT_PATH" "$SAVED_PAIR_OTHER_OUTPUT_PATH"
		else
			snapshotOutputFiles "$OUT_DIR/output_files" "$SAVED_PAIR_OTHER_OUTPUT_PATH"
		fi
		return 0
	fi

	# The solver has exited: drop any half-written incremental snapshot, then finish as before.
	rm -rf "$PAIR_OTHER_OUTPUT_PATH.incremental.tmp" "$SAVED_PAIR_OTHER_OUTPUT_PATH.incremental.tmp"
	rm -rf "$SAVED_PAIR_OTHER_OUTPUT_PATH"
	if [ -d "$OUT_DIR/output_files/" ]; then
		log "mv $OUT_DIR/output_files/ $SAVED_PAIR_OTHER_OUTPUT_PATH"
		mv "$OUT_DIR/output_files/" "$SAVED_PAIR_OTHER_OUTPUT_PATH"
	elif [ -d "$PAIR_OTHER_OUTPUT_PATH" ]; then
		log "cp -r $PAIR_OTHER_OUTPUT_PATH $SAVED_PAIR_OTHER_OUTPUT_PATH"
		cp -r "$PAIR_OTHER_OUTPUT_PATH" "$SAVED_PAIR_OTHER_OUTPUT_PATH"
	fi
}

# takes in a stage number as an argument so we know where to put the output
# $1 The current stage number
# $2 the stdout copy option (1 means don't save, otherwise save)
# $3 the other output copy option (same as above)
# $4 the benchmarking framework
function copyOutput {
	updateStats $VARFILE $WATCHFILE $2 $3 $4

	# Runsolver's own verdict files have to leave the sandbox in container mode.
	#
	# copyOutputNoStats copies only $STDOUT_FILE and $OUT_DIR/output_files/, so var.out
	# and watcher.out stayed inside $OUT_DIR and died with the pod. The container
	# backends read them out of STAREXEC_OUTPUT_DIR to classify limit breaches from
	# runsolver's authoritative TIMEOUT=/MEMOUT= booleans rather than from grepping its
	# English prose (see RunsolverVerdict). Without this copy that classification finds
	# no files, abstains, and silently falls back to the prose-derived status.json --
	# the very failure the verdict logic exists to remove.
	#
	# Same mechanism the post-processor branch below already uses for attributes.txt,
	# but unconditional: these two files matter whether or not a post-processor is set.
	# Written before the pod exits, and the Job is only observed complete after that, so
	# the backend cannot read a half-copied file.
	if [ "$CONTAINER_MODE" = "true" ] && [ -n "${STAREXEC_OUTPUT_DIR:-}" ]; then
		mkdir -p "$STAREXEC_OUTPUT_DIR"
		# if/then rather than `[ -f x ] && cp`, whose non-zero status would abort the
		# script under set -e when the file is simply absent.
		if [ -f "$VARFILE" ]; then
			cp "$VARFILE" "$STAREXEC_OUTPUT_DIR/var.out"
			log "copied var.out to STAREXEC_OUTPUT_DIR for limit classification"
		fi
		if [ -f "$WATCHFILE" ]; then
			cp "$WATCHFILE" "$STAREXEC_OUTPUT_DIR/watcher.out"
			log "copied watcher.out to STAREXEC_OUTPUT_DIR for limit classification"
		fi
	fi

	if [ "${POST_PROCESSOR_PATH:-}" != "" ]; then
		log "getting postprocessor"
		# This helper runs under set -e. Keep preparation in one guarded chain so a
		# filesystem failure reaches the component-specific status below instead of
		# falling through the EXIT trap's generic ERROR_RUNSCRIPT fallback.
		# Recursively chmod to ensure all files and directories are executable. The
		# postprocessor may have a nested structure like process/process.
		if ! {
			mkdir "$OUT_DIR/postProcessor" &&
				safeCpAll "copying post processor" "$POST_PROCESSOR_PATH" "$OUT_DIR/postProcessor" &&
				chmod -R gu+rwx "$OUT_DIR/postProcessor" &&
				find "$OUT_DIR/postProcessor" -type f -exec chmod a+x {} \; &&
				find "$OUT_DIR/postProcessor" -type d -exec chmod a+x {} \; &&
				cd "$OUT_DIR/postProcessor"
		}; then
			log "post processor error: could not prepare the post processor"
			STATUS_SENT=true
			sendStatus "$ERROR_POST_PROCESSOR" "$1"
			sendStatusToLaterStages "$ERROR_POST_PROCESSOR" 0
			setRunStatsToZeroForLaterStages 0
			setEndTime
			exit 1
		fi
		log "executing post processor"
		log "time limit: $POST_PROCESSOR_TIME_LIMIT minutes"
		# The postprocessor may be in process/process subdirectory or directly as process
		PROC_SCRIPT=$(getProcessorScript)
		if [ -z "$PROC_SCRIPT" ]; then
			log "post processor error: no recognized script found"
			# The stage number, so this names the stage that actually failed. Without it
			# sendStatus defaults to 0, and a precise write keyed on "= 0" gives the status
			# to no stage and NOT_REACHED to every stage the pair has (#152). "$1" is
			# copyOutput's own first argument, which every caller passes as
			# CURRENT_STAGE_NUMBER (jobscript:539, :557).
			STATUS_SENT=true
			sendStatus "$ERROR_POST_PROCESSOR" "$1"
			exit 1
		fi
		# `|| POST_PROC_STATUS=$?` rather than testing $? on the next line: this runs under
		# `set -e`, so a failing post processor aborted the script here and the check below
		# was never reached. The EXIT trap then filed the run as ERROR_BENCHMARK, naming the
		# benchmark for a post-processor fault.
		local POST_PROC_STATUS=0
		timeout --signal=SIGKILL $((POST_PROCESSOR_TIME_LIMIT))m "$PROC_SCRIPT" "$STDOUT_FILE" $LOCAL_BENCH_PATH "$OUT_DIR/output_files" > "$OUT_DIR"/attributes.txt || POST_PROC_STATUS=$?
		if [ "$POST_PROC_STATUS" -ne 0 ]; then
			# 124 is what `timeout` reports when it had to kill the command; any other
			# non-zero status is the post processor's own. They were both logged as a
			# timeout, which sent whoever read the log looking for the wrong fault.
			if [ "$POST_PROC_STATUS" -eq 124 ]; then
				log "post processor exceeded its time limit of $POST_PROCESSOR_TIME_LIMIT minutes"
			else
				log "post processor failed with exit status $POST_PROC_STATUS"
			fi
			STATUS_SENT=true
			sendStatus "$ERROR_POST_PROCESSOR" "$1"
			sendStatusToLaterStages "$ERROR_POST_PROCESSOR" 0
			setRunStatsToZeroForLaterStages 0
			setEndTime
			exit 1
		fi

		log "processing attributes"
		processAttributes $OUT_DIR/attributes.txt $1

		# In CONTAINER_MODE, copy attributes.txt to STAREXEC_OUTPUT_DIR for LocalJobMonitor to find
		if [ "$CONTAINER_MODE" = "true" ] && [ -n "${STAREXEC_OUTPUT_DIR:-}" ]; then
			if [ -f "$OUT_DIR/attributes.txt" ]; then
				mkdir -p "$STAREXEC_OUTPUT_DIR"
				# Copied beside the target and renamed. cp truncates its destination before
				# writing, so a monitor polling mid-copy read an empty attributes.txt.
				cp "$OUT_DIR/attributes.txt" "$STAREXEC_OUTPUT_DIR/attributes.txt.tmp"
				mv -f "$STAREXEC_OUTPUT_DIR/attributes.txt.tmp" "$STAREXEC_OUTPUT_DIR/attributes.txt"
				log "Copied attributes.txt to STAREXEC_OUTPUT_DIR: $STAREXEC_OUTPUT_DIR/attributes.txt"
			fi
		fi

		if isContainerMode; then
			containerWriteStageAttributes "$1" "$OUT_DIR/attributes.txt"
		fi
	fi

	copyOutputNoStats $1 $2 $3
	log "copying job output complete"
}

#fills arrays from file
function fillDependArrays {
	local dependency_file="$JOB_IN_DIR/depend_$PAIR_ID.txt"
	if [[ "${STAREXEC_JOB_PRIVATE_MOUNTS:-}" == "1" && "$HAS_DEPENDS" == 1 ]]; then
		dependency_file="${STAREXEC_JOB_DEPENDENCIES:-}"
		if [[ "$dependency_file" != /* || ! -f "$dependency_file" || -L "$dependency_file" ]]; then
			printf '%s\n' 'Private ordinary dependency input is unavailable' >&2
			return 1
		fi
	fi
	#separator
	sep=',,,'

	INDEX=0

	log "has depends = $HAS_DEPENDS"

	if ((HAS_DEPENDS == 1)); then
		while read line; do
		BENCH_DEPENDS_ARRAY[INDEX]=${line//$sep*};
		LOCAL_DEPENDS_ARRAY[INDEX]=${line//*$sep};
		INDEX=$(( INDEX + 1 ))
		done < "$dependency_file"
	fi
}

function enablePython34 {
	scl enable rh-python34 bash
}

function setupBenchexecCgroups {
	echo $$ > /sys/fs/cgroup/cpuset/system.slice/benchexec-cgroup.service/tasks
	echo $$ > /sys/fs/cgroup/cpuacct/system.slice/benchexec-cgroup.service/tasks
	echo $$ > /sys/fs/cgroup/memory/system.slice/benchexec-cgroup.service/tasks
	echo $$ > /sys/fs/cgroup/freezer/system.slice/benchexec-cgroup.service/tasks
}

# BUG FIX: original function had inverted bash return code semantics (returned 1 for "all
# deps found", 0 for "dep missing"). With `set -euo pipefail`, returning non-zero from a
# standalone function call aborts the script before the caller can capture $?. Corrected
# to standard bash convention: return 0 = all dependencies exist (success), return 1 =
# a dependency file is missing (failure). Call site updated to match.
function checkIfBenchmarkDependenciesExists {
	for (( i = 0 ; i < ${#BENCH_DEPENDS_ARRAY[@]} ; i++ )); do
		log "Checking if axiom at location exists: '${BENCH_DEPENDS_ARRAY[i]}'"
		if [ ! -f "${BENCH_DEPENDS_ARRAY[i]}" ]; then
			log "${BENCH_DEPENDS_ARRAY[i]} did not exist, returning 1 (missing)."
			return 1
		fi
	done
	return 0
}

function copyBenchmarkDependencies {
	if [ "${PRIMARY_PREPROCESSOR_PATH:-}" != "" ]; then
		mkdir $OUT_DIR/preProcessor
		safeCpAll "copying pre processor" "$PRIMARY_PREPROCESSOR_PATH" "$OUT_DIR/preProcessor"
		chmod -R gu+rwx $OUT_DIR/preProcessor
		cd "$OUT_DIR"/preProcessor
	fi

	log "copying benchmark dependencies to execution host..."
	for (( i = 0 ; i < ${#BENCH_DEPENDS_ARRAY[@]} ; i++ )); do
		log "Axiom location = '${BENCH_DEPENDS_ARRAY[i]}'"
		NEW_D=$(dirname "$LOCAL_BENCH_DIR/${LOCAL_DEPENDS_ARRAY[i]}")
		mkdir -p $NEW_D
		if [ "${PRIMARY_PREPROCESSOR_PATH:-}" != "" ]; then
			log "copying benchmark ${BENCH_DEPENDS_ARRAY[i]} to $LOCAL_BENCH_DIR/${LOCAL_DEPENDS_ARRAY[i]} on execution host..."
			"./process" "${BENCH_DEPENDS_ARRAY[i]}" $RAND_SEED > "$LOCAL_BENCH_DIR/${LOCAL_DEPENDS_ARRAY[i]}"
		else
			log "copying benchmark ${BENCH_DEPENDS_ARRAY[i]} to $LOCAL_BENCH_DIR/${LOCAL_DEPENDS_ARRAY[i]} on execution host..."
			cp "${BENCH_DEPENDS_ARRAY[i]}" "$LOCAL_BENCH_DIR/${LOCAL_DEPENDS_ARRAY[i]}"
		fi
	done

	BENCH_INPUT_INDEX=0
	mkdir -p $BENCH_INPUT_DIR

	while ((BENCH_INPUT_INDEX < NUM_BENCH_INPUTS)); do
		CURRENT_BENCH_INPUT_PATH=${BENCH_INPUT_PATHS[BENCH_INPUT_INDEX]}
		cp "$CURRENT_BENCH_INPUT_PATH" "$BENCH_INPUT_DIR/$((BENCH_INPUT_INDEX+1))"
		BENCH_INPUT_INDEX=$(( BENCH_INPUT_INDEX + 1 ))
	done

	log "benchmark dependencies copy complete"
}

function sandboxWorkspace {
	cd $WORKING_DIR

	# In container mode, we don't need sudo since containers provide isolation
	# and we're already running as the correct user
	# Check both CONTAINER_MODE variable and direct detection for robustness
	if isContainerMode || [ -f /.dockerenv ] || [ -f /run/.containerenv ] || grep -q 'docker\|kubepods\|containerd' /proc/1/cgroup 2>/dev/null; then
		log "Container mode: skipping chown (container provides isolation)"
		# Just ensure proper permissions for group access
		chmod -R gu+rwx "$WORKING_DIR" 2>/dev/null || true
		chmod a=rx,u+w "$WORKING_DIR"
		chmod -R a=rX,u+w "$LOCAL_BENCH_DIR"
		return
	fi

	# First, recursively change the owner of everything *inside* WORKING_DIR to
	# the sandbox user
	if [[ $WORKING_DIR == *sandbox2* ]]; then
		log "sandboxing workspace with second sandbox user"
		sudo chown -R $SANDBOX_USER_TWO $WORKING_DIR 2>/dev/null || true
	else
		log "sandboxing workspace with first sandbox user"
		sudo chown -R $SANDBOX_USER_ONE $WORKING_DIR 2>/dev/null || true
	fi

	# Then, change the owner of the WORKING_DIR *itself* back to tomcat
	# and change the owner of everything inside the benchmark dir to tomcat
	# but give everybody permission to read (but not write or delete) the benchmark
	sudo chown $(whoami) "$WORKING_DIR"
	chmod a=rx,u+w "$WORKING_DIR"

	sudo chown -R $(whoami) "$LOCAL_BENCH_DIR"
	chmod -R a=rX,u+w "$LOCAL_BENCH_DIR"
}

#will see if a solver is cached and change the SOLVER_PATH to the cache if so
function checkCache {
	# Ephemeral pods get an isolated emptyDir per attempt; no shared solver cache exists.
	if isEphemeralPod; then
		return 0
	fi
	# Never for a build job. It builds the solver from its source, at the solver's path, which
	# ends in "_src"; copySolverBack copies the build next to that path. A cached copy is what a
	# run pair of the same solver copied: the built solver, or the source of a solver whose build
	# failed. Build jobs never store one: copyDependencies skips them.
	if [ "$BUILD_JOB" == "true" ]; then
		return 0
	fi
	if [ -d "$SOLVER_CACHE_PATH" ]; then
		if [ -d "$SOLVER_CACHE_PATH/finished.lock" ]; then
			log "solver exists in cache at $SOLVER_CACHE_PATH"
			SOLVER_PATH=$SOLVER_CACHE_PATH
			SOLVER_CACHED=1
		fi
	fi
}

# Container builds stage their log beside their output; trusted publication decides
# which log belongs to the current solver. Legacy database-connected jobs keep their path.
function requireBuildStaging {
	local staged="${STAREXEC_BUILD_OUTPUT_DIR:-}"
	local source="${SOLVER_PATH:-}"
	if [[ "$staged" != /* || "$staged" == / || "$staged" == "$source" || "$staged" == "${source%_src}" ]]; then
		log "container build requires an isolated output directory"
		return 1
	fi
}

# Best effort: a killed build may have no saved output, and log failure must not
# misreport an otherwise successful build. It must never fall back to shared input.
function saveBuildLog {
	local output="$PAIR_OUTPUT_DIRECTORY/$PAIR_ID.txt"
	local dir="$SHARED_DIR/Solvers/buildoutput/$SOLVER_ID"
	if [[ "${CONTAINER_MODE:-false}" == "true" ]]; then
		if ! requireBuildStaging; then return 0; fi
		dir="$STAREXEC_BUILD_OUTPUT_DIR/logs"
	fi
	if [ ! -f "$output" ]; then
		log "no build output at $output, so there is no build log to save"
		return 0
	fi
	log "saving the build output $output as the build log in $dir"
	if ! { mkdir -p "$dir" && cp "$output" "$dir/starexec_build_log"; }; then
		log "the build log could not be saved in $dir"
	fi
	return 0
}

# Run once a build job's starexec_build has finished without error, before anything reports
# the pair complete. Container builds write only execution output; the server
# validates and publishes it. Nothing here touches the database.
function copySolverBack {
	if [[ "$SOLVER_PATH" != *_src ]]; then
		log "the solver path $SOLVER_PATH does not end in _src, so there is no built path to copy the solver to"
		return 1
	fi
	NEW_SOLVER_PATH="${SOLVER_PATH%_src}"
	if [[ "${CONTAINER_MODE:-false}" == "true" ]]; then
		requireBuildStaging || return 1
		NEW_SOLVER_PATH="$STAREXEC_BUILD_OUTPUT_DIR/solver"
	fi

	log "OLD solver path: $SOLVER_PATH"
	log "NEW solver path: $NEW_SOLVER_PATH"

	saveBuildLog

	# The build script is not part of the built solver.
	if [ -e "$LOCAL_CONFIG_PATH" ]; then
		rm "$LOCAL_CONFIG_PATH"
	fi

	mkdir -p "$NEW_SOLVER_PATH"
	safeCpAll "copying solver back" "$LOCAL_SOLVER_DIR" "$NEW_SOLVER_PATH"
	log "solver copied back to $NEW_SOLVER_PATH"

	# Container inputs are read-only; the server owns their cleanup.
	if [[ "${CONTAINER_MODE:-false}" != "true" ]]; then
		rm -f "$BENCH_PATH" || log "could not delete the build's helper benchmark $BENCH_PATH"
	fi
}

# For build jobs this cleans up files used in the build script. The server records the failed
# build from the pair's status.
function cleanUpAfterKilledBuildJob {
	if [ $BUILD_JOB == "true" ]; then
		log "Build job has been failed, cleaning up:"
		saveBuildLog

		if [[ "${CONTAINER_MODE:-false}" != "true" ]]; then
			BENCH_PATH_DIR=$(dirname "$BENCH_PATH")
			log "Deleting benchmark directory: $BENCH_PATH_DIR"
			safeRm benchmark-directory "$BENCH_PATH_DIR"
		fi
	fi
}

function copyDependencies {
	safeCpAll "copying solver" "$SOLVER_PATH" "$LOCAL_SOLVER_DIR"
	log "solver copy complete"
	if ((SOLVER_CACHED == 0)) && [[ $BUILD_JOB != "true" ]] && ! isEphemeralPod; then
		mkdir -p "$SOLVER_CACHE_PATH"
		if mkdir "$SOLVER_CACHE_PATH/lock.lock" ; then
			if [ ! -d "$SOLVER_CACHE_PATH/finished.lock" ]; then
				#store solver in a cache
				#if the copy was successful
				if safeCpAll "storing solver in cache" "$LOCAL_SOLVER_DIR" "$SOLVER_CACHE_PATH" ; then
					log "the solver was successfully copied into the cache"
					mkdir "$SOLVER_CACHE_PATH/finished.lock"
					rm -r "$SOLVER_CACHE_PATH/lock.lock"
				else
					#if we failed to copy the solver, remove the cache entry for the solver
					log "the solver could not be copied into the cache successfully"
					rm -r "$SOLVER_CACHE_PATH"
				fi
			fi
		fi
	fi

	log "chmod gu+rwx on the solver directory on the execution host ($LOCAL_SOLVER_DIR)"
	chmod -R gu+rwx $LOCAL_SOLVER_DIR

	# Use system runsolver instead of copying to avoid "unimplemented" errors in containers
	# The container-compiled runsolver at /usr/local/bin/runsolver works correctly
	log "using system runsolver at /usr/local/bin/runsolver"
	LOCAL_RUNSOLVER_PATH="/usr/local/bin/runsolver"
	if shouldLogDiagnosticListings; then
		ls -l "$LOCAL_RUNSOLVER_PATH"
	fi

	log "copying benchmark $BENCH_PATH to $LOCAL_BENCH_PATH on execution host..."
	cp "$BENCH_PATH" "$LOCAL_BENCH_PATH"

	log "benchmark copy complete"

	#doing benchmark preprocessing here if the pre_processor actually exists
	if [ "${PRE_PROCESSOR_PATH:-}" != "" ]; then
		mkdir -p $OUT_DIR/preProcessor
		safeCpAll "copying preProcessor" "$PRE_PROCESSOR_PATH" $OUT_DIR/preProcessor
		chmod -R gu+rwx $OUT_DIR/preProcessor
		cd "$OUT_DIR"/preProcessor
		log "executing pre processor"
		log "random seed = $RAND_SEED"
		log "time limit: $PRE_PROCESSOR_TIME_LIMIT"

		PROC_SCRIPT=$(getProcessorScript)
		if [ -z "$PROC_SCRIPT" ]; then
			log "pre processor error: no recognized script found"
			# The stage number, so this names the stage that actually failed. Without it
			# sendStatus defaults to 0, and a precise write keyed on "= 0" gives the status
			# to no stage and NOT_REACHED to every stage the pair has (#152). Taken from
			# STAGE_NUMBERS[STAGE_INDEX] and not CURRENT_STAGE_NUMBER: copyDependencies runs
			# at jobscript:307, before CURRENT_STAGE_NUMBER is assigned at :314, so that
			# variable is still the previous iteration's value here, or unset on the first.
			STATUS_SENT=true
			sendStatus "$ERROR_PRE_PROCESSOR" "${STAGE_NUMBERS[STAGE_INDEX]}"
			exit 1
		fi
		# See the matching note in the post-processor path: under `set -e` a failing pre
		# processor aborted before the check below could run, and the EXIT trap reported
		# ERROR_BENCHMARK instead.
		local PRE_PROC_STATUS=0
		timeout --signal=SIGKILL $((PRE_PROCESSOR_TIME_LIMIT))m "$PROC_SCRIPT" "$LOCAL_BENCH_PATH" $RAND_SEED > "$PROCESSED_BENCH_PATH" || PRE_PROC_STATUS=$?
		if [ "$PRE_PROC_STATUS" -ne 0 ]; then
			if [ "$PRE_PROC_STATUS" -eq 124 ]; then
				log "pre processor exceeded its time limit of $PRE_PROCESSOR_TIME_LIMIT minutes"
			else
				log "pre processor failed with exit status $PRE_PROC_STATUS"
			fi
			STATUS_SENT=true
			sendStatus "$ERROR_PRE_PROCESSOR" "${STAGE_NUMBERS[STAGE_INDEX]}"
			sendStatusToLaterStages "$ERROR_PRE_PROCESSOR" 0
			setRunStatsToZeroForLaterStages 0
			setEndTime
			exit 1
		fi

		#use the processed benchmark in subsequent steps
		rm -f "$LOCAL_BENCH_PATH"
		mv "$PROCESSED_BENCH_PATH" "$LOCAL_BENCH_PATH"
	fi
}

# Saves a file as a benchmark on Starexec
# $1 The path to the file to save
# $2 1 or 2. Whether to use the pair's benchmark name for the new benchmark name. If 2,
# uses the name of the given file
function saveFileAsBenchmark {
	if isContainerMode; then
		log "Container mode: skipping saveFileAsBenchmark (database registration is unavailable in isolated containers)"
		return 0
	fi
	CURRENT_OUTPUT_FILE=$1
	BENCH_NAME_ADDON="stage-"
	FILE_NAME=$BENCH_NAME
	if (($2 == 2)); then
		FILE_NAME=$(basename $1)
	fi
	# if no suffix is given, we just use the suffix of the benchmark
	if [ "$CURRENT_BENCH_SUFFIX" == "" ] ; then
		if [[ "$FILE_NAME" = *.* ]] ; then
			CURRENT_BENCH_SUFFIX=".${FILE_NAME##*.}"
		fi
	fi

	CURRENT_BENCH_NAME=${FILE_NAME%%.*}$BENCH_NAME_ADDON$CURRENT_STAGE_NUMBER
	MAX_BENCH_NAME_LENGTH=$(( BENCH_NAME_LENGTH_LIMIT - ${#CURRENT_BENCH_SUFFIX} ))
	CURRENT_BENCH_NAME=${CURRENT_BENCH_NAME:0:$MAX_BENCH_NAME_LENGTH}
	CURRENT_BENCH_NAME="$CURRENT_BENCH_NAME$CURRENT_BENCH_SUFFIX"
	CURRENT_BENCH_PATH=$BENCH_SAVE_DIR/$SPACE_PATH/$PAIR_ID/$CURRENT_STAGE_NUMBER
	log "saving benchmark to dir: $CURRENT_BENCH_PATH"

	FILE_SIZE_IN_BYTES=$(wc -c < $CURRENT_OUTPUT_FILE)

	createDir $CURRENT_BENCH_PATH

	CURRENT_BENCH_PATH=$CURRENT_BENCH_PATH/$CURRENT_BENCH_NAME

	QUERY="CALL AddAndAssociateBenchmark('$(dbEscape $CURRENT_BENCH_NAME)', '$(dbEscape $CURRENT_BENCH_PATH)', false, $((USER_ID)), 1, $((FILE_SIZE_IN_BYTES)), $((SPACE_ID)), NULL)"
	log "Adding benchmark using query: $QUERY"
	if ! (dbExec "$QUERY") ; then
		log "error saving output as benchmark-- benchmark was not created"
	else
		cp $CURRENT_OUTPUT_FILE "$CURRENT_BENCH_PATH"
		log "benchmark $CURRENT_BENCH_NAME copied to $CURRENT_BENCH_PATH"
	fi
}

# sets the variable REMAINING_DISK_QUOTA with the number of bytes the user should be allowed
# to write. This includes a 1G buffer for going over their quota
function setRemainingDiskQuota {
	if isContainerMode; then
		# In container mode, assume no quota restriction
		REMAINING_DISK_QUOTA=1073741824000  # 1 TiB default
		log "Container mode: using default disk quota"
		return
	fi
	# Query PostgreSQL for the user's disk usage. Use -t -A to return only the value.
	DISK_USAGE=$(PGPASSWORD="$DB_PASS" psql -h "$REPORT_HOST" -U "$DB_USER" -d "$DB_NAME" -t -A -c "SELECT GetUserDiskUsage($((USER_ID)));")
	# sanitize empty/null results
	if [[ -z "$DISK_USAGE" || "$DISK_USAGE" == "NULL" ]]; then
		DISK_USAGE=0
	fi
	log "user disk usage is $DISK_USAGE"
	# include a 1 GiB buffer
	REMAINING_DISK_QUOTA=$(( DISK_QUOTA - DISK_USAGE + 1073741824 ))
	log "remaining user disk quota: $REMAINING_DISK_QUOTA"
	if ((REMAINING_DISK_QUOTA < 0)); then
		REMAINING_DISK_QUOTA=0
	fi
}

# Sets the DISK_QUOTA_EXCEEDED variable to 1 if the user is over their quota.
# Option to copy back stdout
# Option to copy back other output files
function setDiskQuotaExceeded {
	if ((DISK_QUOTA_EXCEEDED == 1)); then
		return
	fi
	getTotalOutputSizeToCopy $1 $2
	setRemainingDiskQuota
	if ((DISK_SIZE > REMAINING_DISK_QUOTA)); then
		DISK_QUOTA_EXCEEDED=1
		# we may have already copied some data, so we want to delete that
		safeRm pair-output-directory "$PAIR_OUTPUT_DIRECTORY"
	fi
}

# Gets the size, in bytes, of all the output we are copying back to the head node. If DISK_QUOTA_EXCEEDED
# is already set, this will simply set DISK_QUOTA to 0, as we won't be copying anything
# $1 The argument for whether we are copying back the stdout (1 = no copy, 2 = copy, 3 = copy + benchmark)
# $2 The argument for whether we are copying back the other output files
function getTotalOutputSizeToCopy {
	if ((DISK_QUOTA_EXCEEDED == 1)); then
		DISK_SIZE=0
		return
	fi
	STDOUT_SIZE=0
	OTHER_SIZE=0
	if (($1 != 1)); then
		STDOUT_SIZE=$(wc -c < "$STDOUT_FILE")
	fi

	if (($1 == 3)); then
		# user is requesting two copies
		STDOUT_SIZE=$(( STDOUT_SIZE * 2 ))
	fi
	log "found the following stdout size: $STDOUT_SIZE"

	if (($2 != 1)); then
		OTHER_SIZE=$(du -sb "$OUT_DIR/output_files" | awk '{print $1}')
	fi

	if (($2 == 3)); then
		# user is requesting two copies
		OTHER_SIZE=$(( OTHER_SIZE * 2 ))
	fi
	log "found the following other files size: $OTHER_SIZE"
	DISK_SIZE=$(( OTHER_SIZE + STDOUT_SIZE ))
	log "returning the following disk size: $DISK_SIZE"
}

# Saves the current stdout as a new benchmark
function saveStdoutAsBenchmark {
	if ((DISK_QUOTA_EXCEEDED == 1)); then
		log "not saving new benchmark: user disk quota has been exceeded"
		return
	fi
	log "saving output as benchmark for stage $CURRENT_STAGE_NUMBER"
	saveFileAsBenchmark $SAVED_OUTPUT_DIR/$CURRENT_STAGE_NUMBER 1
}

# Saves the extra output directory as a new set of benchmarks
function saveExtraOutputAsBenchmarks {
	if ((DISK_QUOTA_EXCEEDED == 1)); then
		log "not saving new benchmarks: user disk quota has been exceeded"
		return
	fi
	OUTPUT_DIR=$SAVED_OUTPUT_DIR"/"$CURRENT_STAGE_NUMBER"_output/*"
	for f in $OUTPUT_DIR; do
		if [ -f $f ]
		then
			saveFileAsBenchmark $f 2
		fi
	done
}

#benchmark dependencies not currently verified.
function verifyWorkspace {
	# Make sure the configuration exists before we execute it
	if ! [ -x "$LOCAL_CONFIG_PATH" ]; then
		log "job error: could not locate the configuration script '$CONFIG_NAME' on the execution host"
		# This failure is local to the attempt. Other attempts may be copying from
		# the shared cache, so a missing configuration must not evict their source.
		STATUS_SENT=true
		sendStatus $ERROR_RUNSCRIPT "${CURRENT_STAGE_NUMBER:-0}"
		exit 1
	fi
	log "execution host solver configuration verified"

	# Make sure the benchmark exists before the job runs
	if ! [ -r "$LOCAL_BENCH_PATH" ]; then
		log "job error: could not locate the readable benchmark '$BENCH_NAME' on the execution host."
		STATUS_SENT=true
		sendStatus $ERROR_BENCHMARK "${CURRENT_STAGE_NUMBER:-0}"
		exit 1
	fi
	log "execution host benchmark verified"
}

# Marks this pair as having had a runscript error
# $1 The current stage number
function markRunscriptError {
	# $1 is the stage that failed, 1-based. The two branches below want different numbers
	# from it, which is why the subtraction is here and not shared.
	local STAGE=$(($1))
	if isContainerMode; then
		# An IDENTITY: the monitor reads this number out of status.json and hands it to
		# UpdatePairStatusPrecise as "the stage that took this result". Subtracting one made a
		# stage-1 failure arrive as stage 0, which that routine applies to no stage at all
		# while marking every stage of the pair not reached (#152).
		containerWriteStatus $ERROR_RUNSCRIPT "$STAGE"
	else
		# A THRESHOLD: RunscriptError passes its stage argument to UpdateLaterStageStatuses
		# and SetRunStatsForLaterStagesToZero, both of which act on stages strictly greater
		# than it. "This stage and everything after it" is therefore one less, and this is the
		# arithmetic the -1 was always for.
		dbExec "CALL RunscriptError('$HOSTNAME', $PAIR_ID, $((STAGE - 1)))"
	fi
}

# this function checks to make sure that runsolver output was generated correctly.
# runsolver output should have a terminating line that contains 'EOF'. If this is not present,
# output was cut off for some reason and we should mark the pair as invalid
# returns 0 if valid and 1 if invalid
# $1 Output file to check
# $2 The current stage number
# $3 The SUPPRESS_TIMESTAMP param. If this is true, we cannot check for EOF, as it does not exist
# $4 The benchmarking framework
function isOutputValid {
	log "checking to see if runsolver output is valid for stage $2"
	if [ ! -f $1 ]; then
		log "Runsolver output could not be found"
		markRunscriptError $2
		return 1
	fi

	if [ "$4" = "$BENCHEXEC" ] ; then
		log "benchmarking framework was benchexec so there will be no EOF appended."
		return 0
	fi

	if [ "$3" = true ] ; then
		log "no EOF line was appended, so we cannot check for it"
		return 0
	fi

	if [[ $(tail -n 1 $1) == *"EOF"* ]]; then
		log "Runsolver output was valid"
		return 0
	else
		log "Runsolver output was NOT valid"
		return 1
	fi
}

function exitJobscript {
	local EXIT_CODE=${1:-0}
	# B7: safety net for the watchdog started before this stage's pre-processor --
	# every early exit between there and the explicit stopDeadlockWatchdog call after
	# copyOutput (a missing varfile/watchfile, invalid output, a pre/post-processor
	# error) leaves it still sleeping otherwise. Idempotent with that later call and
	# a no-op if no watchdog is currently running.
	stopDeadlockWatchdog
	# On non-zero exit, ensure orchestrator receives a terminal status (fail closed).
	# Do not run commands that can fail and mask the original exit code.
	if [ "$EXIT_CODE" -ne 0 ] && [ "$STATUS_SENT" != "true" ]; then
		STATUS_SENT=true
		# The stage that was running, or 0 when none was: the monitor hands this number to
		# UpdatePairStatusPrecise, and 0 names the pair rather than a stage. ERROR_RUNSCRIPT is
		# what the other failures on this path report; ERROR_BENCHMARK named the benchmark for
		# failures that had nothing to do with it (#145).
		sendStatus $ERROR_RUNSCRIPT "${CURRENT_STAGE_NUMBER:-0}" || true
	fi
	removePrivateWorkspace
	echo "Jobscript ending."
	exit "$EXIT_CODE"
}

# Removes this attempt's private execution workspace.
#
# Here, in the EXIT trap, rather than in cleanWorkspace, for two reasons.
#
# It runs on EVERY exit. cleanWorkspace 0 is reached only when the stage loop finishes or
# breaks; a pair that exits early -- a missing benchmark dependency, an unreadable watchfile,
# a processor failure, a limit breach -- never reaches it. Cleaning only there would have left
# one workspace behind per failed execution, for the life of the deployment, with nothing to
# reclaim it: before this directory was per-attempt the NEXT pair cleared the shared sandbox,
# and that is no longer true.
#
# And it runs after the status is settled. cleanWorkspace 0 is called from the jobscript AFTER
# the pair has already reported STATUS_COMPLETE, and sendStatus does not set STATUS_SENT, so a
# failure anywhere in that window is turned into ERROR_BENCHMARK by the branch above -- a
# completed pair recorded as a benchmark error. `rm -rf` returns non-zero for ordinary reasons
# here, an orphaned solver descendant still writing into the tree being the obvious one, so
# putting a bare `rm -rf` in that window would have made a wrong recorded result reachable
# through nothing worse than untidy solver shutdown.
#
# Every command is therefore failure-tolerant: losing a directory is an operational problem,
# and misreporting a pair is a scientific one.
function removePrivateWorkspace {
	if [[ "${STAREXEC_BUILD_PRIVATE_MOUNTS:-}" == "1" || "${STAREXEC_JOB_PRIVATE_MOUNTS:-}" == "1" ]]; then return 0; fi
	if isEphemeralPod; then
		# Ephemeral Kubernetes pods allocate per-attempt emptyDir mounts discarded on exit.
		return 0
	fi
	if ! isContainerMode || [ "${STAREXEC_FORCE_SANDBOX:-false}" = "true" ]; then
		# The non-container sandboxes are a fixed pair of directories governed by the lock
		# protocol and are meant to persist.
		return 0
	fi
	if [ -z "${WORKING_DIR:-}" ] || [ -z "${WORKING_DIR_BASE:-}" ]; then
		# Exited before initSandbox chose one; there is nothing of ours to remove.
		return 0
	fi
	# The shell's working directory is inside the tree about to go.
	cd "$WORKING_DIR_BASE" 2>/dev/null || cd / || true
	log "removing the private execution workspace $WORKING_DIR"
	rm -rf "$WORKING_DIR" 2>/dev/null ||
		log "could not remove $WORKING_DIR; leaving it rather than failing a finished pair"
	return 0
}
