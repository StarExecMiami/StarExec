# Developer Guide

Complete guide to setting up a StarExec development environment and contributing to the project.

## Overview

This guide covers:

- Development environment setup
- Building from source
- Running tests
- Code structure overview
- Contribution workflow
- Debugging techniques

---

## Quick Start

```bash
# Clone repository
git clone https://github.com/StarExecMiami/StarExec.git
cd StarExec
git checkout containerised

# Start development environment
make start

# Access at http://localhost:7827/starexec
# Default credentials: admin:admin
```

---

## Prerequisites

### Required

| Tool | Version | Purpose |
|------|---------|---------|
| Java JDK | 17+ | Application runtime and compilation. The build compiles with `--release 17`, so a newer JDK works, but it must be a full JDK that ships `lib/ct.sym` |
| Maven | 3.8+ | Build system |
| Podman | 4.0+ | Container runtime |
| Git | 2.0+ | Version control |

### Optional

| Tool | Version | Purpose |
|------|---------|---------|
| Node.js | 24 LTS | SCSS compilation and JS regression tests (`node --test`) |
| PostgreSQL client | 15+ | Direct database access |
| IntelliJ IDEA / VS Code | Latest | IDE with Java support |

### Installation

#### Ubuntu/Debian

```bash
# Java and Maven
sudo apt-get update
sudo apt-get install -y openjdk-17-jdk maven

# Podman
sudo apt-get install -y podman catatonit passt fuse-overlayfs

# Optional: Node.js 24 LTS
curl -fsSL https://deb.nodesource.com/setup_24.x | sudo -E bash -
sudo apt-get install -y nodejs

# Optional: PostgreSQL client
sudo apt-get install -y postgresql-client
```

#### macOS

```bash
# Homebrew
brew install openjdk@17 maven podman

# Add Java to PATH
echo 'export PATH="/opt/homebrew/opt/openjdk@17/bin:$PATH"' >> ~/.zshrc

# Optional
brew install node@24 postgresql@15
```

#### Verify Installation

```bash
java --version    # Should show 17+
mvn --version     # Should show 3.8+
podman --version  # Should show 4.0+
node --version    # Should show 24+ (optional)
```

---

## Project Structure

```
StarExec/
├── starexec-app/                 # Live Maven module
│   ├── src/
│   │   ├── main/
│   │   │   ├── java/org/starexec/  # Java source code
│   │   │   │   ├── app/            # Bootstrap, filters, RESTServices/RESTHelpers
│   │   │   │   ├── backend/        # Execution backends (Local, Podman, K8s, legacy)
│   │   │   │   ├── command/        # CLI (StarExecCommand)
│   │   │   │   ├── config/         # EnvironmentConfig
│   │   │   │   ├── constants/      # Constants (DB, R, Web, PaginationQueries)
│   │   │   │   ├── data/           # database/ (DAOs), security/, to/ (models)
│   │   │   │   ├── jobs/           # Job management
│   │   │   │   ├── logger/         # StarLogger
│   │   │   │   ├── migration/      # Migration helpers
│   │   │   │   ├── servlets/       # HTTP endpoints (HealthCheck, Upload*, ...)
│   │   │   │   └── util/           # Utilities
│   │   │   ├── resources/db/migration/  # Flyway migrations (V0001..V0137, R__*.sql)
│   │   │   └── webapp/             # Web resources
│   │   │       ├── css/            # SCSS stylesheets
│   │   │       ├── js/             # JavaScript
│   │   │       ├── images/         # Static images
│   │   │       └── secure/         # JSP pages
│   │   └── test/java/              # JUnit 5 unit and integration tests
│   └── pom.xml                     # Application Maven configuration
├── tomcat-credential-handler/    # Independent BCrypt CredentialHandler JAR (v2.1.0)
├── sql/                            # Audit/repair SQL scripts (not migrations)
├── charts/starexec/                # Helm chart
├── scripts/                        # DevOps, release, and mysql2pg scripts
├── docker/                         # Container entrypoints and job scripts
├── docs/                           # Documentation
├── Dockerfile                      # Container build (noble glibc runtime)
├── Makefile                        # DevOps automation
├── pom.xml                         # Parent Maven configuration
└── docker-compose.yml              # Docker Compose config
```

