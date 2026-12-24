# StarExec API Guide

This guide documents how to interact with StarExec programmatically via HTTP requests.

**Base URL (`STAREXEC_BASE_URL`)**: Set this variable to your StarExec instance URL without a trailing slash, for example:

```bash
export STAREXEC_BASE_URL="https://starexec.acorn.miami.edu/starexec"
```

---

## Table of Contents

1. [Authentication](#authentication)
2. [Quick Job Submission](#quick-job-submission)
3. [Job XML Upload](#job-xml-upload)
4. [Common Issues & Troubleshooting](#common-issues--troubleshooting)
5. [Live Job Pair Log Streaming (SSE)](#live-job-pair-log-streaming-sse)
6. [Pair Reproducibility Manifest](#pair-reproducibility-manifest)
7. [Job and Pair Output Downloads](#job-and-pair-output-downloads)

---

## Authentication

StarExec uses **cookie-based session authentication**. You must:

1. Obtain a session ID (JSESSIONID)
2. Submit credentials via form-based login
3. Maintain the session cookie for all subsequent requests

### Login Flow (3 Steps)

#### Step 1: Get Initial Session

```bash
# Get initial JSESSIONID
curl -c cookies.txt -b cookies.txt \
  -H "StarExecCommand: StarExecCommand" \
  "$STAREXEC_BASE_URL/secure/index.jsp"
```

#### Step 2: Submit Credentials

```bash
# Login with credentials (form-based authentication)
curl -c cookies.txt -b cookies.txt \
  -H "StarExecCommand: StarExecCommand" \
  -L \
  -d "j_username=YOUR_EMAIL&j_password=YOUR_PASSWORD&cookieexists=false" \
  "$STAREXEC_BASE_URL/secure/j_security_check"
```

#### Step 3: Verify Login

```bash
# Check if logged in (should return "true")
curl -c cookies.txt -b cookies.txt \
  -H "StarExecCommand: StarExecCommand" \
  "$STAREXEC_BASE_URL/services/session/logged-in"
```

**Expected response**: `true` (plain text)

### Important Notes

- **API Header**: All state-mutating requests (`POST`, `PUT`, `PATCH`, `DELETE`) to `/secure/*`, `/services/*`, and `/public/registration/*` require either `-H "StarExecCommand: StarExecCommand"` (for CLI/script callers) or a valid session `X-CSRF-Token` / `csrfToken` parameter (for browser callers). Without either, `CsrfFilter` returns HTTP 403. The `User-Agent` header is not used for API client detection.
- **Cookies**: The JSESSIONID cookie must be sent with ALL subsequent requests
- **Cookie Persistence**: Use a cookie jar (`-c cookies.txt -b cookies.txt` in curl)

---

## Quick Job Submission

**Endpoint**: `POST /starexec/secure/add/job`  
**Content-Type**: `application/x-www-form-urlencoded`

### Required Parameters

| Parameter | Type | Description |
|-----------|------|-------------|
| `sid` | integer | Space ID where the job will be created |
| `name` | string | Job name (1-255 chars, alphanumeric + `_-.+^=,!?:$%#@ `) |
| `runChoice` | string | Must be `"quickJob"` for quick jobs |
| `solver` | integer | Solver ID |
| `bench` | string | Benchmark content (the actual problem text) |
| `benchName` | string | Name for the uploaded benchmark |
| `benchProcess` | integer | Benchmark processor ID (use `-1` for none) |
| `queue` | integer | Queue ID |
| `seed` | long | Random seed (use `0` for default) |
| `pause` | string | `"yes"` or `"no"` - start job paused? |
| `benchmarkingFramework` | string | **REQUIRED**: `"RUNSOLVER"` or `"BENCHEXEC"` |

### Optional Parameters

| Parameter | Type | Description |
|-----------|------|-------------|
| `desc` | string | Job description; absent or empty, the job shows `no description` |
| `preProcess` | integer | Pre-processor ID (`-1` or absent for none) |
| `postProcess` | integer | Post-processor ID (`-1` or absent for none) |
| `wallclockTimeout` | integer | Wallclock timeout in seconds |
| `cpuTimeout` | integer | CPU timeout in seconds |
| `maxMem` | double | Maximum memory in gigabytes |

### Example: Quick Job via curl

```bash
curl -X POST \
  -c cookies.txt -b cookies.txt \
  -H "StarExecCommand: StarExecCommand" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  -d "sid=12345" \
  -d "name=TestJob-$(date +%Y%m%d-%H%M%S)" \
  -d "runChoice=quickJob" \
  -d "solver=3894" \
  -d "bench=fof(test, conjecture, p | ~p)." \
  -d "benchName=test-benchmark" \
  -d "benchProcess=-1" \
  -d "queue=1" \
  -d "seed=0" \
  -d "pause=no" \
  -d "preProcess=-1" \
  -d "postProcess=-1" \
  -d "wallclockTimeout=60" \
  -d "cpuTimeout=60" \
  -d "maxMem=1.0" \
  -d "benchmarkingFramework=RUNSOLVER" \
  "$STAREXEC_BASE_URL/secure/add/job"
```

### Success Response

- **HTTP 302** (Redirect) with `New_ID` cookie containing the job ID
- Redirects to job details page

### Error Response

- **HTTP 400** with error message in `STATUS_MESSAGE_COOKIE` cookie
- Common error: `"You do not have permission to add jobs in this space"`

---

## Job XML Upload

For more complex jobs, use the XML upload endpoint.

**Endpoint**: `POST /starexec/secure/upload/jobXML`  
**Content-Type**: `multipart/form-data`

### Required Form Fields

| Field | Type | Description |
|-------|------|-------------|
| `space` | integer | Space ID for the job |
| `f` | file | Archive file (.zip, .tar, or .tgz) containing XML |

### XML Schema

The XML file must follow the StarExec batch job schema.

#### Minimal Job XML Example

```xml
<?xml version="1.0" encoding="UTF-8"?>
<tns:Jobs xmlns:tns="https://www.starexec.org/starexec/public/batchJobSchema.xsd"
          xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
          xsi:schemaLocation="https://www.starexec.org/starexec/public/batchJobSchema.xsd batchJobSchema.xsd">

  <Job name="MyTestJob">
    <JobAttributes>
      <description value="Job created via XML upload"/>
      <queue-id value="1"/>
      <cpu-timeout value="60"/>
      <wallclock-timeout value="60"/>
      <mem-limit value="1.0"/>
      <bench-framework value="runsolver"/>
    </JobAttributes>

    <!-- Single job pair using existing benchmark and config -->
    <JobPair
        config-id="401022"
        bench-id="4281293"
        job-space-path="."/>
  </Job>

</tns:Jobs>
```

#### JobAttributes Elements

| Element | Required | Description |
|---------|----------|-------------|
| `queue-id` | Yes | Queue ID |
| `cpu-timeout` | Yes | CPU timeout in seconds |
| `wallclock-timeout` | Yes | Wallclock timeout in seconds |
| `mem-limit` | Yes | Memory limit in gigabytes |
| `description` | No | Job description |
| `start-paused` | No | `true` or `false` (default: false) |
| `seed` | No | Random seed |
| `postproc-id` | No | Post-processor ID |
| `preproc-id` | No | Pre-processor ID |
| `bench-framework` | No | `runsolver` or `benchexec` |

#### JobPair Attributes

| Attribute | Required | Description |
|-----------|----------|-------------|
| `config-id` | Yes | Configuration ID |
| `bench-id` | Yes | Benchmark ID |
| `job-space-path` | No | Path in job space hierarchy (use `.` for root) |
| `job-space-id` | No | Alternative to path |
| `bench-name` | No | Override benchmark name |
| `solver-id` | No | Solver ID (optional, inferred from config) |

### Example: Job XML Upload via curl

```bash
# Create a zip file containing the job XML
zip job.zip job.xml

# Upload
curl -X POST \
  -c cookies.txt -b cookies.txt \
  -H "StarExecCommand: StarExecCommand" \
  -F "space=12345" \
  -F "f=@job.zip" \
  "$STAREXEC_BASE_URL/secure/upload/jobXML"
```

---

## Live Job Pair Log Streaming (SSE)

StarExec provides a live stream endpoint for job pair logs using
**Server-Sent Events (SSE)**.

**Endpoint**: `GET /starexec/services/jobs/pairs/{pairId}/log/stream`  
**Content-Type**: `text/event-stream`

### Behavior

- `chunk` events stream the log's text incrementally, in pieces of at most
  `STAREXEC_PAIR_LOG_STREAM_READ_CHUNK_BYTES` bytes that end on whole UTF-8 characters.
  While the pair runs, a character only partly written to the log is sent once it is
  whole; only a finished log that stops partway through a character ends with those
  bytes as they are, which decode to U+FFFD.
- `complete` event is emitted once the pair has reached a terminal status and its whole
  log has been sent.
- `error` event indicates stream timeout or transient read failure.
- heartbeat comments are sent periodically to keep the connection alive.

The stream resumes at the byte offset in `Last-Event-ID` on automatic reconnect.
A client opening a new connection can pass its last received `offsetEnd` as
`?offset=<byte-offset>`. The header takes precedence when both are present.
If the log has shrunk below that offset, the stream emits a `reset` with event
ID `0` and starts again from the beginning.

### Example: curl

```bash
curl -N -b cookies.txt \
  -H "StarExecCommand: StarExecCommand" \
  "$STAREXEC_BASE_URL/services/jobs/pairs/123456/log/stream"
```

### Notes

- The existing non-streaming endpoint remains available:
  `GET /starexec/services/jobs/pairs/{pairId}/log`
- If stream capacity is saturated, the API can return **HTTP 429** with
  `Retry-After`.

---

## Pair Reproducibility Manifest

StarExec provides a per-attempt reproducibility manifest for job pairs.
For the full state model and precedence rules, see [REPRO_MANIFEST_CONTRACT.md](REPRO_MANIFEST_CONTRACT.md).

**Endpoint**: `GET /starexec/services/jobs/pairs/{pairId}/reproducibility-manifest`  
**Content-Type**: `application/json`

### Query parameters

- `attempt` (optional): explicit attempt number. If omitted, StarExec returns
  the latest finalized attempt when available.

### Response fields (summary)

- `pairId`, `attemptNo`
- `state` (`COLLECTING`, `FINALIZING`, `FINAL`, `FINAL_DERIVED`, `FAILED`)
- `provenance` (`LIVE`, `DERIVED_LEGACY`)
- `schemaVersion`
- `manifestSha256`
- `manifest` (sanitized, allowlisted metadata)

### Security semantics

- `403` if the user is authenticated but cannot view the pair's owning job.
- `404` if the pair or requested attempt does not exist.

---

## Common Issues & Troubleshooting

### Issue: "You do not have permission to add jobs in this space"

**Cause**: Session not properly authenticated or wrong user ID being detected.

**Solutions**:

1. **Verify session is active**:
   ```bash
   curl -b cookies.txt \
     "$STAREXEC_BASE_URL/services/session/logged-in"
   ```
   Should return `true`.

2. **Check API header**: POST requests must include `-H "StarExecCommand: StarExecCommand"`. Without this header the CSRF filter returns HTTP 403.

3. **Ensure cookies are being sent**: Use `-b cookies.txt` with every request

4. **Re-login if session expired**: Sessions expire after 60 minutes of inactivity

### Issue: Missing `benchmarkingFramework` Parameter

**Symptom**: Job creation fails with validation error.

**Solution**: Always include `benchmarkingFramework=RUNSOLVER` or `benchmarkingFramework=BENCHEXEC` in quick job requests.

### Issue: HTTP 400 on Job XML Upload

**Possible causes**:
- Archive format not .zip, .tar, or .tgz
- XML schema validation failure
- Missing required fields in XML

**Debug**: Check the `STATUS_MESSAGE_COOKIE` in the response headers.

### Issue: Invalid Benchmark/Solver/Config IDs

**Solution**: Verify IDs exist and you have permission to access them:
- Benchmark: Check at `secure/details/benchmark.jsp?id=XXX`
- Solver: Check at `secure/details/solver.jsp?id=XXX`
- Config: Check at `secure/details/configuration.jsp?id=XXX`

---

## Complete Working Example (Bash Script)

```bash
#!/bin/bash

# Configuration
STAREXEC_BASE_URL="${STAREXEC_BASE_URL:-https://starexec.acorn.miami.edu/starexec}"
USERNAME="your-email@example.com"
PASSWORD="your-password"
SPACE_ID="12345"
SOLVER_ID="3894"
QUEUE_ID="1"

COOKIES="cookies.txt"

# Clean up old cookies
rm -f "$COOKIES"

echo "=== Step 1: Getting initial session ==="
curl -s -c "$COOKIES" -b "$COOKIES" \
  -H "StarExecCommand: StarExecCommand" \
  "$STAREXEC_BASE_URL/secure/index.jsp" > /dev/null

echo "=== Step 2: Logging in ==="
curl -s -c "$COOKIES" -b "$COOKIES" \
  -H "StarExecCommand: StarExecCommand" \
  -L \
  -d "j_username=$USERNAME&j_password=$PASSWORD&cookieexists=false" \
  "$STAREXEC_BASE_URL/secure/j_security_check" > /dev/null

echo "=== Step 3: Verifying login ==="
LOGGED_IN=$(curl -s -b "$COOKIES" \
  -H "StarExecCommand: StarExecCommand" \
  "$STAREXEC_BASE_URL/services/session/logged-in")

if [ "$LOGGED_IN" != "true" ]; then
  echo "ERROR: Login failed!"
  exit 1
fi
echo "Login successful!"

echo "=== Step 4: Submitting quick job ==="
RESPONSE=$(curl -s -D - -c "$COOKIES" -b "$COOKIES" \
  -H "StarExecCommand: StarExecCommand" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  --data-urlencode "sid=$SPACE_ID" \
  --data-urlencode "name=APITest-$(date +%Y%m%d-%H%M%S)" \
  --data-urlencode "runChoice=quickJob" \
  --data-urlencode "solver=$SOLVER_ID" \
  --data-urlencode "bench=fof(test, conjecture, p | ~p)." \
  --data-urlencode "benchName=api-test-bench" \
  --data-urlencode "benchProcess=-1" \
  --data-urlencode "queue=$QUEUE_ID" \
  --data-urlencode "seed=0" \
  --data-urlencode "pause=no" \
  --data-urlencode "preProcess=-1" \
  --data-urlencode "postProcess=-1" \
  --data-urlencode "wallclockTimeout=60" \
  --data-urlencode "cpuTimeout=60" \
  --data-urlencode "maxMem=1.0" \
  --data-urlencode "benchmarkingFramework=RUNSOLVER" \
  "$STAREXEC_BASE_URL/secure/add/job")

# Extract job ID from New_ID cookie
JOB_ID=$(echo "$RESPONSE" | grep -i "Set-Cookie.*New_ID" | sed 's/.*New_ID=\([0-9]*\).*/\1/')

if [ -n "$JOB_ID" ]; then
  echo "Job created successfully! Job ID: $JOB_ID"
  echo "View at: $STAREXEC_BASE_URL/secure/details/job.jsp?id=$JOB_ID"
else
  echo "Job creation may have failed. Check response:"
  echo "$RESPONSE" | head -50
fi

echo "=== Step 5: Logging out ==="
curl -s -X POST -b "$COOKIES" \
  -H "StarExecCommand: StarExecCommand" \
  "$STAREXEC_BASE_URL/services/session/logout" > /dev/null

echo "Done!"
```

---

## API Endpoints Reference

| Endpoint | Method | Description |
|----------|--------|-------------|
| `/public/health/liveness` | GET | Unauthenticated liveness probe (`200 OK`) |
| `/public/health/readiness` | GET | Unauthenticated readiness probe (checks DB connectivity) |
| `/secure/index.jsp` | GET | Homepage (for initial session) |
| `/secure/j_security_check` | POST | Login authentication |
| `/services/session/logged-in` | GET | Check login status |
| `/services/session/logout` | POST | Logout (requires CSRF token or `StarExecCommand` header) |
| `/secure/add/job` | POST | Create quick job |
| `/secure/upload/jobXML` | POST | Upload job XML |
| `/secure/upload/benchmarks` | POST | Upload benchmarks |
| `/secure/upload/solvers` | POST | Upload solvers |
| `/services/delete/{type}` | POST | Delete primitives |
| `/services/delete/picture/{type}/{id}` | POST | Delete profile/space picture |

---

## Notes for StarExec Miami Instance

- **Base URL (production example)**: `https://starexec.acorn.miami.edu/starexec`
- **Session timeout**: 60 minutes
- **Max upload size**: 50MB for job XML
- **Supported archive formats**: .zip, .tar, .tgz

## Job and Pair Output Downloads

Use `GET /secure/download` with the session cookie and one of these output types:

| `type` | Target parameter | Result |
|---|---|---|
| `j_outputs` | `id`: positive job ID | Job output ZIP |
| `jp_output` | `id`: positive pair ID | Pair output ZIP |
| `jp_outputs` | `id[]`: comma-separated positive pair IDs from one job | Pair output ZIP |

For job output, optional `since` and `lastTimestamp` retain their signed 32-bit
completion-ID and signed 64-bit timestamp formats, respectively. Query parameter
brackets must be URL-encoded when constructing a bulk request.

Incremental clients send the previous `Max-Completion` cookie as `since` and the
previous `Last-Modified` date, converted to epoch milliseconds, as `lastTimestamp`.
A poll with no new completed pairs or newer running output returns 304 without a
response body. Newly completed pairs still return their output even when their
file modification times are at or before that timestamp.

| Condition | HTTP response |
|---|---|
| Authorized existing output | Existing ZIP response and contents |
| Absent target or insufficient visibility | 404, `Output not found.` |
| Malformed IDs, filters or a bulk request spanning visible jobs | 400 |
| Database or output-generation failure detected before response commit | 500, `Failed to generate download` |

Output errors use `Cache-Control: no-store` and the encoded status-message cookie
consumed by StarExecCommand. Missing and inaccessible targets use the same message
and cookie value. Permission checks precede archive creation and repeat before
export; internal diagnostics stay in server logs. This response policy does not
promise equal request timing.
Once response bytes have been committed, a later transport failure cannot replace
the HTTP status; clients must also verify that the ZIP was received completely.

Successful exports, CSV/XML downloads, reproducibility manifests and existing
anonymous-link and method restrictions retain their own contracts. In particular,
an anonymous link does not authorize job output downloads, and mixing `anonId`
with a sequential `id` remains a bad request.

The uniform 404 choice follows
[RFC 9110 section 15.5.5](https://www.rfc-editor.org/rfc/rfc9110.html#section-15.5.5).
Explicit cache prevention follows
[RFC 9111 section 5.2.2.5](https://www.rfc-editor.org/rfc/rfc9111.html#section-5.2.2.5).
