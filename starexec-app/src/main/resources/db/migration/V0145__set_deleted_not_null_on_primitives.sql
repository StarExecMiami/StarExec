-- V0145: Enforce NOT NULL on starexec.benchmarks.deleted and starexec.solvers.deleted.
--
-- V0001 defined both columns as BOOLEAN DEFAULT FALSE (nullable), while application queries,
-- stored procedures (e.g. GetRecycledBenchmarkIds, GetRecycledSolverIds, GetUserTrashSummary),
-- and the V0143 partial indexes (WHERE recycled = true AND deleted = false) all rely on
-- non-null boolean semantics.
--
-- Paired with V0145__set_deleted_not_null_on_primitives.sql.conf (executeInTransaction=false)
-- so each phase commits independently and minimizes table lock duration on large installations:
--   1. ADD CONSTRAINT ... CHECK (deleted IS NOT NULL) NOT VALID  (brief SHARE ROW EXCLUSIVE)
--   2. VALIDATE CONSTRAINT                                       (SHARE UPDATE EXCLUSIVE scan)
--   3. ALTER COLUMN deleted SET NOT NULL                         (metadata-only in PG 12+)
--   4. DROP CONSTRAINT                                           (remove redundant CHECK)

-- ---------------------------------------------------------------------------
-- 1. starexec.benchmarks.deleted
-- ---------------------------------------------------------------------------
DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM pg_attribute
        WHERE attrelid = 'starexec.benchmarks'::regclass
          AND attname = 'deleted'
          AND NOT attisdropped
          AND NOT attnotnull
    ) AND NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conrelid = 'starexec.benchmarks'::regclass
          AND conname = 'benchmarks_deleted_not_null_chk'
    ) THEN
        ALTER TABLE starexec.benchmarks
            ADD CONSTRAINT benchmarks_deleted_not_null_chk
            CHECK (deleted IS NOT NULL) NOT VALID;
    END IF;
END $$;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conrelid = 'starexec.benchmarks'::regclass
          AND conname = 'benchmarks_deleted_not_null_chk'
          AND NOT convalidated
    ) THEN
        ALTER TABLE starexec.benchmarks
            VALIDATE CONSTRAINT benchmarks_deleted_not_null_chk;
    END IF;
END $$;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM pg_attribute
        WHERE attrelid = 'starexec.benchmarks'::regclass
          AND attname = 'deleted'
          AND NOT attisdropped
          AND NOT attnotnull
    ) THEN
        ALTER TABLE starexec.benchmarks
            ALTER COLUMN deleted SET NOT NULL;
    END IF;
END $$;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conrelid = 'starexec.benchmarks'::regclass
          AND conname = 'benchmarks_deleted_not_null_chk'
    ) THEN
        ALTER TABLE starexec.benchmarks
            DROP CONSTRAINT benchmarks_deleted_not_null_chk;
    END IF;
END $$;

-- ---------------------------------------------------------------------------
-- 2. starexec.solvers.deleted
-- ---------------------------------------------------------------------------
DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM pg_attribute
        WHERE attrelid = 'starexec.solvers'::regclass
          AND attname = 'deleted'
          AND NOT attisdropped
          AND NOT attnotnull
    ) AND NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conrelid = 'starexec.solvers'::regclass
          AND conname = 'solvers_deleted_not_null_chk'
    ) THEN
        ALTER TABLE starexec.solvers
            ADD CONSTRAINT solvers_deleted_not_null_chk
            CHECK (deleted IS NOT NULL) NOT VALID;
    END IF;
END $$;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conrelid = 'starexec.solvers'::regclass
          AND conname = 'solvers_deleted_not_null_chk'
          AND NOT convalidated
    ) THEN
        ALTER TABLE starexec.solvers
            VALIDATE CONSTRAINT solvers_deleted_not_null_chk;
    END IF;
END $$;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM pg_attribute
        WHERE attrelid = 'starexec.solvers'::regclass
          AND attname = 'deleted'
          AND NOT attisdropped
          AND NOT attnotnull
    ) THEN
        ALTER TABLE starexec.solvers
            ALTER COLUMN deleted SET NOT NULL;
    END IF;
END $$;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conrelid = 'starexec.solvers'::regclass
          AND conname = 'solvers_deleted_not_null_chk'
    ) THEN
        ALTER TABLE starexec.solvers
            DROP CONSTRAINT solvers_deleted_not_null_chk;
    END IF;
END $$;
