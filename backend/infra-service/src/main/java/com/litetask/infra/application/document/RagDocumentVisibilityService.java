package com.litetask.infra.application.document;

import com.litetask.infra.domain.file.ProjectDocumentEntity;
import com.litetask.infra.infrastructure.mapper.ProjectDocumentMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Batch visibility check for RAG DOCUMENT sources (plan §10.4). Returns the subset of document ids
 * whose {@code project_documents} row is still active. {@code selectByIds} respects {@code @TableLogic},
 * so it returns only active rows - the visible set is exactly the active subset.
 */
@Service
@RequiredArgsConstructor
public class RagDocumentVisibilityService {

    private final ProjectDocumentMapper projectDocumentMapper;

    /**
     * Returns the ids from {@code documentIds} whose {@code project_documents} row is still active.
     * Soft-deleted rows are excluded automatically because {@code selectByIds} respects
     * {@code @TableLogic}.
     *
     * @param documentIds candidate document ids; may be {@code null} or empty
     * @return the active subset (empty when nothing is visible)
     */
    public Set<UUID> checkVisibility(List<UUID> documentIds) {
        Set<UUID> visible = new HashSet<>();
        if (documentIds == null || documentIds.isEmpty()) {
            return visible;
        }
        for (ProjectDocumentEntity doc : projectDocumentMapper.selectByIds(documentIds)) {
            visible.add(doc.getId());
        }
        return visible;
    }
}
