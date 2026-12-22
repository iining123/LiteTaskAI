package com.litetask.ai.rag;

import com.litetask.ai.infrastructure.client.AiCoreClient;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Builds the structured Spring AI {@link org.springframework.ai.document.Document} objects that
 * are embedded for Issue and Comment sources.
 *
 * <p>Issue and Comment are indexed as a single whole structured-text document (per the M12
 * plan §9.1) — no chunking. Project Documents are chunked separately by {@link RagTextSplitter}.
 *
 * <p>Every document carries workspaceId / projectId / sourceType / sourceId / chunkIndex /
 * title in its metadata so {@code RagSearchService} can filter by scope and the response can
 * describe the sources back to the caller.
 */
@Component
public class RagDocumentBuilder {

    /** Metadata keys shared with the search filter and the response mapping. */
    public static final String META_WORKSPACE_ID = "workspaceId";
    public static final String META_PROJECT_ID = "projectId";
    public static final String META_SOURCE_TYPE = "sourceType";
    public static final String META_SOURCE_ID = "sourceId";
    public static final String META_CHUNK_INDEX = "chunkIndex";
    public static final String META_TITLE = "title";
    /**
     * The parent issue id stamped onto every Comment document (task card F #2). Lets
     * {@link com.litetask.ai.rag.infrastructure.RagRecordMaintenanceRepository#deleteIssueScope}
     * drop an Issue's Comments from retrieval when the Issue is deleted/purged, by matching
     * {@code metadata.issueId} (plan §10.3 "Issue scope delete 必须同时清理 Issue 和 Comment records").
     */
    public static final String META_ISSUE_ID = "issueId";
    /**
     * The lifecycle version at which this vector was indexed (task card F #2). Reserved for
     * per-vector version observability; the authoritative version guard lives in
     * {@code rag.resource_lifecycle_state} (checked by {@code RagLifecycleStateService.isScopeActive}
     * before each write). Stamped 0 on CRUD-driven indexes; the restore reindex path stamps the
     * lifecycle event's version so stale vectors can be distinguished from the current active set.
     */
    public static final String META_LIFECYCLE_VERSION = "lifecycleVersion";

    /** Build an Issue document with a randomly generated document id and lifecycle version 0. */
    public org.springframework.ai.document.Document buildIssueDocument(UUID workspaceId, UUID projectId,
                                                                       AiCoreClient.IssueRagContext issue) {
        return buildIssueDocument(workspaceId, projectId, issue, java.util.UUID.randomUUID());
    }

    /** Build an Issue document with an explicit document id and lifecycle version 0. */
    public org.springframework.ai.document.Document buildIssueDocument(UUID workspaceId, UUID projectId,
                                                                       AiCoreClient.IssueRagContext issue,
                                                                       java.util.UUID docId) {
        return buildIssueDocument(workspaceId, projectId, issue, docId, 0L);
    }

    /**
     * Build the single whole-structured-text document for an Issue (per the M12 plan, Issues are
     * indexed whole, not chunked). The text is rendered by {@link #buildIssueText}; the metadata
     * stamps the workspace/project scope, source type/id, chunk index 0, title and lifecycle
     * version so the search filter can scope and the response can describe the source.
     *
     * @param docId            the document id used as the vector id (so reindex can delete by id)
     * @param lifecycleVersion the lifecycle watermark this vector was indexed at (0 for CRUD-driven
     *                         indexes; the restore-reindex path stamps the lifecycle event's version)
     */
    public org.springframework.ai.document.Document buildIssueDocument(UUID workspaceId, UUID projectId,
                                                                       AiCoreClient.IssueRagContext issue,
                                                                       java.util.UUID docId, long lifecycleVersion) {
        String text = buildIssueText(issue);
        Map<String, Object> metadata = baseMetadata(workspaceId, projectId, RagSourceType.ISSUE,
                issue.issueId(), issue.title());
        metadata.put(META_CHUNK_INDEX, 0);
        metadata.put(META_LIFECYCLE_VERSION, lifecycleVersion);
        return org.springframework.ai.document.Document.builder()
                .id(docId.toString())
                .text(text)
                .metadata(metadata)
                .build();
    }

    /** Build a Comment document with a randomly generated document id and lifecycle version 0. */
    public org.springframework.ai.document.Document buildCommentDocument(UUID workspaceId, UUID projectId,
                                                                         AiCoreClient.CommentRagContext comment) {
        return buildCommentDocument(workspaceId, projectId, comment, java.util.UUID.randomUUID());
    }

    /** Build a Comment document with an explicit document id and lifecycle version 0. */
    public org.springframework.ai.document.Document buildCommentDocument(UUID workspaceId, UUID projectId,
                                                                         AiCoreClient.CommentRagContext comment,
                                                                         java.util.UUID docId) {
        return buildCommentDocument(workspaceId, projectId, comment, docId, null, 0L);
    }

