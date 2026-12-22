package com.litetask.ai.rag.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.UUID;

/**
 * Lifecycle row for a single RAG index job (STARTED → INDEXED | FAILED).
 *
 * <p>Table lives in the {@code rag} schema. Because ai-service's datasource uses
 * {@code currentSchema=ai}, the table name is schema-qualified so MyBatis-Plus resolves it
 * correctly.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("rag.rag_index_jobs")
public class RagIndexJobEntity extends BaseEntity {
    /** The rag event id that triggered this index job. */
    private UUID eventId;
    /** Workspace that owns the indexed source. */
    private UUID workspaceId;
    /** Project that owns the indexed source. */
    private UUID projectId;
    /** Source kind: ISSUE / COMMENT / DOCUMENT. */
    private String sourceType;
    /** Id of the source being indexed. */
    private UUID sourceId;
    /** Job status: STARTED → INDEXED | FAILED, with DEAD for retries given up on. */
    private String status;
    /** Number of vector chunks written for this job. */
    private Integer chunkCount;
    /** Number of pre-existing chunks removed when replacing the source's old index. */
    private Integer deletedOldCount;
    /** Error code when the job ended FAILED. */
    private String errorCode;
    /** Error message when the job ended FAILED. */
    private String errorMessage;
    /** Wall-clock duration of the indexing operation in milliseconds. */
    private Long latencyMs;
    /** INDEX or DELETE — tells the retry compensator which RagIndexService method to re-run. */
    private String jobType;
    /** Bounded retry counter; the compensator gives up (DEAD) past the configured max. */
    private Integer retryCount;
    /**
     * JSONB holding retry-only context: Comment -> {@code {"issueId":...}}, Document ->
     * {@code {"bucket":...,"objectKey":...,"filename":...,"contentType":...}}. Lets a FAILED job
     * be retried self-contained, without re-resolving cross-service context.
     */
    private String context;
}