---

## Building from Source

### Development Build

```bash
# Build with Maven (uses cache)
mvn clean package -DskipTests

# Build container image
make build

# Build without cache (slower, fresh build)
make build-fresh
```

### Production Build

```bash
# Build production image with registry tag (uses IMAGE_VERSION, default 2.6.0)
make build-prod IMAGE_VERSION=2.6.0
```

### Security Considerations: Cache Freshness

Note: Relying entirely on cached images via `--pull=missing` means your local environment will not receive upstream security patches for base images (Debian/Ubuntu, Alpine, OpenJDK, Node.js). If a CVE is published for `eclipse-temurin:17-jre-noble`, `alpine:3.24`, or `node:24-alpine`, your cached copy remains vulnerable.

**Recommendation:** Run `make build-fresh` periodically (at minimum weekly, ideally before each major feature branch or CI merge) to ensure parity with the CI environment and receive upstream security patches.

```bash
# Refresh base images and rebuild
make build-fresh
```

### Build Artifacts

| Artifact | Location | Description |
|----------|----------|-------------|
| WAR file | `starexec-app/target/starexec.war` | Deployable web application |
| CLI archive | `starexec-app/target/starexeccommand.zip` | StarExecCommand CLI distribution |
| Container | `starexec:latest` | Container image |
| Helm chart | `charts/starexec/` | Kubernetes deployment |

### Common Build Issues

#### Maven Out of Memory

```bash
export MAVEN_OPTS="-Xmx2g"
mvn clean package
```

#### SCSS Compilation Fails

```bash
# Ensure Node.js 24+ is installed
node --version

# Install local npm devDependencies (Dart Sass 1.69.5 + stylelint)
npm ci

# Compile all SCSS files using package.json (--load-path is required for partials)
npm run sass-build
```

#### Java Version Mismatch

```bash
# Check Java version
java --version

# Set JAVA_HOME
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk
export PATH=$JAVA_HOME/bin:$PATH
```

---

## Running the Application

### With Makefile (Recommended)

```bash
# Start development environment
make start

# Stop environment
make stop

# View logs
make logs

# Check status
make status

# Complete reset: deletes every volume of the environment (database and
# files) and the image
make reset ENV=dev
```

### With Docker Compose

```bash
# Start
docker compose up --build

# Stop
docker compose down

# Start over with empty volumes: -v deletes every volume of the stack,
# the database and the files alike
docker compose down -v && docker compose up --build
```

### Manual Run (Advanced)

```bash
# Start PostgreSQL
podman run -d --name starexec-postgres \
  -e POSTGRES_USER=starexec \
  -e POSTGRES_PASSWORD=starexec \
  -e POSTGRES_DB=starexec \
  -p 5432:5432 \
  postgres:15

# Run the application (recommended paths)
make build && make start LOCAL=1   # Podman deployment of your checkout
# or
docker compose up --build  # Docker Compose

# Manual WAR deployment: build with
#   mvn -pl starexec-app clean package -DskipTests
# then deploy starexec-app/target/starexec.war to a Tomcat 10.1 container (Jakarta EE 10; Tomcat 9 cannot run it).
```

---

## Running Tests

StarExec enforces **JUnit 5** (`org.junit.jupiter.api.*`) via the `jupiter-only` Maven Enforcer rule.

### Java Unit Tests

```bash
# Main application suite (fast, runs without external DB/containers)
mvn -q test -f starexec-app/pom.xml

# Credential handler module
mvn -q test -f tomcat-credential-handler/pom.xml

# Specific test class or method
mvn -q test -f starexec-app/pom.xml -Dtest=LocalBackendTests
mvn -q test -f starexec-app/pom.xml -Dtest=LocalBackendExecutionHostTest#someMethod
```

