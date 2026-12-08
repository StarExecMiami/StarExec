# Architecture Overview

Complete guide to StarExec's system design, components, and data flow.

## System Overview

StarExec is a web-based platform for running solver benchmarks and competitions. It manages the complete lifecycle of solver execution: upload, configuration, job submission, execution, and result collection.

### High-Level Architecture

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                              User Interface                                  │
│                     (Web UI / StarExecCommand CLI / API)                    │
└─────────────────────────────────────────────────────────────────────────────┘
                                      │
                                      ▼
┌─────────────────────────────────────────────────────────────────────────────┐
│                           StarExec Application                               │
│  ┌─────────────┐  ┌─────────────┐  ┌─────────────┐  ┌─────────────────────┐│
│  │  Servlets   │  │  Services   │  │  Data Layer │  │  Backend Interface  ││
│  │  (Web/API)  │  │  (Business) │  │  (Database) │  │  (Job Execution)    ││
│  └─────────────┘  └─────────────┘  └─────────────┘  └─────────────────────┘│
└─────────────────────────────────────────────────────────────────────────────┘
                                      │
                   ┌──────────────────┼──────────────────┐
                   ▼                  ▼                  ▼
            ┌───────────┐      ┌───────────┐      ┌───────────┐
            │   Local   │      │  Podman   │      │Kubernetes │
            │  Backend  │      │  Backend  │      │  Backend  │
            └───────────┘      └───────────┘      └───────────┘
                   │                  │                  │
                   ▼                  ▼                  ▼
            ┌───────────┐      ┌───────────┐      ┌───────────┐
            │ Processes │      │Containers │      │   Pods    │
            └───────────┘      └───────────┘      └───────────┘
```

---

## Technology Stack

### Core Technologies

| Layer | Technology | Purpose |
|-------|------------|---------|
| **Runtime** | Java 17+ (`eclipse-temurin:17-jre-noble`, `glibc`) | Application runtime with native `SecureDirectoryStream` support |
| **Web Framework** | Jakarta Servlet 6.0 / JSP 3.1 / RESTEasy 6.2 (Jakarta REST 3.1) | HTTP request handling and REST API |
| **Application Server** | Tomcat 10.1.62 (WAR deployment, Jakarta EE 10) | Web container |
| **Database** | PostgreSQL 15+ | Persistent storage |
| **Migrations** | Flyway (`V0001`–`V0137` + repeatable `R__*.sql`) | Database schema management |
| **Frontend** | JSP, jQuery 3.8.0, jQuery UI 1.14.2, DataTables 2.3.8, jsTree 3.3.17 | User interface |
| **Styling** | SCSS (Dart Sass on Node.js 24 LTS) | Stylesheet preprocessing |
| **Containerization** | Podman / Docker | Container runtime |
| **Orchestration** | Kubernetes + Helm | Container orchestration |
| **Build** | Maven | Java build system |

### Supporting Technologies

| Component | Technology |
|-----------|------------|
| Job wrapper | runsolver |
| Process monitoring | cgroups v2 |
| Network (rootless) | pasta / slirp4netns |
| Template rendering | Helm |
| CI/CD | GitHub Actions |

---

## Component Architecture

### Application Layer

```
starexec-app/src/main/java/org/starexec/
├── app/                    # Application bootstrap, filters, and REST API
│   ├── Starexec.java       # Main ServletContextListener / lifecycle bootstrap
│   ├── RESTServices.java   # JAX-RS REST endpoints (/services/*)
│   ├── RESTHelpers.java    # REST formatting and DataTables helpers
│   ├── JobSpaceService.java
│   ├── CsrfFilter.java     # Centralized CSRF protection
│   └── SessionFilter.java  # Session validation and DB revocation gate
├── backend/                # Job execution backends
│   ├── Backend.java        # Backend interface
│   ├── LocalBackend.java   # Process-based execution
│   ├── PodmanBackend.java  # Container-based execution
│   ├── KubernetesBackend.java / KubernetesNativeBackend.java
│   └── ...                 # Legacy SGE / OAR backends
├── command/                # CLI (StarExecCommand)
├── config/                 # Runtime configuration (EnvironmentConfig.java)
├── constants/              # Application constants
│   ├── DB.java             # Database constants
│   ├── R.java              # Resource paths and defaults
│   └── Web.java            # Web constants
├── data/                   # Data access, models, and authorization
│   ├── database/           # JDBC DAOs (Common.java, Jobs.java, Users.java, ...)
│   ├── security/           # Authorization checks (GeneralSecurity, JobSecurity, ...)
│   └── to/                 # Transfer objects
├── jobs/                   # Job management (JobManager.java, ...)
├── logger/                 # Logging wrappers (StarLogger)
├── migration/              # Flyway migration runners / helpers
├── servlets/               # HTTP endpoints (HealthCheck, Upload*, Add*, ...)
├── util/                   # Utilities (ArchiveUtil, Mail, ...)
└── exceptions/             # Custom exceptions
```

### Web Layer

```
starexec-app/src/main/webapp/
├── WEB-INF/
│   ├── web.xml             # Servlet configuration
│   └── classes/
│       └── logback.xml     # Logging configuration
├── css/                    # Stylesheets
│   ├── global.scss         # Main stylesheet
│   └── components/         # Component styles
├── js/                     # JavaScript
│   ├── common/             # Shared utilities
│   ├── lib/                # Third-party libraries
│   └── [page].js           # Page-specific scripts
├── images/                 # Static images
└── secure/                 # Protected pages (JSP)
    ├── details/            # Detail views
    ├── edit/               # Edit forms
    └── explore/            # List/browse views
