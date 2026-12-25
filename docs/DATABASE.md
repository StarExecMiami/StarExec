# Database Guide

Complete guide to PostgreSQL database operations for StarExec.

## Overview

StarExec uses PostgreSQL 15+ as its primary database. This guide covers:

- Database administration
- Flyway migrations
- Backup and restore
- Performance tuning
- Common operations

---

## Quick Reference

```bash
# Open database shell
make db-shell

# Check migration status
make db-status

# Create database dump
make db-dump

# Run migrations manually
make migrate-podman

# Repair migration history
make migrate-repair
```

---

## Database Architecture

### Schema Overview

StarExec's database contains these primary tables:

| Table | Purpose |
|-------|---------|
| `users` | User accounts and authentication |
| `spaces` | Hierarchical space organization |
| `solvers` | Uploaded solver programs |
| `benchmarks` | Problem files for testing |
| `jobs` | Job definitions and metadata |
| `job_pairs` | Individual solver-benchmark pairs |
| `configurations` | Solver configurations |
| `processors` | Pre/post processors |
| `queues` | Execution queues |

### Entity Relationships

```
users ─┬── spaces ─┬── solvers ─── configurations
       │           ├── benchmarks
       │           └── jobs ─── job_pairs
       │
       └── permissions
```

---

## Connection Configuration

### Environment Variables

| Variable | Default | Description |
|----------|---------|-------------|
| `STAREXEC_DB_HOST` | `localhost` | Database hostname |
| `STAREXEC_DB_PORT` | `5432` | Database port |
| `STAREXEC_DB_NAME` | `starexec` | Database name |
| `STAREXEC_DB_USER` | `starexec` | Database username |
| `STAREXEC_DB_PASSWORD` | *(required)* | Database password |

### Connection String

```
jdbc:postgresql://${STAREXEC_DB_HOST}:${STAREXEC_DB_PORT}/${STAREXEC_DB_NAME}
```

### Testing Connection

```bash
# Via Makefile
make db-shell

# Direct connection
podman exec -it starexec-postgres psql -U starexec

# From host (if port is exposed)
psql -h localhost -p 5432 -U starexec -d starexec
```

---

## Flyway Migrations

### How Migrations Work

