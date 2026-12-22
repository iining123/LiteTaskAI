package com.litetask.ai.application;

import reactor.core.publisher.Flux;

/**
 * Provider-neutral LLM boundary used by every ai-service model invocation.
 *
 * <p>Production uses Spring AI; tests use a deterministic fake. Business services must not
 * depend directly on a provider SDK or silently fall back to generated mock responses.</p>
 */
public interface LlmClient {

    /**
     * Perform a synchronous, non-streaming chat completion.
     *
     * @param request the system + user prompt pair
     * @return the assistant's reply including token usage and finish reason, or {@code null}
     *         when the provider returns nothing usable
     */
    LlmResponse call(LlmRequest request);

    /**
     * Open a streaming chat completion. The returned {@link Flux} emits content chunks; token
     * usage and finish reason are typically populated only on the final element.
     *
     * @param request the system + user prompt pair
     * @return a reactive stream of response chunks
     */
    Flux<LlmResponse> stream(LlmRequest request);

    /** Request payload: the system and user prompt pair handed to the provider. */
    record LlmRequest(String systemPrompt, String userPrompt) {
    }

    /** Response payload: assistant text plus optional token usage and finish reason. */
    record LlmResponse(
            String content,
            Integer promptTokens,
            Integer completionTokens,
            Integer totalTokens,
            String finishReason
    ) {
    }
}