```

### Database Schema

```
┌──────────────────┐       ┌──────────────────┐
│      users       │       │     spaces       │
├──────────────────┤       ├──────────────────┤
│ id               │───┐   │ id               │
│ email            │   │   │ name             │
│ first_name       │   │   │ parent_id        │───┐
│ last_name        │   │   │ created          │   │
│ password         │   │   └──────────────────┘   │
│                  │   │            │             │
└──────────────────┘   │            │ (self-ref)  │
         │             │            └─────────────┘
         │             │
         │   ┌─────────┴─────────────────────────────┐
         │   │                                       │
         ▼   ▼                                       ▼
┌──────────────────┐       ┌──────────────────┐  ┌──────────────────┐
│     solvers      │       │   benchmarks     │  │      jobs        │
├──────────────────┤       ├──────────────────┤  ├──────────────────┤
│ id               │       │ id               │  │ id               │
│ name             │       │ name             │  │ name             │
│ user_id          │       │ space_id         │  │ user_id          │
│ space_id         │       │ user_id          │  │ primary_space    │
│ upload_path      │       │ upload_path      │  │ status_code      │
│ created          │       │ created          │  │ created          │
└──────────────────┘       └──────────────────┘  │ completed        │
         │                          │            └──────────────────┘
         │                          │                     │
         ▼                          │                     │
┌──────────────────┐                │                     │
│ configurations   │                │                     │
├──────────────────┤                │                     │
│ id               │                │                     │
│ solver_id        │                │                     │
│ name             │                │                     │
│ description      │                │                     │
└──────────────────┘                │                     │
         │                          │                     │
         └──────────────┬───────────┘                     │
                        │                                 │
                        ▼                                 ▼
                ┌──────────────────────────────────────────┐
                │              job_pairs                    │
                ├──────────────────────────────────────────┤
                │ id                                       │
                │ job_id (FK → jobs)                       │
                │ config_id (FK → configurations)          │
                │ bench_id (FK → benchmarks)               │
                │ status_code                              │
                │ wallclock_time                           │
                │ cpu_time                                 │
                │ result                                   │
                └──────────────────────────────────────────┘
