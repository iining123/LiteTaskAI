package com.litetask.ai.rag;

import com.litetask.ai.application.AiPrompts;
import com.litetask.ai.application.AiPermissionService;
import com.litetask.ai.application.ChatInvocationService;
import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.domain.AiOperation;
import com.litetask.ai.rag.dto.RagAskRequest;
import com.litetask.ai.rag.dto.RagAskResponse;
import com.litetask.ai.rag.dto.RagRetrievalResponse;
import com.litetask.ai.rag.dto.RagSourceResponse;
import com.litetask.common.core.exception.BizException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * RAG project Q&A: retrieve scoped sources → build a context-augmented prompt → call the
 * {@link com.litetask.ai.application.LlmClient} via {@link ChatInvocationService}
 * (reusing M10 quota / conversation /
 * usage-log machinery) → return {@code answer + sources}.
 *
 * <p>Permission: the caller must have project access (resolved via {@link AiPermissionService},
 * which fail-closes), and the vector search is additionally scoped by workspaceId+projectId
 * metadata, so a forbidden caller can neither trigger a search nor see another project's data.
 *
 * <p>When no sources are found, we short-circuit to a canned "no evidence" answer without
 * calling the model — saving quota and avoiding hallucination over an empty context.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagAskService {

    private static final String NO_EVIDENCE_ANSWER = "No supporting evidence was found in the current project material.";

    private final AiPermissionService permissionService;
    private final RagSearchService ragSearchService;
    private final ChatInvocationService chatInvocationService;

    /**
     * Answer a question scoped to a project. Resolves the workspace via the fail-closed permission
     * check, retrieves the matching vectors (scoped to workspace+project), then calls the LLM with
     * the retrieved document text as context. Short-circuits to a canned "no evidence" answer
     * without calling the model when no sources are retrieved.
     *
     * @param projectId the project whose indexed material the question may draw on
     * @param request   the question, with optional {@code topK} and {@code conversationId}
     * @return the model's answer, the sources used as context, and the conversation id
     */
    public RagRetrievalResponse retrieve(UUID projectId, RagAskRequest request) {
        if (request == null || request.question() == null || request.question().isBlank()) {
            throw new BizException(AiErrorCode.AI_INPUT_EMPTY);
        }
        UUID workspaceId = permissionService.requireProjectAccessReturningWorkspace(projectId);
        List<Document> docs = ragSearchService.retrieve(
                workspaceId, projectId, request.question(), request.topK());
        return new RagRetrievalResponse(docs.stream().map(doc -> {
            RagSourceResponse source = toSource(doc);
            return new RagRetrievalResponse.Source(source.sourceType(), source.sourceId(),
                    source.chunkIndex(), source.title(), source.score(), doc.getText());
        }).toList());
    }

    public RagAskResponse ask(UUID projectId, RagAskRequest request) {
        if (request == null || request.question() == null || request.question().isBlank()) {
            throw new BizException(AiErrorCode.AI_INPUT_EMPTY);
        }
        // Fail-closed permission check + workspace resolution for the scope filter.
        UUID workspaceId = permissionService.requireProjectAccessReturningWorkspace(projectId);

        // Retrieve the actual documents (with text) so the model can answer from the project
        // material — metadata-only sources would leave the model blind to the indexed content.
        List<Document> docs = ragSearchService.retrieve(
                workspaceId, projectId, request.question(), request.topK());

        if (docs.isEmpty()) {
            log.info("rag ask no sources projectId={} — returning canned answer", projectId);
            return new RagAskResponse(NO_EVIDENCE_ANSWER, List.of(), null);
        }

        List<RagSourceResponse> sources = docs.stream()
                .map(RagAskService::toSource)
                .collect(Collectors.toList());

        String userPrompt = buildUserPrompt(request.question(), docs);
        com.litetask.ai.dto.response.AiTextResponse result = chatInvocationService.invoke(
                ChatInvocationService.InvocationContext.builder()
                        .operation(AiOperation.PROJECT_ASK)
                        .systemPrompt(AiPrompts.RAG_ASK_SYSTEM)
                        .userPrompt(userPrompt)
                        .workspaceId(workspaceId)
                        .projectId(projectId)
                        .conversationId(request.conversationId())
                        .build());

        return new RagAskResponse(result.content(), sources, result.conversationId());
    }

    /**
     * Build the user prompt: the question plus the retrieved context. Each source is rendered as
     * a metadata header followed by the document's full text, so the model can ground its answer
     * in the Issue description / comment content / document chunk. The prompt itself is never
     * logged in full (ChatInvocationService stores only a digest).
     */
    private static String buildUserPrompt(String question, List<Document> docs) {
        StringBuilder context = new StringBuilder();
        for (Document doc : docs) {
            java.util.Map<String, Object> md = doc.getMetadata();
            context.append("- [")
                    .append(safe(str(md, RagDocumentBuilder.META_SOURCE_TYPE)))
                    .append(' ')
                    .append(safe(str(md, RagDocumentBuilder.META_SOURCE_ID)));
            String title = str(md, RagDocumentBuilder.META_TITLE);
            if (title != null && !title.isEmpty()) {
                context.append(' ').append(title);
            }
            context.append("]\n")
                    .append(doc.getText() == null ? "" : doc.getText())
                    .append('\n');
        }
        return """
                请根据以下项目资料回答用户问题。

                CONTEXT:
                %s

                问题: %s
                """.formatted(context.toString(), question);
    }

    private static RagSourceResponse toSource(Document doc) {
        java.util.Map<String, Object> md = doc.getMetadata();
        return new RagSourceResponse(
                str(md, RagDocumentBuilder.META_SOURCE_TYPE),
                uuid(md.get(RagDocumentBuilder.META_SOURCE_ID)),
                intVal(md.get(RagDocumentBuilder.META_CHUNK_INDEX)),
                str(md, RagDocumentBuilder.META_TITLE),
                doc.getScore());
    }

    private static String str(java.util.Map<String, Object> md, String key) {
        Object o = md == null ? null : md.get(key);
        return o == null ? null : String.valueOf(o);
    }

    private static UUID uuid(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return UUID.fromString(String.valueOf(o));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Integer intVal(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(o));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
