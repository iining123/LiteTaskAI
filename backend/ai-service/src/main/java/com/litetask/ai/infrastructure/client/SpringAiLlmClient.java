package com.litetask.ai.infrastructure.client;

import com.litetask.ai.application.LlmClient;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/** Production {@link LlmClient} backed by the configured Spring AI {@link ChatClient}. */
@Component
@RequiredArgsConstructor
public class SpringAiLlmClient implements LlmClient {

    private final ChatClient chatClient;

    /**
     * Performs a blocking, non-streaming chat completion for the given prompt.
     *
     * @param request the system + user prompts
     * @return the assistant text plus token usage and finish reason
     */
    @Override
    public LlmResponse call(LlmRequest request) {
        return toResponse(chatClient.prompt()
                .system(request.systemPrompt())
                .user(request.userPrompt())
                .call()
                .chatResponse());
    }

    /**
     * Streams the chat completion, emitting one {@link LlmResponse} per model chunk as it
     * arrives over the SSE-backed Spring AI stream.
     *
     * @param request the system + user prompts
     * @return a {@link Flux} of chunk-level {@link LlmResponse}s
     */
    @Override
    public Flux<LlmResponse> stream(LlmRequest request) {
        return chatClient.prompt()
                .system(request.systemPrompt())
                .user(request.userPrompt())
                .stream()
                .chatResponse()
                .map(SpringAiLlmClient::toResponse);
    }

    private static LlmResponse toResponse(ChatResponse response) {
        String content = response != null && response.getResult() != null
                && response.getResult().getOutput() != null
                ? response.getResult().getOutput().getText()
                : "";
        Usage usage = response != null && response.getMetadata() != null
                ? response.getMetadata().getUsage()
                : null;
        ChatGenerationMetadata generationMetadata = response != null && response.getResult() != null
                ? response.getResult().getMetadata()
                : null;
        return new LlmResponse(
                content,
                usage == null ? null : usage.getPromptTokens(),
                usage == null ? null : usage.getCompletionTokens(),
                usage == null ? null : usage.getTotalTokens(),
                generationMetadata == null ? null : generationMetadata.getFinishReason()
        );
    }
}
