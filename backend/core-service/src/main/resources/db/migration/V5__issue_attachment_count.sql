-- V5: Denormalized attachment counter on core.issues.
--
-- core-service does not own file metadata (infra-service does, in the `infra` schema: file_bindings
-- with target_type='ISSUE_ATTACHMENT' / target_id=issueId, joined to file_assets). To show
-- attachment_count on issue list/detail without a cross-service read at query time, core maintains
-- this counter itself, kept in sync by consuming file.issue_attachment.created / .deleted events
-- from infra-service (see CoreIssueAttachmentCountWorker). The only writes are the atomic +1/-1 SQL
-- in IssueMapper; the column is updateStrategy=NEVER on IssueEntity so updateById cannot clobber it.
ALTER TABLE core.issues ADD COLUMN IF NOT EXISTS attachment_count INT NOT NULL DEFAULT 0;

-- Backfill existing issues from the current infra.file_bindings / infra.file_assets state.
--
-- Joins file_assets because deleteFile soft-deletes the asset row but not the binding, so counting
-- bindings alone would over-count already-deleted attachments.
--
-- Guarded by to_regclass so a FRESH deploy (where infra-service has not yet created its tables when
-- core-service migrates) does not fail: on a fresh deploy there are no issues to backfill anyway.
-- On an upgrade of an existing deployment the infra tables already exist, so the backfill runs once.
DO $$
BEGIN
    IF to_regclass('infra.file_bindings') IS NOT NULL
       AND to_regclass('infra.file_assets') IS NOT NULL THEN
        UPDATE core.issues i SET attachment_count = COALESCE((
            SELECT count(*)
            FROM infra.file_bindings b
            JOIN infra.file_assets a ON a.id = b.file_id
            WHERE b.target_type = 'ISSUE_ATTACHMENT'
              AND b.target_id = i.id
              AND b.deleted = false
              AND a.deleted = false
        ), 0)
        WHERE i.deleted = false;
    END IF;
END $$;
