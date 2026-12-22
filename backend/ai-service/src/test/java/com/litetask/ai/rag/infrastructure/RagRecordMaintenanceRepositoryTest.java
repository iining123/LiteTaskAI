package com.litetask.ai.rag.infrastructure;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.ResultSetExtractor;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-1: the maintenance DELETEs use {@link JdbcTemplate#update} (a plain DELETE has no RETURNING,
 * so the old {@code queryForObject} form failed on PostgreSQL). Verifies the SQL + that the
 * affected-row count is returned, and that exclude-by-id / delete-by-id builds the right predicates.
 */
class RagRecordMaintenanceRepositoryTest {

    private JdbcTemplate jdbcTemplate;
    private RagRecordMaintenanceRepository repository;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        repository = new RagRecordMaintenanceRepository(jdbcTemplate);
    }

    @Test
    void deleteBySourceUsesUpdateAndReturnsRowCount() {
        when(jdbcTemplate.update(
                eq("DELETE FROM rag.rag_records WHERE metadata->>'sourceType' = ? AND metadata->>'sourceId' = ?"),
                eq("ISSUE"), eq("11111111-1111-1111-1111-111111111111")))
                .thenReturn(3);

        int deleted = repository.deleteBySource("ISSUE", "11111111-1111-1111-1111-111111111111");

        assertThat(deleted).isEqualTo(3);
        // update(...) — NOT queryForObject — is the contract.
        verify(jdbcTemplate).update(
                eq("DELETE FROM rag.rag_records WHERE metadata->>'sourceType' = ? AND metadata->>'sourceId' = ?"),
                eq("ISSUE"), eq("11111111-1111-1111-1111-111111111111"));
    }

    @Test
    void deleteBySourceNullArgsReturnsZeroWithoutSql() {
        assertThat(repository.deleteBySource(null, "x")).isZero();
        assertThat(repository.deleteBySource("ISSUE", null)).isZero();
    }

    @Test
    void deleteBySourceExcludingKeepsProvidedIds() {
        UUID keep = UUID.randomUUID();
        when(jdbcTemplate.update(eq("DELETE FROM rag.rag_records "
                        + "WHERE metadata->>'sourceType' = ? AND metadata->>'sourceId' = ? AND id <> ALL (?)"),
                any(PreparedStatementSetter.class))).thenReturn(2);

        int deleted = repository.deleteBySourceExcluding("DOCUMENT", "doc-id", List.of(keep));

        assertThat(deleted).isEqualTo(2);
        verify(jdbcTemplate).update(eq("DELETE FROM rag.rag_records "
                        + "WHERE metadata->>'sourceType' = ? AND metadata->>'sourceId' = ? AND id <> ALL (?)"),
                any(PreparedStatementSetter.class));
    }

    @Test
    void deleteBySourceExcludingEmptyKeepFallsBackToDeleteBySource() {
        when(jdbcTemplate.update(any(String.class), eq("ISSUE"), eq("id"))).thenReturn(5);

        int deleted = repository.deleteBySourceExcluding("ISSUE", "id", List.of());

        assertThat(deleted).isEqualTo(5);
    }

    @Test
    void deleteByIdsBuildsAnyPredicate() {
        when(jdbcTemplate.update(eq("DELETE FROM rag.rag_records WHERE id = ANY (?)"),
                any(PreparedStatementSetter.class))).thenReturn(4);

        int deleted = repository.deleteByIds(List.of(UUID.randomUUID(), UUID.randomUUID()));

        assertThat(deleted).isEqualTo(4);
    }

    @Test
    void deleteByIdsEmptyReturnsZeroWithoutSql() {
        assertThat(repository.deleteByIds(List.of())).isZero();
        assertThat(repository.deleteByIds(null)).isZero();
    }

    // --- atomic index-guard revert (task card F #6) ------------------------------

    @Test
    void deleteByIdsIfScopeNotActive_gatesOnScopeExists() {
        UUID ws = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        UUID chunkId = UUID.randomUUID();
        String expectedSql = "DELETE FROM rag.rag_records WHERE id = ANY (?) "
                + "AND EXISTS (SELECT 1 FROM rag.resource_lifecycle_state "
                + "WHERE state <> 'ACTIVE' AND ( "
                + "  (resource_type = 'ISSUE' AND resource_id = ?) "
                + "  OR (resource_type = 'PROJECT' AND resource_id = ?) "
                + "  OR (resource_type = 'WORKSPACE' AND resource_id = ?) "
                + "))";
        when(jdbcTemplate.update(eq(expectedSql), any(PreparedStatementSetter.class))).thenReturn(1);

        int deleted = repository.deleteByIdsIfScopeNotActive(List.of(chunkId), ws, projectId, issueId);

        assertThat(deleted).isEqualTo(1);
        verify(jdbcTemplate).update(eq(expectedSql), any(PreparedStatementSetter.class));
    }

    @Test
    void deleteByIdsIfScopeNotActive_emptyOrNullIdsReturnsZeroWithoutSql() {
        assertThat(repository.deleteByIdsIfScopeNotActive(null, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())).isZero();
        assertThat(repository.deleteByIdsIfScopeNotActive(List.of(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())).isZero();
    }

    @Test
    void finalizeSourceReplacementUsesOneAtomicActiveAndVersionDecision() {
        RagRecordMaintenanceRepository.IndexFinalizeResult expected =
                new RagRecordMaintenanceRepository.IndexFinalizeResult(false, 0, 1);
        when(jdbcTemplate.query(any(String.class), any(PreparedStatementSetter.class),
                any(ResultSetExtractor.class))).thenReturn(expected);
        UUID workspaceId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();

        RagRecordMaintenanceRepository.IndexFinalizeResult result = repository.finalizeSourceReplacement(
                "ISSUE", issueId.toString(), List.of(UUID.randomUUID()), workspaceId, projectId, issueId,
                "ISSUE", issueId, 2L);

        assertThat(result).isEqualTo(expected);
        org.mockito.ArgumentCaptor<String> sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(jdbcTemplate).query(sql.capture(), any(PreparedStatementSetter.class),
                any(ResultSetExtractor.class));
        assertThat(sql.getValue()).contains("WITH decision AS MATERIALIZED")
                .contains("lifecycle_version = ?")
                .contains("reverted_new AS")
                .contains("deleted_old AS");
    }

    @Test
    void finalizeSourceReplacementRejectsEmptyNewIdsWithoutSql() {
        assertThat(repository.finalizeSourceReplacement("ISSUE", "id", List.of(),
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null, null, null).kept()).isFalse();
        verify(jdbcTemplate, never()).query(any(String.class), any(PreparedStatementSetter.class),
                any(ResultSetExtractor.class));
    }

    // --- version-conditioned scope deletes (lifecycle race fix) -----------------

    @Test
    void deleteIssueScopeIfCurrent_gatesOnLifecycleVersionExists() {
        UUID issueId = UUID.randomUUID();
        String id = issueId.toString();
        String expectedSql = "DELETE FROM rag.rag_records "
                + "WHERE ((metadata->>'sourceType' = 'ISSUE' AND metadata->>'sourceId' = ?) "
                + "OR (metadata->>'sourceType' = 'COMMENT' AND metadata->>'issueId' = ?)) "
                + "AND EXISTS (SELECT 1 FROM rag.resource_lifecycle_state "
                + "WHERE resource_type = 'ISSUE' AND resource_id = ? AND lifecycle_version = ?)";
        when(jdbcTemplate.update(eq(expectedSql), eq(id), eq(id), eq(id), eq(3L))).thenReturn(2);

        assertThat(repository.deleteIssueScopeIfCurrent(issueId, 3L)).isEqualTo(2);
        verify(jdbcTemplate).update(eq(expectedSql), eq(id), eq(id), eq(id), eq(3L));
    }

    @Test
    void deleteByProjectIfCurrent_gatesOnLifecycleVersionExists() {
        UUID projectId = UUID.randomUUID();
        String id = projectId.toString();
        when(jdbcTemplate.update(any(String.class), eq(id), eq(id), eq(7L))).thenReturn(4);

        assertThat(repository.deleteByProjectIfCurrent(projectId, 7L)).isEqualTo(4);
    }

    @Test
    void deleteByWorkspaceIfCurrent_gatesOnLifecycleVersionExists() {
        UUID workspaceId = UUID.randomUUID();
        String id = workspaceId.toString();
        when(jdbcTemplate.update(any(String.class), eq(id), eq(id), eq(9L))).thenReturn(11);

        assertThat(repository.deleteByWorkspaceIfCurrent(workspaceId, 9L)).isEqualTo(11);
    }

    @Test
    void ifCurrentScopeDeletes_nullIdReturnsZeroWithoutSql() {
        assertThat(repository.deleteIssueScopeIfCurrent(null, 1L)).isZero();
        assertThat(repository.deleteByProjectIfCurrent(null, 1L)).isZero();
        assertThat(repository.deleteByWorkspaceIfCurrent(null, 1L)).isZero();
    }
}
