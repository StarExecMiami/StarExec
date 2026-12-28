# Configuration Reference

Complete guide to configuring StarExec.

## Configuration Layers

StarExec uses a layered configuration system:

Sources, from lowest to highest priority:

1. **Java defaults** (`EnvironmentConfig.java`) - Fallback values
2. **Base Helm values** (`values.yaml`) - Base defaults
3. **Environment Helm values** (`values-ENV.yaml`) - Deployment-specific
4. **Kubernetes secrets** - Sensitive data (production)
5. **Environment variables** - Runtime overrides (highest priority)

## Quick Configuration

### Minimal Setup (Development)

```bash
export STAREXEC_DB_HOST=localhost
export STAREXEC_DB_PASSWORD=admin  # Change for production!
```

The following have defaults but can be overridden:

```bash
export STAREXEC_DB_PORT=5432
export STAREXEC_DB_NAME=starexec
export STAREXEC_DB_USER=starexec
```

### Production Setup

**Never use default passwords in production!**

Use environment variables or Kubernetes secrets:

```bash
# Preferred: point at a mounted secret file (takes precedence when set)
export STAREXEC_DB_PASSWORD_FILE=/run/secrets/starexec-db-password

# Alternative: inline value from a secret manager
# export STAREXEC_DB_PASSWORD="$(vault kv get -field=password secret/starexec/db)"
```

## Environment Variables Reference

### Database Configuration

| Variable | Default | Required | Example | Notes |
|----------|---------|----------|---------|-------|
| `STAREXEC_DB_HOST` | `localhost` | Yes | `db.local` | Database hostname |
| `STAREXEC_DB_PORT` | `5432` | No | `5432` | PostgreSQL port |
| `STAREXEC_DB_NAME` | `starexec` | No | `starexec` | Database name |
| `STAREXEC_DB_USER` | `starexec` | No | `starexec` | Database username |
| `STAREXEC_DB_PASSWORD` | *(empty)* | **Yes** | `s3cr3t` | ⚠️ **Sensitive** |
| `STAREXEC_DB_PASSWORD_FILE` | *(empty)* | No | `/run/secrets/db-pwd` | Path to password file (preferred) |

**Security Note:** Use `STAREXEC_DB_PASSWORD_FILE` in production to avoid exposing passwords in process listings. The Makefile and `docker-compose.yml` default the password to `starexec_dev_password` for development; production deployments must override it.

### Cluster Compute Configuration

| Variable | Default | Required | Example | Notes |
|----------|---------|----------|---------|-------|
| `STAREXEC_CLUSTER_DB_USER` | `starexec` | No | `cluster_user` | Cluster database user |
| `STAREXEC_CLUSTER_DB_PASSWORD` | *(empty)* | No | `cluster_pass` | ⚠️ **Sensitive** |

### Email Configuration

| Variable | Default | Required | Example | Notes |
|----------|---------|----------|---------|-------|
| `STAREXEC_EMAIL_SMTP` | `localhost` | No | `smtp.example.org` | SMTP server |
| `STAREXEC_EMAIL_PORT` | `25` | No | `587` | SMTP port |
| `STAREXEC_EMAIL_USER` | *(empty)* | No | `mailer@example.org` | ⚠️ **Sensitive** |
| `STAREXEC_EMAIL_PASSWORD` | *(empty)* | No | `...` | ⚠️ **Sensitive** |
| `STAREXEC_EMAIL_FROM` | `starexec@localhost` | No | `starexec@example.org` | Sender address. When `STAREXEC_EMAIL_USER` is set, that value is the sender instead |
| `STAREXEC_CONTACT_EMAIL` | `admin@starexec.org` | No | `support@example.org` | Shown to users who need help, including when an email could not be sent |

### Backend / System Configuration

