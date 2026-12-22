package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.litetask.core.domain.comment.IssueCommentEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for {@link IssueCommentEntity}, persisting the {@code issue_comments} table.
 * Extends the BaseMapper CRUD with the recoverable soft-delete lifecycle operations (active/deleted
 * row locking, conditional soft delete / restore, trash-page pagination) and the RAG reindex lookup
 * of active comments by issue ids. Raw SQL in the custom methods bypasses {@code @TableLogic}, so
 * the {@code deleted_at IS NULL / NOT NULL} filters are explicit.
 */
@Mapper
public interface IssueCommentMapper extends BaseMapper<IssueCommentEntity> {

    // --- Recoverable soft-delete lifecycle (mirror IssueMapper; plan §4.6 / task card B) ---

    /** Locks and returns the ACTIVE comment row ({@code deleted_at IS NULL}). Null = already deleted/missing (idempotent). */
    @Select("SELECT * FROM issue_comments WHERE id = #{id} AND deleted_at IS NULL FOR UPDATE")
    IssueCommentEntity selectActiveByIdForUpdate(@Param("id") UUID id);

    /** Locks and returns the SOFT-DELETED comment row ({@code deleted_at IS NOT NULL}). Null = active/missing. */
    @Select("SELECT * FROM issue_comments WHERE id = #{id} AND deleted_at IS NOT NULL FOR UPDATE")
    IssueCommentEntity selectDeletedByIdForUpdate(@Param("id") UUID id);

    /**
     * Expand-phase soft delete: writes the lifecycle columns AND flips the legacy boolean
     * {@code deleted}. {@code WHERE deleted_at IS NULL} makes a repeat delete a no-op (returns 0):
     * no refresh of {@code deleted_at}, no extension of {@code purge_after}.
     */
    @Update("UPDATE issue_comments SET deleted = true, deleted_at = #{deletedAt}, deleted_by = #{deletedBy}, "
            + "purge_after = #{purgeAfter}, lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NULL")
    int softDeleteById(@Param("id") UUID id,
                       @Param("deletedBy") UUID deletedBy,
                       @Param("deletedAt") Instant deletedAt,
                       @Param("purgeAfter") Instant purgeAfter,
                       @Param("updatedAt") LocalDateTime updatedAt);

    /** Clears the lifecycle columns and the legacy boolean. {@code purge_after > now} enforces the restore window. */
    @Update("UPDATE issue_comments SET deleted = false, deleted_at = NULL, deleted_by = NULL, purge_after = NULL, "
            + "lifecycle_version = lifecycle_version + 1, updated_at = #{updatedAt} "
            + "WHERE id = #{id} AND deleted_at IS NOT NULL AND purge_after > #{now}")
    int restoreById(@Param("id") UUID id,
                    @Param("now") Instant now,
                    @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * Paginates the SOFT-DELETED comments of one issue (the trash list), newest-deleted first.
     *
     * <p>{@code creatorFilter} scopes the list to one author's own deleted comments (plan §2.6: a
     * non-admin member sees only their own; null = all, for a PROJECT_ADMIN). Applied in SQL so
     * pagination is correct.
     */
    @Select("<script>SELECT * FROM issue_comments WHERE issue_id = #{issueId} AND deleted_at IS NOT NULL "
            + "<if test='creatorFilter != null'>AND created_by = #{creatorFilter}</if> "
            + "ORDER BY deleted_at DESC</script>")
    IPage<IssueCommentEntity> selectTrashPage(IPage<IssueCommentEntity> page,
                                              @Param("issueId") UUID issueId,
                                              @Param("creatorFilter") UUID creatorFilter);

    /**
     * Lists the ACTIVE comments (full row) whose issue is in {@code issueIds}, for the RAG
     * workspace-scope reindex context (plan §10.3, blocking issue #3). Raw SQL bypasses
     * {@code @TableLogic}; {@code deleted_at IS NULL} is explicit. Returns the full entity so the
     * service can assemble the Comment RAG context (content/createdBy/createdAt/...).
     */
    @Select("<script>SELECT * FROM issue_comments WHERE deleted_at IS NULL AND issue_id IN "
            + "<foreach collection='issueIds' item='iid' open='(' separator=',' close=')'>#{iid}</foreach>"
            + "</script>")
    java.util.List<IssueCommentEntity> selectActiveByIssueIds(@Param("issueIds") java.util.List<UUID> issueIds);
}
