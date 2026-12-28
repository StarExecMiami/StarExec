-- V0144: Enforce a hard upper bound on upload_sessions.total_chunks at the database layer
-- so no session row can drive an unbounded generate_series() scan during chunk progress updates.
-- Uses NOT VALID so upgrades succeed immediately even if historical rows exist while
-- enforcing the bound on all new inserts and updates.

ALTER TABLE starexec.upload_sessions
    DROP CONSTRAINT IF EXISTS upload_sessions_total_chunks_max_check;

ALTER TABLE starexec.upload_sessions
    ADD CONSTRAINT upload_sessions_total_chunks_max_check
    CHECK (total_chunks <= 500000) NOT VALID;
