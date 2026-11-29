-- Adds explicit phase tracking (QUEUED, EXTRACTING, PROCESSING, COMPLETED, FAILED, CANCELLED)
-- and compressed-byte progress for async archive extraction.

ALTER TABLE starexec.upload_jobs
    ADD COLUMN IF NOT EXISTS phase VARCHAR(24) DEFAULT 'QUEUED';

ALTER TABLE starexec.upload_jobs
    ADD COLUMN IF NOT EXISTS archive_bytes_read BIGINT NOT NULL DEFAULT 0;

UPDATE starexec.upload_jobs
SET phase = CASE status
    WHEN 'PENDING' THEN 'QUEUED'
    WHEN 'COMPLETED' THEN 'COMPLETED'
    WHEN 'COMPLETED_WITH_ERRORS' THEN 'COMPLETED'
    WHEN 'FAILED' THEN 'FAILED'
    WHEN 'CANCELLED' THEN 'CANCELLED'
    ELSE 'PROCESSING'
END
WHERE phase IS NULL;

DROP FUNCTION IF EXISTS starexec.update_upload_job_progress(BIGINT, INT, INT, INT, TEXT, INT);
CREATE OR REPLACE FUNCTION starexec.update_upload_job_progress(
    p_job_id BIGINT,
    p_files_found INT DEFAULT NULL,
    p_files_processed INT DEFAULT NULL,
    p_spaces_created INT DEFAULT NULL,
    p_last_path TEXT DEFAULT NULL,
    p_last_processed_index INT DEFAULT NULL,
    p_phase VARCHAR(24) DEFAULT NULL,
    p_archive_bytes_read BIGINT DEFAULT NULL
)
RETURNS VOID AS $$
BEGIN
    UPDATE starexec.upload_jobs
    SET total_files_found = GREATEST(
            total_files_found,
            COALESCE(p_files_found, total_files_found),
            COALESCE(p_files_processed, total_files_processed)
        ),
        total_files_processed = GREATEST(
            total_files_processed,
            COALESCE(p_files_processed, total_files_processed)
        ),
        total_spaces_created = GREATEST(
            total_spaces_created,
            COALESCE(p_spaces_created, total_spaces_created)
        ),
        last_processed_path = COALESCE(p_last_path, last_processed_path),
        last_processed_index = GREATEST(
            last_processed_index,
            COALESCE(p_last_processed_index, last_processed_index)
        ),
        phase = COALESCE(p_phase, phase),
        archive_bytes_read = GREATEST(
            archive_bytes_read,
            COALESCE(p_archive_bytes_read, archive_bytes_read)
        ),
        last_heartbeat = CURRENT_TIMESTAMP
    WHERE id = p_job_id
      AND status = 'PROCESSING';
END;
$$ LANGUAGE plpgsql;

DROP FUNCTION IF EXISTS starexec.complete_upload_job(BIGINT);
CREATE FUNCTION starexec.complete_upload_job(p_job_id BIGINT)
RETURNS TEXT AS $$
DECLARE
    v_found      INT;
    v_processed  INT;
    v_status     VARCHAR(25);
    v_cancel     BOOLEAN;
    v_new_status VARCHAR(25);
BEGIN
    SELECT total_files_found, total_files_processed, status, cancel_requested
    INTO v_found, v_processed, v_status, v_cancel
    FROM starexec.upload_jobs
    WHERE id = p_job_id
    FOR UPDATE;

    IF NOT FOUND THEN
        RETURN 'NOT_FOUND';
    END IF;

    IF v_cancel THEN
        RETURN 'CANCEL_REQUESTED';
    END IF;

    IF v_status <> 'PROCESSING' THEN
        RETURN 'NOT_PROCESSING:' || v_status;
    END IF;

    IF v_processed < v_found THEN
        v_new_status := 'COMPLETED_WITH_ERRORS';
    ELSE
        v_new_status := 'COMPLETED';
    END IF;

    UPDATE starexec.upload_jobs
    SET status = v_new_status,
        phase = 'COMPLETED',
        cancel_requested = FALSE,
        completed_at = CURRENT_TIMESTAMP,
        last_heartbeat = CURRENT_TIMESTAMP
    WHERE id = p_job_id;

    RETURN v_new_status;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION starexec.fail_upload_job(p_job_id BIGINT, p_error_message TEXT)
RETURNS VOID AS $$
BEGIN
    UPDATE starexec.upload_jobs
    SET status = 'FAILED',
        phase = 'FAILED',
        error_message = p_error_message,
        completed_at = CURRENT_TIMESTAMP,
        last_heartbeat = CURRENT_TIMESTAMP
    WHERE id = p_job_id
      AND status = 'PROCESSING';
END;
$$ LANGUAGE plpgsql;
