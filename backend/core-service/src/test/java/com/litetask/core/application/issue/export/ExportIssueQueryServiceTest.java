package com.litetask.core.application.issue.export;

import com.litetask.core.domain.issue.*;
import com.litetask.core.domain.user.UserProfileEntity;
import com.litetask.core.dto.event.ExportFilters;
import com.litetask.core.infrastructure.mapper.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ExportIssueQueryServiceTest {

    @Mock ProjectMapper projectMapper;
    @Mock IssueMapper issueMapper;
    @Mock IssueStateMapper issueStateMapper;
    @Mock IssueLabelMapper issueLabelMapper;
    @Mock IssueAssigneeMapper issueAssigneeMapper;
    @Mock IssueLabelRelationMapper issueLabelRelationMapper;
    @Mock UserProfileMapper userProfileMapper;

    @InjectMocks ExportIssueQueryService service;

    private final UUID projectId = UUID.randomUUID();
    private final UUID stateId = UUID.randomUUID();
    private final UUID issueId1 = UUID.randomUUID();
    private final UUID issueId2 = UUID.randomUUID();
    private final UUID adam = UUID.randomUUID();
    private final UUID bella = UUID.randomUUID();
    private final UUID labelId = UUID.randomUUID();

    @BeforeEach
    void setupEnrichmentLookups() {
        IssueStateEntity state = new IssueStateEntity();
        state.setId(stateId);
        state.setName("DONE");

        IssueEntity i1 = issue(issueId1, 1, "First", adam);
        IssueEntity i2 = issue(issueId2, 2, "Second", adam);
        lenient().when(issueMapper.selectList(any())).thenReturn(List.of(i1, i2));
        lenient().when(issueStateMapper.selectList(any())).thenReturn(List.of(state));

        IssueAssigneeEntity a1 = assignee(issueId1, adam);
        IssueAssigneeEntity a2 = assignee(issueId1, bella);
        IssueAssigneeEntity a3 = assignee(issueId2, adam);
        lenient().when(issueAssigneeMapper.selectList(any())).thenReturn(List.of(a1, a2, a3));

        IssueLabelRelationEntity lr = new IssueLabelRelationEntity();
        lr.setIssueId(issueId1);
        lr.setLabelId(labelId);
        lenient().when(issueLabelRelationMapper.selectList(any())).thenReturn(List.of(lr));

        IssueLabelEntity label = new IssueLabelEntity();
        label.setId(labelId);
        label.setName("bug");
        lenient().when(issueLabelMapper.selectList(any())).thenReturn(List.of(label));

        UserProfileEntity adamP = profile(adam, "Adam");
        UserProfileEntity bellaP = profile(bella, "Bella");
        lenient().when(userProfileMapper.selectList(any())).thenReturn(List.of(adamP, bellaP));
    }

    @Test
    void fetchNextBatchEnrichesAndAdvancesCursor() {
        ExportIssueQueryService.IssueBatch batch =
                service.fetchNextBatch(projectId, ExportFilters.empty(), null, 500);

        assertThat(batch.rows()).hasSize(2);
        assertThat(batch.nextLastId()).isEqualTo(issueId2);

        ExportIssueRow r1 = batch.rows().get(0);
        assertThat(r1.number()).isEqualTo(1);
        assertThat(r1.title()).isEqualTo("First");
        assertThat(r1.stateName()).isEqualTo("DONE");
        assertThat(r1.assignees()).isEqualTo("Adam, Bella");
        assertThat(r1.labels()).isEqualTo("bug");
        assertThat(r1.createdByName()).isEqualTo("Adam");
    }

    @Test
    void emptyResultReturnsEmptyBatchWithNullCursor() {
        when(issueMapper.selectList(any())).thenReturn(List.of());
        ExportIssueQueryService.IssueBatch batch =
                service.fetchNextBatch(projectId, ExportFilters.empty(), UUID.randomUUID(), 500);
        assertThat(batch.rows()).isEmpty();
        assertThat(batch.nextLastId()).isNull();
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void fetchNextBatchWithFiltersAppliesExistsSubqueries() {
        ExportFilters filters = new ExportFilters(stateId, adam, labelId, "HIGH", "bug");
        
        service.fetchNextBatch(projectId, filters, null, 500);
        
        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.query.QueryWrapper> captor = 
                org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.query.QueryWrapper.class);
        org.mockito.Mockito.verify(issueMapper).selectList(captor.capture());
        
        com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<IssueEntity> qw = captor.getValue();
        String sqlSegment = qw.getCustomSqlSegment();
        
        // Assert that the exists subqueries use the correct table names and alias
        assertThat(sqlSegment).contains("EXISTS (SELECT 1 FROM issue_assignees a WHERE a.issue_id = issues.id AND a.user_id =");
        assertThat(sqlSegment).contains("EXISTS (SELECT 1 FROM issue_label_relations lr WHERE lr.issue_id = issues.id AND lr.label_id =");
    }

    private IssueEntity issue(UUID id, int number, String title, UUID createdBy) {
        IssueEntity e = new IssueEntity();
        e.setId(id);
        e.setNumber(number);
        e.setTitle(title);
        e.setStateId(stateId);
        e.setCreatedBy(createdBy);
        e.setPriority("HIGH");
        e.setDeleted(false);
        return e;
    }

    private IssueAssigneeEntity assignee(UUID issueId, UUID userId) {
        IssueAssigneeEntity a = new IssueAssigneeEntity();
        a.setIssueId(issueId);
        a.setUserId(userId);
        return a;
    }

    private UserProfileEntity profile(UUID userId, String name) {
        UserProfileEntity p = new UserProfileEntity();
        p.setUserId(userId);
        p.setDisplayName(name);
        return p;
    }
}