StarExec uses [Flyway](https://flywaydb.org/) for database schema management:

1. SQL migration files are stored in `starexec-app/src/main/resources/db/migration/`
2. Files are named: `V{version}__{description}.sql`
3. Flyway tracks applied migrations in `flyway_schema_history`
4. Migrations run automatically on application startup

### Migration File Naming

```
V0001__baseline_schema.sql      # Version 1
V0002__seed_minimal_data.sql    # Version 2
V0003__schema_change_1_1.sql    # Version 3
V0137__ordinary_output_reservations.sql  # Latest migration in v2.6.0
V0142__add_upload_job_phase_and_bytes.sql # Latest migration on containerised
```

### Notable Migrations

| Migration | Description |
|-----------|-------------|
| `V0001__baseline_schema.sql` | Full schema baseline |
| `V0021__bcrypt_only_passwords.sql` | BCrypt password migration |
| `V0025__batch_rerun_and_indexes.sql` | PL/pgSQL function `RerunJobPairsBatch(int[])` for efficient batch job pair resets (replaces N+1 loop) |
| `V0026__add_missing_indexes.sql` | 13 performance indexes on hot-path columns; uses regular `CREATE INDEX` inside Flyway's transaction. `CONCURRENTLY` is deliberately avoided because it deadlocks against Flyway's advisory lock (see the migration header). |
| `V0110__fix_fk_delete_actions.sql` | Rebuilds legacy foreign keys with explicit `ON DELETE` behavior (`SET DEFAULT`, `RESTRICT`, `CASCADE`, `SET NULL`) and documents intentionally unconstrained historical snapshot columns |
| `V0111__pipeline_anon_fk_constraints.sql` | Adds `solver_pipelines.user_id → users.id ON DELETE CASCADE` and documents why `anonymous_links.primitive_id` remains polymorphic and intentionally unconstrained |

### Repeatable Procedures and Status Guards

The repeatable migration `R__procedures_and_views.sql` contains several
critical status-management routines. Recent hardening added a shared
`starexec.IsTerminalPairStatus(INT)` function and uses it to prevent
illegal state regressions.

- `starexec.UpdatePairStatus(_jobPairId, _statusCode)` now rejects any
  transition from a terminal pair status back to a non-terminal status.
- `starexec.UpdatePairStatusPrecise(_pairId, _stageNumber, _terminalStatus,
  _notReachedStatus)` applies the same downgrade guard while updating the
  pair-level status and stage rows atomically.
- `starexec.SetBrokenPairStatus(_pairId, _current_status, _new_status)` now
  performs an atomic compare-and-set update (`WHERE status_code =
  _current_status`) so stale reads do not overwrite a pair that changed since
  the caller last observed it. Terminal updates still insert into
  `job_pair_completion` and complete the parent job when no active pairs
  remain.

These guards exist to preserve the integrity of solver result accounting and
prevent races from moving completed benchmark runs back into an earlier state.

### Checking Migration Status

```bash
# Via Makefile
make db-status

# Via database
make db-shell
SELECT * FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 10;
```

### Running Migrations Manually

```bash
# Run pending migrations
make migrate-podman

# This is rarely needed - migrations run on startup
```

### Repairing Failed Migrations

If a migration fails partway through:

```bash
# Repair Flyway schema history
make migrate-repair

# Then restart to retry migrations
make stop && make start
```

### Creating New Migrations

1. Create a new file in `starexec-app/src/main/resources/db/migration/`:
   ```bash
   touch starexec-app/src/main/resources/db/migration/V{next_version}__Description.sql
   ```

2. Add SQL statements (schema-qualified under `starexec`):
   ```sql
   -- V0143__Add_job_priority.sql
   ALTER TABLE starexec.jobs ADD COLUMN priority INTEGER NOT NULL DEFAULT 0;
   CREATE INDEX idx_jobs_priority ON starexec.jobs(priority);
   ```

   Migrations must not use `CREATE INDEX CONCURRENTLY`: it deadlocks against
   Flyway's advisory lock (see `V0026__add_missing_indexes.sql` for the full
   explanation). Use regular `CREATE INDEX`, which runs inside Flyway's transaction.

3. Test locally:
   ```bash
   make stop && make start
   make db-status
   ```

---

## Backup and Restore

### Creating Backups

#### Logical Backup (Recommended)

```bash
# Via Makefile (creates SQL dump)
make db-dump

# Output: backups/starexec-db-20250115-120000.sql

# Manual backup
podman exec starexec-postgres pg_dump -U starexec starexec > backup.sql
```

#### Custom Format (Faster Restore)

```bash
podman exec starexec-postgres \
  pg_dump -U starexec -Fc starexec > backup.dump
```

#### Compressed Backup

```bash
podman exec starexec-postgres \
  pg_dump -U starexec starexec | gzip > backup.sql.gz
```

### Restoring Backups

The app and PostgreSQL run in one pod, and `make stop` removes the whole pod, PostgreSQL
included. Stop only the app container. There is no `postgres` role: the database superuser is
`STAREXEC_DB_USER` (default `starexec`).

```bash
# starexec-app and starexec-postgres, or starexec-pod-app and starexec-pod-postgres with Helm
APP=$(podman ps --format '{{.Names}}' | grep -E '^starexec(-pod)?-app$')
PG=$(podman ps --format '{{.Names}}' | grep -E '^starexec(-pod)?-postgres$')
```

#### From SQL Dump

A plain SQL dump restores into an empty database. Restored over the live one, it fails on every
object that already exists and leaves a mix of old and new rows. These commands delete the
current database, so dump it first (`make db-dump`).

```bash
podman stop "$APP"

podman exec "$PG" psql -U starexec -d postgres -c "DROP DATABASE starexec;"
podman exec "$PG" psql -U starexec -d postgres -c "CREATE DATABASE starexec OWNER starexec;"
podman exec -i "$PG" psql -U starexec -d starexec -v ON_ERROR_STOP=1 < backup.sql

podman start "$APP"
```

