package com.litetask.ai.testsupport;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * In-memory deterministic ChatModel used by ai-service tests.
 * <p>
 * Replaces the Spring-AI auto-configured OpenAI ChatModel so tests never reach a real provider.
 * Supports both the synchronous {@link #call(Prompt)} path and the M11 streaming
 * {@link #stream(Prompt)} path.
 */
public class StubChatModel implements ChatModel {

    private final AtomicReference<Function<Prompt, String>> responder = new AtomicReference<>(p -> "stub-response");
    /**
     * Streaming responder. When set, {@link #stream(Prompt)} emits the supplied list of chunks
     * one by one (the last one carrying the {@code stop} finish reason and usage). When unset,
     * the default {@link ChatModel#stream(Prompt)} kicks in which emits a single chunk built
     * from {@link #call(Prompt)}.
     */
    private final AtomicReference<Function<Prompt, List<String>>> streamResponder = new AtomicReference<>();
    private final AtomicReference<RuntimeException> streamError = new AtomicReference<>();
    private final AtomicInteger callCount = new AtomicInteger();
    private final AtomicInteger streamCallCount = new AtomicInteger();

    public StubChatModel respondWith(String fixedResponse) {
        this.responder.set(p -> fixedResponse);
        return this;
    }

    public StubChatModel respondWith(Function<Prompt, String> fn) {
        this.responder.set(fn);
        return this;
    }

    /** Configure {@link #stream(Prompt)} to emit the supplied chunks in order. */
    public StubChatModel streamChunks(String... chunks) {
        List<String> snapshot = List.of(chunks);
        this.streamResponder.set(p -> snapshot);
        return this;
    }

    /** Configure {@link #stream(Prompt)} to fail with the supplied exception. */
    public StubChatModel streamError(RuntimeException ex) {
        this.streamError.set(ex);
        return this;
    }

    /**
     * Clear stream chunks / error / call counts so a Spring-singleton stub can be safely
     * reused across tests. Synchronous {@link #respondWith} responder is left untouched
     * because tests that need a custom responder set it in their own setUp.
     */
    public StubChatModel resetStreamState() {
        this.streamResponder.set(null);
        this.streamError.set(null);
        this.streamCallCount.set(0);
        return this;
    }

    public int callCount() {
        return callCount.get();
    }

    public int streamCallCount() {
        return streamCallCount.get();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        callCount.incrementAndGet();
        String text = responder.get().apply(prompt);
        AssistantMessage msg = new AssistantMessage(text);
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .id("stub-" + callCount.get())
                .model("stub-chat")
                .usage(new DefaultUsage(11, 22, 33))
                .build();
        return new ChatResponse(List.of(new Generation(msg)), metadata);
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        streamCallCount.incrementAndGet();
        RuntimeException err = streamError.get();
        if (err != null) {
            return Flux.error(err);
        }
        Function<Prompt, List<String>> fn = streamResponder.get();
        if (fn == null) {
            // Fall back to the StreamingChatModel default - emits a single chunk built from call().
            return ChatModel.super.stream(prompt);
        }
        List<String> chunks = fn.apply(prompt);
        if (chunks == null || chunks.isEmpty()) {
            return Flux.empty();
        }
        // Emit each chunk as its own ChatResponse. The last chunk carries the stop finish
        // reason and usage so the caller's accumulator + done event is exercised.
        int last = chunks.size() - 1;
        return Flux.range(0, chunks.size()).map(i -> {
            String text = chunks.get(i);
            boolean isLast = i == last;
            AssistantMessage msg = new AssistantMessage(text);
            Generation gen = isLast
                    ? new Generation(msg, ChatGenerationMetadata.builder().finishReason("stop").build())
                    : new Generation(msg);
            ChatResponseMetadata.Builder mb = ChatResponseMetadata.builder()
                    .id("stub-stream-" + streamCallCount.get())
                    .model("stub-chat");
            if (isLast) {
                mb.usage(new DefaultUsage(11, 22, 33));
            }
            return new ChatResponse(List.of(gen), mb.build());
        });
    }
}