```

---

## Data Flow

### Job Submission Flow

```
┌─────────┐    ┌─────────────┐    ┌─────────────┐    ┌─────────────┐
│  User   │───▶│ Web/API     │───▶│ JobManager  │───▶│  Database   │
│         │    │ Servlet     │    │             │    │  (persist)  │
└─────────┘    └─────────────┘    └─────────────┘    └─────────────┘
                                         │
                                         ▼
                                  ┌─────────────┐
                                  │   Backend   │
                                  │  Interface  │
                                  └─────────────┘
                                         │
                    ┌────────────────────┼────────────────────┐
                    ▼                    ▼                    ▼
              ┌───────────┐       ┌───────────┐       ┌───────────┐
              │   Local   │       │  Podman   │       │Kubernetes │
              │  Backend  │       │  Backend  │       │  Backend  │
              └───────────┘       └───────────┘       └───────────┘
```

### Job Execution Flow (Podman Backend)

```
1. Job Submission
   ┌─────────────────────────────────────────────────────────────┐
   │ JobManager.submitJobToBackend(jobPair)                      │
   │   → PodmanBackend.submitScript(pairId, script, resources)   │
   └─────────────────────────────────────────────────────────────┘
                              │
                              ▼
2. Container Creation
   ┌─────────────────────────────────────────────────────────────┐
   │ PodmanBackend creates container:                            │
   │   - Mount solver at /starexec/solver                        │
   │   - Mount benchmark at /starexec/benchmark                  │
   │   - Mount output at /starexec/output                        │
   │   - Set CONTAINER_MODE=true                                 │
   │   - Apply resource limits (memory, CPU, wallclock)          │
   └─────────────────────────────────────────────────────────────┘
                              │
                              ▼
3. Job Execution (in container)
   ┌─────────────────────────────────────────────────────────────┐
   │ jobscript.sh (functions.bash):                              │
   │   - Run solver with runsolver wrapper                       │
   │   - Write results to /starexec/output/                      │
   │     • status.json (job status)                              │
   │     • stats.json (runtime statistics)                       │
   │     • attributes.txt (solver output attributes)             │
   │     • var.out, watcher.out (runsolver output)               │
   └─────────────────────────────────────────────────────────────┘
                              │
                              ▼
4. Result Collection
   ┌─────────────────────────────────────────────────────────────┐
   │ ContainerJobMonitor (adaptive polling: 1s base – 10s max):  │
   │   - Check for completed containers                          │
   │   - Read output files via DescriptorDirectory               │
   │   - Parse stats.json, status.json (Gson), attributes.txt    │
   │   - Update database via JDBC                                │
   │   - Remove processed container                              │
   └─────────────────────────────────────────────────────────────┘
```

### File Upload Flow

```
┌─────────┐    ┌─────────────┐    ┌────────────────────────┐    ┌─────────────┐
│  User   │───▶│ Upload      │───▶│ PrivateUploadStage     │───▶│  Storage    │
│ Browser │    │ Servlet     │    │ (STAREXEC_UPLOAD_      │    │  (files)    │
└─────────┘    └─────────────┘    │  STAGING_DIR)          │    └─────────────┘
                                  └────────────────────────┘           │
                                                                       ▼
                                                                ┌─────────────┐
                                                                │  Database   │
                                                                │  (metadata) │
                                                                └─────────────┘
