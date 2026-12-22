package com.litetask.ai.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.ai.config.AiExecutorConfig;
import com.litetask.ai.config.SseStreamProperties;
import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.domain.AiOperation;
import com.litetask.ai.dto.request.AssistRequest;
import com.litetask.ai.infrastructure.logging.AiSseStreamLogger;
import com.litetask.ai.infrastructure.quota.AiQuotaService;
import com.litetask.ai.infrastructure.quota.AiQuotaService.SseSlotReservation;
import com.litetask.common.ai.ModelProperties;
import com.litetask.common.core.thread.MdcTaskDecorator;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Drives the M11 SSE streaming AI endpoint.
 * <p>
 * Lifecycle (single stream):
 * <ol>
 *   <li>Authorize caller, reserve daily quota slot, then SSE concurrency slots
 *       (per-user / per-workspace / per-project).</li>
 *   <li>Persist conversation + USER message via {@link ChatInvocationService#prepareStream}.</li>
 *   <li>Emit {@code metadata} event with conversationId / provider / model.</li>
 *   <li>Subscribe to {@link LlmClient#stream} on the dedicated SSE executor.
 *       For each chunk emit {@code delta}; on the final chunk grab token usage.</li>
 *   <li>On normal completion: persist ASSISTANT message + success usage_log
 *       (transactional inside {@link ChatInvocationService}). If persistence fails we
 *       emit {@code error} - never {@code done} - so clients cannot mistake a half-saved
 *       call for full success. On success, emit {@code stream_delta_summary} +
 *       {@code stream_done}, complete the emitter, release SSE concurrency.</li>
 *   <li>On upstream error: emit {@code error}, persist failure usage_log,
 *       complete emitter, release SSE concurrency, log {@code stream_error}.</li>
 *   <li>On client disconnect / timeout: cancel upstream subscription, persist failure usage_log,
 *       release SSE concurrency, log {@code stream_client_disconnect} or {@code stream_client_timeout}.
 *       MDC is preserved by the {@link MdcTaskDecorator} on the SSE executor and explicitly
 *       restored before logging from Reactor scheduler threads. The {@code finally} of every
 *       Reactor handler clears MDC again so the scheduler thread does not leak our traceId
 *       into an unrelated subscription that lands on the same worker next.</li>
 * </ol>
 *
 * <p>The production {@link LlmClient} delegates streaming to Spring AI; ai-service never writes
 * its own OpenAI SSE chunk parser.</p>
 */
@Slf4j
@Service
public class AiAssistStreamService {

    private static final String EVENT_METADATA = "metadata";
    private static final String EVENT_DELTA = "delta";
    private static final String EVENT_DONE = "done";
    private static final String EVENT_ERROR = "error";

    /**
     * Emit a periodic {@code stream_delta_summary} every N deltas. Set to 0 to only emit
     * the final summary at done time. The cadence is intentionally low-frequency: per-token
     * INFO lines are explicitly forbidden by the M11 plan.
     */
    private static final int DELTA_SUMMARY_EVERY = 32;

    private final LlmClient llmClient;
    private final ChatInvocationService chatInvocationService;
    private final AiPermissionService permissionService;
    private final PromptTemplateRegistry promptRegistry;
    private final AiQuotaService quotaService;
    private final AiSseStreamLogger sseLogger;
    private final ModelProperties modelProperties;
    private final SseStreamProperties sseProperties;
    private final ThreadPoolTaskExecutor sseExecutor;
    private final ObjectMapper objectMapper;

    /**
     * Constructor written by hand so {@link Qualifier} reaches the constructor parameter -
     * Lombok's {@code @RequiredArgsConstructor} does not copy field-level annotations to
     * generated parameters by default, which breaks bean selection when multiple
     * {@link ThreadPoolTaskExecutor} beans exist (we have three: ai-call / ai-sse / ai-rag).
     */
    public AiAssistStreamService(LlmClient llmClient,
                                 ChatInvocationService chatInvocationService,
                                 AiPermissionService permissionService,
                                 PromptTemplateRegistry promptRegistry,
                                 AiQuotaService quotaService,
                                 AiSseStreamLogger sseLogger,
                                 ModelProperties modelProperties,
                                 SseStreamProperties sseProperties,
                                 @Qualifier(AiExecutorConfig.AI_SSE_EXECUTOR) ThreadPoolTaskExecutor sseExecutor,
                                 ObjectMapper objectMapper) {
        this.llmClient = llmClient;
        this.chatInvocationService = chatInvocationService;
        this.permissionService = permissionService;
        this.promptRegistry = promptRegistry;
        this.quotaService = quotaService;
        this.sseLogger = sseLogger;
        this.modelProperties = modelProperties;
        this.sseProperties = sseProperties;
        this.sseExecutor = sseExecutor;
        this.objectMapper = objectMapper;
    }

    /**
     * Build, register and return an {@link SseEmitter} for the streaming assist call.
     * The emitter is returned synchronously; the actual streaming work is dispatched on
     * {@link AiExecutorConfig#AI_SSE_EXECUTOR} so the request-handling thread can be released.
     */
    public SseEmitter stream(AssistRequest req) {
        // Permission check FIRST so a forbidden caller never reserves quota or concurrency.
        permissionService.requireCurrentUser();
        if (req.projectId() != null) {
            permissionService.requireProjectAccess(req.projectId());
        }

        // prepareStream resolves userId from UserContextHolder, reserves daily quota and
        // persists the USER message + conversation. It throws BizException on bad input,
        // missing/foreign conversation, or quota exhaustion before we touch any SSE state.
        ChatInvocationService.InvocationContext ctx = ChatInvocationService.InvocationContext.builder()
                .operation(AiOperation.ASSIST_STREAM)
                .systemPrompt(promptRegistry.systemFor(AiOperation.ASSIST))
                .userPrompt(req.prompt())
                .workspaceId(req.workspaceId())
                .projectId(req.projectId())
                .conversationId(req.conversationId())
                .build();
        ChatInvocationService.StreamPreparation prep = chatInvocationService.prepareStream(ctx);

        // SSE concurrency slots (user + workspace + project) - acquired AFTER prepareStream so
        // failed-input requests don't count toward any concurrent stream cap. Atomic per-key
        // and rolled back as a unit if any scope is over capacity.
        SseSlotReservation reservation = quotaService.acquireSseSlots(
                prep.userId(), ctx.workspaceId(), ctx.projectId());

        long timeoutMs = sseProperties.getTimeout().toMillis();
        SseEmitter emitter = new SseEmitter(timeoutMs);
        StreamSession session = new StreamSession(ctx, prep, reservation, emitter, MDC.getCopyOfContextMap());

        // metadata event must go out BEFORE we hand off to the executor: SseEmitter requires
        // the first send to happen on the same dispatcher thread or the response won't be
        // committed in time and clients will see a 500. Sending metadata also lets us discover
        // a closed connection cheaply, before we kick off the upstream model call.
        try {
            sendEvent(emitter, EVENT_METADATA, metadataPayload(prep.conversationId()));
        } catch (IOException ex) {
            // Client already gone - release everything and never start the upstream call.
            log.debug("client gone before metadata sent, conversationId={}", prep.conversationId());
            session.releaseOnce();
            return emitter;
        }

        // Wire client-side lifecycle hooks BEFORE submitting the upstream subscription so a
        // very fast client-disconnect cannot race the subscriber into never-cleaned state.
        emitter.onCompletion(session::onClientCompletion);
        emitter.onTimeout(session::onClientTimeout);
        emitter.onError(session::onClientError);

        sseLogger.logStart(prep.conversationId(), prep.userId(),
                ctx.workspaceId(), ctx.projectId(),
                ctx.operation().name(),
                modelProperties.getProvider(), modelProperties.getChatModel(),
                sseProperties.getTimeout().getSeconds());

        // Submit on the SSE executor (MdcTaskDecorator preserves traceId / userId).
        sseExecutor.execute(() -> driveStream(session));
        return emitter;
    }

    /**
     * Subscribe to LlmClient.stream() and pump deltas into the SseEmitter. Runs on the SSE
     * executor; MDC has already been replayed by {@link MdcTaskDecorator}.
     */
    private void driveStream(StreamSession session) {
        try {
            Disposable subscription = llmClient.stream(new LlmClient.LlmRequest(
                            session.ctx.systemPrompt(), session.ctx.userPrompt()))
                    // Errors and completion handlers run on Reactor scheduler threads; we
                    // re-install MDC inside each handler so log lines keep the right traceId
                    // and CLEAR it in the finally so the scheduler thread does not leak the
                    // traceId into the next subscription it serves.
                    .subscribe(
                            chunk -> withMdc(session, () -> handleChunk(session, chunk)),
                            err -> withMdc(session, () -> handleUpstreamError(session, err)),
                            () -> withMdc(session, () -> handleUpstreamComplete(session)));
            session.subscription.set(subscription);
            // Race: the client may have disconnected between submit() and subscribe(). If so,
            // dispose immediately - the lifecycle callbacks already ran and released everything.
            if (session.terminated.get()) {
                subscription.dispose();
            }
        } catch (RuntimeException ex) {
            // Upstream call failed before subscription (e.g. provider URL invalid) - treat as
            // an upstream error so we still emit `error` and release resources.
            handleUpstreamError(session, ex);
        }
    }

    private void handleChunk(StreamSession session, LlmClient.LlmResponse chunk) {
        if (session.terminated.get() || chunk == null) {
            return;
        }
        // Capture token usage and finishReason as they show up; providers typically only
        // populate these on the final chunk but we keep the most recent non-null values.
        if (chunk.promptTokens() != null) session.promptTokens.set(chunk.promptTokens());
        if (chunk.completionTokens() != null) session.completionTokens.set(chunk.completionTokens());
        if (chunk.totalTokens() != null) session.totalTokens.set(chunk.totalTokens());
        if (chunk.finishReason() != null && !chunk.finishReason().isEmpty()) {
            session.finishReason.set(chunk.finishReason());
        }
        String text = chunk.content();
        if (text != null && !text.isEmpty()) {
            int count = session.deltaCount.incrementAndGet();
            session.accumulated.append(text);
            try {
                sendEvent(session.emitter, EVENT_DELTA, Map.of("text", text));
            } catch (IOException ex) {
                // Client gone mid-stream - cancel upstream and let onCompletion/onError
                // hooks finish releasing resources.
                log.debug("delta send failed, disposing subscription. conversationId={} reason={}",
                        session.prep.conversationId(), ex.getMessage());
                Disposable d = session.subscription.get();
                if (d != null) {
                    d.dispose();
                }
                return;
            }
            // Periodic delta_summary checkpoint. Single line per N deltas keeps the log
            // useful for diagnosing stuck streams without paying a line per token.
            if (DELTA_SUMMARY_EVERY > 0 && count % DELTA_SUMMARY_EVERY == 0) {
                sseLogger.logDeltaSummary(session.prep.conversationId(),
                        count, session.accumulated.length(), session.elapsedMs());
            }
        }
    }

    private void handleUpstreamComplete(StreamSession session) {
        if (!session.terminated.compareAndSet(false, true)) {
            return;
        }
        long latencyMs = session.elapsedMs();
        String assistantText = session.accumulated.toString();
        Integer promptTokens = nullable(session.promptTokens);
        Integer completionTokens = nullable(session.completionTokens);
        Integer totalTokens = nullable(session.totalTokens);

        // Persist ASSISTANT message + success usage_log atomically (recordStreamSuccess is
        // @Transactional inside ChatInvocationService). On persistence failure we MUST switch
        // to the error path - sending `done` after a failed save would tell the client the
        // call fully succeeded while the database is missing the assistant turn / usage log.
        try {
            chatInvocationService.recordStreamSuccess(session.ctx, session.prep.userId(),
                    session.prep.conversationId(), assistantText, latencyMs,
                    promptTokens, completionTokens, totalTokens);
        } catch (RuntimeException persistEx) {
            log.warn("recordStreamSuccess failed, switching to error event. conversationId={} message={}",
                    session.prep.conversationId(), persistEx.getMessage());
            // The transactional method either committed both rows or neither; we don't have
            // a half-state to recover. Treat as an internal failure and tell the client.
            emitErrorAndComplete(session, AiErrorCode.AI_PROVIDER_FAILURE,
                    "assistant message persistence failed", latencyMs, /*recordFailureLog=*/false);
            return;
        }

        // Final delta_summary so the log carries one summary line per stream even when
        // the periodic threshold wasn't reached (e.g. very short replies).
        sseLogger.logDeltaSummary(session.prep.conversationId(),
                session.deltaCount.get(), assistantText.length(), latencyMs);

        Map<String, Object> donePayload = new LinkedHashMap<>();
        donePayload.put("finishReason", session.finishReason.get());
        donePayload.put("totalChars", assistantText.length());
        donePayload.put("deltaCount", session.deltaCount.get());
        if (totalTokens != null) donePayload.put("totalTokens", totalTokens);
        try {
            sendEvent(session.emitter, EVENT_DONE, donePayload);
        } catch (IOException ignored) {
            // Client may have gone right at the end; nothing actionable.
        }
        session.emitter.complete();
        session.releaseOnce();
        sseLogger.logDone(session.prep.conversationId(), session.finishReason.get(),
                assistantText.length(), session.deltaCount.get(),
                latencyMs, promptTokens, completionTokens);
    }

    private void handleUpstreamError(StreamSession session, Throwable err) {
        if (!session.terminated.compareAndSet(false, true)) {
            return;
        }
        long latencyMs = session.elapsedMs();
        AiErrorCode mapped = classifyProviderException(err);
        emitErrorAndComplete(session, mapped, err == null ? null : err.getMessage(),
                latencyMs, /*recordFailureLog=*/true);
    }

    /**
     * Shared error tail: persist a failure usage_log row, send the {@code error} event,
     * complete the emitter, release SSE concurrency, log {@code stream_error}.
     * <p>
     * {@code recordFailureLog=false} is used by the persistence-failure path
     * ({@link #handleUpstreamComplete}) - in that case the persistence layer is the very
     * thing that broke, so attempting another insert would just throw again.
     */
    private void emitErrorAndComplete(StreamSession session, AiErrorCode mapped,
                                      String errorMessage, long latencyMs, boolean recordFailureLog) {
        if (recordFailureLog) {
            try {
                chatInvocationService.recordStreamFailure(session.ctx, session.prep.userId(),
                        session.prep.conversationId(), latencyMs,
                        new RuntimeException(errorMessage == null ? mapped.name() : errorMessage),
                        mapped);
            } catch (RuntimeException persistEx) {
                log.warn("recordStreamFailure persistence failed conversationId={} message={}",
                        session.prep.conversationId(), persistEx.getMessage());
            }
        }
        Map<String, Object> errorPayload = new LinkedHashMap<>();
        errorPayload.put("errorCode", mapped.name());
        errorPayload.put("message", mapped.getMessage());
        try {
            sendEvent(session.emitter, EVENT_ERROR, errorPayload);
        } catch (IOException ignored) {
            // Client may have already gone.
        }
        try {
            session.emitter.complete();
        } catch (RuntimeException ignored) {
            // Already completed in another callback - nothing to do.
        }
        session.releaseOnce();
        sseLogger.logError(session.prep.conversationId(), mapped.name(), errorMessage, latencyMs);
    }

    /** Reuses the same heuristic as the synchronous path. Kept private to avoid coupling. */
    private static AiErrorCode classifyProviderException(Throwable ex) {
        Throwable cur = ex;
        for (int i = 0; cur != null && i < 5; i++) {
            String name = cur.getClass().getName();
            String msg = cur.getMessage() == null ? "" : cur.getMessage().toLowerCase();
            if (name.contains("Timeout") || name.endsWith("TimeoutException")
                    || msg.contains("timed out") || msg.contains("timeout")) {
                return AiErrorCode.AI_PROVIDER_TIMEOUT;
            }
            cur = cur.getCause();
        }
        return AiErrorCode.AI_PROVIDER_FAILURE;
    }

    private void sendEvent(SseEmitter emitter, String name, Object payload) throws IOException {
        try {
            emitter.send(SseEmitter.event()
                    .name(name)
                    .data(objectMapper.writeValueAsString(payload), org.springframework.http.MediaType.APPLICATION_JSON));
        } catch (JsonProcessingException ex) {
            // We construct the payload ourselves out of plain Maps / records, so this only
            // happens if a future caller passes an unserializable type. Wrap as IOException
            // so the existing emitter-error handling kicks in.
            throw new IOException("failed to serialize sse payload", ex);
        }
    }

    private Map<String, Object> metadataPayload(UUID conversationId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("conversationId", conversationId);
        payload.put("provider", modelProperties.getProvider());
        payload.put("model", modelProperties.getChatModel());
        payload.put("timeoutSeconds", sseProperties.getTimeout().getSeconds());
        return payload;
    }

    private static Integer nullable(AtomicInteger v) {
        int n = v.get();
        return n <= 0 ? null : n;
    }

    /**
     * Re-install the originating MDC map before running {@code action} on whatever Reactor
     * scheduler thread happens to deliver the event, then RESTORE (not just clear) so the
     * scheduler thread is left exactly as we found it. If the previous MDC was empty we
     * explicitly {@code MDC.clear()} so a leaked traceId from an earlier subscription on
     * the same worker thread cannot land on the next one.
     */
    private void withMdc(StreamSession session, Runnable action) {
        Map<String, String> previous = MDC.getCopyOfContextMap();
        try {
            if (session.mdcSnapshot == null || session.mdcSnapshot.isEmpty()) {
                MDC.clear();
            } else {
                MDC.setContextMap(session.mdcSnapshot);
            }
            action.run();
        } finally {
            if (previous == null || previous.isEmpty()) {
                MDC.clear();
            } else {
                MDC.setContextMap(previous);
            }
        }
    }

    /**
     * Per-stream mutable state. Lives only inside {@link AiAssistStreamService} - the
     * controller never sees it. All mutation is single-writer (the SSE executor for chunk
     * pumping; the client thread for completion/timeout/error callbacks). The
     * {@code terminated} flag funnels every terminal path through exactly one branch.
     */
    private final class StreamSession {

        final ChatInvocationService.InvocationContext ctx;
        final ChatInvocationService.StreamPreparation prep;
        final SseSlotReservation reservation;
        final SseEmitter emitter;
        final Map<String, String> mdcSnapshot;
        final long startedAtNanos = System.nanoTime();
        final StringBuilder accumulated = new StringBuilder();
        final AtomicInteger deltaCount = new AtomicInteger();
        final AtomicInteger promptTokens = new AtomicInteger();
        final AtomicInteger completionTokens = new AtomicInteger();
        final AtomicInteger totalTokens = new AtomicInteger();
        final AtomicReference<String> finishReason = new AtomicReference<>("stop");
        final AtomicReference<Disposable> subscription = new AtomicReference<>();
        final AtomicBoolean terminated = new AtomicBoolean(false);
        final AtomicBoolean concurrencyReleased = new AtomicBoolean(false);
        // Tracks the elapsed-ms field on terminal events; not used for timing math but
        // available for debug-logging when a stream went through multiple terminal hooks.
        @SuppressWarnings("unused")
        final AtomicLong terminalElapsedMs = new AtomicLong();

        StreamSession(ChatInvocationService.InvocationContext ctx,
                      ChatInvocationService.StreamPreparation prep,
                      SseSlotReservation reservation,
                      SseEmitter emitter,
                      Map<String, String> mdcSnapshot) {
            this.ctx = ctx;
            this.prep = prep;
            this.reservation = reservation;
            this.emitter = emitter;
            this.mdcSnapshot = mdcSnapshot;
        }

        long elapsedMs() {
            return (System.nanoTime() - startedAtNanos) / 1_000_000;
        }

        /** Idempotent SSE concurrency release (all reserved scopes). Safe to call from any callback. */
        void releaseOnce() {
            if (concurrencyReleased.compareAndSet(false, true)) {
                quotaService.releaseSseSlots(reservation);
            }
        }

        void onClientCompletion() {
            // Reached after our own complete() OR after the client disconnected. We rely on
            // `terminated` to distinguish: if we already terminated normally, this is a
            // post-complete cleanup; otherwise it's an unexpected client disconnect.
            if (!terminated.compareAndSet(false, true)) {
                releaseOnce();
                return;
            }
            withMdc(this, () -> {
                long elapsed = elapsedMs();
                cancelUpstream();
                releaseOnce();
                // Persist a failure usage_log so analytics still sees the call landed.
                // We use AI_PROVIDER_FAILURE as a generic "stream did not finish" code -
                // we don't have a more specific cause here.
                try {
                    chatInvocationService.recordStreamFailure(ctx, prep.userId(),
                            prep.conversationId(), elapsed,
                            new RuntimeException("client disconnect"),
                            AiErrorCode.AI_PROVIDER_FAILURE);
                } catch (RuntimeException ignored) {
                    // Persistence failure on a disconnect is silent - no client to surface to.
                }
                sseLogger.logClientDisconnect(prep.conversationId(), elapsed, true);
            });
        }

        void onClientTimeout() {
            if (!terminated.compareAndSet(false, true)) {
                return;
            }
            withMdc(this, () -> {
                long elapsed = elapsedMs();
                cancelUpstream();
                releaseOnce();
                try {
                    chatInvocationService.recordStreamFailure(ctx, prep.userId(),
                            prep.conversationId(), elapsed,
                            new java.util.concurrent.TimeoutException("sse emitter timeout"),
                            AiErrorCode.AI_PROVIDER_TIMEOUT);
                } catch (RuntimeException ignored) {
                    // Persistence failure on timeout is silent.
                }
                sseLogger.logClientTimeout(prep.conversationId(), elapsed, true);
                emitter.complete();
            });
        }

        void onClientError(Throwable t) {
            if (!terminated.compareAndSet(false, true)) {
                return;
            }
            withMdc(this, () -> {
                long elapsed = elapsedMs();
                cancelUpstream();
                releaseOnce();
                AiErrorCode mapped = classifyProviderException(t);
                try {
                    chatInvocationService.recordStreamFailure(ctx, prep.userId(),
                            prep.conversationId(), elapsed, t, mapped);
                } catch (RuntimeException ignored) {
                    // Persistence failure on error is silent.
                }
                sseLogger.logError(prep.conversationId(), mapped.name(),
                        t == null ? null : t.getMessage(), elapsed);
            });
        }

        private void cancelUpstream() {
            Disposable d = subscription.get();
            if (d != null && !d.isDisposed()) {
                d.dispose();
            }
        }
    }

    // Suppress the unused-import warning when List is used only via SseSlotReservation generics.
    @SuppressWarnings("unused")
    private static final List<?> KEEP_LIST_IMPORT = null;
}
