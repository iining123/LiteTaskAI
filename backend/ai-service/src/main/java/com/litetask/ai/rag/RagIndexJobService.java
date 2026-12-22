package com.litetask.ai.rag;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.litetask.ai.rag.domain.RagIndexJobEntity;
import com.litetask.ai.rag.infrastructure.RagIndexJobMapper;
import com.litetask.common.ai.support.AiLogSanitizer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Tracks each RAG index job lifecycle in {@code rag.rag_index_jobs} (STARTED → INDEXED | FAILED,
 * with bounded retry → DEAD). Error messages are sanitized before persistence so a provider /
 * extraction exception that echoes document text never lands in the DB.
 *
 * <p>The {@code jobType} (INDEX vs DELETE) and {@code context} JSONB let the
 * {@link RagIndexRetryJob} compensator re-run a FAILED job self-contained.
 */
@Service
@RequiredArgsConstructor
public class RagIndexJobService {

    public static final String STATUS_STARTED = "STARTED";
    public static final String STATUS_INDEXED = "INDEXED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_DEAD = "DEAD";

    public static final String JOB_INDEX = "INDEX";
    public static final String JOB_DELETE = "DELETE";

    private final RagIndexJobMapper ragIndexJobMapper;

    /** Start an INDEX job for a source (no retry context); returns the new job id. */
    public UUID start(UUID eventId, UUID workspaceId, UUID projectId,
                      RagSourceType sourceType, UUID sourceId) {
        return start(eventId, workspaceId, projectId, sourceType, sourceId, JOB_INDEX, null);
    }

    /**
     * Start a RAG index/delete job row in STARTED state. The {@code jobType} (INDEX vs DELETE) and
     * {@code context} JSONB let the {@link RagIndexRetryJob} compensator re-run a FAILED job
     * self-contained.
     *
     * @return the new job id
     */
    public UUID start(UUID eventId, UUID workspaceId, UUID projectId,
                      RagSourceType sourceType, UUID sourceId, String jobType, String context) {
        RagIndexJobEntity entity = new RagIndexJobEntity();
        entity.setId(UUID.randomUUID());
        entity.setEventId(eventId);
        entity.setWorkspaceId(workspaceId);
        entity.setProjectId(projectId);
        entity.setSourceType(sourceType.name());
        entity.setSourceId(sourceId);
        entity.setStatus(STATUS_STARTED);
        entity.setJobType(jobType == null ? JOB_INDEX : jobType);
        entity.setRetryCount(0);
        entity.setContext(context);
        LocalDateTime now = LocalDateTime.now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        ragIndexJobMapper.insert(entity);
        return entity.getId();
    }

    /** Mark a job INDEXED, recording the chunk / deleted-old counts and the total latency. */
    public void succeed(UUID jobId, int chunkCount, int deletedOldCount, long latencyMs) {
        RagIndexJobEntity entity = ragIndexJobMapper.selectById(jobId);
        if (entity == null) {
            return;
        }
        entity.setStatus(STATUS_INDEXED);
        entity.setChunkCount(chunkCount);
        entity.setDeletedOldCount(deletedOldCount);
        entity.setLatencyMs(latencyMs);
        entity.setUpdatedAt(LocalDateTime.now());
        ragIndexJobMapper.updateById(entity);
    }

    /** Mark a job FAILED, persisting only a sanitized error (never raw document/chunk text). */
    public void fail(UUID jobId, String errorCode, String errorMessage) {
        RagIndexJobEntity entity = ragIndexJobMapper.selectById(jobId);
        if (entity == null) {
            return;
        }
        entity.setStatus(STATUS_FAILED);
        entity.setErrorCode(errorCode);
        entity.setErrorMessage(AiLogSanitizer.safeMessage(errorMessage));
        entity.setUpdatedAt(LocalDateTime.now());
        ragIndexJobMapper.updateById(entity);
    }

    /** Count existing jobs for a source in a given status (used by reindex reporting). */
    public long countBySource(RagSourceType sourceType, UUID sourceId) {
        Long c = ragIndexJobMapper.selectCount(
                Wrappers.<RagIndexJobEntity>lambdaQuery()
                        .eq(RagIndexJobEntity::getSourceType, sourceType.name())
                        .eq(RagIndexJobEntity::getSourceId, sourceId));
        return c == null ? 0 : c;
    }

    /**
     * Lists FAILED jobs that have not exhausted their retry budget, oldest first. Used by
     * {@link RagIndexRetryJob}.
     */
    public List<RagIndexJobEntity> listRetryable(int maxRetry, int limit) {
        return ragIndexJobMapper.selectList(
                Wrappers.<RagIndexJobEntity>lambdaQuery()
                        .eq(RagIndexJobEntity::getStatus, STATUS_FAILED)
                        .lt(RagIndexJobEntity::getRetryCount, maxRetry)
                        .orderByAsc(RagIndexJobEntity::getUpdatedAt)
                        .last("LIMIT " + limit));
    }

    /** Lists STARTED jobs that have been stuck longer than the threshold (consumer crash mid-index). */
    public List<RagIndexJobEntity> listStuck(LocalDateTime olderThan, int limit) {
        return ragIndexJobMapper.selectList(
                Wrappers.<RagIndexJobEntity>lambdaQuery()
                        .eq(RagIndexJobEntity::getStatus, STATUS_STARTED)
                        .lt(RagIndexJobEntity::getUpdatedAt, olderThan)
                        .orderByAsc(RagIndexJobEntity::getUpdatedAt)
                        .last("LIMIT " + limit));
    }

    /**
     * Marks a job as STARTED again for a retry attempt, bumping the retry counter.
     *
     * @return the post-increment retry count, so the caller can decide DEAD-ness from the
     *         fresh value rather than from its stale in-memory snapshot of the job (the row was
     *         fetched before this increment).
     */
    public int markRetrying(UUID jobId) {
        RagIndexJobEntity entity = ragIndexJobMapper.selectById(jobId);
        if (entity == null) {
            return 0;
        }
        int newRetryCount = (entity.getRetryCount() == null ? 0 : entity.getRetryCount()) + 1;
        entity.setStatus(STATUS_STARTED);
        entity.setRetryCount(newRetryCount);
        entity.setUpdatedAt(LocalDateTime.now());
        ragIndexJobMapper.updateById(entity);
        return newRetryCount;
    }

    /** Marks a job DEAD — retries exhausted; needs manual intervention. */
    public void markDead(UUID jobId, String reason) {
        RagIndexJobEntity entity = ragIndexJobMapper.selectById(jobId);
        if (entity == null) {
            return;
        }
        entity.setStatus(STATUS_DEAD);
        entity.setErrorMessage(AiLogSanitizer.safeMessage(reason));
        entity.setUpdatedAt(LocalDateTime.now());
        ragIndexJobMapper.updateById(entity);
    }
}