### Frontend & Script Tests

```bash
# JavaScript UI and security regression suite
node --test scripts/tests/*.test.cjs

# Python script and mysql2pg unit suite
python3 -m pytest -q scripts/

# Shell syntax check
for s in scripts/*.sh; do bash -n "$s"; done
```

### Skip Tests During Build

```bash
mvn package -DskipTests
```

### Test Coverage

```bash
mvn test jacoco:report -pl starexec-app
# Report at: starexec-app/target/site/jacoco/index.html
```

### Integration Tests

```bash
# Runs *IT.java integration tests (container-backed tests skip automatically if no runtime is available)
mvn verify -pl starexec-app -Pit
```

---

## Code Style

### Java Style Guide

- **Indentation**: 4 spaces (no tabs)
- **Line length**: 120 characters max
- **Naming**:
  - Classes: `PascalCase`
  - Methods/variables: `camelCase`
  - Constants: `SCREAMING_SNAKE_CASE`
- **Braces**: Same line as statement
- **Imports**: No wildcards, organize by package

### Formatter and Linter

Neither runs as part of the build; run them before opening a pull request.

```bash
mvn spotless:check -pl starexec-app   # report files that are not formatted
mvn spotless:apply -pl starexec-app   # format them
mvn pmd:check -pl starexec-app        # lint; results in starexec-app/target/pmd.xml
```

- **Formatter**: Spotless with palantir-java-format, which produces the style above. It only
  looks at files that differ from `origin/containerised`, because most existing sources predate
  it; a file you touch is formatted as a whole, so expect a larger diff the first time. Compare
  against another ref with `-Dspotless.ratchetFrom=<ref>`. The ref must exist locally: fetch it
  first in a shallow clone.
- **Linter**: PMD with the small rule set in `config/pmd/ruleset.xml` (defects and dead code,
  not style). It reports without failing while existing findings remain; add
  `-Dpmd.failOnViolation=true` to make it fail.

### Example

```java
package org.starexec.example;

import org.starexec.data.database.Common;

public class ExampleClass {
    private static final int MAX_RETRIES = 3;

    public void processJob(int jobId) {
        if (jobId <= 0) {
            throw new IllegalArgumentException("Invalid job ID: " + jobId);
        }

        for (int i = 0; i < MAX_RETRIES; i++) {
            if (tryProcess(jobId)) {
                return;
            }
        }
    }

    private boolean tryProcess(int jobId) {
        // Use Common.query / Common.runInTransaction for JDBC access
        return Common.update("{CALL SomeProcedure(?)}", stmt -> stmt.setInt(1, jobId));
    }
}
```

### JavaScript Style

- Use ES6+ features
- Prefer `const` over `let`
- Use template literals for string interpolation
- Document public APIs with JSDoc

### SCSS Style

- Use variables for colors and spacing
- Follow BEM naming convention
- Keep specificity low
- Use component-based organization

---

## Database Development

### Accessing the Database

```bash
# Via Makefile
make db-shell

# Direct access
podman exec -it starexec-postgres psql -U starexec
```

### Creating Migrations

1. Create a new file in `starexec-app/src/main/resources/db/migration/` using the next sequential version (v2.6.0 ends at `V0137`):
   ```bash
   touch starexec-app/src/main/resources/db/migration/V{next_version}__Description_of_change.sql
   ```

