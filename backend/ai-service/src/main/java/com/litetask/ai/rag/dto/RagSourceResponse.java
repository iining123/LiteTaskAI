package com.litetask.ai.rag.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

/**
 * A single citation returned with a RAG answer: source type and id, chunk index, title and the
 * similarity score that matched it.
 */
@Schema(description = "RAG 引用来源")
public record RagSourceResponse(
        @Schema(description = "来源类型", example = "ISSUE")
        String sourceType,

        @Schema(description = "来源 ID")
        UUID sourceId,

        @Schema(description = "切片序号，Issue/Comment 为 0", example = "0")
        Integer chunkIndex,

        @Schema(description = "来源标题")
        String title,

        @Schema(description = "相似度分数（0-1，越大越相关）", example = "0.82")
        Double score
) {
}
