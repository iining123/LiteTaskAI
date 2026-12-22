package com.litetask.ai.rag.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * Summary of a reindex submission for a project: planned source count and how many were submitted
 * successfully or failed.
 */
@Schema(description = "RAG 重新索引任务结果摘要")
public record RagReindexJobResponse(
        @Schema(description = "项目 ID")
        UUID projectId,

        @Schema(description = "计划重新索引的来源总数")
        int total,

        @Schema(description = "已成功提交索引的来源数")
        int reindexed,

        @Schema(description = "提交失败的来源数")
        int failed,

        @Schema(description = "说明（comments/documents 暂未支持等）")
        String note
) {
}
