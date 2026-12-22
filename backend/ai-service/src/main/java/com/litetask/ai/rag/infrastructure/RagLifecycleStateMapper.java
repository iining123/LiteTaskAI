package com.litetask.ai.rag.infrastructure;

import com.litetask.ai.rag.domain.RagLifecycleStateEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.UUID;

/**
 * SQL for {@code rag.resource_lifecycle_state} (V4). All writes are explicit - never MyBatis-Plus
 * {@code insert/updateById} - because the version guard needs a conditional upsert.
 *
 * <p>Schema is fully-qualified {@code rag.*} (NOT {@code ai.*}): ai-service's Flyway config sets
 * {@code schemas: ai}, but every existing RAG migration uses the fully-qualified {@code rag.*} table
 * name (V2/V3). This mapper follows that convention (plan §4.8 / §1.5).
 */
@Mapper
public interface RagLifecycleStateMapper {

    /**
     * Upsert that ONLY applies when the event's {@code lifecycleVersion} is strictly greater than the
     * stored one (or there is no row yet). Returns 1 if applied (inserted or updated), 0 if ignored
     * (the stored version is &ge; the event's - an out-of-order or duplicate event).
     *
     * <p>The {@code ON CONFLICT ... DO UPDATE ... WHERE lifecycle_version < EXCLUDED.lifecycle_version}
     * clause is what enforces the version guard atomically: a race between two concurrent events is
     * resolved by the row lock the conflict takes, and the older one's UPDATE is a no-op.
     */
    @Insert("INSERT INTO rag.resource_lifecycle_state "
            + "(resource_type, resource_id, workspace_id, project_id, lifecycle_version, state, updated_at) "
            + "VALUES (#{resourceType}, #{resourceId}, #{workspaceId}, #{projectId}, #{lifecycleVersion}, #{state}, #{now}) "
            + "ON CONFLICT (resource_type, resource_id) DO UPDATE "
            + "SET workspace_id = EXCLUDED.workspace_id, project_id = EXCLUDED.project_id, "
            + "lifecycle_version = EXCLUDED.lifecycle_version, state = EXCLUDED.state, "
            + "updated_at = EXCLUDED.updated_at "
            + "WHERE rag.resource_lifecycle_state.lifecycle_version < EXCLUDED.lifecycle_version")
    int upsertIfNewer(@Param("resourceType") String resourceType,
                      @Param("resourceId") UUID resourceId,
                      @Param("workspaceId") UUID workspaceId,
                      @Param("projectId") UUID projectId,
                      @Param("lifecycleVersion") long lifecycleVersion,
                      @Param("state") String state,
                      @Param("now") Instant now);

    /**
     * Count of scope ancestors (ISSUE / PROJECT / WORKSPACE) that are NOT ACTIVE - i.e. have been
     * soft-deleted or purged. Used by the index guard: a source whose scope is not active must not be
     * (re)indexed, so a stale async index job completing after a delete cannot revive deleted vectors.
     *
     * <p>Null ids are naturally excluded: {@code resource_id = NULL} is never true in SQL, so passing
     * a null {@code issueId} (e.g. for a Document source) simply omits that ancestor from the check.
     */
    @Select("SELECT count(*) FROM rag.resource_lifecycle_state "
            + "WHERE state <> 'ACTIVE' AND ( "
            + "  (resource_type = 'ISSUE' AND resource_id = #{issueId}) "
            + "  OR (resource_type = 'PROJECT' AND resource_id = #{projectId}) "
            + "  OR (resource_type = 'WORKSPACE' AND resource_id = #{workspaceId}) "
            + ")")
    int countNonActiveInScope(@Param("workspaceId") UUID workspaceId,
                              @Param("projectId") UUID projectId,
                              @Param("issueId") UUID issueId);

    @Select("SELECT * FROM rag.resource_lifecycle_state "
            + "WHERE resource_type = #{resourceType} AND resource_id = #{resourceId}")
    RagLifecycleStateEntity findById(@Param("resourceType") String resourceType,
                                     @Param("resourceId") UUID resourceId);

    /** Bounded deletion of expired lifecycle watermark history (independent operational TTL). */
    @Delete("WITH expired AS (SELECT resource_type, resource_id FROM rag.resource_lifecycle_state "
            + "WHERE updated_at < #{cutoff} ORDER BY updated_at LIMIT #{limit}) "
            + "DELETE FROM rag.resource_lifecycle_state s USING expired e "
            + "WHERE s.resource_type = e.resource_type AND s.resource_id = e.resource_id")
    int deleteExpired(@Param("cutoff") Instant cutoff, @Param("limit") int limit);
}
