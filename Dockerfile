# syntax=docker/dockerfile:1
# ==============================================================================
# Stage 1: Compile SCSS/CSS Assets
# ==============================================================================
FROM docker.io/library/node:24-alpine AS assets

LABEL stage=assets

WORKDIR /build

# Copy package files first (better caching)
COPY package.json package-lock.json* ./

# Install dependencies (npm ci for deterministic builds)
RUN npm ci --silent

# Copy CSS sources
COPY starexec-app/src/main/webapp/css ./src/main/webapp/css

# Compile SCSS to CSS
RUN npx sass --style=compressed --load-path src/main/webapp/css src/main/webapp/css

# ==============================================================================
# Stage 2: Compile runsolver (separate stage for build tools)
# ==============================================================================
FROM docker.io/library/alpine:3.24 AS runsolver-builder

WORKDIR /build

# Install build dependencies
RUN apk upgrade --no-cache && \
    apk add --no-cache build-base

# Build runsolver from the source vendored in this repository.
#
# This stage used to curl runsolver-3.4.1.tar.bz2 from cril.univ-artois.fr with no
# checksum and no pinned digest, while RunSolverSource/ sat in the repo referenced by no
# COPY at all. runsolver is the instrument every recorded measurement comes from, so its
# provenance is not a packaging detail: the audit of its output format, units and exit
# behaviour was performed against the vendored tree, and the shipped binary was only
# assumed to match it. Building the vendored tree makes the audited source the shipped
# binary, and removes a network fetch from the image build.
COPY starexec-app/src/main/java/org/starexec/config/sge/RunSolverSource/ ./src/

