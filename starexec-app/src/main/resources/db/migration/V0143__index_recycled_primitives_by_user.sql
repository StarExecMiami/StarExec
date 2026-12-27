-- V0143: Covering partial indexes for per-user active recycle bin summaries.
--
-- GetUserTrashSummary aggregates COUNT(*) and SUM(disk_size) for a user's
-- recycled, non-deleted benchmarks and solvers. Users may own hundreds of
-- thousands of active benchmarks while keeping only a small subset in the
-- trash bin. Indexing only WHERE recycled = true AND deleted = false with
-- INCLUDE (disk_size) keeps index size minimal and allows PostgreSQL to serve
-- per-user trash summaries via an Index-Only Scan without heap fetches.

CREATE INDEX IF NOT EXISTS idx_benchmarks_user_recycled_active
    ON starexec.benchmarks (user_id)
    INCLUDE (disk_size)
    WHERE recycled = true AND deleted = false;

CREATE INDEX IF NOT EXISTS idx_solvers_user_recycled_active
    ON starexec.solvers (user_id)
    INCLUDE (disk_size)
    WHERE recycled = true AND deleted = false;
