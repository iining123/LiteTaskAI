package com.litetask.ai.rag;

import com.litetask.ai.application.AiPermissionService;
import com.litetask.ai.application.ChatInvocationService;
import com.litetask.ai.dto.response.AiTextResponse;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.rag.dto.RagAskRequest;
import com.litetask.ai.rag.dto.RagAskResponse;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link RagAskService} behaviour: empty retrieval short-circuits to a canned answer without
 * calling the model; a non-empty retrieval builds a context-augmented prompt and returns the
 * model's answer together with the sources.
 */
class RagAskServiceTest {

    private final UUID ws = UUID.randomUUID();
    private final UUID projectId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();

    private AiCoreClient aiCoreClient;
    private AiPermissionService permissionService;
    private RagSearchService ragSearchService;
    private ChatInvocationService chatInvocationService;
    private RagAskService askService;

    @BeforeEach
    void setUp() {
        UserContextHolder.set(new CurrentUser(userId, "u@example.com", "U"));
        aiCoreClient = mock(AiCoreClient.class);
        permissionService = new AiPermissionService(aiCoreClient);
        ragSearchService = mock(RagSearchService.class);
        chatInvocationService = mock(ChatInvocationService.class);
        askService = new RagAskService(permissionService, ragSearchService, chatInvocationService);
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void noSourcesReturnsCannedAnswerWithoutCallingModel() {
        authorizeProject();
        when(ragSearchService.retrieve(ws, projectId, "question", null)).thenReturn(List.of());

        RagAskResponse response = askService.ask(projectId, new RagAskRequest("question", null, null));

        assertThat(response.answer()).isEqualTo("No supporting evidence was found in the current project material.");
        assertThat(response.sources()).isEmpty();
        assertThat(response.conversationId()).isNull();
        verify(chatInvocationService, never()).invoke(any());
    }

    @Test
    void withSourcesCallsModelAndReturnsAnswerAndSources() {
        authorizeProject();
        UUID sourceId = UUID.randomUUID();
        // The retrieved document carries the indexed body text the model must be able to see.
        Document doc = new Document(
                "登录接口接收 email 与 password 两个参数",
                Map.of(
                        RagDocumentBuilder.META_SOURCE_TYPE, "ISSUE",
                        RagDocumentBuilder.META_SOURCE_ID, sourceId.toString(),
                        RagDocumentBuilder.META_CHUNK_INDEX, 0,
                        RagDocumentBuilder.META_TITLE, "实现登录接口"));
        when(ragSearchService.retrieve(ws, projectId, "登录接口入参", 5)).thenReturn(List.of(doc));
        UUID conversationId = UUID.randomUUID();
        when(chatInvocationService.invoke(any())).thenReturn(
                new AiTextResponse(conversationId, "email 与 password", "stub", "stub-chat", 10, 5, 15));

        RagAskResponse response = askService.ask(projectId, new RagAskRequest("登录接口入参", 5, null));

        assertThat(response.answer()).isEqualTo("email 与 password");
        assertThat(response.sources()).hasSize(1);
        assertThat(response.sources().get(0).sourceType()).isEqualTo("ISSUE");
        assertThat(response.sources().get(0).sourceId()).isEqualTo(sourceId);
        assertThat(response.conversationId()).isEqualTo(conversationId);

        ArgumentCaptor<ChatInvocationService.InvocationContext> captor =
                ArgumentCaptor.forClass(ChatInvocationService.InvocationContext.class);
        verify(chatInvocationService).invoke(captor.capture());
        ChatInvocationService.InvocationContext ctx = captor.getValue();
        assertThat(ctx.userPrompt()).contains("登录接口入参");
        assertThat(ctx.userPrompt()).contains("CONTEXT:");
        // The model must receive the retrieved document BODY, not just metadata.
        assertThat(ctx.userPrompt()).contains("登录接口接收 email 与 password");
    }

    @Test
    void retrieveReturnsOriginalTextWithoutCallingChatModel() {
        authorizeProject();
        UUID sourceId = UUID.randomUUID();
        Document doc = new Document("Release approver: Zhiyuan Hu.", Map.of(
                RagDocumentBuilder.META_SOURCE_TYPE, "DOCUMENT",
                RagDocumentBuilder.META_SOURCE_ID, sourceId.toString(),
                RagDocumentBuilder.META_CHUNK_INDEX, 0,
                RagDocumentBuilder.META_TITLE, "Release Guide"));
        when(ragSearchService.retrieve(ws, projectId, "approver", 3)).thenReturn(List.of(doc));
        var response = askService.retrieve(projectId, new RagAskRequest("approver", 3, null));
        assertThat(response.sources()).hasSize(1);
        assertThat(response.sources().get(0).snippet()).isEqualTo("Release approver: Zhiyuan Hu.");
        assertThat(response.sources().get(0).sourceId()).isEqualTo(sourceId);
        verify(chatInvocationService, never()).invoke(any());
    }

    @Test
    void retrieveRejectsUnauthorizedProjectBeforeSearching() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                askService.retrieve(projectId, new RagAskRequest("approver", 3, null)))
                .isInstanceOf(com.litetask.common.core.exception.BizException.class);
        org.mockito.Mockito.verifyNoInteractions(ragSearchService, chatInvocationService);
    }

    private void authorizeProject() {
        when(aiCoreClient.canAccessProject(projectId, userId)).thenReturn(true);
        when(aiCoreClient.getProjectContext(projectId, userId))
                .thenReturn(new AiCoreClient.ProjectContext(projectId, ws, "APP"));
    }
}