RUN set -eux; \
    cd src; \
    # The repo carries committed build artifacts (runsolver, runsolver.o,
    # SignalNames.o). Never link against those -- build from source every time.
    rm -f ./*.o runsolver; \
    # Patches, applied fail-closed. A sed whose pattern stops matching is a silent
    # no-op, so each anchor is asserted first: under set -e a failed grep aborts the
    # build rather than shipping a binary that quietly missed a patch.
    #
    # NUMA support is removed because the headers are absent in this image, and
    # 'long long' becomes 'long' to compile under this toolchain.
    grep -q 'long long mem,memFree;' runsolver.cc; \
    sed -i 's/long long mem,memFree;/long mem,memFree;/g' runsolver.cc; \
    grep -q -- '-DWITH_NUMA' Makefile; \
    sed -i 's/-DWITH_NUMA//g' Makefile; \
    grep -q -- '-lnuma' Makefile; \
    sed -i 's/-lnuma//g' Makefile; \
    make; \
    # Smoke test: a binary that cannot report its own version is not one to ship.
    ./runsolver --version; \
    mkdir -p /tmp/runsolver-output; \
    cp runsolver /tmp/runsolver-output/runsolver; \
    chmod +x /tmp/runsolver-output/runsolver; \
    # Provenance, so a recorded result can name the instrument that produced it.
    ./runsolver --version | head -1 > /tmp/runsolver-output/runsolver.version; \
    sha256sum runsolver | cut -d' ' -f1 > /tmp/runsolver-output/runsolver.sha256

# ==============================================================================
# Stage 3: Build Credential Handler for Tomcat lib
# ==============================================================================
FROM docker.io/library/maven:3.9-eclipse-temurin-17-alpine AS credential-handler

WORKDIR /build
COPY .mvn ./.mvn
COPY tomcat-credential-handler/pom.xml ./pom.xml
COPY tomcat-credential-handler/src ./src
RUN --mount=type=cache,id=starexec-m2,target=/root/.m2/repository,sharing=locked \
    mvn -s .mvn/settings.xml clean package -B -q

# ==============================================================================
# Stage 4: Build Application with Maven (Multi-Module Structure)
# ==============================================================================
FROM docker.io/library/maven:3.9-eclipse-temurin-17-alpine AS builder

LABEL stage=builder

WORKDIR /build

# Set Maven options for faster builds in containers
ENV MAVEN_OPTS="-XX:+TieredCompilation -XX:TieredStopAtLevel=1 -Xmx3g"

# Copy Maven resolver throttling/retry config and POM/NPM files for dependency caching
COPY .mvn ./.mvn
COPY pom.xml ./
COPY starexec-app/pom.xml ./starexec-app/

# Copy package files to both root and module directory (frontend-maven-plugin needs it in module dir)
COPY package.json package-lock.json* ./
COPY package.json package-lock.json* ./starexec-app/

# Download dependencies
RUN --mount=type=cache,id=starexec-m2,target=/root/.m2/repository,sharing=locked \
    mvn -s .mvn/settings.xml dependency:go-offline -B -pl starexec-app

# Copy source code
COPY starexec-app/src ./starexec-app/src

# Copy compiled CSS from assets stage
COPY --from=assets /build/src/main/webapp/css ./starexec-app/src/main/webapp/css

# Build metadata using ARG (no git dependency needed)
ARG BUILD_DATE=unknown
ARG VCS_REF=unknown
ARG VERSION=unknown

RUN mkdir -p /build/build-metadata && \
    echo "BUILD_VERSION=${VERSION}" > /build/build-metadata/build-info.properties && \
    echo "BUILD_DATE=${BUILD_DATE}" >> /build/build-metadata/build-info.properties && \
    echo "VCS_REF=${VCS_REF}" >> /build/build-metadata/build-info.properties && \
    echo "BUILD_USER=docker" >> /build/build-metadata/build-info.properties

# Build the WAR (skip tests to speed iteration)
RUN --mount=type=cache,id=starexec-m2,target=/root/.m2/repository,sharing=locked \
    mvn -s .mvn/settings.xml clean install -DskipTests -Dmaven.test.skip=true -Dskip.sass=true -B -V -pl starexec-app && \
    mkdir -p /build/output && \
    cp starexec-app/target/starexec.war /build/output/starexec.war

# ==============================================================================
# Stage 5: Runtime - Tomcat with Security Hardening
# ==============================================================================
# Use a glibc-based JRE runtime: OpenJDK built against musl (Alpine) does not
# enable SecureDirectoryStream, which DescriptorDirectory requires for
# symlink/TOCTOU-safe stage status ingestion. Stage 2's runsolver is statically
# linked so runsolver-parity with docker/job-runner.Dockerfile is preserved.
FROM docker.io/library/eclipse-temurin:17-jre-noble

LABEL maintainer="StarExec Team" \
    org.opencontainers.image.title="StarExec" \
    org.opencontainers.image.description="Logic solver evaluation platform" \
    org.opencontainers.image.vendor="StarExec"

# Rebuild the package layer on every CI build.
#
# Refreshing the apt index and running upgrade with a BUILD_DATE-keyed marker
# avoids shipping stale package versions from a cached runtime layer when
# Ubuntu security updates publish after the previous CI run.
ARG BUILD_DATE=unknown

# Install runtime dependencies
# - bash: Required for job execution scripts
# - curl: Health checks and downloads
# - ca-certificates: HTTPS/TLS support
# - tzdata: Timezone data
# - tini: Init process for proper signal handling
# - tcsh: Alternative shell (solver requirements)
# - unzip: WAR/archive extraction
# - util-linux: Provides flock (with -w option) and lscpu for job scripts
# - postgresql-client: PostgreSQL client for database connectivity
# - procps: Provides ps command with -p option for process monitoring
# - sudo: Required by job execution scripts to switch to sandbox users
# - file: Required by Util.isBinaryFile(), used by the configuration details page
# - libstdc++6: C++ standard library (required by dynamically linked solvers)
# - libgcc-s1: GCC runtime library
RUN echo "package layer built for ${BUILD_DATE}" > /etc/starexec-package-layer && \
    export DEBIAN_FRONTEND=noninteractive && \
    apt-get update && \
    apt-get upgrade -y && \
    apt-get install -y --no-install-recommends \
    bash \
    curl \
    ca-certificates \
    tzdata \
    tini \
    tcsh \
    unzip \
    tar \
    gzip \
    git \
    util-linux \
    postgresql-client \
    procps \
    sudo \
    file \
    libstdc++6 \
    libgcc-s1 && \
    # Restore legacy tcsh behavior: don't error on non-matching globs
    echo "set nonomatch" > /etc/csh.env && \
    echo "set nonomatch" >> /etc/csh.cshrc && \
    rm -rf /var/lib/apt/lists/*

# Verify critical tools for job execution
RUN which flock lscpu psql ps sudo file && \
    flock --version && \
    lscpu --version && \
    psql --version && \
    ps --version && \
    sudo --version && \
    file --version

# Verify PostgreSQL client tools required for migration checks are present
RUN echo "Verifying PostgreSQL client tools for migrations..." && \
    which pg_isready || { echo "ERROR: pg_isready not found - required for migration DB checks"; exit 1; } && \
    pg_isready --version && \
    echo "✅ pg_isready verified successfully"

# Database migrations are handled by EmbeddedFlywayLauncher (in the application WAR)
# which uses flyway-core from the Maven dependency (included in WEB-INF/lib).
# This approach keeps the container image smaller and avoids bundling the Flyway CLI.

# Create non-root user and group (replace Noble's pre-created UID/GID 1000 ubuntu account)
RUN if id -u ubuntu >/dev/null 2>&1; then userdel -r ubuntu; fi && \
    if getent group ubuntu >/dev/null 2>&1; then groupdel ubuntu; fi && \
    groupadd -g 1000 starexec && \
    useradd -m -u 1000 -g starexec -s /bin/bash starexec

# Set environment variables
ENV CATALINA_HOME=/opt/tomcat \
    TOMCAT_VERSION=10.1.62 \
    JAVA_OPTS="-Djava.security.egd=file:/dev/./urandom -Djava.awt.headless=true -Xms512m -Xmx2048m -XX:+UseG1GC -XX:+UseStringDeduplication" \
    STAREXEC_DATA_DIR=/var/starexec/data \
    STAREXEC_LOG_DIR=/var/log/starexec \
    PATH="/home/starexec/bin:${PATH}"

# Download, verify and install Tomcat
RUN cd /tmp && \
    curl -fsSL -o tomcat.tar.gz "https://archive.apache.org/dist/tomcat/tomcat-10/v${TOMCAT_VERSION}/bin/apache-tomcat-${TOMCAT_VERSION}.tar.gz" && \
    curl -fsSL -o tomcat.tar.gz.sha512 "https://archive.apache.org/dist/tomcat/tomcat-10/v${TOMCAT_VERSION}/bin/apache-tomcat-${TOMCAT_VERSION}.tar.gz.sha512" && \
    echo "$(awk '{print $1}' tomcat.tar.gz.sha512)  tomcat.tar.gz" | sha512sum -c - && \
    tar xzf tomcat.tar.gz && \
    mv apache-tomcat-${TOMCAT_VERSION} ${CATALINA_HOME} && \
    rm tomcat.tar.gz tomcat.tar.gz.sha512 && \
    # Remove default webapps for security (clear ROOT so Tomcat's default favicon/assets are removed)
    rm -rf ${CATALINA_HOME}/webapps/examples \
    ${CATALINA_HOME}/webapps/docs \
    ${CATALINA_HOME}/webapps/manager \
    ${CATALINA_HOME}/webapps/host-manager \
    ${CATALINA_HOME}/webapps/ROOT && \
    # Create minimal ROOT webapp with loading page placeholder
    mkdir -p ${CATALINA_HOME}/webapps/ROOT && \
    # Create necessary directories
    mkdir -p ${STAREXEC_DATA_DIR} ${STAREXEC_LOG_DIR} && \
    mkdir -p /app/backend /app/work /app/data /app/sandbox && \
    mkdir -p /app/data/jobin /app/data/jobout /app/data/pictures && \
    # Avoid creating a top-level /starexec directory here so we can create a top-level
    # symlink to the webapp at /starexec later during WAR expansion.
    # Set permissions
    chown -R starexec:starexec ${CATALINA_HOME} ${STAREXEC_DATA_DIR} ${STAREXEC_LOG_DIR} \
    /app/backend /app/work /app/data /app/sandbox

# Copy runsolver binary from builder stage
COPY --from=runsolver-builder /tmp/runsolver-output/runsolver /usr/local/bin/runsolver
RUN chmod +x /usr/local/bin/runsolver && \
    chown root:root /usr/local/bin/runsolver

# Provenance of the measurement instrument, carried into the runtime image so a recorded
# result can be traced to the binary that produced it. Every timing and memory figure in
# the database comes from this executable.
COPY --from=runsolver-builder /tmp/runsolver-output/runsolver.version /usr/local/share/runsolver.version
COPY --from=runsolver-builder /tmp/runsolver-output/runsolver.sha256 /usr/local/share/runsolver.sha256

# Copy GetComputerInfo binary for system monitoring
# Note: /home/starexec permissions are set later after sandbox users are added to the starexec group
COPY scripts/GetComputerInfo /usr/local/bin/GetComputerInfo
RUN chmod +x /usr/local/bin/GetComputerInfo && \
    chown root:root /usr/local/bin/GetComputerInfo && \
    mkdir -p /home/starexec/bin && \
    ln -s /usr/local/bin/GetComputerInfo /home/starexec/bin/GetComputerInfo && \
    chown -R starexec:starexec /home/starexec/bin

# Copy BCrypt credential handler to Tomcat lib (needed for Realm initialization)
COPY --from=credential-handler /build/target/starexec-credential-handler-2.1.0.jar ${CATALINA_HOME}/lib/

# Copy WAR from builder and expand it
COPY --from=builder --chown=starexec:starexec /build/output/starexec.war ${CATALINA_HOME}/webapps/starexec.war

# Expand WAR file to allow runtime configuration modification
RUN cd ${CATALINA_HOME}/webapps && \
    mkdir -p starexec && \
    cd starexec && \
    unzip -q ../starexec.war && \
    rm ../starexec.war && \
    # Create symlink for STAREXEC_ROOT
    ln -sf ${CATALINA_HOME}/webapps/starexec /starexec && \
    chown -R starexec:starexec ${CATALINA_HOME}/webapps/starexec /starexec

# Copy migration SQL files into the image to ensure they are available
# at container startup (avoid race with WAR expansion). These will be used
# by the embedded Flyway launcher executed from the entrypoint.
COPY --from=builder --chown=starexec:starexec /build/starexec-app/src/main/resources/db/migration /app/migrations
RUN chmod -R a+r /app/migrations && chown -R starexec:starexec /app/migrations || true

# Copy default pictures (only the files needed)
COPY --from=builder /build/starexec-app/src/main/resources/static/default-pics/* /app/data/pictures/
RUN chmod -R a+r /app/data/pictures && \
    chown -R starexec:starexec /app/data/pictures

# Copy external configuration assets
COPY --from=builder /build/starexec-app/src/main/java/org/starexec/config/ /config/
RUN chown -R starexec:starexec /config

# Copy build metadata
COPY --from=builder --chown=starexec:starexec /build/build-metadata/build-info.properties /tmp/build-info.properties

# Copy loading page and StarExec favicons for Tomcat ROOT
COPY --chown=starexec:starexec docker/loading.html ${CATALINA_HOME}/webapps/ROOT/index.html
COPY --chown=starexec:starexec starexec-app/src/main/webapp/images/favicon.ico ${CATALINA_HOME}/webapps/ROOT/favicon.ico
COPY --chown=starexec:starexec starexec-app/src/main/webapp/images/favicon.svg ${CATALINA_HOME}/webapps/ROOT/favicon.svg

# Copy entrypoint and configuration scripts
COPY --chown=starexec:starexec docker/entrypoint.sh /usr/local/bin/entrypoint.sh
COPY --chown=starexec:starexec docker/migrations.sh /usr/local/bin/migrations.sh
COPY --chown=starexec:starexec docker/sync-sge-scripts.sh /usr/local/bin/sync-sge-scripts.sh
RUN chmod +x /usr/local/bin/entrypoint.sh /usr/local/bin/migrations.sh /usr/local/bin/sync-sge-scripts.sh

# Create sandbox users for job execution
RUN groupadd -g 2001 starexec1 && \
    useradd -M -u 2001 -g starexec1 -s /bin/bash starexec1 && \
    groupadd -g 2002 starexec2 && \
    useradd -M -u 2002 -g starexec2 -s /bin/bash starexec2

# Configure sudo for passwordless execution (required for job execution)
# Restrictions applied:
#   - Job execution: Can only run /bin/bash, /bin/sh as starexec1/starexec2
#   - File ownership: Can only use /bin/chown (path validated by app)
#   - No NOPASSWD on unrestricted commands
#   - All commands use absolute paths (prevents PATH manipulation)
#
# See docker/sudoers-starexec for full configuration and security justification
# See DOCKER_SECURITY_DESIGN.md for threat model
COPY docker/sudoers-starexec /etc/sudoers.d/starexec
RUN chmod 0440 /etc/sudoers.d/starexec && \
    visudo -c -f /etc/sudoers.d/starexec

# Set proper permissions for sandbox directory so all users can access it
# Add sandbox users to starexec group to allow shared access
RUN usermod -a -G starexec starexec1 && \
    usermod -a -G starexec starexec2 && \
    chmod g+rwxs /app/sandbox && \
    chmod g+rwxs /app/work && \
    # Set group-based permissions for /home/starexec (sandbox users need access to bin/)
    # Using group permissions instead of world-readable for better security
    chmod 750 /home/starexec && \
    chmod 750 /home/starexec/bin && \
    # Private application-only upload staging root (0700, outside runner-writable roots)
    mkdir -p /var/lib/starexec/uploads-private && \
    chown root:root /var/lib/starexec && \
    chmod 0755 /var/lib/starexec && \
    chown starexec:starexec /var/lib/starexec/uploads-private && \
    chmod 0700 /var/lib/starexec/uploads-private

# Security hardening - Update Tomcat server.xml and bound Tomcat log retention
# Sets connection limits to prevent resource exhaustion while allowing slow large uploads and clean error responses,
# caps AccessLogValve retention at 14 days, and lowers JULI AsyncFileHandler retention from 90 to 30 days.
RUN sed -i 's/port="8080"/port="8080" maxThreads="200" minSpareThreads="10" disableUploadTimeout="false" connectionUploadTimeout="600000" maxSwallowSize="52428800"/' ${CATALINA_HOME}/conf/server.xml && \
    sed -i 's/className="org.apache.catalina.valves.AccessLogValve" directory="logs"/className="org.apache.catalina.valves.AccessLogValve" directory="logs" maxDays="14"/' ${CATALINA_HOME}/conf/server.xml && \
    grep -q 'AccessLogValve.*maxDays="14"' ${CATALINA_HOME}/conf/server.xml && \
    sed -i 's/\.maxDays = 90/.maxDays = 30/g' ${CATALINA_HOME}/conf/logging.properties && \
    grep -q '\.maxDays = 30' ${CATALINA_HOME}/conf/logging.properties

# Health check.
# Uses the readiness endpoint rather than liveness: nothing here restarts on
# unhealthy, so this status is read by humans and by compose `depends_on:
# service_healthy`, and both want "can it actually serve?" rather than "is the
# process up?". It must not be `/starexec/` -- Tomcat serves that page happily
# with a dead database, so the old check reported healthy through an outage.
HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
    CMD curl -f http://localhost:8080/starexec/public/health/readiness || exit 1

# Expose port
EXPOSE 8080

# Switch to non-root user
USER starexec

# Set working directory
WORKDIR ${CATALINA_HOME}

# Use tini as init process (handles signals properly)
ENTRYPOINT ["/usr/bin/tini", "--"]

# Start with entrypoint script
CMD ["/usr/local/bin/entrypoint.sh"]
