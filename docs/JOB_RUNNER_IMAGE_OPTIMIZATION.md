# StarExec Job Runner Image Optimization & Runtime Inventory

This document explains the packaging strategy, runtime software inventory,
provenance guarantees, and measured size footprint of the container image built
from [`docker/job-runner.Dockerfile`](../docker/job-runner.Dockerfile)
(`ghcr.io/starexecmiami/starexec-job-runner`).

## Design Goals

1. **Minimal attack surface and predictable size:** Keep the Alpine 3.24 (`musl`)
   runtime image free of build toolchains (`gcc`, `g++`, `cmake`, `make`),
   database clients (`psql`), interactive GUI/X11 toolkits, and unnecessary
   network utilities (`iputils`, `bind-tools`).
2. **Solver and competition-script compatibility:** Ship the runtimes, shared
   libraries, and legacy compatibility paths required by ATP/SMT/TPTP solvers
   and StarExec harness scripts executing in isolated Kubernetes/Podman job pods.
3. **Reproducible instrumentation and zero rolling-repo drift:** Build both
   `runsolver` (from vendored source) and `swipl` (from a pinned official stable
   source tarball verified by SHA-256) on the exact same `alpine:3.24` base,
   without mixing Alpine `edge/testing` repositories.
4. **Fail-closed unprivileged execution:** Kubernetes job pods execute with
   `runAsNonRoot: true` (`uid=1000`), `readOnlyRootFilesystem: true`,
   `allowPrivilegeEscalation: false`, `capabilities.drop: [ALL]`, and writable
   `emptyDir` mounts only at `/tmp` and `HOME=/app/home`. The Dockerfile runs a
   fail-closed build-time smoke test as `starexec_user` (`uid=1000`) covering
   all runtimes, symlinks, and shared-library relocations.

## Multi-Stage Architecture

`docker/job-runner.Dockerfile` uses three stages on `docker.io/library/alpine:3.24`:

1. **`runsolver-builder`:** Compiles `runsolver` 3.4.1 from the vendored source
   under `starexec-app/src/main/java/org/starexec/config/sge/RunSolverSource/`
   at `WORKDIR /build`. Kept byte-identical to the application `Dockerfile`'s
   `runsolver-builder` stage and enforced by `.github/workflows/runsolver-parity.yml`.
2. **`swipl-builder`:** Downloads the pinned SWI-Prolog stable source archive
   (`SWIPL_VERSION=11.0.4`), verifies its SHA-256 digest via `sha256sum -c -`,
   and builds a headless release with CMake + Ninja (`samurai`), explicitly
   disabling documentation, tests, GUI/X11/Qt (`xpce`), Java (`JPL`), ODBC,
   Berkeley DB, Python (`Janus`), and TIPC. Strips man pages, CMake/pkg-config
   metadata, headers, demos, and static archives before staging into
   `/tmp/swipl-root/usr/local`. Because this stage is independent of
   `runsolver-builder`, BuildKit builds both stages in parallel and caches them
   independently.
3. **Runtime image:** Installs only required Alpine 3.24 packages, copies the
   built `runsolver`, headless `swipl`, and provenance files, creates legacy
   compatibility symlinks, and executes the non-root fail-closed smoke test.

## Runtime Software Inventory

| Component | Source / Package | Purpose | Compatibility Paths & Provenance |
|---|---|---|---|
| Base & shell utilities | `bash`, `coreutils`, `findutils`, `grep`, `sed`, `tcsh`, `procps-ng` | Entrypoint orchestration and solver scripts (`#!/bin/bash`, `#!/bin/tcsh`) | — |
| Native solver ABI & shared libs | `gcompat`, `libstdc++`, `libgcc`, `libcurl`, `gmp`, `libgomp`, `numactl` | C/C++/OpenMP/GMP/libcurl solver binaries and `runsolver` | — |
| Java 21 (headless) | `openjdk21-jre-headless` | JVM-based solvers (e.g., Leo-III) | `JAVA_HOME=/usr/lib/jvm/java-21-openjdk`, `/usr/local/bin/java` |
| Perl 5 | `perl` (`5.42.3-r0`) | Perl-based solver wrappers and TPTP scripts | `/usr/bin/perl` |
| Python 3 (stdlib) | `python3` (`3.14.11-r0`, full standard library, `PYTHONDONTWRITEBYTECODE=1`) | Python solver wrappers without third-party wheel bloat | `/usr/bin/python3`, symlink `/usr/local/bin/python -> /usr/bin/python3` |
| SWI-Prolog (headless) | Source build (`swipl-11.0.4.tar.gz`) + runtime libs (`libarchive`, `ossp-uuid-libs`, `pcre2`, `utf8proc`, `yaml`, plus shared `gmp`, `libncursesw`, `libssl3`, `libcrypto3`, `zlib`) | SWI-Prolog solvers with GMP arbitrary-precision arithmetic, `clpfd`, `lists`, `readutil`, `http/json`, `ssl`/`crypto`, `archive`, `pcre`, `yaml`, `uuid` | `/usr/local/bin/swipl`, symlink `/cluster/apps/swipl/bin/swipl -> /usr/local/bin/swipl`; `/usr/local/share/swipl.version`, `/usr/local/share/swipl.sha256` |
| Measurement & host info | `runsolver` 3.4.1 (vendored), `scripts/GetComputerInfo` (Bash) | CPU/memory/wallclock measurement and host metadata | `/usr/local/bin/runsolver`, `/usr/local/share/runsolver.{version,sha256}`; `/usr/local/bin/GetComputerInfo`, symlink `/home/starexec/bin/GetComputerInfo -> /usr/local/bin/GetComputerInfo` |