#### From Custom Format

```bash
podman stop "$APP"
podman exec -i "$PG" pg_restore -U starexec -d starexec --clean --if-exists < backup.dump
podman start "$APP"
```

### Automated Backups

Create a cron job:

```bash
# /etc/cron.d/starexec-db-backup
0 3 * * * starexec cd /opt/starexec && make db-dump >> /var/log/starexec-backup.log 2>&1
```

---

## Common Operations

### User Management

```sql
-- List all users
SELECT u.id, u.email, u.first_name, u.last_name, ur.role
FROM starexec.users u
LEFT JOIN starexec.user_roles ur ON ur.email = u.email;

-- Reset user password (hash required from application)
-- Use application UI or API instead

-- Suspend / restore user (`starexec.users` has no `enabled` column; roles live in `starexec.user_roles`)
UPDATE starexec.user_roles SET role = 'suspended' WHERE email = 'user@example.com';
UPDATE starexec.user_roles SET role = 'user' WHERE email = 'user@example.com';

-- Check admin users
SELECT u.id, u.email
FROM starexec.users u
JOIN starexec.user_roles ur ON ur.email = u.email
WHERE ur.role = 'admin';
```

### Job Management

```sql
-- Count pairs by status (a job's status comes from its pairs;
-- jobs.status_code is never updated and stays 0)
SELECT status_code, COUNT(*)
FROM job_pairs
GROUP BY status_code
ORDER BY status_code;

-- Jobs with pairs enqueued (2) or running (4) that were submitted more than
-- 24 hours ago
SELECT jp.job_id, j.name, jp.status_code, COUNT(*) AS pairs,
       MIN(jp.queuesub_time) AS oldest_submission
FROM job_pairs jp
JOIN jobs j ON j.id = jp.job_id
WHERE NOT j.deleted
  AND jp.status_code IN (2, 4)
  AND jp.queuesub_time < NOW() - INTERVAL '24 hours'
GROUP BY jp.job_id, j.name, jp.status_code
ORDER BY oldest_submission;
```

Stop or remove jobs from the job page (Pause, Delete), not with `UPDATE` or
`DELETE`. Delete stops the job's running pairs, removes its pairs and its
output directory, and gives its disk usage back to the owner's quota. Setting
`status_code` in SQL stops nothing and overwrites results that were already
recorded. Deleting `job_pairs` rows cascades into eight tables of results,
while the output files and the quota charge stay behind.

### Space Management

```sql
-- List root spaces
SELECT id, name FROM spaces WHERE parent_id IS NULL;

-- Count items in space
SELECT 
  (SELECT COUNT(*) FROM solvers WHERE space_id = ?) as solvers,
  (SELECT COUNT(*) FROM benchmarks WHERE space_id = ?) as benchmarks,
  (SELECT COUNT(*) FROM jobs WHERE primary_space = ?) as jobs;

-- Find orphaned resources
SELECT id, name FROM solvers 
WHERE space_id NOT IN (SELECT id FROM spaces);
```

### Storage Statistics

```sql
-- Database size
SELECT pg_size_pretty(pg_database_size('starexec'));

-- Table sizes
SELECT 
  tablename,
  pg_size_pretty(pg_total_relation_size('starexec.' || tablename)) as size
FROM pg_tables 
WHERE schemaname = 'starexec'
ORDER BY pg_total_relation_size('starexec.' || tablename) DESC;

-- Row counts
SELECT 
  'users' as table_name, COUNT(*) FROM users
UNION ALL SELECT 'jobs', COUNT(*) FROM jobs
UNION ALL SELECT 'job_pairs', COUNT(*) FROM job_pairs
UNION ALL SELECT 'solvers', COUNT(*) FROM solvers
UNION ALL SELECT 'benchmarks', COUNT(*) FROM benchmarks;
```

---

## Performance Tuning

### PostgreSQL Configuration

For production workloads, adjust `postgresql.conf`:

