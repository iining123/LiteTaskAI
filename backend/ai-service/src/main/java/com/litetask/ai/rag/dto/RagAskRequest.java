package com.litetask.ai.rag.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;

/**
 * Request payload for the RAG project Q&A endpoint: the user's question plus optional retrieval
 * and session controls (topK and conversationId).
 */
@Schema(description = "RAG 项目问答请求")
public record RagAskRequest(
        @Schema(description = "用户针对项目知识库的问题", example = "登录接口的入参有哪些？")
        @NotBlank String question,

        @Schema(description = "检索 topK，留空使用默认值", example = "5", nullable = true)
        Integer topK,

        @Schema(description = "复用已有会话；留空则新建会话", nullable = true)
        java.util.UUID conversationId
) {
}
