package com.litetask.ai.application;

import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Cross-service authorization for ai-service. Delegates to {@link AiCoreClient} so
 * core-service stays the single source of truth for project / issue membership.
 * <p>
 * All checks are fail-closed: a missing user context, a network error or a 4xx/5xx
 * from core-service is treated as denial.
 */
@Service
@RequiredArgsConstructor
public class AiPermissionService {

    private final AiCoreClient aiCoreClient;

    /**
     * Resolve the current caller's userId from the security context. Fail-closed: throws a
     * 403 {@link BizException} when no authenticated user is present.
     *
     * @return the current user's id
     */
    public UUID requireCurrentUser() {
        CurrentUser user = UserContextHolder.get();
        if (user == null || user.getUserId() == null) {
            throw new BizException(AiErrorCode.AI_RESOURCE_FORBIDDEN);
        }
        return user.getUserId();
    }

    /**
     * Verify the current user can access {@code projectId}. Delegates to core-service; a null
     * id, an access denial or a remote error all surface as a 403 {@link BizException}.
     *
     * @param projectId the project to check
     */
    public void requireProjectAccess(UUID projectId) {
        UUID userId = requireCurrentUser();
        if (projectId == null || !aiCoreClient.canAccessProject(projectId, userId)) {
            throw new BizException(AiErrorCode.AI_RESOURCE_FORBIDDEN);
        }
    }

    /**
     * Verifies the caller can access {@code projectId} and resolves its workspaceId. RAG
     * {@code /ask} needs the workspaceId because every {@code rag_records} row is scoped by
     * (workspaceId, projectId) metadata and the similarity search must filter on both.
     * <p>
     * Fail-closed: any access denial, network error or missing project context surfaces as a
     * 403 rather than letting an unauthorized caller run a vector search.
     */
    public UUID requireProjectAccessReturningWorkspace(UUID projectId) {
        requireProjectAccess(projectId);
        UUID userId = requireCurrentUser();
        AiCoreClient.ProjectContext ctx = aiCoreClient.getProjectContext(projectId, userId);
        if (ctx == null || ctx.workspaceId() == null) {
            throw new BizException(AiErrorCode.AI_RESOURCE_FORBIDDEN);
        }
        return ctx.workspaceId();
    }

    /**
     * Verify the current user can access {@code issueId}. Delegates to core-service; a null
     * id, an access denial or a remote error all surface as a 403 {@link BizException}.
     *
     * @param issueId the issue to check
     */
    public void requireIssueAccess(UUID issueId) {
        UUID userId = requireCurrentUser();
        if (issueId == null || !aiCoreClient.canAccessIssue(issueId, userId)) {
            throw new BizException(AiErrorCode.AI_RESOURCE_FORBIDDEN);
        }
    }

    /**
     * Resolve the canonical issue context (title, description, project/workspace ids) from
     * core-service for the current user. Fail-closed: throws a 403 {@link BizException} if the
     * user cannot access the issue or no context is returned.
     *
     * @param issueId the issue to fetch
     * @return the resolved issue context
     */
    public AiCoreClient.IssueContext fetchIssueContext(UUID issueId) {
        UUID userId = requireCurrentUser();
        AiCoreClient.IssueContext ctx = aiCoreClient.getIssueContext(issueId, userId);
        if (ctx == null) {
            throw new BizException(AiErrorCode.AI_RESOURCE_FORBIDDEN);
        }
        return ctx;
    }
}
