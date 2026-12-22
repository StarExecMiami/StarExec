-- Acquire build identities only after the caller has completed its job-stop sweep.
-- Refuse contention rather than wait while holding a different cascade lock order.
-- Within a single transaction, repeated calls for the same user skip redundant
-- full-table FOR UPDATE scans because LockUserJobLifecycle and row locks are
-- already held until commit/rollback (or savepoint rollback, which also reverts
-- the transaction-local GUC).
CREATE OR REPLACE FUNCTION starexec.lock_user_solver_storage_for_deletion(_user INTEGER)
RETURNS VOID AS $$
DECLARE
    _tx_token TEXT;
    _locked_tokens TEXT;
BEGIN
    IF _user IS NULL THEN
        RAISE EXCEPTION 'User % not found', _user USING ERRCODE='P0002';
    END IF;
    _tx_token := pg_current_xact_id()::text || ':' || _user::text;
    _locked_tokens := COALESCE(current_setting('starexec.locked_user_storage_tx', true), '');
    IF strpos(',' || _locked_tokens || ',', ',' || _tx_token || ',') > 0 THEN
        PERFORM id FROM starexec.users WHERE id=_user FOR UPDATE NOWAIT;
        IF NOT FOUND THEN RAISE EXCEPTION 'User % not found', _user USING ERRCODE='P0002'; END IF;
        RETURN;
    END IF;
    PERFORM starexec.LockUserJobLifecycle(_user);
    PERFORM id FROM starexec.jobs WHERE user_id=_user ORDER BY id FOR UPDATE NOWAIT;
    PERFORM jp.id FROM starexec.job_pairs jp JOIN starexec.jobs j ON j.id=jp.job_id
        WHERE j.user_id=_user ORDER BY jp.id FOR UPDATE OF jp NOWAIT;
    PERFORM a.pair_id FROM starexec.job_pair_attempts a
        JOIN starexec.job_pairs jp ON jp.id=a.pair_id JOIN starexec.jobs j ON j.id=jp.job_id
        WHERE j.user_id=_user ORDER BY a.pair_id FOR UPDATE OF a NOWAIT;
    PERFORM id FROM starexec.users WHERE id=_user FOR UPDATE NOWAIT;
    IF NOT FOUND THEN RAISE EXCEPTION 'User % not found', _user USING ERRCODE='P0002'; END IF;
    PERFORM id FROM starexec.solvers WHERE user_id=_user ORDER BY id FOR UPDATE NOWAIT;
    PERFORM set_config(
        'starexec.locked_user_storage_tx',
        CASE WHEN _locked_tokens = '' THEN _tx_token ELSE _locked_tokens || ',' || _tx_token END,
        true
    );
END;
$$ LANGUAGE plpgsql;

-- Expand a normalized absolute non-root path into all of its directory prefixes
-- including the path itself (e.g. '/a/b/c' -> '/a', '/a/b', '/a/b/c').
-- Used so path overlap checks can execute as Hash operations (HashSetOp Intersect)
-- rather than O(N*M) cross-joins over starts_with(...).
CREATE OR REPLACE FUNCTION starexec.path_ancestors(_path TEXT)
RETURNS SETOF TEXT
LANGUAGE SQL
IMMUTABLE
STRICT
ROWS 6
AS $$
    SELECT '/' || array_to_string(s.parts[1:idx], '/')
    FROM (SELECT string_to_array(substr(rtrim(_path, '/'), 2), '/') AS parts) s,
         generate_subscripts(s.parts, 1) AS idx
    WHERE left(_path, 1) = '/' AND rtrim(_path, '/') <> '';
$$;

-- Account deletion must not orphan retained bytes, charges or surviving inputs.
CREATE OR REPLACE FUNCTION starexec.assert_user_solver_storage_deletable(
    _user INTEGER, _roots TEXT[] DEFAULT ARRAY[]::TEXT[]) RETURNS VOID AS $$
DECLARE
    _paths TEXT[];
    _candidate_exact TEXT[];
    _candidate_ancestors TEXT[];