```

---

## Backend Architecture

### Backend Interface

All backends implement `org.starexec.backend.Backend`:

```java
public interface Backend {
    void initialize(String BACKEND_ROOT);
    void destroyIf();
    String submitScript(String script, String workingDirectoryPath, String logPath);
    boolean killPair(int execId);
    boolean killAll();
    String getRunningJobsStatus();
    String getStatus(int execId);
    Set<Integer> getActiveExecutionIds() throws IOException;
    void clearPairTracking(int pairId);
}
```

### LocalBackend Architecture

```
┌─────────────────────────────────────────────────────────────┐
│                      LocalBackend                           │
│                                                             │
│   ┌─────────────────────────────────────────────────────┐   │
│   │            ThreadPoolExecutor                        │   │
│   │   ┌─────────────────────────────────────────────┐   │   │
│   │   │ Core = max pool: one thread per CPU lease   │   │   │
│   │   │ Leases: STAREXEC_LOCAL_CORE_LIST, else      │   │   │
│   │   │   STAREXEC_LOCAL_CONCURRENCY, else up to    │   │   │
│   │   │   min(4, CPUs), one per physical core       │   │   │
│   │   │ Queue: bounded (default 10,000)             │   │   │
│   │   │ Policy: AbortPolicy (submission deferred)   │   │   │
│   │   └─────────────────────────────────────────────┘   │   │
│   └─────────────────────────────────────────────────────┘   │
│                              │                              │
│   ┌──────────────────────────┼──────────────────────────┐   │
│   │                          ▼                          │   │
│   │   ┌─────────┐ ┌─────────┐ ┌─────────┐ ┌─────────┐   │   │
│   │   │ Worker  │ │ Worker  │ │ Worker  │ │ Worker  │   │   │
│   │   │ Thread  │ │ Thread  │ │ Thread  │ │ Thread  │   │   │
│   │   └────┬────┘ └────┬────┘ └────┬────┘ └────┬────┘   │   │
│   │        │           │           │           │        │   │
│   └────────┼───────────┼───────────┼───────────┼────────┘   │
│            ▼           ▼           ▼           ▼            │
│       ┌─────────┐ ┌─────────┐ ┌─────────┐ ┌─────────┐       │
│       │ Process │ │ Process │ │ Process │ │ Process │       │
│       │ (job 1) │ │ (job 2) │ │ (job 3) │ │ (job 4) │       │
│       └─────────┘ └─────────┘ └─────────┘ └─────────┘       │
│                                                             │
│   ┌─────────────────────────────────────────────────────┐   │
│   │              In-Memory Job Tracking                 │   │
│   │   ConcurrentHashMap<pairId, JobInfo>                │   │
│   └─────────────────────────────────────────────────────┘   │
└─────────────────────────────────────────────────────────────┘
```

**Queue-saturation contract.** `LocalBackend.submitScript` registers the job
(future and tracking entry) before handing it to the executor and never runs a
solver on the submitting thread, so it never holds the backend monitor for the
duration of a solver. If the bounded queue is full or the executor is shutting
down, the entry is removed and:

- a job-pair submission (`pairId > 0`) throws `SubmissionDeferredException`;
  `JobManager.submitJobs` returns the pair to `PENDING_SUBMIT` and ends the pass;
- a maintenance submission (`pairId <= 0`, e.g. solver cache clearing) returns `-1`.

No terminal execution ID is left in `getActiveExecutionIds()` on either path.

### PodmanBackend Architecture

```
┌─────────────────────────────────────────────────────────────┐
│                     PodmanBackend                           │
│                                                             │
│   ┌─────────────────────────────────────────────────────┐   │
│   │                  Job Submitter                       │   │
│   │                                                      │   │
│   │   - Create container with Podman API                │   │
│   │   - Apply resource limits (cgroups)                 │   │
│   │   - Mount volumes (solver, benchmark, output)       │   │
│   │   - Set container labels for tracking               │   │
│   └─────────────────────────────────────────────────────┘   │
│                              │                              │
│                              ▼                              │
│   ┌─────────────────────────────────────────────────────┐   │
│   │               Container Fleet                        │   │
│   │   ┌─────────┐ ┌─────────┐ ┌─────────┐              │   │
│   │   │Container│ │Container│ │Container│  ...          │   │
│   │   │ Job 1   │ │ Job 2   │ │ Job 3   │              │   │
│   │   └─────────┘ └─────────┘ └─────────┘              │   │
│   └─────────────────────────────────────────────────────┘   │
│                              │                              │
│   ┌─────────────────────────────────────────────────────┐   │
│   │            ContainerJobMonitor (Thread)              │   │
│   │                                                      │   │
│   │   - Poll every POLL_INTERVAL_MS (default: 5s)       │   │
│   │   - List completed containers                       │   │
│   │   - Read output files from volumes                  │   │
│   │   - Update database                                 │   │
│   │   - Clean up processed containers                   │   │
│   └─────────────────────────────────────────────────────┘   │
└─────────────────────────────────────────────────────────────┘
```

---

## Deployment Architecture

### Single-Node (Podman)

```
┌─────────────────────────────────────────────────────────────┐
│                         Host System                         │
│                                                             │
│   ┌─────────────────────────────────────────────────────┐   │
│   │                Podman Pod (starexec-pod)            │   │
│   │                                                      │   │
│   │   ┌─────────────────┐   ┌─────────────────┐        │   │
│   │   │  starexec-app   │   │starexec-postgres│        │   │
│   │   │  (Java/Tomcat)  │   │ (PostgreSQL 15) │        │   │
│   │   │                 │   │                 │        │   │
│   │   │ 8080 (host 7827)│   │  Port: 5432     │        │   │
│   │   └────────┬────────┘   └────────┬────────┘        │   │
│   │            │                     │                  │   │
│   └────────────┼─────────────────────┼──────────────────┘   │
│                │                     │                      │
│   ┌────────────┼─────────────────────┼──────────────────┐   │
│   │            ▼                     ▼                  │   │
│   │   ┌─────────────────┐   ┌─────────────────┐        │   │
│   │   │ starexec-data   │   │starexec-postgres│        │   │
│   │   │ (volume)        │   │ (volume)        │        │   │
│   │   └─────────────────┘   └─────────────────┘        │   │
│   │                    Podman Volumes                   │   │
│   └─────────────────────────────────────────────────────┘   │
│                                                             │
│   ┌─────────────────────────────────────────────────────┐   │
│   │                 Job Containers                       │   │
│   │   ┌─────────┐ ┌─────────┐ ┌─────────┐ ┌─────────┐   │   │
│   │   │ job-001 │ │ job-002 │ │ job-003 │ │   ...   │   │   │
│   │   └─────────┘ └─────────┘ └─────────┘ └─────────┘   │   │
│   └─────────────────────────────────────────────────────┘   │
└─────────────────────────────────────────────────────────────┘
```

> Podman volume names are environment-specific: `starexec-{ENV}-data`,
> `starexec-{ENV}-sandbox`, `starexec-{ENV}-backend`, `starexec-{ENV}-work`,
> `starexec-{ENV}-postgres`.

### Kubernetes Cluster

```
┌─────────────────────────────────────────────────────────────────────────┐
│                         Kubernetes Cluster                              │
│                                                                         │
│   ┌─────────────────────────────────────────────────────────────────┐   │
│   │                        Namespace: starexec                       │   │
│   │                                                                  │   │
│   │   ┌─────────────────────────────────────────────────────────┐   │   │
│   │   │              Deployment: starexec                        │   │   │
│   │   │   ┌─────────────┐  ┌─────────────┐                      │   │   │
│   │   │   │   Pod       │  │   Pod       │  (replicas)          │   │   │
│   │   │   │ starexec-0  │  │ starexec-1  │                      │   │   │
│   │   │   └─────────────┘  └─────────────┘                      │   │   │
│   │   └─────────────────────────────────────────────────────────┘   │   │
│   │                              │                                   │   │
│   │   ┌─────────────────────────┼───────────────────────────────┐   │   │
│   │   │                         ▼                               │   │   │
│   │   │              StatefulSet: postgres                      │   │   │
│   │   │   ┌─────────────────────────────────────────────────┐   │   │   │
│   │   │   │                 postgres-0                       │   │   │   │
│   │   │   │   ┌─────────────────┐   ┌─────────────────┐     │   │   │   │
│   │   │   │   │   PostgreSQL    │   │      PVC        │     │   │   │   │
│   │   │   │   └─────────────────┘   └─────────────────┘     │   │   │   │
│   │   │   └─────────────────────────────────────────────────┘   │   │   │
│   │   └─────────────────────────────────────────────────────────┘   │   │
│   │                                                                  │   │
│   │   ┌─────────────────────────────────────────────────────────┐   │   │
│   │   │                    Job Pods                              │   │   │
│   │   │   ┌────────┐ ┌────────┐ ┌────────┐ ┌────────┐          │   │   │
│   │   │   │ job-01 │ │ job-02 │ │ job-03 │ │  ...   │          │   │   │
│   │   │   │ Node 1 │ │ Node 2 │ │ Node 3 │ │        │          │   │   │
│   │   │   └────────┘ └────────┘ └────────┘ └────────┘          │   │   │
│   │   └─────────────────────────────────────────────────────────┘   │   │
│   │                                                                  │   │
│   │   ┌──────────────┐   ┌──────────────┐   ┌──────────────┐       │   │
│   │   │   Service    │   │   Ingress    │   │   Secrets    │       │   │
│   │   │  (ClusterIP) │   │  (external)  │   │  (db creds)  │       │   │
│   │   └──────────────┘   └──────────────┘   └──────────────┘       │   │
│   │                                                                  │   │
│   └──────────────────────────────────────────────────────────────────┘   │
│                                                                         │
│   ┌─────────────────────────────────────────────────────────────────┐   │
│   │                    Storage (PersistentVolumes)                   │   │
│   │   ┌─────────────────┐   ┌─────────────────┐                     │   │
│   │   │  starexec-data  │   │ starexec-postgres│                    │   │
│   │   │      PVC        │   │       PVC        │                    │   │
│   │   └─────────────────┘   └─────────────────┘                     │   │
│   └─────────────────────────────────────────────────────────────────┘   │
└─────────────────────────────────────────────────────────────────────────┘
```

> The chart has no StatefulSet: when `postgres.host=localhost`, PostgreSQL runs
> as an embedded sidecar container named `postgres` inside the app Deployment.
> PVC names follow the chart's `<volumePrefix>-<environment>-<type>` scheme
> (e.g. `starexec-dev-data`); `kubernetes.dataPvc.name` can override the data claim.

---

## Security Architecture

### Authentication Flow

```
┌─────────┐    ┌─────────────────┐    ┌─────────────────┐
│  User   │───▶│  Login Servlet  │───▶│ SecurityFilter  │
│         │    │                 │    │                 │
└─────────┘    └─────────────────┘    └─────────────────┘
                       │                       │
                       ▼                       ▼
               ┌─────────────────┐    ┌─────────────────┐
               │  Password Hash  │    │ Session Manager │
               │  Verification   │    │ (JSESSIONID)    │
               └─────────────────┘    └─────────────────┘
                       │
                       ▼
               ┌─────────────────┐
               │    Database     │
               │ (users table)   │
               └─────────────────┘