    /**
     * Build a Comment document, stamping the parent {@code issueId} (so an Issue scope delete drops
     * its Comments) and the {@code lifecycleVersion}.
     */
    public org.springframework.ai.document.Document buildCommentDocument(UUID workspaceId, UUID projectId,
                                                                         AiCoreClient.CommentRagContext comment,
                                                                         java.util.UUID docId,
                                                                         java.util.UUID issueId, long lifecycleVersion) {
        String text = buildCommentText(comment);
        String title = comment.issueKey() == null ? "Comment" : (comment.issueKey() + " comment");
        Map<String, Object> metadata = baseMetadata(workspaceId, projectId, RagSourceType.COMMENT,
                comment.commentId(), title);
        metadata.put(META_CHUNK_INDEX, 0);
        if (issueId != null) {
            metadata.put(META_ISSUE_ID, issueId.toString());
        }
        metadata.put(META_LIFECYCLE_VERSION, lifecycleVersion);
        return org.springframework.ai.document.Document.builder()
                .id(docId.toString())
                .text(text)
                .metadata(metadata)
                .build();
    }

    /**
     * Apply the project/document metadata to a chunk produced by the text splitter. The
     * splitter preserves the original document's metadata, but we overwrite the scope + source
     * fields explicitly so a chunk is never accidentally searchable across projects.
     */
    public org.springframework.ai.document.Document stampDocumentChunk(org.springframework.ai.document.Document chunk,
                                                                      UUID workspaceId, UUID projectId,
                                                                      UUID sourceId, String filename,
                                                                      String title, int chunkIndex) {
        return stampDocumentChunkWithId(chunk, workspaceId, projectId, sourceId, filename, title, chunkIndex,
                chunk.getId() == null ? java.util.UUID.randomUUID() : java.util.UUID.fromString(chunk.getId()));
    }

    /** Same as {@link #stampDocumentChunk} but with an explicit chunk id (used for delete-by-id). */
    public org.springframework.ai.document.Document stampDocumentChunkWithId(org.springframework.ai.document.Document chunk,
                                                                             UUID workspaceId, UUID projectId,
                                                                             UUID sourceId, String filename,
                                                                             String title, int chunkIndex,
                                                                             java.util.UUID chunkId) {
        Map<String, Object> metadata = new java.util.HashMap<>(chunk.getMetadata());
        metadata.put(META_WORKSPACE_ID, workspaceId.toString());
        metadata.put(META_PROJECT_ID, projectId.toString());
        metadata.put(META_SOURCE_TYPE, RagSourceType.DOCUMENT.name());
        metadata.put(META_SOURCE_ID, sourceId.toString());
        metadata.put(META_CHUNK_INDEX, chunkIndex);
        metadata.put(META_TITLE, title);
        metadata.putIfAbsent("filename", filename);
        return org.springframework.ai.document.Document.builder()
                .id(chunkId.toString())
                .text(chunk.getText())
                .metadata(metadata)
                .build();
    }

    static String buildIssueText(AiCoreClient.IssueRagContext issue) {
        String key = issue.issueKey() != null ? issue.issueKey()
                : (issue.identifier() != null && issue.number() != null
                        ? issue.identifier() + "-" + issue.number() : "ISSUE");
        StringBuilder sb = new StringBuilder();
        sb.append("Source: Issue\n");
        sb.append("Title: ").append(nullSafe(issue.title())).append('\n');
        sb.append("Identifier: ").append(key).append('\n');
        sb.append("State: ").append(nullSafe(issue.stateName())).append('\n');
        sb.append("Priority: ").append(nullSafe(issue.priority())).append('\n');
        sb.append("Assignees: ").append(join(issue.assigneeNames())).append('\n');
        sb.append("Labels: ").append(join(issue.labelNames())).append('\n');
        sb.append("Description:\n").append(nullSafe(issue.description()));
        return sb.toString();
    }

    static String buildCommentText(AiCoreClient.CommentRagContext comment) {
        String key = comment.issueKey() != null ? comment.issueKey() : "ISSUE";
        StringBuilder sb = new StringBuilder();
        sb.append("Source: Comment\n");
        sb.append("Issue: ").append(key).append(' ').append(nullSafe(comment.issueTitle())).append('\n');
        sb.append("Author: ").append(nullSafe(comment.authorName())).append('\n');
        sb.append("CreatedAt: ").append(comment.createdAt() == null ? "" : comment.createdAt().toString()).append('\n');
        sb.append("Content:\n").append(nullSafe(comment.content()));
        return sb.toString();
    }

    private static Map<String, Object> baseMetadata(UUID workspaceId, UUID projectId, RagSourceType sourceType,
                                                    UUID sourceId, String title) {
        Map<String, Object> metadata = new java.util.HashMap<>();
        metadata.put(META_WORKSPACE_ID, workspaceId.toString());
        metadata.put(META_PROJECT_ID, projectId.toString());
        metadata.put(META_SOURCE_TYPE, sourceType.name());
        metadata.put(META_SOURCE_ID, sourceId.toString());
        metadata.put(META_TITLE, title);
        return metadata;
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }

    private static String join(List<String> parts) {
        if (parts == null || parts.isEmpty()) {
            return "";
        }
        return String.join(", ", parts);
    }
}
