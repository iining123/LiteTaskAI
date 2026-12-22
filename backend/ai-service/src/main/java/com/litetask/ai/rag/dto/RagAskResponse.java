package com.litetask.ai.rag.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import java.util.UUID;

/**
 * Response payload for the RAG project Q&A endpoint: the generated answer, its citation sources,
 * and the conversation id (null when no model call was made).
 */
@Schema(description = "RAG 项目问答响应")
public record RagAskResponse(
        @Schema(description = "回答内容；当项目资料中无依据时返回固定提示")
        String answer,

        @Schema(description = "引用来源列表；无依据时为空数组")
        List<RagSourceResponse> sources,

        @Schema(description = "会话 ID；无依据（未调用模型）时为 null", nullable = true)
        UUID conversationId
) {
}
