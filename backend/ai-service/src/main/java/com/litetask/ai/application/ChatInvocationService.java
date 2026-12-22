package com.litetask.ai.application;

import com.litetask.ai.domain.AiConversationEntity;
import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.domain.AiMessageEntity;
import com.litetask.ai.domain.AiOperation;
import com.litetask.ai.domain.AiUsageLogEntity;
import com.litetask.ai.dto.response.AiTextResponse;
import com.litetask.ai.infrastructure.logging.AiInvocationEvent;
import com.litetask.ai.infrastructure.logging.AiInvocationLogger;
import com.litetask.ai.infrastructure.mapper.AiConversationMapper;
import com.litetask.ai.infrastructure.mapper.AiMessageMapper;
import com.litetask.ai.infrastructure.mapper.AiUsageLogMapper;
import com.litetask.ai.infrastructure.quota.AiQuotaService;
import com.litetask.common.ai.ModelProperties;
import com.litetask.common.ai.support.AiLogSanitizer;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Central LLM orchestration.
 * <p>
 * Every AI operation in M10 funnels through {@link #invoke}, which:
 * <ol>
 *   <li>Validates input is non-empty.</li>
 *   <li>Reserves a quota slot via {@link AiQuotaService}.</li>
 *   <li>Persists user message under a (possibly new) conversation.</li>
 *   <li>Calls the provider-neutral {@link LlmClient}.</li>
 *   <li>Persists assistant response, usage log, and the dedicated ai-invocation log entry.</li>
 * </ol>
 * AI never writes core business tables - only its own ai_* tables.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatInvocationService {

    private final LlmClient llmClient;
    private final AiConversationMapper conversationMapper;
    private final AiMessageMapper messageMapper;
    private final AiUsageLogMapper usageLogMapper;
    private final AiQuotaService quotaService;
    private final AiInvocationLogger invocationLogger;
    private final ModelProperties modelProperties;

    /**
     * Run a one-shot chat invocation end to end: validate the prompt, reserve a quota slot,
     * ensure/persist the conversation and messages, call the provider via {@link LlmClient}
     * and record a success usage log entry. Returns the assistant reply as a DTO.
     *
     * @param ctx the invocation inputs (operation, system/user prompts, scoping ids)
     * @return the assistant's text reply with provider/model metadata and token usage
     */
    public AiTextResponse invoke(InvocationContext ctx) {
        InvocationResult result = invokeRaw(ctx);
        // invokeRaw deliberately does NOT persist the success usage_log entry; the
        // caller is the only authority that knows whether downstream parsing succeeded.
        recordSuccess(ctx, result);
        return new AiTextResponse(
                result.conversationId(),
                result.content(),
                modelProperties.getProvider(),
                modelProperties.getChatModel(),
                result.promptTokens(),
                result.completionTokens(),
                result.totalTokens()
        );
    }

    /**
     * Run the chat call and return the raw assistant text plus everything the caller needs
     * to record the outcome (conversationId, userId, latencyMs, usage).
     * <p>
     * <b>Important</b>: this method only persists the USER and ASSISTANT messages; it does
     * NOT write a usage_log row. The caller MUST call either
     * {@link #recordSuccess(InvocationContext, InvocationResult)} (after downstream parsing
     * succeeds) or {@link #recordParseFailure(InvocationContext, InvocationResult, Throwable)}
     * (after downstream parsing fails). Failing to do so would lose the usage_log entry.
     * <p>
     * Provider-level failures (HTTP errors, timeouts) are still recorded here as a single
     * failure usage_log row before rethrowing, because there is no downstream parsing to do.
     */
    public InvocationResult invokeRaw(InvocationContext ctx) {
        if (ctx.userPrompt() == null || ctx.userPrompt().isBlank()) {
            throw new BizException(AiErrorCode.AI_INPUT_EMPTY);
        }

        CurrentUser user = UserContextHolder.get();
        UUID userId = user != null && user.getUserId() != null ? user.getUserId() : ctx.fallbackUserId();
        if (userId == null) {
            throw new BizException(AiErrorCode.AI_INPUT_EMPTY);
        }

        quotaService.acquire(userId);

        UUID conversationId = ensureConversation(ctx, userId);
        persistMessage(conversationId, "USER", ctx.userPrompt());

        long start = System.nanoTime();
        LlmClient.LlmResponse response;
        try {
            response = llmClient.call(new LlmClient.LlmRequest(ctx.systemPrompt(), ctx.userPrompt()));
        } catch (RuntimeException ex) {
            long latencyMs = (System.nanoTime() - start) / 1_000_000;
            AiErrorCode mapped = classifyProviderException(ex);
            recordFailure(ctx, userId, conversationId, latencyMs, ex, mapped);
            throw new BizException(mapped);
        }

        long latencyMs = (System.nanoTime() - start) / 1_000_000;
        String assistantText = response == null || response.content() == null ? "" : response.content();
        Integer promptTokens = response == null ? null : response.promptTokens();
        Integer completionTokens = response == null ? null : response.completionTokens();
        Integer totalTokens = response == null ? null : response.totalTokens();

        persistMessage(conversationId, "ASSISTANT", assistantText);

        return new InvocationResult(
                conversationId,
                userId,
                assistantText,
                latencyMs,
                promptTokens,
                completionTokens,
                totalTokens
        );
    }

    /**
     * Persist the success usage_log + ai-invocation log entry for an invocation that has
     * already returned from {@link #invokeRaw} and whose downstream parsing succeeded.
     * Idempotent callers should call this exactly once per successful AI operation.
     */
    public void recordSuccess(InvocationContext ctx, InvocationResult result) {
        recordSuccess(ctx, result.userId(), result.conversationId(), result.latencyMs(),
                result.promptTokens(), result.completionTokens(), result.totalTokens(),
                ctx.userPrompt(), result.content());
    }

    private UUID ensureConversation(InvocationContext ctx, UUID userId) {
        if (ctx.conversationId() != null) {
            AiConversationEntity existing = conversationMapper.selectById(ctx.conversationId());
            if (existing == null) {
                throw new BizException(AiErrorCode.AI_CONVERSATION_NOT_FOUND);
            }
            // Ownership check: a conversation can only be appended to by its owner.
            // Without this, anyone who knows a UUID could leak / poison another user's history.
            if (existing.getUserId() == null || !existing.getUserId().equals(userId)) {
                log.warn("conversation ownership mismatch attempt: conversationId={} actualOwner={} caller={}",
                        existing.getId(), existing.getUserId(), userId);
                throw new BizException(AiErrorCode.AI_CONVERSATION_NOT_FOUND);
            }
            return existing.getId();
        }
        AiConversationEntity entity = new AiConversationEntity();
        entity.setId(UUID.randomUUID());
        entity.setUserId(userId);
        entity.setWorkspaceId(ctx.workspaceId());
        entity.setProjectId(ctx.projectId());
        entity.setIssueId(ctx.issueId());
        entity.setOperation(ctx.operation().name());
        LocalDateTime now = LocalDateTime.now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        conversationMapper.insert(entity);
        return entity.getId();
    }

    private void persistMessage(UUID conversationId, String role, String content) {
        AiMessageEntity msg = new AiMessageEntity();
        msg.setId(UUID.randomUUID());
        msg.setConversationId(conversationId);
        msg.setRole(role);
        msg.setContent(content);
        msg.setContentDigest(AiLogSanitizer.digest(content));
        msg.setContentLength(content == null ? 0 : content.length());
        LocalDateTime now = LocalDateTime.now();
        msg.setCreatedAt(now);
        msg.setUpdatedAt(now);
        messageMapper.insert(msg);
    }

    private void recordSuccess(InvocationContext ctx, UUID userId, UUID conversationId, long latencyMs,
                               Integer promptTokens, Integer completionTokens, Integer totalTokens,
                               String prompt, String response) {
        AiUsageLogEntity log = baseUsageLog(ctx, userId, conversationId, latencyMs);
        log.setPromptTokens(promptTokens);
        log.setCompletionTokens(completionTokens);
        log.setTotalTokens(totalTokens);
        log.setSuccess(Boolean.TRUE);
        usageLogMapper.insert(log);

        invocationLogger.logSuccess(AiInvocationEvent.builder()
                .operation(ctx.operation().name())
                .userId(userId)
                .workspaceId(ctx.workspaceId())
                .projectId(ctx.projectId())
                .provider(modelProperties.getProvider())
                .model(modelProperties.getChatModel())
                .latencyMs(latencyMs)
                .promptTokens(promptTokens)
                .completionTokens(completionTokens)
                .totalTokens(totalTokens)
                .promptDigest(AiLogSanitizer.digest(prompt))
                .responseDigest(AiLogSanitizer.digest(response))
                .jsonParseStatus(jsonParseStatus(ctx.operation(), true))
                .build());
    }

    private void recordFailure(InvocationContext ctx, UUID userId, UUID conversationId, long latencyMs,
                               Throwable ex, AiErrorCode mapped) {
        AiUsageLogEntity entry = baseUsageLog(ctx, userId, conversationId, latencyMs);
        entry.setSuccess(Boolean.FALSE);
        entry.setErrorCode(mapped.name());
        // The persisted error_message column must also be sanitized: provider exceptions are
        // known to echo the request body or the model response. We never store raw content.
        entry.setErrorMessage(truncate(AiLogSanitizer.safeMessage(ex.getMessage()), 480));
        try {
            usageLogMapper.insert(entry);
        } catch (RuntimeException persistEx) {
            ChatInvocationService.log.warn("failed to persist ai_usage_logs failure record: {}",
                    AiLogSanitizer.safeMessage(persistEx.toString()));
        }

        invocationLogger.logFailure(AiInvocationEvent.builder()
                        .operation(ctx.operation().name())
                        .userId(userId)
                        .workspaceId(ctx.workspaceId())
                        .projectId(ctx.projectId())
                        .provider(modelProperties.getProvider())
                        .model(modelProperties.getChatModel())
                        .latencyMs(latencyMs)
                        .promptDigest(AiLogSanitizer.digest(ctx.userPrompt()))
                        .jsonParseStatus(mapped == AiErrorCode.AI_OUTPUT_PARSE_FAILURE
                                ? "failure" : jsonParseStatus(ctx.operation(), false))
                        .build(),
                mapped.name(),
                ex.getMessage());
    }

    private static String jsonParseStatus(AiOperation operation, boolean success) {
        if (operation == AiOperation.ISSUES_GENERATE || operation == AiOperation.ISSUE_BREAKDOWN) {
            return success ? "success" : "not_attempted";
        }
        return "not_applicable";
    }

    /**
     * Public hook so structured-output parse failures (which happen AFTER the provider call
     * returned successfully) can still be recorded as a failed AI usage log entry without
     * letting the parse error or raw model response leak.
     * <p>
     * Pairs with {@link #invokeRaw}: invokeRaw intentionally defers the success usage_log
     * entry, so when downstream parsing fails we MUST end up with exactly one failure row
     * here - never a stale success row from invokeRaw plus a second failure row.
     */
    public void recordParseFailure(InvocationContext ctx, InvocationResult result, Throwable ex) {
        recordFailure(ctx, result.userId(), result.conversationId(), result.latencyMs(),
                ex, AiErrorCode.AI_OUTPUT_PARSE_FAILURE);
    }

    /**
     * SSE streaming hook. Resolves and validates the caller, reserves a daily quota slot,
     * creates (or reuses) the conversation and persists the USER message. Returns the
     * conversation id so the SSE handler can emit {@code metadata} immediately and later
     * drive {@link #recordStreamSuccess} / {@link #recordStreamFailure}.
     * <p>
     * This is the streaming counterpart of {@link #invokeRaw} - it deliberately splits the
     * call into "prepare", "...stream happens outside this service...", "record". Persisting
     * the ASSISTANT message and writing the usage log are deferred until the stream actually
     * terminates.
     */
    public StreamPreparation prepareStream(InvocationContext ctx) {
        if (ctx.userPrompt() == null || ctx.userPrompt().isBlank()) {
            throw new BizException(AiErrorCode.AI_INPUT_EMPTY);
        }
        CurrentUser user = UserContextHolder.get();
        UUID userId = user != null && user.getUserId() != null ? user.getUserId() : ctx.fallbackUserId();
        if (userId == null) {
            throw new BizException(AiErrorCode.AI_INPUT_EMPTY);
        }
        quotaService.acquire(userId);
        UUID conversationId = ensureConversation(ctx, userId);
        persistMessage(conversationId, "USER", ctx.userPrompt());
        return new StreamPreparation(conversationId, userId);
    }

    /**
     * Called from the SSE completion path: persists the accumulated ASSISTANT message and
     * writes a single success usage_log row. Mirrors {@link #recordSuccess(InvocationContext, InvocationResult)}
     * but takes the assistant text from the streaming buffer instead of a one-shot ChatResponse.
     * <p>
     * Marked {@code @Transactional} so the message insert and usage_log insert commit together.
     * If either insert throws, both rows roll back and the SSE handler observes the
     * {@link RuntimeException}, which routes the client to an {@code error} event instead of
     * sending {@code done} on top of half-saved data.
     */
    @org.springframework.transaction.annotation.Transactional
    public void recordStreamSuccess(InvocationContext ctx,
                                    UUID userId,
                                    UUID conversationId,
                                    String assistantText,
                                    long latencyMs,
                                    Integer promptTokens,
                                    Integer completionTokens,
                                    Integer totalTokens) {
        persistMessage(conversationId, "ASSISTANT", assistantText == null ? "" : assistantText);
        recordSuccess(ctx, userId, conversationId, latencyMs,
                promptTokens, completionTokens, totalTokens,
                ctx.userPrompt(), assistantText);
    }

    /**
     * Called from the SSE error / timeout / disconnect path: writes a single failure usage_log
     * row using the supplied error code and the (sanitized) provider exception. The accumulated
     * assistant text is intentionally NOT persisted on failure to avoid storing partial outputs.
     */
    public void recordStreamFailure(InvocationContext ctx,
                                    UUID userId,
                                    UUID conversationId,
                                    long latencyMs,
                                    Throwable ex,
                                    AiErrorCode errorCode) {
        recordFailure(ctx, userId, conversationId, latencyMs, ex, errorCode);
    }

    /**
     * Map a provider-side exception to an {@link AiErrorCode}. We only inspect class names and
     * message keywords, not message content, to avoid coupling to specific provider SDKs.
     */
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

    private AiUsageLogEntity baseUsageLog(InvocationContext ctx, UUID userId, UUID conversationId, long latencyMs) {
        AiUsageLogEntity log = new AiUsageLogEntity();
        log.setId(UUID.randomUUID());
        log.setUserId(userId);
        log.setWorkspaceId(ctx.workspaceId());
        log.setProjectId(ctx.projectId());
        log.setConversationId(conversationId);
        log.setTraceId(MDC.get("traceId"));
        log.setOperation(ctx.operation().name());
        log.setProvider(modelProperties.getProvider());
        log.setModel(modelProperties.getChatModel());
        log.setLatencyMs(latencyMs);
        LocalDateTime now = LocalDateTime.now();
        log.setCreatedAt(now);
        log.setUpdatedAt(now);
        return log;
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** Inputs to {@link #invoke}. systemPrompt and userPrompt are required. */
    @lombok.Builder
    public record InvocationContext(
            AiOperation operation,
            String systemPrompt,
            String userPrompt,
            UUID workspaceId,
            UUID projectId,
            UUID issueId,
            UUID conversationId,
            UUID fallbackUserId
    ) {
    }

    /**
     * Raw chat invocation outcome carried back to {@link AiAssistService} so it can run a
     * structured-output parse and, on failure, ask {@link #recordParseFailure} to write a
     * separate failed usage_log entry.
     */
    public record InvocationResult(
            UUID conversationId,
            UUID userId,
            String content,
            long latencyMs,
            Integer promptTokens,
            Integer completionTokens,
            Integer totalTokens
    ) {
    }

    /**
     * Outcome of {@link #prepareStream(InvocationContext)}: the (new or reused) conversation id
     * and the resolved caller userId, both of which the SSE handler needs to drive lifecycle
     * events and the eventual {@link #recordStreamSuccess} / {@link #recordStreamFailure}.
     */
    public record StreamPreparation(UUID conversationId, UUID userId) {
    }
}
