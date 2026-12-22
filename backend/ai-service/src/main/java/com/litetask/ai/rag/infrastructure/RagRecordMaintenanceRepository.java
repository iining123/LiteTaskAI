package com.litetask.ai.rag.infrastructure;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.PreparedStatement;
import java.util.Collection;
import java.util.UUID;

/**
 * The ONLY place ai-service issues raw SQL against {@code rag.rag_records}.
 *
 * <p>This is a maintenance boundary — metadata-scoped {@code DELETE}s used to drop a source's
 * old chunks. It deliberately does NOT implement similarity search; that is the job of
 * {@link org.springframework.ai.vectorstore.VectorStore#similaritySearch}, so the business layer
 * never contains a {@code embedding <=> ?} query (per M12 plan §9.4).
 *
 * <p>Simple deletes use {@link JdbcTemplate#update(String, Object...)}. The atomic replacement
 * finalizer is the one exception: it uses writable CTEs with {@code RETURNING} to report whether
 * the new chunks were kept or reverted in the same statement snapshot.
 */
@Slf4j
@Repository
@RequiredArgsConstructor
public class RagRecordMaintenanceRepository {

    private final JdbcTemplate jdbcTemplate;

    /** Outcome of the atomic post-write replacement decision. */
    public record IndexFinalizeResult(boolean kept, int deletedOldCount, int revertedNewCount) {
    }

    /**
     * Deletes all {@code rag_records} belonging to {@code (sourceType, sourceId)}.
     *
     * @return number of rows deleted
     */
    public int deleteBySource(String sourceType, String sourceId) {
        if (sourceType == null || sourceId == null) {
            return 0;
        }
        return jdbcTemplate.update(
                "DELETE FROM rag.rag_records "
                        + "WHERE metadata->>'sourceType' = ? AND metadata->>'sourceId' = ?",
                sourceType, sourceId);
    }

    /**
     * Deletes all {@code rag_records} for {@code (sourceType, sourceId)} EXCEPT the given ids.
     * Used by the re-index path: new chunks are written first (so an embedding failure never
     * loses the existing index), then the old chunks for the same source are removed while the
     * freshly written ones survive.
     *
     * @param keepIds ids of the newly written chunks to preserve; when empty this is equivalent
     *                to {@link #deleteBySource(String, String)}
     * @return number of old rows deleted
     */
    public int deleteBySourceExcluding(String sourceType, String sourceId, Collection<UUID> keepIds) {
        if (sourceType == null || sourceId == null) {
            return 0;
        }
        if (keepIds == null || keepIds.isEmpty()) {
            return deleteBySource(sourceType, sourceId);
        }
        UUID[] idArray = keepIds.toArray(new UUID[0]);
        return jdbcTemplate.update(
                "DELETE FROM rag.rag_records "
                        + "WHERE metadata->>'sourceType' = ? AND metadata->>'sourceId' = ? "
                        + "AND id <> ALL (?)",
                ps -> {
                    ps.setString(1, sourceType);
                    ps.setString(2, sourceId);
                    ps.setArray(3, uuidArray(ps, idArray));
                });
    }

    /**
     * Deletes the exact chunk ids given. Used to clean up half-written new chunks when a document
     * embedding batch partially fails, so no partial/half-baked index is left searchable while the
     * previous (still-good) index for the source is preserved.
     *
     * @return number of rows deleted
     */
    public int deleteByIds(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        UUID[] idArray = ids.toArray(new UUID[0]);
        return jdbcTemplate.update(
                "DELETE FROM rag.rag_records WHERE id = ANY (?)",
                ps -> ps.setArray(1, uuidArray(ps, idArray)));
    }

    // --- index-guard atomic revert (lifecycle race fix, task card F #6) -------------------------
    // The post-write revert in RagIndexService must be atomic with the scope-active check: the old
    // "if (!isScopeIndexable) deleteByIds(...)" was a check-then-act TOCTOU, and a crash between the
    // write and the revert left an orphan vector reviving deleted content. This method makes the
    // revert a single statement - it deletes the just-written chunks ONLY when a scope ancestor is
    // non-ACTIVE (the same 3-axis condition as countNonActiveInScope), so a stale reindex that writes
    // after a newer DELETED's scope-delete ran is atomically reverted. Returns 0 when the scope is
    // still active (keep the chunks); >0 when reverted (the caller skips dropping old chunks).

