package com.litetask.ai.rag.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * Optional filters for the RAG reindex endpoint. The body is optional (an empty body reindexes
 * every supported source); reserved for narrowing reindex to specific source types / ids in a
 * later milestone.
 */
@Schema(description = "RAG 重新索引请求（可选，默认重建全部已支持来源）")
public record RagReindexRequest(
        @Schema(description = "只重建这些来源类型；为空则重建全部（Issue、Comment）",
                example = "[\"ISSUE\",\"COMMENT\"]")
        List<String> sourceTypes
) {
}