```

### Container Isolation (Podman)

```
┌─────────────────────────────────────────────────────────────┐
│                    Host System                              │
│                                                             │
│   ┌─────────────────────────────────────────────────────┐   │
│   │              Rootless Podman (user namespace)       │   │
│   │                                                      │   │
│   │   ┌───────────────────────────────────────────────┐  │   │
│   │   │              Job Container                     │  │   │
│   │   │                                                │  │   │
│   │   │   - Isolated user namespace                   │  │   │
│   │   │   - Isolated network namespace                │  │   │
│   │   │   - Isolated PID namespace                    │  │   │
│   │   │   - cgroups v2 resource limits                │  │   │
│   │   │   - No host filesystem access                 │  │   │
│   │   │   - No privileged capabilities                │  │   │
│   │   │                                                │  │   │
│   │   │   Mounted volumes (read-only where possible): │  │   │
│   │   │   - /starexec/solver (RO)                     │  │   │
│   │   │   - /starexec/benchmark (RO)                  │  │   │
│   │   │   - /starexec/output (RW)                     │  │   │
│   │   │                                                │  │   │
│   │   └───────────────────────────────────────────────┘  │   │
│   │                                                      │   │
│   └─────────────────────────────────────────────────────┘   │
│                                                             │
└─────────────────────────────────────────────────────────────┘
```

---

## Configuration Architecture

### Configuration Layers

```
┌─────────────────────────────────────────────────────────────┐
│  Priority 1: Environment Variables (Runtime)                │
│  STAREXEC_DB_PASSWORD, STAREXEC_BACKEND_TYPE, etc.         │
└─────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────┐
│  Priority 2: Kubernetes Secrets (Mounted)                   │
│  /run/secrets/db-password, etc.                            │
└─────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────┐
│  Priority 3: Helm Values (values-ENV.yaml)                  │
│  values-local-dev.yaml, values-dev.yaml, values-prod.yaml  │
└─────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────┐
│  Priority 4: Default Values (values.yaml)                   │
│  Base Helm chart defaults                                   │
└─────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────┐
│  Priority 5: Java Defaults (EnvironmentConfig.java)         │
│  Hardcoded fallback values                                  │
└─────────────────────────────────────────────────────────────┘
```

---

## Performance Considerations

### Bottlenecks

| Component | Bottleneck | Mitigation |
|-----------|------------|------------|
| Database | Connection pool | Configure pool size |
| Job submission | Sequential processing | Batch submissions |
| Result collection | Polling interval | Tune poll frequency |
| File I/O | Disk throughput | Use SSD storage |
| Container startup | Image pull | Pre-cache images |

### Scaling Limits

| Deployment | Max Jobs/Hour | Limiting Factor |
|------------|---------------|-----------------|
| Local (4 cores) | 24 | CPU cores |
| Local (16 cores) | 96 | CPU cores |
| Podman (single node) | 600 | Memory, I/O |
| Kubernetes (10 nodes) | 6,000+ | Node count |

*Kubernetes-native throughput is an estimate; it has not been benchmarked yet. See [BACKENDS.md](BACKENDS.md).*

---

## Integration Points

### External APIs

| Endpoint | Purpose |
|----------|---------|
| `/starexec/services/session/logged-in` | Check login status |
| `/starexec/services/session/logout` | Logout |
| `/starexec/secure/add/job` | Submit job |
| `/starexec/secure/upload/jobXML` | Upload job XML |

See [API Guide](API_GUIDE.md) for complete API documentation.

### Database Connections

- JDBC connection pool to PostgreSQL
- Flyway for schema migrations
- Connection string: `jdbc:postgresql://${host}:${port}/${database}`

### File System

| Path | Purpose |
|------|---------|
| `/starexec/data/solvers/` | Uploaded solvers |
| `/starexec/data/benchmarks/` | Uploaded benchmarks |
| `/starexec/data/outputs/` | Job outputs |
| `/starexec/data/uploads/` | Pending uploads |

---

## Related Documentation

- **[Backend Configuration](BACKENDS.md)** - Backend details
- **[Configuration Reference](CONFIGURATION.md)** - Configuration options
- **[Execution Storage Isolation](EXECUTION_STORAGE.md)** - Private execution storage and leases
- **[Solver Build Artifacts](SOLVER_ARTIFACTS.md)** - Build artifact lifecycle and cleanup
- **[Kubernetes Execution Identity](k8s-execution-identity.md)** - Attempt fencing and naming
- **[Reproducibility Manifest Contract](REPRO_MANIFEST_CONTRACT.md)** - Per-attempt manifest schema
- **[Performance Tuning](PERFORMANCE.md)** - Optimization
- **[Deployment Guide](DEPLOYMENT.md)** - Deployment procedures