| Variable | Default | Required | Example | Notes |
|----------|---------|----------|---------|-------|
| `STAREXEC_BACKEND_TYPE` | `local` | No | `podman` | Backend: local, podman, kubernetes, k8s, kubernetes-native, sge, oar (legacy). Note: Makefile `make start` uses Podman deployment by default. |
| `STAREXEC_DATA_DIR` | `/tmp/starexec/data` | No | `/var/lib/starexec/data` | Data directory path |
| `STAREXEC_BUILD_ARTIFACT_DIR` | *(empty)* | For managed build publication | `/var/lib/starexec/build-artifacts` | Existing application-owned directory with mode `0700`, separate from all runner-writable roots. No shared-data fallback. See [execution storage](EXECUTION_STORAGE.md). |
| `STAREXEC_UPLOAD_STAGING_DIR` | *(empty)* | For private upload staging | `/var/lib/starexec/uploads-private` | Existing application-owned directory with mode `0700`, outside runner-writable roots and their mount aliases. The application never provisions the root or falls back to shared data. |
| `STAREXEC_UPLOAD_EXTRACTION_TIMEOUT_SECONDS` | `1800` | No | `3600` | Inactivity timeout (seconds without progress) for async benchmark archive extraction, paired with a bounded `4x` total duration ceiling. |
| `STAREXEC_UPLOAD_EXTRACTION_MAX_UNCOMPRESSED_BYTES` | `107374182400` | No | `214748364800` | Hard cap for total extracted bytes during async benchmark archive extraction. Effective limit is the smaller of this value and the uploader's remaining disk quota. |
| `STAREXEC_UPLOAD_SESSION_CHUNK_SIZE_BYTES` | `8388608` | No | `8388608` | Chunk size in bytes (`8 MiB` default, clamped to `64 MiB`) for resumable browser benchmark uploads. |
| `STAREXEC_UPLOAD_SESSION_MAX_CHUNKS` | `100000` | No | `100000` | Maximum chunks allowed per resumable upload session (clamped to `[1, 500000]`) to bound PostgreSQL chunk-progress scans. |
| `STAREXEC_UPLOAD_SESSION_MAX_TOTAL_BYTES` | `107374182400` | No | `107374182400` | Maximum declared archive size in bytes for a resumable upload session (defaults to `STAREXEC_UPLOAD_EXTRACTION_MAX_UNCOMPRESSED_BYTES`, `100 GiB`). |
| `STAREXEC_UPLOAD_CLEANUP_ENABLED` | `true` | No | `true` | Enables DB-driven cleanup of expired upload-owned artifacts. |
| `STAREXEC_UPLOAD_CLEANUP_INTERVAL_SECONDS` | `900` | No | `300` | Interval between upload artifact cleanup sweeps. |
| `STAREXEC_UPLOAD_CLEANUP_BATCH_SIZE` | `100` | No | `50` | Maximum upload artifacts claimed per cleanup sweep. |
| `STAREXEC_UPLOAD_ARTIFACT_RETENTION_HOURS` | `168` | No | `72` | Retry/artifact retention window for upload source archives before cleanup and retry expiry. |
| `STAREXEC_UPLOAD_HISTORY_RETENTION_DAYS` | `30` | No | `30` | Days to keep terminal upload history rows in PostgreSQL once staged PVC artifacts are cleaned (`0` disables automatic pruning). |
| `STAREXEC_VALIDATE_AT_STARTUP` | `false` (`true` in K8s/prod templates) | No | `true` | Validates required DB credentials and startup invariants before serving traffic. |
| `STAREXEC_URL_DOWNLOAD_ALLOW_PRIVATE_NETWORKS` | `false` | No | `false` | Blocks SSRF to loopback/private/link-local addresses on URL uploads unless explicitly enabled. |
| `LOG_LEVEL` | `INFO` | No | `DEBUG` | Runtime log level for both `org.starexec` and the root logger (`logback.xml`). In Helm, `app.logLevel` (default `"INFO"`) sets `LOG_LEVEL` unless `env.LOG_LEVEL` is explicitly set. When `LOG_LEVEL` is unset, `<root>` falls back to build-time `@LOGGING_LEVEL@` (`INFO` in `pom.xml`). |
| `STAREXEC_PIPELINE_LOG_LEVEL` | `INFO` | No | `DEBUG` | Independent log level for `org.starexec.data.to.pipelines.JoblineStage` (`logback.xml`) to avoid per-stage debug floods when `LOG_LEVEL=DEBUG`. |
| `STAREXEC_PROCESSOR_MEMORY_LIMIT_MB` | `1536` | No | `0` | Virtual memory limit (MiB) applied to sandboxed processor subprocesses via `prlimit --as`. Set to `0` to disable (for example, for JVM-based processors). |
| `STAREXEC_PROCESSOR_TIMEOUT_SECONDS` | `120` | No | `300` | Timeout (seconds) applied to sandboxed processor subprocesses before terminating the process tree. |
| `STAREXEC_TRASH_REMINDER_BYTES` | `1073741824` | No | `2147483648` | Recycled trash size threshold in bytes (`1 GiB` default, clamped to `>= 0`) that triggers the per-user trash bin reminder banner. Set to `0` to disable the absolute byte threshold. |
| `STAREXEC_TRASH_REMINDER_QUOTA_PERCENT` | `10` | No | `15` | Percentage of a user's disk quota (`0`–`100`) occupied by recycled items that triggers the per-user trash reminder banner. Set to `0` to disable the quota-percentage check. |
| `STAREXEC_TRASH_REMINDER_ITEM_COUNT` | `500` | No | `1000` | Active recycled item count (solvers + benchmarks, clamped to `>= 0`) that triggers the per-user trash reminder banner. Set to `0` to disable the item-count check. |
| `STAREXEC_TRASH_REMINDER_CACHE_TTL_SECONDS` | `600` | No | `900` | Per-session cache TTL in seconds (`60`–`3600`, `10 min` default) for per-user trash summary lookups. Invalidated immediately on recycle, restore, and delete mutations. |