2. Add SQL statements (always schema-qualify objects under `starexec` and never use `CREATE INDEX CONCURRENTLY`, which deadlocks Flyway's transaction):
   ```sql
   -- V0138__Add_job_priority.sql
   ALTER TABLE starexec.jobs ADD COLUMN priority INTEGER NOT NULL DEFAULT 0;
   CREATE INDEX idx_jobs_priority ON starexec.jobs(priority);
   ```

3. Test migration:
   ```bash
   make stop && make start
   make db-status
   ```

### Migration Best Practices

- **One concern per migration**
- **Never modify existing applied versioned migrations**
- **Never use `CREATE INDEX CONCURRENTLY`** (see [Database Standards](DATABASE_STANDARDS.md))
- **Test backwards compatibility** (both fresh install and populated upgrade)
- **Include rollback comments** (for manual rollback if needed)

### Viewing Migration Status

```bash
make db-status

# Or directly
make db-shell
SELECT * FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 10;
```

---

## IDE Setup

### IntelliJ IDEA

1. **Import Project**
   - File → Open → Select `pom.xml`
   - Choose "Open as Project"

2. **Configure JDK**
   - File → Project Structure → Project SDK → 17+

3. **Install Plugins**
   - Lombok (if used)
   - CheckStyle-IDEA
   - Database Navigator

4. **Run Configuration**
   - Add Tomcat Local Server
   - Deploy `starexec:war exploded`
   - Set context path: `/starexec`

### VS Code

1. **Install Extensions**
   - Extension Pack for Java
   - Spring Boot Extension Pack
   - Docker

2. **Configure Java**
   ```json
   // settings.json
   {
     "java.configuration.runtimes": [
       {
         "name": "JavaSE-17",
         "path": "/usr/lib/jvm/java-17-openjdk",
         "default": true
       }
     ]
   }
   ```

3. **Debugging**
   ```json
   // launch.json
   {
     "type": "java",
     "name": "Debug StarExec",
     "request": "attach",
     "hostName": "localhost",
     "port": 5005
   }
   ```

---

## Debugging

### Remote Debugging

```bash
# Start with debug port
export JAVA_OPTS="-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005"
make start

# Connect IDE to localhost:5005
```

### Log-Based Debugging

`org.starexec` is already configured at `DEBUG` level in `starexec-app/src/main/resources/logback.xml` (while `SessionFilter`, `SessionUtil`, and `Permissions` stay at `INFO` to avoid per-request noise). To inspect debug logs from a running Podman deployment:

```bash
# Tail debug logs (already enabled in logback.xml)
make logs-app | grep DEBUG
```

For runtime tuning via environment variables (such as `STAREXEC_BACKEND_TYPE`), set them in the Helm values `env:` map (or `docker-compose.yml`), not by exporting shell variables before `make start`.

### Database Debugging

```bash
# Enable SQL logging
make db-shell
ALTER SYSTEM SET log_statement = 'all';
SELECT pg_reload_conf();

# View PostgreSQL logs
make logs-postgres
```

### Frontend Debugging

1. Open browser Developer Tools (F12)
2. Check Console for JavaScript errors
3. Use Network tab for API calls
4. Use Sources tab for breakpoints

---

## Contribution Workflow

### 1. Fork and Clone

```bash
# Fork on GitHub
# Clone your fork
git clone https://github.com/YOUR_USERNAME/StarExec.git
cd StarExec

# Add upstream remote
git remote add upstream https://github.com/StarExecMiami/StarExec.git
```

### 2. Create Feature Branch

```bash
# Sync with upstream
git fetch upstream
git checkout containerised
git merge upstream/containerised

# Create feature branch
git checkout -b feature/my-feature
```

### 3. Make Changes

```bash
# Make your changes
# Write tests
# Run tests
mvn test

# Build and test locally (LOCAL=1 deploys the image you just built)
make stop && make build && make start LOCAL=1
```

### 4. Commit Changes

```bash
# Stage changes
git add .

# Commit with descriptive message
git commit -m "feat: add job priority feature

- Add priority column to jobs table
- Update job submission to accept priority
- Add priority sorting in job queue

Closes #123"
```

### Commit Message Format

```
type(scope): subject

body (optional)

footer (optional)
```

Types:
- `feat`: New feature
- `fix`: Bug fix
- `docs`: Documentation
- `style`: Formatting (no code change)
- `refactor`: Code restructuring
- `test`: Adding tests
- `chore`: Maintenance

### 5. Push and Create PR

```bash
# Push to your fork
git push origin feature/my-feature

# Create Pull Request on GitHub
# Target: containerised branch
```

### 6. Address Review Comments

```bash
# Make requested changes
git add .
git commit -m "fix: address review comments"
git push origin feature/my-feature
```

---

## Testing Guidelines

### Unit Tests

- Test individual components in isolation
- Mock external dependencies
- Aim for 80% code coverage

```java
@Test
public void testJobSubmission_validJob_returnsId() {
    // Arrange
    Job job = new Job();
    job.setName("Test Job");
    
    // Act
    int jobId = jobManager.submit(job);
    
    // Assert
    assertTrue(jobId > 0);
}
```

### Integration Tests

- Test component interactions
- Use test database
- Clean up after tests

### End-to-End Tests

- Test complete user flows
- Use Selenium or similar
- Run in CI pipeline

---

## Makefile Reference

```bash
# Build
make build              # Build container image
make build-fresh        # Build without cache
make build-prod         # Production build

# Deployment
make start              # Start environment with the registry's latest image
make start LOCAL=1      # Start environment with the image from make build
make stop               # Stop environment
make status             # Check status
make logs               # View logs
make reset              # Delete all data and the image

# Database
make db-shell           # Database CLI
make db-status          # Migration status
make db-dump            # Create backup

# Volumes
make volumes-create     # Create volumes
make volumes-backup     # Backup volumes
make volumes-restore    # Restore volumes

# Maintenance
make clean-podman       # Clean containers
make clean-cache        # Clear build cache
make lint               # Lint Helm charts
```

See `make help` for complete list.

---

## Troubleshooting Development Issues

### Build Fails

```bash
# Clear Maven cache
rm -rf ~/.m2/repository/org/starexec
mvn clean package -U
```

### Container Won't Start

```bash
# Check logs
podman logs starexec-app

# Redeploy; volumes and their data are kept
make stop && make start ENV=dev

# Last resort: delete every volume of the environment and the image
make reset ENV=dev
```

### Database Issues

`make volumes-delete` has no `VOLUMES=` option: it deletes all five volumes of
the environment, files included, so there is no database-only reset. To start
the development environment over with empty volumes:

```bash
make stop
make volumes-backup ENV=dev   # optional copy, taken while stopped
make volumes-delete ENV=dev   # asks you to type DELETE
make volumes-create ENV=dev
make start ENV=dev            # migrations run on startup
```

### Port Already in Use

```bash
# Find process
sudo lsof -i :7827

# Use different port
make deploy-podman APP_PORT=8080
```

---

## Resources

### Documentation

- **[Architecture](ARCHITECTURE.md)** - System design
- **[API Guide](API_GUIDE.md)** - REST API reference
- **[Configuration](CONFIGURATION.md)** - Configuration options
- **[Troubleshooting](TROUBLESHOOTING.md)** - Common issues
- **[Test Resources](test-resources.md)** - Maven test profiles and test-data fixtures
- **[Database Standards](DATABASE_STANDARDS.md)** - Schema conventions and FK constraints
- **[CPU Partition Scheduling](cpu-partition-scheduling.md)** - CPU pinning for reproducible benchmark results

### External Resources

- [Maven Documentation](https://maven.apache.org/guides/)
- [Podman Documentation](https://docs.podman.io/)
- [PostgreSQL Documentation](https://www.postgresql.org/docs/)
- [Java 17 Documentation](https://docs.oracle.com/en/java/javase/17/)

### Getting Help

- **Issues**: [GitHub Issues](https://github.com/StarExecMiami/StarExec/issues)
- **Discussions**: [GitHub Discussions](https://github.com/StarExecMiami/StarExec/discussions)
- **Contributing**: [CONTRIBUTING.md](../CONTRIBUTING.md)

---

## Next Steps

After setting up your development environment:

1. **Explore the codebase** - Start with `starexec-app/src/main/java/org/starexec/app/`
2. **Run the tests** - `mvn test`
3. **Pick a good first issue** - Look for `good first issue` label
4. **Join discussions** - Participate in GitHub discussions
5. **Submit a PR** - Start with documentation or small fixes
