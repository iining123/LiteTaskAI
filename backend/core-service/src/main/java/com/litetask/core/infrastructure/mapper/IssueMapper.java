package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.litetask.core.domain.issue.IssueEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for {@link IssueEntity}, persisting the {@code issues} table.
 * Extends the BaseMapper CRUD with the atomic attachment-counter updates, the recoverable
 * soft-delete lifecycle operations (active/deleted row locking, conditional soft delete / restore,
 * trash-page pagination) and the RAG reindex lookup of active issues by project ids. Raw SQL in the
 * custom methods bypasses {@code @TableLogic}, so the {@code deleted_at IS NULL / NOT NULL} filters
 * are explicit.
 */
@Mapper
public interface IssueMapper extends BaseMapper<IssueEntity> {

    /**
     * Atomically increments {@code attachment_count} for one issue. Used by the
     * {@code file.issue_attachment.created} consumer. A soft-deleted issue matches no rows (0
     * returned), which is harmless - the event is still recorded as consumed upstream.
     */
    @Update("UPDATE issues SET attachment_count = attachment_count + 1 WHERE id = #{issueId} AND deleted = false")
    int incrementAttachmentCount(@Param("issueId") UUID issueId);

    /**
     * Atomically decrements {@code attachment_count}, clamped at 0 via GREATEST so an out-of-order
     * or redelivered delete (e.g. processed before its create) cannot drive the counter negative.
     */
    @Update("UPDATE issues SET attachment_count = GREATEST(attachment_count - 1, 0) WHERE id = #{issueId} AND deleted = false")
    int decrementAttachmentCount(@Param("issueId") UUID issueId);

    /**
     * Locks and returns the ACTIVE issue row ({@code deleted_at IS NULL}) for {@code FOR UPDATE}.
     * Raw SQL bypasses {@code @TableLogic}, so the {@code deleted_at IS NULL} filter is explicit.
     * Used by the soft-delete path so the delete + lifecycle write is serialized against concurrent
     * deletes / restores on the same issue.
     */
    @Select("SELECT * FROM issues WHERE id = #{id} AND deleted_at IS NULL FOR UPDATE")
    IssueEntity selectActiveByIdForUpdate(@Param("id") UUID id);

    /**
     * Locks and returns the SOFT-DELETED issue row ({@code deleted_at IS NOT NULL}) for
     * {@code FOR UPDATE}. Raw SQL bypasses {@code @TableLogic}. Used by the restore path so the
     * expiry check + restore write is serialized. Returns {@code null} when the issue is active or
     * missing (caller surfaces that as not-found).
     */
    @Select("SELECT * FROM issues WHERE id = #{id} AND deleted_at IS NOT NULL FOR UPDATE")
    IssueEntity selectDeletedByIdForUpdate(@Param("id") UUID id);

    /**
     * Expand-phase soft delete: writes the recoverable-delete lifecycle columns AND flips the
     * legacy boolean {@code deleted} in one conditional update, so {@code @TableLogic} and all
     * existing {@code deleted = false} reads keep excluding the row until the Contract release.
     *
     * <p>The {@code WHERE deleted_at IS NULL} guard makes a repeat delete a no-op (returns 0 rows):
     * it does NOT refresh {@code deleted_at} and does NOT extend {@code purge_after}, satisfying
     * the delete-idempotency requirement. {@code updated_at} is set from the same injected Clock as
     * the lifecycle timestamps (audit time stays in sync with retention time).
     *
     * @return affected row count: 1 on first delete, 0 on a repeat delete (already deleted)
     */
    @Update("UPDATE issues SET deleted = true, deleted_at = #{deletedAt}, deleted_by = #{deletedBy}, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NULL")
    int softDeleteById(@Param("id") UUID id,
                       @Param("deletedBy") UUID deletedBy,
                       @Param("deletedAt") Instant deletedAt,
                       @Param("purgeAfter") Instant purgeAfter,
                       @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * Clears the recoverable-delete lifecycle columns and the legacy boolean {@code deleted} in one
     * conditional update.
     *
     * <p>The {@code WHERE deleted_at IS NOT NULL AND purge_after > #{now}} guard means the restore
     * only succeeds strictly before the purge deadline ({@code now < purge_after}); once
     * {@code now >= purge_after} the update matches 0 rows and the caller surfaces
     * {@code RESOURCE_RESTORE_EXPIRED}. This also closes the restore-vs-expiry race: even if the
     * deadline elapses between the service-level check and this write, the SQL re-checks it under
     * the {@code FOR UPDATE} lock held by {@link #selectDeletedByIdForUpdate}.
     *
     * @return affected row count: 1 on successful restore, 0 if already expired / not deleted
     */
    @Update("UPDATE issues SET deleted = false, deleted_at = NULL, deleted_by = NULL, purge_after = NULL, "
            + "lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NOT NULL AND purge_after > #{now}")
    int restoreById(@Param("id") UUID id,
                    @Param("now") Instant now,
                    @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * Paginates the SOFT-DELETED issues of one project (the trash list), newest-deleted first.
     * Raw SQL bypasses {@code @TableLogic}; the {@code deleted_at IS NOT NULL} filter is explicit.
     * Expired rows ({@code purge_after <= now}) are still listed (the physical purge job is not part
     * of this task); the service marks them {@code restorable = false}.
     *
     * <p>{@code creatorFilter} scopes the list to one creator's own deleted issues (plan §2.6: a
     * non-admin member sees only their own; null = all, for a PROJECT_ADMIN). Applied in SQL so
     * pagination is correct, not in-memory.
     */
    @Select("<script>SELECT * FROM issues WHERE project_id = #{projectId} AND deleted_at IS NOT NULL "
            + "<if test='creatorFilter != null'>AND created_by = #{creatorFilter}</if> "
            + "ORDER BY deleted_at DESC</script>")
    IPage<IssueEntity> selectTrashPage(IPage<IssueEntity> page,
                                       @Param("projectId") UUID projectId,
                                       @Param("creatorFilter") UUID creatorFilter);

    /**
     * Lists the ACTIVE issues (full row) whose project is in {@code projectIds}, for the RAG
     * workspace-scope reindex context (plan §10.3, blocking issue #3). Raw SQL bypasses
     * {@code @TableLogic}; {@code deleted_at IS NULL} is explicit. Returns the full entity so the
     * service can assemble the Issue RAG context (title/description/stateId/priority/createdBy/...).
     */
    @Select("<script>SELECT * FROM issues WHERE deleted_at IS NULL AND project_id IN "
            + "<foreach collection='projectIds' item='pid' open='(' separator=',' close=')'>#{pid}</foreach>"
            + "</script>")
    java.util.List<IssueEntity> selectActiveByProjectIds(@Param("projectIds") java.util.List<UUID> projectIds);
}