BEGIN
    PERFORM starexec.lock_user_solver_storage_for_deletion(_user);
    IF EXISTS (SELECT 1 FROM starexec.solver_build_helpers h WHERE h.owner_id=_user AND h.cleanup_finished_at IS NULL
        AND EXISTS (SELECT 1 FROM starexec.solver_build_artifacts a
            WHERE a.helper_benchmark_id=h.benchmark_id AND a.execution_token IS NOT NULL)) THEN
        RAISE EXCEPTION 'Managed build helper cleanup is unsettled' USING ERRCODE='55006';
    END IF;
    _paths := COALESCE(_roots,ARRAY[]::TEXT[]) || ARRAY(
        SELECT p FROM starexec.solvers s,
            unnest(ARRAY[s.path,s.build_source_path,
                CASE WHEN right(s.path,4)='_src' THEN s.path ELSE s.path || '_src' END]) p
        WHERE s.user_id=_user AND p IS NOT NULL);
    IF EXISTS (SELECT 1 FROM unnest(_paths) p WHERE p IS NULL OR left(p,1)<>'/' OR p='/'
        OR p ~ '(^|/)[.]{1,2}(/|$)' OR strpos(p,'//')>0 OR right(p,1)='/') THEN
        RAISE EXCEPTION 'User cleanup requires absolute normalized non-root paths' USING ERRCODE='55006';
    END IF;

    _candidate_exact := ARRAY(SELECT DISTINCT p FROM unnest(_paths) AS p);
    _candidate_ancestors := ARRAY(
        SELECT DISTINCT a
        FROM unnest(_candidate_exact) AS c,
             LATERAL starexec.path_ancestors(c) AS a
    );

    -- Two normalized absolute non-root paths A (protected) and B (candidate) satisfy
    -- (A = B OR starts_with(A, B || '/') OR starts_with(B, A || '/')) if and only if
    -- A is in ancestors(B) OR some ancestor of A is in B.
    -- Using INTERSECT guarantees PostgreSQL executes a HashSetOp Intersect regardless
    -- of cardinality estimates on unnest() expressions (avoiding Nested Loop fallbacks).
    IF cardinality(_candidate_exact) > 0 AND EXISTS (
        WITH active_helpers AS MATERIALIZED (
            SELECT DISTINCT rtrim(h.path, '/') AS path
            FROM starexec.solver_build_helpers h
            WHERE h.cleanup_finished_at IS NULL
              AND h.path IS NOT NULL
              AND left(h.path, 1) = '/'
              AND rtrim(h.path, '/') <> ''
              AND EXISTS (
                  SELECT 1 FROM starexec.solver_build_artifacts a
                  WHERE a.helper_benchmark_id = h.benchmark_id AND a.execution_token IS NOT NULL)
        )
        SELECT path FROM (
            SELECT path FROM active_helpers
            INTERSECT
            SELECT p AS path FROM unnest(_candidate_ancestors) AS p
        ) direct_overlap
        UNION ALL
        SELECT path FROM (
            SELECT ha AS path
            FROM active_helpers h,
                 LATERAL starexec.path_ancestors(h.path) AS ha
            INTERSECT
            SELECT p AS path FROM unnest(_candidate_exact) AS p
        ) ancestor_overlap
    ) THEN
        RAISE EXCEPTION 'Managed build helper cleanup is unsettled' USING ERRCODE='55006';
    END IF;

    IF EXISTS (
        SELECT 1 FROM starexec.solver_build_artifacts a
        WHERE (a.execution_token IS NOT NULL OR a.storage_root IS NOT NULL OR a.artifact_path IS NOT NULL)
          AND (a.state<>'DELETED' OR EXISTS (
              SELECT 1 FROM starexec.solvers s WHERE s.build_output_artifact_id=a.id))
          AND (a.origin_owner_id=_user OR EXISTS (
              SELECT 1 FROM starexec.solvers s WHERE s.user_id=_user AND s.id=a.origin_solver_id)))
        OR (cardinality(_candidate_exact) > 0 AND EXISTS (
            WITH artifact_protected AS MATERIALIZED (
                SELECT DISTINCT rtrim(p, '/') AS path
                FROM starexec.solver_build_artifacts a,
                     LATERAL unnest(ARRAY[a.source_path, a.staging_path, a.storage_root, a.artifact_path]) AS p
                WHERE (a.execution_token IS NOT NULL OR a.storage_root IS NOT NULL OR a.artifact_path IS NOT NULL)
                  AND (a.state<>'DELETED' OR EXISTS (
                      SELECT 1 FROM starexec.solvers s WHERE s.build_output_artifact_id=a.id))
                  AND p IS NOT NULL
                  AND left(p, 1) = '/'
                  AND rtrim(p, '/') <> ''
            )
            SELECT path FROM (
                SELECT path FROM artifact_protected
                INTERSECT
                SELECT p AS path FROM unnest(_candidate_ancestors) AS p
            ) direct_overlap
            UNION ALL
            SELECT path FROM (
                SELECT apa AS path
                FROM artifact_protected ap,
                     LATERAL starexec.path_ancestors(ap.path) AS apa
                INTERSECT
                SELECT p AS path FROM unnest(_candidate_exact) AS p
            ) ancestor_overlap
        ))
        OR EXISTS (
            SELECT 1 FROM starexec.jobpair_stage_data sd
            JOIN starexec.solvers s ON s.id=sd.solver_id
            JOIN starexec.job_pairs jp ON jp.id=sd.jobpair_id JOIN starexec.jobs j ON j.id=jp.job_id
            WHERE s.user_id=_user AND j.user_id IS DISTINCT FROM _user)
        OR (cardinality(_candidate_exact) > 0 AND EXISTS (
            WITH foreign_protected AS MATERIALIZED (
                SELECT DISTINCT rtrim(p, '/') AS path
                FROM starexec.solvers s,
                     LATERAL unnest(ARRAY[
                         s.path,
                         s.build_source_path,
                         CASE WHEN right(s.path, 4) = '_src' THEN s.path ELSE s.path || '_src' END
                     ]) AS p
                WHERE s.user_id IS DISTINCT FROM _user
                  AND p IS NOT NULL
                  AND left(p, 1) = '/'
                  AND rtrim(p, '/') <> ''
            )
            SELECT path FROM (
                SELECT path FROM foreign_protected
                INTERSECT
                SELECT p AS path FROM unnest(_candidate_ancestors) AS p
            ) direct_overlap
            UNION ALL
            SELECT path FROM (
                SELECT fpa AS path
                FROM foreign_protected fp,
                     LATERAL starexec.path_ancestors(fp.path) AS fpa
                INTERSECT
                SELECT p AS path FROM unnest(_candidate_exact) AS p
            ) ancestor_overlap
        )) THEN
        RAISE EXCEPTION 'Solver storage is still retained or referenced' USING ERRCODE='55006';
    END IF;
END;
$$ LANGUAGE plpgsql;