```ini
# Memory (adjust based on available RAM)
shared_buffers = 1GB              # 25% of RAM
effective_cache_size = 3GB        # 75% of RAM
work_mem = 64MB                   # Per-operation memory
maintenance_work_mem = 256MB      # For VACUUM, CREATE INDEX

# Connections
max_connections = 100

# Write Ahead Log
wal_buffers = 64MB
checkpoint_completion_target = 0.9

# Query Planning
random_page_cost = 1.1            # For SSD storage
effective_io_concurrency = 200   # For SSD storage

# Logging
log_min_duration_statement = 1000 # Log queries > 1 second
```

### Index Optimization

Performance-critical indexes on `job_pairs`, `jobs`, `solvers`, `configurations`,
`benchmarks`, `logins`, `job_spaces`, and `jobpair_stage_data` are created automatically
by Flyway migration **V0026** using regular `CREATE INDEX` (not `CONCURRENTLY`). Do not create them
manually — Flyway will detect duplicate index names and fail.

To diagnose missing indexes on other columns:

```sql
-- Find tables with high sequential scan counts (candidates for new indexes)
SELECT 
  schemaname, tablename, 
  seq_scan, seq_tup_read,
  idx_scan, idx_tup_fetch
FROM pg_stat_user_tables
WHERE seq_scan > 1000
ORDER BY seq_tup_read DESC;
```

### Query Analysis

```sql
-- Enable timing
\timing on

-- Explain slow query
EXPLAIN ANALYZE 
SELECT * FROM job_pairs 
WHERE job_id = 123 
AND status_code = 7;

-- Find slow queries (if pg_stat_statements enabled)
SELECT query, calls, mean_time, total_time
FROM pg_stat_statements
ORDER BY mean_time DESC
LIMIT 10;
```

### Maintenance

```sql
-- Reclaim space from deleted rows
VACUUM FULL;

-- Update query planner statistics
ANALYZE;

-- Rebuild all indexes
REINDEX DATABASE starexec;

-- Check for bloat
SELECT 
  schemaname, tablename,
  pg_size_pretty(pg_total_relation_size(schemaname||'.'||tablename)) as total_size,
  pg_size_pretty(pg_relation_size(schemaname||'.'||tablename)) as table_size,
  pg_size_pretty(pg_indexes_size(schemaname||'.'||tablename::regclass)) as index_size
FROM pg_tables
WHERE schemaname = 'starexec'
ORDER BY pg_total_relation_size(schemaname||'.'||tablename) DESC;
```

---

## Troubleshooting

### Connection Refused

```bash
# Check if PostgreSQL is running
podman ps | grep postgres

# Check PostgreSQL logs
make logs-postgres

# Test connection
podman exec starexec-postgres pg_isready

# Verify network
podman network inspect starexec-net
```

### Authentication Failed

```bash
# Verify password is set
echo $STAREXEC_DB_PASSWORD

# Check pg_hba.conf authentication
podman exec starexec-postgres cat /var/lib/postgresql/data/pg_hba.conf

# Reset password (the superuser is STAREXEC_DB_USER; there is no postgres role)
podman exec starexec-postgres psql -U starexec -c \
  "ALTER USER starexec WITH PASSWORD 'new-password';"
```

### Migration Failure

```bash
# Check Flyway status
make db-status

# View migration history
make db-shell
SELECT * FROM flyway_schema_history WHERE success = false;

# Repair and retry
make migrate-repair
make stop && make start
```

### Database Locked

```sql
-- Find blocking queries
SELECT pid, usename, query, state, wait_event
FROM pg_stat_activity 
WHERE state = 'active';

-- Terminate blocking query (use with caution)
SELECT pg_terminate_backend(pid);

-- Find locks
SELECT 
  l.locktype, l.mode, l.granted,
  a.usename, a.query
FROM pg_locks l
JOIN pg_stat_activity a ON l.pid = a.pid
WHERE NOT l.granted;
```

### Out of Disk Space

