package com.litetask.ai.testsupport;

import com.litetask.ai.application.LlmClient;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** Deterministic test-only fake. It is never component-scanned into dev or production. */
public final class FakeLlmClient implements LlmClient {

    private final AtomicReference<Function<LlmRequest, LlmResponse>> responder =
            new AtomicReference<>(request -> response("fake-response"));
    private final AtomicReference<List<LlmResponse>> streamResponses =
            new AtomicReference<>(List.of(response("fake-response")));
    private final AtomicReference<RuntimeException> failure = new AtomicReference<>();

    public FakeLlmClient respondWith(String content) {
        responder.set(request -> response(content));
        return this;
    }

    public FakeLlmClient respondWith(Function<LlmRequest, LlmResponse> function) {
        responder.set(function);
        return this;
    }

    public FakeLlmClient streamWith(String... chunks) {
        streamResponses.set(java.util.Arrays.stream(chunks).map(FakeLlmClient::response).toList());
        return this;
    }

    public FakeLlmClient failWith(RuntimeException exception) {
        failure.set(exception);
        return this;
    }

    @Override
    public LlmResponse call(LlmRequest request) {
        RuntimeException exception = failure.get();
        if (exception != null) {
            throw exception;
        }
        return responder.get().apply(request);
    }

    @Override
    public Flux<LlmResponse> stream(LlmRequest request) {
        RuntimeException exception = failure.get();
        if (exception != null) {
            return Flux.error(exception);
        }
        return Flux.fromIterable(streamResponses.get());
    }

    public static LlmResponse response(String content) {
        return new LlmResponse(content, 11, 22, 33, "stop");
    }
}
