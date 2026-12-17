#!/usr/bin/env bash
# Staging post-deploy smoke test for quokka + n021.
#
# 1. Verifies HTTPS readiness (/public/health/readiness == 200) and clean app logs.
# 2. If smoke-job coordinates are configured, authenticates, submits one minimal
#    job on n021, waits for completion, and deletes the synthetic job on exit.

set -euo pipefail

STAREXEC_URL="${STAREXEC_URL:-https://quokka.acorn.miami.edu/starexec}"
READINESS_RETRIES="${READINESS_RETRIES:-12}"
READINESS_INTERVAL="${READINESS_INTERVAL:-5}"
JOB_POLL_RETRIES="${JOB_POLL_RETRIES:-36}"
JOB_POLL_INTERVAL="${JOB_POLL_INTERVAL:-5}"
CURL_INSECURE_TLS="${CURL_INSECURE_TLS:-false}"
ALLOW_INSECURE_HTTP="${ALLOW_INSECURE_HTTP:-false}"

# quokka/starexec enforces web.secureCookies=true; curl drops Secure cookies over plain HTTP.
if [[ "${STAREXEC_URL}" != https://* ]] && [ "${ALLOW_INSECURE_HTTP}" != "true" ]; then
  echo "[smoke][FAIL] STAREXEC_URL must use https:// because secureCookies=true (got '${STAREXEC_URL}')" >&2
  exit 1
fi

CURL_OPTS=()
if [ "${CURL_INSECURE_TLS}" = "true" ]; then
  echo "[smoke][WARN] CURL_INSECURE_TLS=true enabled for staging only"
  CURL_OPTS+=(-k)
fi
if [ -n "${CURL_RESOLVE:-}" ]; then
  CURL_OPTS+=(--resolve "${CURL_RESOLVE}")
fi

echo "[smoke] Checking HTTPS readiness at ${STAREXEC_URL}/public/health/readiness"
ready=0
attempt=0
while [ "$attempt" -lt "$READINESS_RETRIES" ]; do
  attempt=$((attempt + 1))
  code=$(curl "${CURL_OPTS[@]}" -sS -o /dev/null -w '%{http_code}' --max-time 10 "${STAREXEC_URL}/public/health/readiness" || true)
  if [ "$code" = "200" ]; then
    ready=1
    break
  fi
  echo "[smoke] Attempt ${attempt}/${READINESS_RETRIES}: HTTP ${code:-000}, waiting ${READINESS_INTERVAL}s..."
  sleep "$READINESS_INTERVAL"
done

if [ "$ready" -ne 1 ]; then
  echo "[smoke][FAIL] Readiness endpoint did not return HTTP 200" >&2
  exit 1
fi
echo "[smoke] Readiness HTTP 200 OK"

if command -v kubectl >/dev/null 2>&1 && [ -n "${KUBECONFIG:-}" ]; then
  LOGS=$(kubectl logs -n starexec deploy/starexec -c app --since=5m)
  if printf '%s\n' "$LOGS" | grep -E '\[MIGRATION\]\[FATAL\]|FlywayException|Application startup failed'; then
    echo "[smoke][FAIL] Fatal startup or migration error found in staging pod logs" >&2
    exit 1
  fi
  echo "[smoke] Staging pod logs clean"
fi

if [ -z "${SMOKE_USER:-}" ] || [ -z "${SMOKE_PASSWORD:-}" ] || \
   [ -z "${SMOKE_QUEUE_ID:-}" ] || [ -z "${SMOKE_SPACE_ID:-}" ] || \
   [ -z "${SMOKE_SOLVER_CONFIG_ID:-}" ] || [ -z "${SMOKE_BENCHMARK_ID:-}" ]; then
  echo "[smoke] Mini-job coordinates not fully configured; skipping synthetic job submission."
  exit 0
fi

COOKIE_JAR=$(mktemp)
JOB_ID=""
CSRF_TOKEN=""

cleanup() {
  if [ -n "$JOB_ID" ] && [ -n "$CSRF_TOKEN" ]; then
    echo "[smoke] Cleaning up synthetic job ${JOB_ID}"
    curl "${CURL_OPTS[@]}" -sS -b "$COOKIE_JAR" -c "$COOKIE_JAR" \
      -H "X-CSRF-Token: ${CSRF_TOKEN}" \
      -X POST \
      --data-urlencode "selectedIds[]=${JOB_ID}" \
      "${STAREXEC_URL}/services/delete/job" >/dev/null || true
  fi
  rm -f "$COOKIE_JAR"
}
trap cleanup EXIT

echo "[smoke] Authenticating smoke user over HTTPS"
curl "${CURL_OPTS[@]}" -fsS -c "$COOKIE_JAR" "${STAREXEC_URL}/secure/index.jsp" >/dev/null
curl "${CURL_OPTS[@]}" -fsS -b "$COOKIE_JAR" -c "$COOKIE_JAR" -L \
  --data-urlencode "j_username=${SMOKE_USER}" \
  --data-urlencode "j_password=${SMOKE_PASSWORD}" \
  "${STAREXEC_URL}/j_security_check" >/dev/null

CSRF_TOKEN=$(curl "${CURL_OPTS[@]}" -fsSL -b "$COOKIE_JAR" -c "$COOKIE_JAR" "${STAREXEC_URL}/secure/explore/spaces.jsp" \
  | sed -n 's/.*name="csrf-token" content="\([^"]*\)".*/\1/p' | head -n 1)
if [ -z "$CSRF_TOKEN" ]; then
  echo "[smoke][FAIL] Could not obtain CSRF token after login" >&2
  exit 1
fi

JOB_NAME="cd-smoke-$(date -u +%Y%m%d%H%M%S)"
echo "[smoke] Submitting synthetic mini-job '${JOB_NAME}' to queue ${SMOKE_QUEUE_ID} (space ${SMOKE_SPACE_ID})"
HEADERS_FILE=$(mktemp)
BODY_FILE=$(mktemp)
HTTP_SUBMIT=$(curl "${CURL_OPTS[@]}" -sS -D "$HEADERS_FILE" -o "$BODY_FILE" -w '%{http_code}' \
  -b "$COOKIE_JAR" -c "$COOKIE_JAR" \
  -H "X-CSRF-Token: ${CSRF_TOKEN}" \
  -X POST \
  --data-urlencode "name=${JOB_NAME}" \
  --data-urlencode "desc=Automated staging CD smoke test" \
  --data-urlencode "sid=${SMOKE_SPACE_ID}" \
  --data-urlencode "queue=${SMOKE_QUEUE_ID}" \
  --data-urlencode "cpuTimeout=30" \
  --data-urlencode "wallclockTimeout=60" \
  --data-urlencode "maxMem=1" \
  --data-urlencode "seed=0" \
  --data-urlencode "resultsInterval=0" \
  --data-urlencode "pause=no" \
  --data-urlencode "traversal=depth" \
  --data-urlencode "benchmarkingFramework=RUNSOLVER" \
  --data-urlencode "runChoice=choose" \
  --data-urlencode "benchChoice=choose" \
  --data-urlencode "configs=${SMOKE_SOLVER_CONFIG_ID}" \
  --data-urlencode "bench=${SMOKE_BENCHMARK_ID}" \
  "${STAREXEC_URL}/secure/add/job")

JOB_ID=$(grep -i '^Set-Cookie: New_ID=' "$HEADERS_FILE" | sed -E 's/.*New_ID=([0-9]+).*/\1/' | head -n 1 || true)
if [ -z "$JOB_ID" ]; then
  JOB_ID=$(grep -i '^Location:' "$HEADERS_FILE" | sed -nE 's/.*[?&]id=([0-9]+).*/\1/p' | head -n 1 || true)
fi
rm -f "$HEADERS_FILE" "$BODY_FILE"
if [ -z "$JOB_ID" ]; then
  echo "[smoke][FAIL] Job submission (HTTP ${HTTP_SUBMIT}) did not return New_ID cookie or job redirect" >&2
  exit 1
fi
echo "[smoke] Submitted job ID=${JOB_ID} (HTTP ${HTTP_SUBMIT}); resolving root job space"

JOB_SPACE_ID=$(curl "${CURL_OPTS[@]}" -fsS -b "$COOKIE_JAR" \
  "${STAREXEC_URL}/services/space/${JOB_ID}/jobspaces/false" \
  | jq -r '.[0].id // .id // empty' 2>/dev/null || true)
if [ -z "$JOB_SPACE_ID" ]; then
  echo "[smoke][FAIL] Could not resolve root jobSpaceId for job ${JOB_ID}" >&2
  exit 1
fi
echo "[smoke] Waiting for completion on worker node (jobSpaceId=${JOB_SPACE_ID})..."

poll=0
completed=0
pair_status=""
while [ "$poll" -lt "$JOB_POLL_RETRIES" ]; do
  poll=$((poll + 1))
  matrix_json=$(curl "${CURL_OPTS[@]}" -fsS -b "$COOKIE_JAR" \
    "${STAREXEC_URL}/services/matrix/finished/${JOB_SPACE_ID}/1" || true)
  # getFinishedJobPairsForMatrix returns MatrixJson { done, benchSolverConfigElementMap: { key -> { status, ... } } }.
  is_done=$(printf '%s' "$matrix_json" | jq -r '.done // false' 2>/dev/null || echo "false")
  pair_status=$(printf '%s' "$matrix_json" | jq -r '
      (.benchSolverConfigElementMap // {})
      | to_entries | map(.value.status // empty) | .[0] // ""
    ' 2>/dev/null || true)
  if [ "$is_done" = "true" ] && [ -n "$pair_status" ]; then
    lower_status=$(printf '%s' "$pair_status" | tr '[:upper:]' '[:lower:]')
    if [ "$lower_status" = "complete" ]; then
      completed=1
      break
    fi
    echo "[smoke][FAIL] Synthetic job ${JOB_ID} finished with non-complete status: ${pair_status}" >&2
    exit 1
  fi
  sleep "$JOB_POLL_INTERVAL"
done

if [ "$completed" -ne 1 ]; then
  echo "[smoke][FAIL] Synthetic job ${JOB_ID} did not complete (status=7 / complete) within timeout" >&2
  exit 1
fi
echo "[smoke] Synthetic mini-job ${JOB_ID} completed (status=7 / ${pair_status}) successfully"