```sql
-- Check database size
SELECT pg_size_pretty(pg_database_size('starexec'));

-- Find largest tables
SELECT tablename, pg_size_pretty(pg_total_relation_size('starexec.' || tablename))
FROM pg_tables WHERE schemaname = 'starexec'
ORDER BY pg_total_relation_size('starexec.' || tablename) DESC
LIMIT 10;

-- Jobs using the most disk; delete them from the job page, which also removes
-- their files and gives the space back to the owner's quota
SELECT id, name, user_id, pg_size_pretty(disk_size) AS size, completed
FROM jobs
WHERE NOT deleted
ORDER BY disk_size DESC NULLS LAST
LIMIT 20;

-- Avoid VACUUM FULL on a full disk: it writes a new copy of the table before
-- it releases the old one, and locks the table against every query meanwhile
```

### Slow Queries

```sql
-- Enable slow query logging
ALTER SYSTEM SET log_min_duration_statement = 500;
SELECT pg_reload_conf();

-- Check current long-running queries
SELECT pid, now() - query_start as duration, query
FROM pg_stat_activity
WHERE state = 'active' AND now() - query_start > interval '5 seconds';
```

---

## Security

### Password Management

```bash
# Use password file (recommended)
echo "secure-password" > /run/secrets/db-password
chmod 600 /run/secrets/db-password
export STAREXEC_DB_PASSWORD_FILE=/run/secrets/db-password
```

### Network Security

```sql
-- Restrict connections (pg_hba.conf)
# Only allow from application container
host    starexec    starexec    10.88.0.0/16    scram-sha-256
# Deny all other connections
host    all         all         0.0.0.0/0       reject
```

### Audit Logging

```sql
-- Enable logging of all statements (verbose)
ALTER SYSTEM SET log_statement = 'all';
SELECT pg_reload_conf();

-- Or just DDL and modifications
ALTER SYSTEM SET log_statement = 'mod';
SELECT pg_reload_conf();
```

### SSL/TLS

```bash
# Enable SSL in PostgreSQL
# In postgresql.conf:
ssl = on
ssl_cert_file = '/var/lib/postgresql/server.crt'
ssl_key_file = '/var/lib/postgresql/server.key'

# Application connection string
jdbc:postgresql://host:5432/starexec?ssl=true&sslmode=require
```

---

## Monitoring

### Health Checks

```sql
-- Simple health check
SELECT 1;

-- Connection count
SELECT count(*) FROM pg_stat_activity;

-- Replication lag (if applicable)
SELECT 
  client_addr,
  state,
  sent_lsn - write_lsn AS write_lag,
  sent_lsn - flush_lsn AS flush_lag,
  sent_lsn - replay_lsn AS replay_lag
FROM pg_stat_replication;
```

### Key Metrics

```sql
-- Active connections
SELECT count(*) FROM pg_stat_activity WHERE state = 'active';

-- Cache hit ratio (should be > 99%)
SELECT 
  sum(heap_blks_hit) / (sum(heap_blks_hit) + sum(heap_blks_read)) as ratio
FROM pg_statio_user_tables;

-- Transaction rate
SELECT xact_commit + xact_rollback as total_transactions
FROM pg_stat_database WHERE datname = 'starexec';

-- Deadlocks
SELECT deadlocks FROM pg_stat_database WHERE datname = 'starexec';
```

---

## High Availability

### Streaming Replication Setup

Primary server:

```sql
-- Create replication user
CREATE USER replicator WITH REPLICATION PASSWORD 'repl-password';

-- postgresql.conf
wal_level = replica
max_wal_senders = 3
wal_keep_size = 1GB
```

Standby server:

```bash
# Initialize from primary
pg_basebackup -h primary -U replicator -D /var/lib/postgresql/data -P

# standby.signal file
touch /var/lib/postgresql/data/standby.signal

# postgresql.conf
primary_conninfo = 'host=primary user=replicator password=repl-password'
```

### Failover

```bash
# Promote standby to primary
podman exec postgres-standby pg_ctl promote
```

---

## Related Documentation

- **[Configuration Reference](CONFIGURATION.md)** - Database environment variables
- **[Volume Management](VOLUMES.md)** - Database backups with volumes
- **[Deployment Guide](DEPLOYMENT.md)** - Initial database setup
- **[Troubleshooting](TROUBLESHOOTING.md)** - Common database issues