    /**
     * Atomically deletes the given chunks iff a scope ancestor (issue / project / workspace) is in a
     * non-ACTIVE lifecycle state. Used by {@link com.litetask.ai.rag.RagIndexService}'s post-write
     * revert. Null scope ids are naturally excluded ({@code resource_id = NULL} is never true), so a
     * Document source (no issueId) only checks the project/workspace axes.
     *
     * @return number of just-written chunks deleted (0 = scope still active, keep them).
     */
    public int deleteByIdsIfScopeNotActive(Collection<UUID> ids, UUID workspaceId, UUID projectId, UUID issueId) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        UUID[] idArray = ids.toArray(new UUID[0]);
        return jdbcTemplate.update(
                "DELETE FROM rag.rag_records WHERE id = ANY (?) "
                        + "AND EXISTS (SELECT 1 FROM rag.resource_lifecycle_state "
                        + "WHERE state <> 'ACTIVE' AND ( "
                        + "  (resource_type = 'ISSUE' AND resource_id = ?) "
                        + "  OR (resource_type = 'PROJECT' AND resource_id = ?) "
                        + "  OR (resource_type = 'WORKSPACE' AND resource_id = ?) "
                        + "))",
                ps -> {
                    ps.setArray(1, uuidArray(ps, idArray));
                    ps.setObject(2, issueId);
                    ps.setObject(3, projectId);
                    ps.setObject(4, workspaceId);
                });
    }

    /**
     * Atomically finalizes a write-new-then-delete-old source replacement.
     *
     * <p>The lifecycle decision and both possible deletes share one PostgreSQL statement snapshot:
     * when the scope is ACTIVE and the optional restore guard is still current, the newly-written
     * chunks are kept and every older chunk for the source is removed. Otherwise the new chunks are
     * reverted and old chunks are left untouched. This closes the restore race where a delayed v2
     * index could otherwise pass an ACTIVE-only check and delete vectors already produced by v4.
     *
     * <p>A null lifecycle type means a non-lifecycle/manual index: only the ACTIVE scope check is
     * applied. Restore-driven writes must provide all three guard fields.
     */
    public IndexFinalizeResult finalizeSourceReplacement(
            String sourceType, String sourceId, Collection<UUID> newIds,
            UUID workspaceId, UUID projectId, UUID issueId,
            String lifecycleType, UUID lifecycleResourceId, Long lifecycleVersion) {
        if (sourceType == null || sourceId == null || newIds == null || newIds.isEmpty()) {
            return new IndexFinalizeResult(false, 0, 0);
        }
        UUID[] idArray = newIds.toArray(new UUID[0]);
        String sql = "WITH decision AS MATERIALIZED ("
                + "SELECT NOT EXISTS (SELECT 1 FROM rag.resource_lifecycle_state "
                + "WHERE state <> 'ACTIVE' AND ("
                + "(resource_type = 'ISSUE' AND resource_id = ?) OR "
                + "(resource_type = 'PROJECT' AND resource_id = ?) OR "
                + "(resource_type = 'WORKSPACE' AND resource_id = ?))) "
                + "AND (CAST(? AS varchar) IS NULL OR EXISTS ("
                + "SELECT 1 FROM rag.resource_lifecycle_state "
                + "WHERE resource_type = CAST(? AS varchar) AND resource_id = ? AND lifecycle_version = ?)) AS keep_new"
                + "), reverted_new AS ("
                + "DELETE FROM rag.rag_records WHERE id = ANY (?) "
                + "AND NOT (SELECT keep_new FROM decision) RETURNING 1"
                + "), deleted_old AS ("
                + "DELETE FROM rag.rag_records WHERE metadata->>'sourceType' = ? "
                + "AND metadata->>'sourceId' = ? AND id <> ALL (?) "
                + "AND (SELECT keep_new FROM decision) RETURNING 1"
                + ") SELECT (SELECT keep_new FROM decision) AS kept, "
                + "(SELECT count(*) FROM deleted_old) AS deleted_old_count, "
                + "(SELECT count(*) FROM reverted_new) AS reverted_new_count";

        PreparedStatementSetter setter = ps -> {
            ps.setObject(1, issueId);
            ps.setObject(2, projectId);
            ps.setObject(3, workspaceId);
            ps.setString(4, lifecycleType);
            ps.setString(5, lifecycleType);
            ps.setObject(6, lifecycleResourceId);
            if (lifecycleVersion == null) {
                ps.setNull(7, java.sql.Types.BIGINT);
            } else {
                ps.setLong(7, lifecycleVersion);
            }
            ps.setArray(8, uuidArray(ps, idArray));
            ps.setString(9, sourceType);
            ps.setString(10, sourceId);
            ps.setArray(11, uuidArray(ps, idArray));
        };
        ResultSetExtractor<IndexFinalizeResult> extractor = rs -> {
            if (!rs.next()) {
                throw new java.sql.SQLException("RAG replacement finalization returned no result");
            }
            return new IndexFinalizeResult(rs.getBoolean("kept"),
                    rs.getInt("deleted_old_count"), rs.getInt("reverted_new_count"));
        };
        return jdbcTemplate.query(sql, setter, extractor);
    }

    // --- version-conditioned scope deletes (lifecycle race fix) ------------------
    // The lifecycle handler's authority decision and the side effect are separate steps, so a NEWER
    // event can land between them (e.g. RESTORED v4 reindexes, then a delayed DELETED v3 runs its
    // scope delete and would wipe v4's just-rebuilt vectors). These methods make the delete ATOMIC
    // with the version check by gating the DELETE on an EXISTS subquery against
    // rag.resource_lifecycle_state: the delete only fires when the watermark is STILL at this event's
    // version. If a newer event has advanced the watermark, the EXISTS is false and no rows are
    // touched - the newer state wins. (The handler now also skips stale events via applyAndCheckAuthority,
    // but this EXISTS gate is the authoritative defense for the delete side-effect.)

    /**
     * Version-conditioned Issue scope delete. Only deletes when the Issue's lifecycle watermark is
     * still {@code lifecycleVersion} (no newer delete/restore/purge has superseded). Used by
     * {@link com.litetask.ai.rag.RagLifecycleHandler} on {@code issue.deleted} / {@code issue.purged}.
     */
    public int deleteIssueScopeIfCurrent(UUID issueId, long lifecycleVersion) {
        if (issueId == null) {
            return 0;
        }
        String id = issueId.toString();
        return jdbcTemplate.update(
                "DELETE FROM rag.rag_records "
                        + "WHERE ((metadata->>'sourceType' = 'ISSUE' AND metadata->>'sourceId' = ?) "
                        + "OR (metadata->>'sourceType' = 'COMMENT' AND metadata->>'issueId' = ?)) "
                        + "AND EXISTS (SELECT 1 FROM rag.resource_lifecycle_state "
                        + "WHERE resource_type = 'ISSUE' AND resource_id = ? AND lifecycle_version = ?)",
                id, id, id, lifecycleVersion);
    }

    /** Version-conditioned Project scope delete (see {@link #deleteIssueScopeIfCurrent}). */
    public int deleteByProjectIfCurrent(UUID projectId, long lifecycleVersion) {
        if (projectId == null) {
            return 0;
        }
        String id = projectId.toString();
        return jdbcTemplate.update(
                "DELETE FROM rag.rag_records "
                        + "WHERE metadata->>'projectId' = ? "
                        + "AND EXISTS (SELECT 1 FROM rag.resource_lifecycle_state "
                        + "WHERE resource_type = 'PROJECT' AND resource_id = ? AND lifecycle_version = ?)",
                id, id, lifecycleVersion);
    }

    /** Version-conditioned Workspace scope delete (see {@link #deleteIssueScopeIfCurrent}). */
    public int deleteByWorkspaceIfCurrent(UUID workspaceId, long lifecycleVersion) {
        if (workspaceId == null) {
            return 0;
        }
        String id = workspaceId.toString();
        return jdbcTemplate.update(
                "DELETE FROM rag.rag_records "
                        + "WHERE metadata->>'workspaceId' = ? "
                        + "AND EXISTS (SELECT 1 FROM rag.resource_lifecycle_state "
                        + "WHERE resource_type = 'WORKSPACE' AND resource_id = ? AND lifecycle_version = ?)",
                id, id, lifecycleVersion);
    }

    private static Array uuidArray(PreparedStatement ps, UUID[] ids) throws java.sql.SQLException {
        return ps.getConnection().createArrayOf("uuid", ids);
    }
}
