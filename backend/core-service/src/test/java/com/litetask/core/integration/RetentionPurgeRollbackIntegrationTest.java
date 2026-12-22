package com.litetask.core.integration;

import com.litetask.core.application.outbox.OutboxEventPublisher;
import com.litetask.core.application.retention.RetentionPurgeBatchService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/**
 * Failure-rollback test for the Issue purge batch (task card C #5, #9).
 *
 * <p>Lives in a separate context from {@link RetentionPurgeIntegrationTest} because it
 * {@code @MockBean}s the {@link OutboxEventPublisher}: the {@code issue.purged} publish is the last
 * step of the aggregate delete, so stubbing it to throw forces a mid-batch failure AFTER the child
 * deletes + issue delete, proving the whole batch transaction rolls back (no half aggregate).
 *
 * <p>A {@code @MockBean} (not {@code @SpyBean}) is required: {@code OutboxEventPublisher.publishEvent}
 * is {@code @Transactional(MANDATORY)}, and a Mockito spy of it still goes through the CGLIB
 * transactional proxy, so {@code doThrow().when(spy).publishEvent(...)} triggers the MANDATORY
 * transaction check during stubbing (there is no active transaction at test-setup time) and throws
 * {@code IllegalTransactionStateException}. A pure mock has no transactional proxy, so the stub
 * records cleanly and throws when the real purgeBatch calls it inside its own transaction.
 */
class RetentionPurgeRollbackIntegrationTest extends RetentionPurgeTestSupport {

    @Autowired private RetentionPurgeBatchService purgeBatchService;

    @MockBean private OutboxEventPublisher outboxEventPublisher;

    @Test
    void purgeBatch_failureRollsBack_leavesNoHalfAggregate() {
        UUID workspaceId = insertWorkspace();
        UUID projectId = insertProject(workspaceId);
        UUID issueId = insertSoftDeletedIssue(workspaceId, projectId, EXPIRED_DELETED_AT, EXPIRED_PURGE_AFTER);
        insertIssueChildren(issueId, workspaceId, projectId);

        // Force a failure when the issue.purged outbox event is published (after the deletes). The
        // whole batch transaction must roll back: no half-deleted aggregate, no orphan children.
        doThrow(new RuntimeException("simulated outbox publish failure"))
                .when(outboxEventPublisher).publishEvent(eq("issue.purged"), any());

        assertThrows(RuntimeException.class, () -> purgeBatchService.purgeIssueBatch(NOW, 10));

        // Nothing was committed: the Issue and all its children are still present.
        assertEquals(1, countIssues(issueId), "issue row must remain after rollback");
        assertEquals(1, countRows("issue_comments", "issue_id", issueId));
        assertEquals(1, countRows("issue_activities", "issue_id", issueId));
        assertEquals(1, countRows("comment_mentions", "issue_id", issueId));
        // And no issue.purged outbox event was committed either.
        assertEquals(0, countOutbox(issueId, "issue.purged"));
    }
}
