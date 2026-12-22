package com.litetask.ai.application;

import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiPermissionServiceTest {

    private AiCoreClient aiCoreClient;
    private AiPermissionService service;
    private UUID userId;

    @BeforeEach
    void setUp() {
        aiCoreClient = mock(AiCoreClient.class);
        service = new AiPermissionService(aiCoreClient);
        userId = UUID.randomUUID();
        UserContextHolder.set(new CurrentUser(userId, "tester", null));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void requireCurrentUserReturnsUserIdFromContext() {
        assertEquals(userId, service.requireCurrentUser());
    }

    @Test
    void requireCurrentUserThrowsWhenContextEmpty() {
        UserContextHolder.clear();
        BizException ex = assertThrows(BizException.class, service::requireCurrentUser);
        assertEquals(AiErrorCode.AI_RESOURCE_FORBIDDEN, ex.getErrorCode());
    }

    @Test
    void requireProjectAccessFailsClosedWhenCoreReturnsFalse() {
        UUID projectId = UUID.randomUUID();
        when(aiCoreClient.canAccessProject(projectId, userId)).thenReturn(false);
        BizException ex = assertThrows(BizException.class, () -> service.requireProjectAccess(projectId));
        assertEquals(AiErrorCode.AI_RESOURCE_FORBIDDEN, ex.getErrorCode());
    }

    @Test
    void requireProjectAccessSucceedsWhenAuthorized() {
        UUID projectId = UUID.randomUUID();
        when(aiCoreClient.canAccessProject(projectId, userId)).thenReturn(true);
        service.requireProjectAccess(projectId); // does not throw
    }

    @Test
    void requireIssueAccessFailsClosedWhenCoreReturnsFalse() {
        UUID issueId = UUID.randomUUID();
        when(aiCoreClient.canAccessIssue(issueId, userId)).thenReturn(false);
        assertThrows(BizException.class, () -> service.requireIssueAccess(issueId));
    }

    @Test
    void fetchIssueContextThrowsWhenCoreReturnsNull() {
        UUID issueId = UUID.randomUUID();
        when(aiCoreClient.getIssueContext(issueId, userId)).thenReturn(null);
        BizException ex = assertThrows(BizException.class, () -> service.fetchIssueContext(issueId));
        assertEquals(AiErrorCode.AI_RESOURCE_FORBIDDEN, ex.getErrorCode());
    }

    @Test
    void fetchIssueContextReturnsCoreServiceData() {
        UUID issueId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        AiCoreClient.IssueContext ctx = new AiCoreClient.IssueContext(
                issueId, projectId, null, "Title", "desc", "OPEN", "HIGH");
        when(aiCoreClient.getIssueContext(issueId, userId)).thenReturn(ctx);

        AiCoreClient.IssueContext fetched = service.fetchIssueContext(issueId);
        assertNotNull(fetched);
        assertEquals("Title", fetched.title());
    }
}
