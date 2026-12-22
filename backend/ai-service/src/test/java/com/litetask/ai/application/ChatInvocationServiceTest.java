package com.litetask.ai.application;

import com.litetask.ai.domain.AiConversationEntity;
import com.litetask.ai.domain.AiMessageEntity;
import com.litetask.ai.domain.AiOperation;
import com.litetask.ai.domain.AiUsageLogEntity;
import com.litetask.ai.dto.response.AiTextResponse;
import com.litetask.ai.infrastructure.logging.AiInvocationLogger;
import com.litetask.ai.infrastructure.mapper.AiConversationMapper;
import com.litetask.ai.infrastructure.mapper.AiMessageMapper;
import com.litetask.ai.infrastructure.mapper.AiUsageLogMapper;
import com.litetask.ai.infrastructure.quota.AiQuotaService;
import com.litetask.ai.testsupport.FakeLlmClient;
import com.litetask.common.ai.ModelProperties;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatInvocationServiceTest {

    private FakeLlmClient llmClient;
    private AiConversationMapper conversationMapper;
    private AiMessageMapper messageMapper;
    private AiUsageLogMapper usageLogMapper;
    private AiQuotaService quotaService;
    private AiInvocationLogger invocationLogger;
    private ModelProperties modelProperties;
    private ChatInvocationService service;
    private UUID currentUserId;

    @BeforeEach
    void setUp() {
        llmClient = new FakeLlmClient();
        conversationMapper = mock(AiConversationMapper.class);
        messageMapper = mock(AiMessageMapper.class);
        usageLogMapper = mock(AiUsageLogMapper.class);
        quotaService = mock(AiQuotaService.class);
        invocationLogger = mock(AiInvocationLogger.class);
        modelProperties = new ModelProperties();
        modelProperties.setProvider("stub");
        modelProperties.setChatModel("stub-chat");

        service = new ChatInvocationService(
                llmClient, conversationMapper, messageMapper, usageLogMapper,
                quotaService, invocationLogger, modelProperties);

        currentUserId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(currentUserId, "tester", null));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void invokeHappyPath() {
        llmClient.respondWith("hello world");
        when(conversationMapper.insert(any(AiConversationEntity.class))).thenReturn(1);
        when(messageMapper.insert(any(AiMessageEntity.class))).thenReturn(1);
        when(usageLogMapper.insert(any(AiUsageLogEntity.class))).thenReturn(1);

        AiTextResponse out = service.invoke(ChatInvocationService.InvocationContext.builder()
                .operation(AiOperation.ASSIST)
                .systemPrompt("sys")
                .userPrompt("hi")
                .build());

        assertEquals("hello world", out.content());
        assertEquals("stub", out.provider());
        assertEquals("stub-chat", out.model());
        assertEquals(11, out.promptTokens());
        assertEquals(22, out.completionTokens());
        assertEquals(33, out.totalTokens());
        assertNotNull(out.conversationId());

        verify(quotaService).acquire(any());

        // user + assistant message persisted
        ArgumentCaptor<AiMessageEntity> msgCaptor = ArgumentCaptor.forClass(AiMessageEntity.class);
        verify(messageMapper, atLeastOnce()).insert(msgCaptor.capture());
        boolean hasUser = msgCaptor.getAllValues().stream().anyMatch(m -> "USER".equals(m.getRole()));
        boolean hasAssistant = msgCaptor.getAllValues().stream().anyMatch(m -> "ASSISTANT".equals(m.getRole()));
        assertTrue(hasUser);
        assertTrue(hasAssistant);

        // usage log written
        ArgumentCaptor<AiUsageLogEntity> usageCaptor = ArgumentCaptor.forClass(AiUsageLogEntity.class);
        verify(usageLogMapper).insert(usageCaptor.capture());
        AiUsageLogEntity logged = usageCaptor.getValue();
        assertEquals(Boolean.TRUE, logged.getSuccess());
        assertEquals("ASSIST", logged.getOperation());
        assertEquals(33, logged.getTotalTokens());
        assertNotNull(logged.getLatencyMs());

        // ai-invocation logger received the success event
        verify(invocationLogger).logSuccess(any());
    }

    /**
     * Critical contract: {@code invokeRaw} must NOT persist the success usage_log entry,
     * otherwise a downstream parse failure would leave both a success row and a failure
     * row in {@code ai_usage_logs} for the same call. Only {@code recordSuccess} writes
     * the success row.
     */
    @Test
    void invokeRawDoesNotPersistSuccessUsageLog() {
        llmClient.respondWith("raw output");
        when(conversationMapper.insert(any(AiConversationEntity.class))).thenReturn(1);
        when(messageMapper.insert(any(AiMessageEntity.class))).thenReturn(1);

        ChatInvocationService.InvocationResult result = service.invokeRaw(
                ChatInvocationService.InvocationContext.builder()
                        .operation(AiOperation.ISSUES_GENERATE)
                        .systemPrompt("sys")
                        .userPrompt("hi")
                        .build());

        assertEquals("raw output", result.content());
        // user + assistant message persisted, but no usage_log yet, no ai-invocation log yet
        verify(usageLogMapper, org.mockito.Mockito.never()).insert(any(AiUsageLogEntity.class));
        verify(invocationLogger, org.mockito.Mockito.never()).logSuccess(any());

        // Now the caller explicitly commits the success row
        service.recordSuccess(ChatInvocationService.InvocationContext.builder()
                        .operation(AiOperation.ISSUES_GENERATE)
                        .systemPrompt("sys").userPrompt("hi").build(),
                result);
        verify(usageLogMapper).insert(any(AiUsageLogEntity.class));
        verify(invocationLogger).logSuccess(any());
    }

    /**
     * Verifies the parse-failure path produces exactly one failure usage_log row and never
     * a success row - the regression test for the previously contradictory double insert.
     */
    @Test
    void recordParseFailureWritesExactlyOneFailureRow() {
        llmClient.respondWith("not json");
        when(messageMapper.insert(any(AiMessageEntity.class))).thenReturn(1);
        when(usageLogMapper.insert(any(AiUsageLogEntity.class))).thenReturn(1);

        ChatInvocationService.InvocationResult result = service.invokeRaw(
                ChatInvocationService.InvocationContext.builder()
                        .operation(AiOperation.ISSUES_GENERATE)
                        .systemPrompt("sys")
                        .userPrompt("hi")
                        .build());

        service.recordParseFailure(
                ChatInvocationService.InvocationContext.builder()
                        .operation(AiOperation.ISSUES_GENERATE)
                        .systemPrompt("sys").userPrompt("hi").build(),
                result, new RuntimeException("invalid json"));

        // Exactly one failure row (no success row before it).
        ArgumentCaptor<AiUsageLogEntity> captor = ArgumentCaptor.forClass(AiUsageLogEntity.class);
        verify(usageLogMapper).insert(captor.capture());
        AiUsageLogEntity row = captor.getValue();
        assertEquals(Boolean.FALSE, row.getSuccess());
        assertEquals("AI_OUTPUT_PARSE_FAILURE", row.getErrorCode());
        verify(invocationLogger).logFailure(any(), any(), any());
    }

    @Test
    void invokeReusesExistingConversationOwnedByCaller() {
        llmClient.respondWith("ok");
        UUID convId = UUID.randomUUID();
        AiConversationEntity existing = new AiConversationEntity();
        existing.setId(convId);
        existing.setUserId(currentUserId);
        when(conversationMapper.selectById(convId)).thenReturn(existing);

        AiTextResponse out = service.invoke(ChatInvocationService.InvocationContext.builder()
                .operation(AiOperation.ASSIST)
                .systemPrompt("sys")
                .userPrompt("hi")
                .conversationId(convId)
                .build());

        assertEquals(convId, out.conversationId());
    }

    @Test
    void invokeRejectsConversationOwnedByOtherUser() {
        llmClient.respondWith("ok");
        UUID convId = UUID.randomUUID();
        AiConversationEntity existing = new AiConversationEntity();
        existing.setId(convId);
        existing.setUserId(UUID.randomUUID()); // some other user owns it
        when(conversationMapper.selectById(convId)).thenReturn(existing);

        com.litetask.common.core.exception.BizException ex =
                org.junit.jupiter.api.Assertions.assertThrows(
                        com.litetask.common.core.exception.BizException.class,
                        () -> service.invoke(ChatInvocationService.InvocationContext.builder()
                                .operation(AiOperation.ASSIST)
                                .systemPrompt("sys")
                                .userPrompt("hi")
                                .conversationId(convId)
                                .build()));

        assertEquals("ai.conversation.notFound", ex.getErrorCode().getMessage());
    }

    @Test
    void invokeRejectsMissingConversation() {
        UUID convId = UUID.randomUUID();
        when(conversationMapper.selectById(convId)).thenReturn(null);

        com.litetask.common.core.exception.BizException ex =
                org.junit.jupiter.api.Assertions.assertThrows(
                        com.litetask.common.core.exception.BizException.class,
                        () -> service.invoke(ChatInvocationService.InvocationContext.builder()
                                .operation(AiOperation.ASSIST)
                                .systemPrompt("sys")
                                .userPrompt("hi")
                                .conversationId(convId)
                                .build()));

        assertEquals("ai.conversation.notFound", ex.getErrorCode().getMessage());
    }

    @Test
    void invokePropagatesProviderFailure() {
        FakeLlmClient failingClient = new FakeLlmClient()
                .failWith(new RuntimeException("provider down"));
        ChatInvocationService failing = new ChatInvocationService(
                failingClient, conversationMapper, messageMapper, usageLogMapper,
                quotaService, invocationLogger, modelProperties);

        com.litetask.common.core.exception.BizException ex =
                org.junit.jupiter.api.Assertions.assertThrows(
                        com.litetask.common.core.exception.BizException.class,
                        () -> failing.invoke(ChatInvocationService.InvocationContext.builder()
                                .operation(AiOperation.ASSIST)
                                .systemPrompt("sys")
                                .userPrompt("hi")
                                .build()));

        assertEquals("ai.provider.failure", ex.getErrorCode().getMessage());
        verify(invocationLogger).logFailure(any(), any(), any());
    }

    @Test
    void invokeClassifiesTimeoutSeparately() {
        FakeLlmClient timeoutClient = new FakeLlmClient().failWith(
                new RuntimeException("read timed out", new java.util.concurrent.TimeoutException("upstream")));
        ChatInvocationService timing = new ChatInvocationService(
                timeoutClient, conversationMapper, messageMapper, usageLogMapper,
                quotaService, invocationLogger, modelProperties);

        com.litetask.common.core.exception.BizException ex =
                org.junit.jupiter.api.Assertions.assertThrows(
                        com.litetask.common.core.exception.BizException.class,
                        () -> timing.invoke(ChatInvocationService.InvocationContext.builder()
                                .operation(AiOperation.ASSIST)
                                .systemPrompt("sys")
                                .userPrompt("hi")
                                .build()));

        assertEquals("ai.provider.timeout", ex.getErrorCode().getMessage());
    }
}