## Measured Image Size Evolution (`linux/amd64`)

Measured locally with Podman against the production baseline image
(`ghcr.io/starexecmiami/starexec-job-runner@sha256:173bd9ffa9f01018621ae940dd949f3e4b1f2bdbe48d0167d5235b548b5421a7`,
which includes OpenJDK 21 + `libcurl`/`gmp`/`libgomp` + `runsolver` + `GetComputerInfo`):

| Image Build | Uncompressed Size (Bytes) | Uncompressed Size (MiB) | Delta vs. Baseline |
|---|---:|---:|---:|
| Baseline (JRE 21 + native solver libs) | 228,746,960 | 218.15 MiB | — |
| With Perl 5.42 + Python 3.14 + SWI-Prolog 11.0.4 | 332,767,369 | 317.35 MiB | **+104,020,409 B (+99.20 MiB / +45.47%)** |

### Breakdown of the +99.20 MiB Delta

Measured via `/lib/apk/db/installed` diff (zero base-package version drift) and
`du -sb` on `/usr/local/lib/swipl`:

| Block | Installed Components | Size (Bytes) | Size (MiB) |
|---|---|---:|---:|
| **Perl 5.42.3** | `perl` (38.39 MiB) + `libbz2` (0.07 MiB, shared with `libarchive`) | 40,336,328 | 38.47 MiB |
| **Python 3.14.11** | `python3` (22.96 MiB) + `python3-pycache-pyc0` (11.56 MiB, precompiled stdlib bytecode beneficial under read-only rootfs) + `sqlite-libs` (1.59 MiB) + `mpdecimal`, `libexpat`, `gdbm`, `python3-ndbm`, `libpanelw` (0.44 MiB) | 38,314,797 | 36.54 MiB |
| **SWI-Prolog 11.0.4** | `/usr/local/lib/swipl` + provenance (19.31 MiB) + added runtime shared libs: `libarchive` + `xz-libs` + `lz4-libs` (1.02 MiB), `utf8proc` (0.34 MiB), `yaml` (0.10 MiB), `libmd` + `ossp-uuid-libs` (0.08 MiB) | 21,864,831 | 20.85 MiB |
| **Layer & filesystem metadata** | Tar headers, symlinks, APK DB, and directory alignment | 3,504,453 | 3.34 MiB |
| **Total delta** | | **104,020,409** | **99.20 MiB** |

> **Note on shared dependencies:** `gmp`, `pcre2`, `libncursesw`,
> `libssl3`, `libcrypto3`, `zlib`, `zstd-libs`, and `acl-libs` were already
> present in the baseline image (required by `bash`, `grep`, `libcurl`, and
> solver compatibility), so SWI-Prolog reuses them at zero additional byte cost.

## Security, Provenance, and Multi-Arch CI Notes

- **Vulnerability scanning & SBOM:** `.github/workflows/job-runner-publish.yml`
  generates BuildKit provenance and SPDX SBOM attestations and scans the image
  with Trivy (`CRITICAL,HIGH`, uploaded as SARIF). All Alpine APK packages
  (including `perl`, `python3`, and SWI-Prolog's dynamic libraries) are tracked
  automatically in the APK database. Because `swipl` itself is compiled from
  source, upstream SWI-Prolog advisories are tracked via the pinned
  `SWIPL_VERSION` / `SWIPL_SHA256` args and `/usr/local/share/swipl.{version,sha256}`
  provenance files (mirroring `runsolver`).
- **Multi-arch builds (`linux/amd64`, `linux/arm64`):** Pull-request validation
  builds native `linux/amd64` only. Branch pushes and `job-runner-v*` releases
  build both `linux/amd64` and `linux/arm64` via Buildx + QEMU with
  `cache-from: type=gha` and `cache-to: type=gha,mode=max`, so `swipl-builder`
  is cached across runs unless `SWIPL_VERSION`, `SWIPL_SHA256`, or the Alpine
  base changes.
- **Production rollout contract:** Isolated compute workers pull the job-runner
  image by immutable `linux/amd64` manifest digest with `IfNotPresent`
  (`charts/starexec/values-prod.yaml`, guarded by `ProductionJobRunnerPinTest`).
  Updating runtime software therefore follows a two-PR rollout:
  1. Merge the Dockerfile, test, and documentation changes so GitHub Actions
     publishes the new multi-arch image and `:latest` can be validated on staging
     (`starexec-dev`).
  2. Pre-load the validated `linux/amd64` digest onto isolated worker nodes and
     update `charts/starexec/values-prod.yaml` (and its regression pin tests) in
     a follow-up pin PR.

## Local Verification Commands

```bash
# Contract and CI workflow tests
pytest -v scripts/tests/test_dockerfile_runtime.py \
  scripts/tests/test_get_computer_info.py \
  scripts/test_runner_sarif_workflows.py
python3 scripts/check-job-runner-isolation.py

# Build image locally (runs build-time non-root fail-closed checks)
podman build -t starexec/job-runner:local -f docker/job-runner.Dockerfile .

# Hardened read-only non-root runtime verification
podman run --rm --read-only --cap-drop=ALL --security-opt=no-new-privileges \
  --tmpfs /tmp:rw,nosuid,nodev --tmpfs /app/home:rw,nosuid,nodev \
  -e HOME=/app/home -u 1000:1000 --entrypoint /bin/sh starexec/job-runner:local -eu -c '
    perl --version | head -n 2
    python --version && python3 --version
    /cluster/apps/swipl/bin/swipl --version
    /home/starexec/bin/GetComputerInfo -p --no-lookup THIS Model CPUModel OS
    runsolver --version | head -n 1
  '
```
