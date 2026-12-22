package com.litetask.ai.rag;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Idempotent cleanup of AI conversation data on a business resource's permanent purge (task card F
 * #12, plan §10.6). Consumes {@code workspace.purged} / {@code project.purged} / {@code issue.purged}
 * and removes the scoped {@code ai_conversations} + {@code ai_messages}, while MINIMIZING
 * {@code ai_usage_logs} (nulls out {@code conversation_id} so the metering row survives for audit
 * but is detached from the purged business content).
 *
 * <p>Order matters: {@code ai_messages} and the {@code ai_usage_logs} minimization are keyed by a
 * subquery over {@code ai_conversations}, so they MUST run before the conversations themselves are
 * deleted. The whole cleanup is idempotent - re-running it on an already-purged scope is a no-op
 * (the subqueries return nothing).
 *
 * <p>{@code ai_service}'s datasource uses {@code currentSchema=ai}, so the table names are
 * unqualified and resolve to the {@code ai} schema (NOT {@code rag} - these are AI conversation
 * tables, not RAG vector tables).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiConversationCleanupService {

    private final JdbcTemplate jdbcTemplate;

    /**
     * Purge conversation data for a scope. {@code resourceType} is ISSUE / PROJECT / WORKSPACE
     * (upper-case); the column is selected from a hard-coded switch so it is never derived from
     * external input.
     */
    public void cleanupPurged(String resourceType, UUID resourceId) {
        if (resourceType == null || resourceId == null) {
            return;
        }
        String column = switch (resourceType) {
            case "WORKSPACE" -> "workspace_id";
            case "PROJECT" -> "project_id";
            case "ISSUE" -> "issue_id";
            default -> null;
        };
        if (column == null) {
            log.info("ignoring conversation cleanup for unsupported resourceType={}", resourceType);
            return;
        }
        String convSub = "SELECT id FROM ai_conversations WHERE " + column + " = ?";
        int messages = jdbcTemplate.update(
                "DELETE FROM ai_messages WHERE conversation_id IN (" + convSub + ")", resourceId);
        int usage = jdbcTemplate.update(
                "UPDATE ai_usage_logs SET conversation_id = NULL WHERE conversation_id IN (" + convSub + ")",
                resourceId);
        int conversations = jdbcTemplate.update(
                "DELETE FROM ai_conversations WHERE " + column + " = ?", resourceId);
        log.info("conversation cleanup resourceType={} resourceId={} messages={} usageDetached={} conversations={}",
                resourceType, resourceId, messages, usage, conversations);
    }
}