#### Async benchmark upload extraction

Resumable benchmark uploads now use a safer extraction lifecycle:

- `.tar`, `.tar.gz`, and `.tgz` archives are extracted **in-process** instead of calling external `tar`
- extraction runs in a temporary `upload_*.extracting` directory first
- the final extraction directory is published only after extraction succeeds
- chunk directories (`*.chunks`) are cleaned after successful session finalization
- extracted bytes are bounded by both the configured safety cap and the uploader's remaining disk quota
- expired retry archives are cleaned by a DB-driven upload artifact cleanup worker;
  once cleaned or expired, users must re-upload instead of retrying the old job

This is especially relevant for large uploads on slower shared storage such as NFS.

### Kubernetes Backend Configuration

These variables configure the KubernetesNativeBackend when `STAREXEC_BACKEND_TYPE=kubernetes`.

| Variable | Default | Required | Example | Notes |
|----------|---------|----------|---------|-------|
| `STAREXEC_K8S_NAMESPACE` | `starexec` | No | `starexec` | Kubernetes namespace for job execution. Must match the namespace that contains the shared data PVC and job ServiceAccount. |
| `STAREXEC_K8S_JOB_IMAGE` | `starexec/job-runner:latest` | No | `ghcr.io/starexecmiami/starexec-job-runner:latest` | Container image for job execution |
| `STAREXEC_K8S_DATA_PVC` | `starexec-data` | No | `starexec-data` | PVC name for shared data volume |
| `STAREXEC_K8S_ISOLATED_MOUNTS` | `false` | No | `true` | Opt-in per-pair `subPath` mount isolation for Kubernetes job pods. When `true`, pods never mount `/app/data` directly; control scripts, solvers, benchmarks, and processors are mounted `readOnly: true` and only the pair's pre-created monitor, output, and (for build jobs) build-staging directories are mounted writable. |
| `STAREXEC_K8S_SERVICE_ACCOUNT` | `starexec-job` | No | `starexec-job` | ServiceAccount for job pods |
| `STAREXEC_K8S_QUEUE_LABEL` | `starexec/queue` | No | `starexec/queue` | Label key that assigns worker nodes to queues. A named queue's pods run only on worker nodes labelled `<key>=<queue name>`, and the default queue's on workers without the key; see BACKENDS.md, Queue Management. |
| `STAREXEC_K8S_MEMORY_LIMIT` | `2Gi` | No | `4Gi` | Memory limit per job pod |
| `STAREXEC_K8S_CPU_LIMIT` | `1` | No | `2` | CPU core limit per job pod |
| `STAREXEC_K8S_JOB_TTL_SECONDS` | `3600` | No | `7200` | Job cleanup TTL after completion |
| `STAREXEC_K8S_KILL_CONFIRM_SECONDS` | `45` | No | `90` | How long a kill waits for the foreground deletion of a running pod's Job to finish before it reports the stop as unproven. Keep it above the job pods' termination grace period (30 s by default): below it, deleting a running job leaves its pairs running and deleting its owner is refused. `0` checks once, immediately. |
| `STAREXEC_K8S_STATUS_GRACE_SECONDS` | `120` | No | `180` | How long a finished execution's missing `status.json` is treated as not yet visible on shared storage (NFS directory caching) rather than absent. Keep it above the NFS `acdirmax` of the app's mount. |
| `STAREXEC_K8S_JOB_BACKOFF_LIMIT` | `0` | No | `3` | Kubernetes job retry limit |
| `STAREXEC_K8S_MAX_CONCURRENT_JOBS` | `50` | No | `6` | Cap on concurrently tracked Kubernetes jobs. A submission above the cap is deferred, not rejected: the pair returns to the queue and is submitted once an existing job completes, is killed, or is reconciled away. Set it to the number of job pods the workers can run at once (workers x pods that fit per worker at the job's cpu/memory limits); Jobs beyond that wait as Pending pods, which the pending timeout cannot tell apart from pods that will never start. |
| `STAREXEC_K8S_ORPHAN_SWEEP_INTERVAL_MS` | `300000` | No | `60000` | Periodic sweep interval for deleting managed Kubernetes Jobs whose DB pair rows disappeared while StarExec stayed online. Set to `0` to disable the sweep. |
| `STAREXEC_K8S_STRICT_ONE_PAIR_PER_CPU` | `true` | No | `false` | Integer Guaranteed CPU contract: refuses a `STAREXEC_K8S_CPU_LIMIT` that is not a whole number of CPUs and sets `requests == limits` (`Guaranteed` QoS). It does not configure the kubelet itself; at completion, StarExec reads each pod's `cpu-topology.json` and records `ATTESTED` (`k8s-cpuset-static`, `physical_exclusivity_attested=true`) in `attempt_cpu_attestation` only when exclusive whole physical cores are observed, or `UNQUALIFIED` otherwise (e.g. `cpuManagerPolicy=none` or partial SMT). See [What Kubernetes needs for exclusive cores](BACKENDS.md#what-kubernetes-needs-for-exclusive-cores). |
| `STAREXEC_K8S_STRICT_CPU_NODE_LABEL` | `""` | No | `""` | Optional opt-in `key=value` node label selector (for example `starexec.org/cpu-manager=static`) added to job pods only when `STAREXEC_K8S_STRICT_ONE_PAIR_PER_CPU=true`. Leave empty until worker nodes are qualified with `cpuManagerPolicy=static` + `full-pcpus-only=true` and labeled, or pods remain `Pending`. |
| `STAREXEC_K8S_WORKER_SELECTOR_KEY` | `starexec.org/worker` | No | `starexec.org/worker` | Node selector key for worker nodes |
| `STAREXEC_K8S_WORKER_SELECTOR_VALUE` | `true` | No | `true` | Node selector value for worker nodes |

### Performance Tuning

> **Scientific benchmarking default**
>
> StarExec is frequently used for academic SAT/SMT experiments where timing,
> memory, and solver-behavior metrics must remain comparable across runs.
> For that reason, the recommended default is **one job pair per physical CPU
> core**, not per logical CPU. Avoid SMT / Hyper-Threading siblings when
> assigning cores, because shared L1/L2/L3 caches and shared execution
> resources can skew solver measurements. Throughput tuning must not override
> benchmark reproducibility unless you have workload-specific evidence that the
> results remain stable.

| Variable | Default | Description |
|----------|---------|-------------|
| `STAREXEC_LOCAL_CONCURRENCY` | `min(4, JVM available processors)`, lowered to the distinct physical-core count | Max parallel jobs when `STAREXEC_LOCAL_CORE_LIST` is unset. LocalBackend selects one online, allowed logical CPU from each sysfs sibling group. Multiple leases require complete, reciprocal topology and fail if an explicit N exceeds the distinct physical-core count. A missing or malformed online mask fails startup. This does not reserve unused siblings from unrelated host workloads. |
| `STAREXEC_LOCAL_CORE_LIST` | unset | Ordered comma-separated logical CPU IDs. When set, startup validates every ID against both `Cpus_allowed_list` and `/sys/devices/system/cpu/online`, rejects empty/non-integer/negative/duplicate IDs and SMT siblings, and derives concurrency from the validated list. Multiple leases require readable sysfs sibling topology. |
| `STAREXEC_LOCAL_ISOLATION_MODE` | `permissive` | Local CPU isolation profile: `permissive` (default local dev / throughput profile using `taskset -c`, recorded as `UNQUALIFIED` with `physical_exclusivity_attested=false`) or `strict` (scientific profile requiring delegated cgroups v2 `cpuset` with `cpuset.cpus.partition=isolated` reserving all SMT siblings per attempt, failing closed on startup if unverified; check readiness with `scripts/check-local-cpu-isolation.sh`). |
| `STAREXEC_LOCAL_JOB_TIMEOUT_SECONDS` | `3600` | Job timeout (1 hour) |
| `STAREXEC_CONTAINER_DEFAULT_MEMORY_MB` | `2048` | Podman cgroup memory ceiling per container (MiB). It caps every job's memory limit: a solver the kernel stops there is recorded as `EXCEED_MEM` |
| `STAREXEC_CPU_PARTITION_COUNT` | `auto` | `N > 1` creates topology-aware Podman partitions; `auto` uses multiple NUMA nodes and otherwise remains unpinned |
| `STAREXEC_CPU_PARTITIONS` | unset | Explicit Podman cpusets; overrides the partition count |
| `STAREXEC_PARTITION_MAX_JOBS` | `STAREXEC_CONTAINER_MAX_CONCURRENT_JOBS` | Maximum concurrent jobs in each CPU partition |
| `STAREXEC_CONTAINER_CPU_QUOTA_CORES` | `0` | CFS bandwidth cap, in cores, only for unpartitioned Podman containers; it does not provide affinity |
| `STAREXEC_CONTAINER_EXITED_CLEANUP_AGE_SECONDS` | `86400` | Minimum age before sweeping an exited managed Podman container that was not processed by the normal completion monitor (`0` disables the sweep) |

CPU-time and wallclock budgets are generated from the selected StarExec queue and
job. The former `STAREXEC_CONTAINER_DEFAULT_CPU_LIMIT` and
`STAREXEC_CONTAINER_DEFAULT_WALLCLOCK_LIMIT` settings never controlled those
budgets and have been removed. For reproducible CPU placement, follow
[CPU partition scheduling](cpu-partition-scheduling.md); use a CFS quota only as
an operational bound on an unpartitioned host.

### Live Log Streaming (SSE)

These settings tune the live pair log stream endpoint (`/services/jobs/pairs/{id}/log/stream`).

| Variable | Default | Recommended (prod, benchmark-priority) | Description |
|----------|---------|------------------------------------------|-------------|
| `STAREXEC_PAIR_LOG_STREAM_ENABLED` | `true` | `true` | Enable/disable live SSE pair log streaming |
| `STAREXEC_PAIR_LOG_STREAM_MAX_ACTIVE` | `100` | `30` | Max concurrent active live log streams |
| `STAREXEC_PAIR_LOG_STREAM_POLL_INTERVAL_MS` | `1000` | `2500` | Interval for checking newly appended log bytes |
| `STAREXEC_PAIR_LOG_STREAM_STATUS_POLL_INTERVAL_MS` | `5000` | `15000` | Interval for polling pair terminal status |
| `STAREXEC_PAIR_LOG_STREAM_READ_CHUNK_BYTES` | `8192` | `8192` | Max bytes emitted per SSE chunk event. One poll sends at most 32 chunks; a stream still behind its log polls again at once |
| `STAREXEC_PAIR_LOG_STREAM_HEARTBEAT_SECONDS` | `15` | `25` | Heartbeat comment interval to keep connections alive |
| `STAREXEC_PAIR_LOG_STREAM_MAX_DURATION_SECONDS` | `1800` | `900` | Max lifetime for one stream connection |
| `STAREXEC_PAIR_LOG_STREAM_RETRY_AFTER_SECONDS` | `10` | `10` | Retry-After value when stream capacity is saturated |

**Operational guidance:**
- Lower `MAX_ACTIVE` first if benchmark throughput drops.
- Increase `POLL_INTERVAL_MS` and `STATUS_POLL_INTERVAL_MS` before increasing capacity.
- Keep `READ_CHUNK_BYTES` moderate to avoid bursty memory/network usage.

## Helm Values Configuration

### Structure

Helm values are organized by environment:

```
charts/starexec/
├── values.yaml                 # Base defaults
├── values-local-dev.yaml       # Local Podman development overrides
├── values-dev.yaml             # Quokka Kubernetes development overrides
├── values-ci.yaml              # CI/testing overrides
├── values-kubernetes.yaml      # Kubernetes-native backend profile
├── values-microk8s.yaml        # Single-node MicroK8s profile
├── values-podman.yaml.example  # Template for Podman values; copies are gitignored
├── values-auto-detected.yaml   # Generated by `make k8s-generate-values`
└── values-prod.yaml            # Kubernetes production overrides
```

### Base Values Example

```yaml
# values-local-dev.yaml (abridged)
image:
  repository: localhost/local/starexec
  tag: dev
  pullPolicy: Never

postgres:
  host: localhost          # In-pod embedded PostgreSQL
  port: 5432
  user: starexec
  database: starexec
  password: "starexec_dev_password"      # Dev only!
  rootPassword: "starexec_dev_password"  # Dev only!
  allowInsecureDevCredentials: true

backend:
  type: podman
  dataDir: /app/data
```

### Production Values Example

```yaml
# values-prod.yaml
image:
  repository: ghcr.io/starexecmiami/starexec
  tag: 2.6.0  # Or immutable sha-<full-git-sha> + image.digest
  pullPolicy: IfNotPresent

postgres:
  host: postgres.prod.svc.cluster.local
  # Password managed via Kubernetes secret
  existingSecret: starexec-postgres-secret

resources:
  app:
    limits:
      memory: 8Gi
      cpu: 4
    requests:
      memory: 4Gi
      cpu: 2

persistence:
  enabled: true
  storageClass: "fast-ssd"
  appDataSize: 100Gi

backend:
  type: kubernetes
  dataDir: /var/lib/starexec/data

# Kubernetes-specific configuration
kubernetes:
  enabled: true
  # Must match the Helm release namespace for the current backend design
  jobNamespace: "starexec"
  jobImage: "ghcr.io/starexecmiami/starexec-job-runner:latest"
  dataPvc:
    name: "starexec-data"
    storageClass: "fast-nfs"
    size: "100Gi"
  resources:
    limits:
      memory: "2Gi"
      cpu: "1"
    requests:
      memory: "512Mi"
      cpu: "500m"
```

## Configuration Validation

### Check Current Configuration

```bash
# View effective configuration
make config-show ENV=dev

# Render templates to see final values
make template ENV=prod
cat render.yaml
```

### Verify Database Connection

```bash
# Test connection from app container
make db-shell

# Check migration status
make db-status
```

### Common Validation Issues

**Issue:** Database connection refused
```bash
# Check host resolution
podman exec starexec-app ping -c 1 starexec-postgres

# Verify PostgreSQL is listening
podman exec starexec-postgres pg_isready
```

**Issue:** Password authentication failed
```bash
# Verify password is set correctly
echo $STAREXEC_DB_PASSWORD  # Should not be empty

# Check if using password file
cat $STAREXEC_DB_PASSWORD_FILE
```

## Environment-Specific Configuration

### Development (ENV=dev)

- Uses named volumes for persistence
- Default passwords acceptable
- Local container builds
- Minimal resource limits

```bash
make deploy-podman ENV=dev
```

### CI (ENV=ci)

- Ephemeral volumes
- Automated cleanup
- Fast startup/teardown
- Minimal logging

```bash
make deploy-podman ENV=ci
```

### Production (ENV=prod)

- **Requires secure passwords**
- Persistent volumes with backups
- Registry-pulled images
- Resource limits enforced
- Monitoring enabled

```bash
# Production deployment requires env-specific values + secure password
cp charts/starexec/values-podman.yaml.example charts/starexec/values-podman-prod.yaml
# Edit values-podman-prod.yaml: set postgres.password and postgres.rootPassword
export STAREXEC_DB_PASSWORD='<the postgres.password you set>'

# Live log streaming (benchmark-priority profile)
export STAREXEC_PAIR_LOG_STREAM_ENABLED=true
export STAREXEC_PAIR_LOG_STREAM_MAX_ACTIVE=30
export STAREXEC_PAIR_LOG_STREAM_POLL_INTERVAL_MS=2500
export STAREXEC_PAIR_LOG_STREAM_STATUS_POLL_INTERVAL_MS=15000
export STAREXEC_PAIR_LOG_STREAM_READ_CHUNK_BYTES=8192
export STAREXEC_PAIR_LOG_STREAM_HEARTBEAT_SECONDS=25
export STAREXEC_PAIR_LOG_STREAM_MAX_DURATION_SECONDS=900
export STAREXEC_PAIR_LOG_STREAM_RETRY_AFTER_SECONDS=10

make deploy-podman ENV=prod VALS=charts/starexec/values-podman-prod.yaml
```

These values prioritize benchmark execution throughput over live log latency.

## Advanced Configuration

### Custom Helm Values

Create a custom values file:

```yaml
# my-custom-values.yaml
backend:
  type: kubernetes
  
postgres:
  host: external-db.company.com
  existingSecret: company-db-secret

resources:
  app:
    limits:
      memory: 16Gi
      cpu: 8

# SSE live log stream tuning (benchmark-priority profile)
env:
  STAREXEC_PAIR_LOG_STREAM_ENABLED: "true"
  STAREXEC_PAIR_LOG_STREAM_MAX_ACTIVE: "30"
  STAREXEC_PAIR_LOG_STREAM_POLL_INTERVAL_MS: "2500"
  STAREXEC_PAIR_LOG_STREAM_STATUS_POLL_INTERVAL_MS: "15000"
  STAREXEC_PAIR_LOG_STREAM_READ_CHUNK_BYTES: "8192"
  STAREXEC_PAIR_LOG_STREAM_HEARTBEAT_SECONDS: "25"
  STAREXEC_PAIR_LOG_STREAM_MAX_DURATION_SECONDS: "900"
  STAREXEC_PAIR_LOG_STREAM_RETRY_AFTER_SECONDS: "10"
  STAREXEC_UPLOAD_EXTRACTION_TIMEOUT_SECONDS: "3600"
  STAREXEC_UPLOAD_EXTRACTION_MAX_UNCOMPRESSED_BYTES: "214748364800"
```

Use the `env` map for application-level upload extraction tuning. Keep Kubernetes-native backend settings under `.Values.kubernetes.*`, but regular StarExec application environment variables such as upload extraction limits belong under `.Values.env`.

Deploy with custom values:

```bash
helm install starexec starexec/starexec \
  -f my-custom-values.yaml \
  -n starexec
```

### Using Kubernetes Secrets

Create secrets for sensitive data:

```bash
# Create database secret. The chart reads three keys from it: user, password and database
# (postgres.existingSecretKeys sets their names). A missing key stops the pod from starting.
kubectl create secret generic starexec-postgres-secret \
  --from-literal=user=starexec \
  --from-literal=password="$(openssl rand -base64 32)" \
  --from-literal=database=starexec \
  -n starexec

# Create SMTP secret
kubectl create secret generic starexec-smtp-secret \
  --from-literal=user="notifications@example.com" \
  --from-literal=password="$(generate-password)" \
  -n starexec
```

Reference in values:

```yaml
postgres:
  existingSecret: starexec-postgres-secret
  
email:
  existingSecret: starexec-smtp-secret
```

### Java System Properties

The image starts Tomcat with this `JAVA_OPTS` (set in the `Dockerfile`):

```text
-Djava.security.egd=file:/dev/./urandom -Djava.awt.headless=true -Xms512m -Xmx2048m -XX:+UseG1GC -XX:+UseStringDeduplication
```

To change it, set `JAVA_OPTS` under `env` in your Helm values. The value replaces the image's whole setting, so repeat the flags you keep:

```yaml
env:
  JAVA_OPTS: "-Djava.security.egd=file:/dev/./urandom -Djava.awt.headless=true -Xms512m -Xmx4g -XX:+UseG1GC -XX:+UseStringDeduplication"

resources:
  app:
    limits:
      memory: 6Gi
```

Keep `-Xmx` well below `resources.app.limits.memory`: the JVM also uses memory outside the heap, and when its total use reaches the limit the kernel kills the container. Under Podman, on a host with swap, it moves what does not fit to swap instead, while swap has room, because `podman kube play` gives the pod no swap limit. A `JAVA_OPTS` exported in your shell does not reach the container.

Every values profile in the chart keeps the image's 2 GiB heap at or below 75% of the app's limit (the defaults, `values-local-dev.yaml` and `values-ci.yaml` set 3Gi), and `scripts/check-chart-app-heap.py` fails the Helm validation workflow when one does not. Size the heap with `-Xmx`, not `-XX:MaxRAMPercentage`: a percentage needs a limit the JVM can read. Under rootless Podman, `/sys/fs/cgroup` in the container has mode `0750` and belongs to the user and group the host user is mapped to: the container's root by default, or the host user's own uid and gid with `--userns=keep-id`, which `make start` uses. So the image's user (uid and gid 1000) can read the limit under `make start` when the host user is uid 1000, and not without keep-id or for a host user whose uid and gid are not 1000. When it cannot, the JVM reports `Memory Limit: Unlimited` and takes the percentage of the host's memory.

## Configuration Precedence

From highest to lowest priority:

1. **Environment variables** (runtime)
2. **Kubernetes secrets** (mounted)
3. **Helm values** (deployment-specific)
4. **Default values.yaml** (base defaults)
5. **Java EnvironmentConfig.java** (hardcoded fallbacks)

Example resolution for `STAREXEC_DB_HOST`:

```
Environment variable → Helm values → values.yaml → EnvironmentConfig.java → "localhost"
```

## Troubleshooting Configuration

### View Effective Configuration

```bash
# Show all configuration sources
make config-show ENV=dev

# Check rendered manifest
make template ENV=prod
less render.yaml
```

### Debug Database Connection

```bash
# Test from app container
podman exec starexec-app bash -c '
  psql "postgresql://$STAREXEC_DB_USER:$STAREXEC_DB_PASSWORD@$STAREXEC_DB_HOST:5432/$STAREXEC_DB_NAME" \
    -c "SELECT version();"
'
```

### Common Mistakes

1. **Forgetting to set `STAREXEC_DB_PASSWORD`**
   - Symptom: Authentication failed
   - Fix: `export STAREXEC_DB_PASSWORD=your-password`

2. **Wrong environment selected**
   - Symptom: Using dev config in production
   - Fix: Always specify `ENV=prod` explicitly

3. **Secrets not mounted**
   - Symptom: Empty password in container
   - Fix: Verify secret exists and is referenced correctly

## Next Steps

- **Backend configuration:** [BACKENDS.md](BACKENDS.md)
- **Security hardening:** [SECURITY.md](SECURITY.md)
- **Performance tuning:** [PERFORMANCE.md](PERFORMANCE.md)
