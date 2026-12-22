package com.litetask.ai.application;

import com.litetask.ai.dto.request.AssistRequest;
import com.litetask.ai.dto.request.BreakdownIssueRequest;
import com.litetask.ai.dto.request.GenerateIssuesRequest;
import com.litetask.ai.dto.request.SummarizeIssueRequest;
import com.litetask.ai.dto.request.WeeklyReportRequest;
import com.litetask.ai.dto.response.AiTextResponse;
import com.litetask.ai.dto.response.BreakdownResponse;
import com.litetask.ai.dto.response.GenerateIssuesResponse;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.common.ai.ModelProperties;
import com.litetask.common.core.exception.BizException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AiAssistServiceTest {

    private ChatInvocationService chatInvocationService;
    private AiPermissionService permissionService;
    private PromptTemplateRegistry promptRegistry;
    private ModelProperties modelProperties;
    private AiAssistService aiAssistService;

    @BeforeEach
    void setUp() {
        chatInvocationService = mock(ChatInvocationService.class);
        permissionService = mock(AiPermissionService.class);
        promptRegistry = new PromptTemplateRegistry();
        modelProperties = new ModelProperties();
        modelProperties.setProvider("stub");
        modelProperties.setChatModel("stub-chat");
        aiAssistService = new AiAssistService(chatInvocationService, permissionService, promptRegistry, modelProperties);
    }

    private ChatInvocationService.InvocationResult fakeRaw(String content) {
        return new ChatInvocationService.InvocationResult(
                UUID.randomUUID(), UUID.randomUUID(), content, 12L, 1, 2, 3);
    }

    private AiTextResponse fakeText(String content) {
        return new AiTextResponse(UUID.randomUUID(), content, "stub", "stub-chat", 1, 2, 3);
    }

    @Test
    void assistDelegates() {
        when(chatInvocationService.invoke(any())).thenReturn(fakeText("hello"));
        AiTextResponse out = aiAssistService.assist(new AssistRequest("hi", null, null, null));
        assertEquals("hello", out.content());
        verify(permissionService).requireCurrentUser();
    }

    @Test
    void assistWithProjectIdRequiresProjectAccess() {
        when(chatInvocationService.invoke(any())).thenReturn(fakeText("hello"));
        UUID projectId = UUID.randomUUID();
        aiAssistService.assist(new AssistRequest("hi", null, projectId, null));
        verify(permissionService).requireProjectAccess(projectId);
    }

    @Test
    void generateIssuesParsesStructuredOutput() {
        UUID projectId = UUID.randomUUID();
        String json = "{\"items\":[" +
                "{\"title\":\"A\",\"description\":\"do A\",\"priority\":\"HIGH\",\"labels\":[\"x\"]}," +
                "{\"title\":\"B\",\"description\":\"do B\",\"priority\":\"LOW\",\"labels\":[]}" +
                "]}";
        when(chatInvocationService.invokeRaw(any())).thenReturn(fakeRaw(json));

        GenerateIssuesResponse out = aiAssistService.generateIssues(
                new GenerateIssuesRequest(projectId, "build a login flow", 2));

        verify(permissionService).requireProjectAccess(projectId);
        assertEquals(2, out.suggestions().size());
        assertEquals("A", out.suggestions().get(0).title());
        assertEquals("HIGH", out.suggestions().get(0).priority());
        assertTrue(out.suggestions().get(0).labels().contains("x"));
        // On a successful parse, exactly one success usage_log row must be committed
        // (and no failure row). This is the contract that prevents double-counting.
        verify(chatInvocationService).recordSuccess(any(), any());
        verify(chatInvocationService, never())
                .recordParseFailure(any(), any(), any(Throwable.class));
    }

    @Test
    void generateIssuesRecordsParseFailureOnInvalidJson() {
        UUID projectId = UUID.randomUUID();
        when(chatInvocationService.invokeRaw(any())).thenReturn(fakeRaw("not json at all"));

        BizException ex = assertThrows(BizException.class, () ->
                aiAssistService.generateIssues(new GenerateIssuesRequest(projectId, "req", 1)));

        assertEquals("ai.output.parseFailure", ex.getErrorCode().getMessage());
        // The parse failure must be recorded as the single failed usage_log entry.
        verify(chatInvocationService).recordParseFailure(any(), any(), any(Throwable.class));
        // And no success row must be written for the same call (this is the bug that
        // previously caused contradictory rows in ai_usage_logs).
        verify(chatInvocationService, never()).recordSuccess(any(), any());
    }

    @Test
    void breakdownUsesIssueContextFromCoreService() {
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        AiCoreClient.IssueContext ctx = new AiCoreClient.IssueContext(
                issueId, projectId, null, "Parent title", "desc", "OPEN", "MEDIUM");
        when(permissionService.fetchIssueContext(issueId)).thenReturn(ctx);
        String json = "{\"items\":[{\"title\":\"Sub1\",\"description\":\"\",\"priority\":\"MEDIUM\",\"labels\":[]}]}";
        when(chatInvocationService.invokeRaw(any())).thenReturn(fakeRaw(json));

        BreakdownResponse out = aiAssistService.breakdown(issueId,
                new BreakdownIssueRequest("focus on backend", 3));

        verify(permissionService).requireIssueAccess(issueId);
        verify(permissionService).fetchIssueContext(issueId);
        assertEquals(issueId, out.issueId());
        assertEquals(1, out.subIssues().size());
        assertEquals("Sub1", out.subIssues().get(0).title());
        verify(chatInvocationService).recordSuccess(any(), any());
    }

    @Test
    void summarizePullsContextFromCoreServiceNotCaller() {
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        AiCoreClient.IssueContext ctx = new AiCoreClient.IssueContext(
                issueId, projectId, null, "Real Title", "Real description", "OPEN", "MEDIUM");
        when(permissionService.fetchIssueContext(issueId)).thenReturn(ctx);
        when(chatInvocationService.invoke(any())).thenReturn(fakeText("- bullet 1\n- bullet 2"));

        AiTextResponse out = aiAssistService.summarize(issueId, new SummarizeIssueRequest("attacker comments"));

        verify(permissionService).requireIssueAccess(issueId);
        verify(permissionService).fetchIssueContext(issueId);
        assertTrue(out.content().contains("bullet"));
    }

    @Test
    void summarizeForbiddenWhenNoIssueAccess() {
        UUID issueId = UUID.randomUUID();
        doThrow(new BizException(com.litetask.ai.domain.AiErrorCode.AI_RESOURCE_FORBIDDEN))
                .when(permissionService).requireIssueAccess(issueId);

        assertThrows(BizException.class, () ->
                aiAssistService.summarize(issueId, new SummarizeIssueRequest(null)));
    }

    @Test
    void weeklyReportRequiresProjectAccess() {
        UUID projectId = UUID.randomUUID();
        when(chatInvocationService.invoke(any())).thenReturn(fakeText("# Highlights\nstuff"));
        AiTextResponse out = aiAssistService.weeklyReport(projectId,
                new WeeklyReportRequest("activity", "issues"));
        verify(permissionService).requireProjectAccess(projectId);
        assertFalse(out.content().isEmpty());
    }
}
