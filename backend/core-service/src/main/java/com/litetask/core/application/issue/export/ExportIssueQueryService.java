package com.litetask.core.application.issue.export;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.litetask.core.domain.issue.*;
import com.litetask.core.domain.project.ProjectEntity;
import com.litetask.core.domain.user.UserProfileEntity;
import com.litetask.core.dto.event.ExportFilters;
import com.litetask.core.infrastructure.mapper.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Streams issues for export using <b>keyset pagination</b> on the primary key.
 *
 * <p>Large exports must never load the full result set (or use deep {@code OFFSET} pages, which
 * degrade badly). Instead each batch queries {@code WHERE project_id = ? AND id > #lastId ORDER BY id
 * LIMIT #batch} — a stable, index-backed seek that stays cheap no matter how far into the result set
 * we are. Each batch is then enriched (state, assignees, labels, creator display name) with a small,
 * bounded number of {@code IN} lookups, so the writers receive ready-to-emit rows without per-row
 * queries (no N+1).
 *
 * <p>Assignee / label filters are applied via an {@code IN} on the pre-resolved issue-id set, matching
 * {@code IssueQueryService.getIssuesPage}. The resolved set is bounded by the project's issue volume
 * and held only transiently per request.
 */
@Service
@RequiredArgsConstructor
public class ExportIssueQueryService {

    private final ProjectMapper projectMapper;
    private final IssueMapper issueMapper;
    private final IssueStateMapper issueStateMapper;
    private final IssueLabelMapper issueLabelMapper;
    private final IssueAssigneeMapper issueAssigneeMapper;
    private final IssueLabelRelationMapper issueLabelRelationMapper;
    private final UserProfileMapper userProfileMapper;

    /** Resolves the project (for the human-readable issue key prefix). */
    @Transactional(readOnly = true)
    public ProjectEntity getProject(UUID projectId) {
        return projectMapper.selectById(projectId);
    }

    /** Loads all state names for the project once per export (cheap — typically a handful of rows). */
    @Transactional(readOnly = true)
    public Map<UUID, String> loadStateNames(UUID projectId) {
        return issueStateMapper.selectList(
                        Wrappers.<IssueStateEntity>lambdaQuery().eq(IssueStateEntity::getProjectId, projectId))
                .stream()
                .collect(Collectors.toUnmodifiableMap(IssueStateEntity::getId, s -> s.getName() == null ? "" : s.getName()));
    }

    /**
     * Fetches the next batch of enriched export rows after {@code lastId} (exclusive).
     *
     * @return the batch; {@link IssueBatch#nextLastId()} is {@code null} when there are no more rows.
     */
    @Transactional(readOnly = true)
    public IssueBatch fetchNextBatch(UUID projectId, ExportFilters filters, UUID lastId, int batchSize) {
        QueryWrapper<IssueEntity> qw = baseQuery(projectId, filters);
        if (lastId != null) {
            qw.gt("id", lastId);
        }
        qw.orderByAsc("id");
        qw.last("LIMIT " + Math.max(1, batchSize));

        List<IssueEntity> issues = issueMapper.selectList(qw);
        if (issues.isEmpty()) {
            return IssueBatch.empty();
        }

        Map<UUID, String> stateNames = loadStateNames(projectId);
        List<ExportIssueRow> rows = enrich(issues, stateNames);
        UUID nextLastId = issues.get(issues.size() - 1).getId();
        return new IssueBatch(rows, nextLastId);
    }

    private QueryWrapper<IssueEntity> baseQuery(UUID projectId, ExportFilters filters) {
        QueryWrapper<IssueEntity> qw = new QueryWrapper<>();
        qw.eq("project_id", projectId);
        qw.eq("deleted", false);

        if (filters == null) {
            return qw;
        }
        if (filters.stateId() != null) {
            qw.eq("state_id", filters.stateId());
        }
        if (filters.priority() != null && !filters.priority().isBlank()) {
            qw.eq("priority", filters.priority());
        }
        if (filters.keyword() != null && !filters.keyword().isBlank()) {
            String like = "%" + filters.keyword().trim() + "%";
            qw.and(w -> w.like("title", like).or().like("description", like));
        }
        if (filters.assigneeId() != null) {
            qw.exists("SELECT 1 FROM issue_assignees a WHERE a.issue_id = issues.id AND a.user_id = {0}", filters.assigneeId());
        }
        if (filters.labelId() != null) {
            qw.exists("SELECT 1 FROM issue_label_relations lr WHERE lr.issue_id = issues.id AND lr.label_id = {0}", filters.labelId());
        }
        return qw;
    }

    /** Enriches a batch with state/assignees/labels/creator name using bounded IN-queries (no N+1). */
    private List<ExportIssueRow> enrich(List<IssueEntity> issues, Map<UUID, String> stateNames) {
        List<UUID> issueIds = issues.stream().map(IssueEntity::getId).toList();

        // assignees per issue
        Map<UUID, List<UUID>> assigneesByIssue = issueAssigneeMapper.selectList(
                        Wrappers.<IssueAssigneeEntity>lambdaQuery().in(IssueAssigneeEntity::getIssueId, issueIds))
                .stream().collect(Collectors.groupingBy(IssueAssigneeEntity::getIssueId,
                        Collectors.mapping(IssueAssigneeEntity::getUserId, Collectors.toList())));

        // labels per issue
        Map<UUID, List<UUID>> labelIdsByIssue = issueLabelRelationMapper.selectList(
                        Wrappers.<IssueLabelRelationEntity>lambdaQuery().in(IssueLabelRelationEntity::getIssueId, issueIds))
                .stream().collect(Collectors.groupingBy(IssueLabelRelationEntity::getIssueId,
                        Collectors.mapping(IssueLabelRelationEntity::getLabelId, Collectors.toList())));

        Set<UUID> allLabelIds = labelIdsByIssue.values().stream().flatMap(Collection::stream).collect(Collectors.toSet());
        Map<UUID, String> labelNames = allLabelIds.isEmpty() ? Map.of()
                : issueLabelMapper.selectList(Wrappers.<IssueLabelEntity>lambdaQuery().in(IssueLabelEntity::getId, allLabelIds))
                .stream().collect(Collectors.toMap(IssueLabelEntity::getId, l -> l.getName() == null ? "" : l.getName(), (a, b) -> a));

        // user display names for creators + assignees
        Set<UUID> userIds = new HashSet<>();
        issues.forEach(i -> { if (i.getCreatedBy() != null) userIds.add(i.getCreatedBy()); });
        assigneesByIssue.values().forEach(userIds::addAll);
        Map<UUID, String> displayNames = userIds.isEmpty() ? Map.of()
                : userProfileMapper.selectList(Wrappers.<UserProfileEntity>lambdaQuery().in(UserProfileEntity::getUserId, userIds))
                .stream().collect(Collectors.toMap(UserProfileEntity::getUserId,
                        p -> p.getDisplayName() == null ? p.getUserId().toString() : p.getDisplayName(), (a, b) -> a));

        List<ExportIssueRow> rows = new ArrayList<>(issues.size());
        for (IssueEntity issue : issues) {
            String stateName = stateNames.getOrDefault(issue.getStateId(), "");
            String assignees = joinNames(assigneesByIssue.getOrDefault(issue.getId(), List.of()), displayNames);
            String labels = joinLabelNames(labelIdsByIssue.getOrDefault(issue.getId(), List.of()), labelNames);
            String createdByName = displayNames.getOrDefault(issue.getCreatedBy(),
                    issue.getCreatedBy() == null ? "" : issue.getCreatedBy().toString());
            rows.add(new ExportIssueRow(
                    issue.getNumber() == null ? 0 : issue.getNumber(),
                    nullToEmpty(issue.getTitle()),
                    nullToEmpty(issue.getDescription()),
                    stateName,
                    nullToEmpty(issue.getPriority()),
                    assignees,
                    labels,
                    issue.getStartDate(),
                    issue.getDueDate(),
                    createdByName,
                    issue.getCreatedAt(),
                    issue.getUpdatedAt()
            ));
        }
        return rows;
    }

    private static String joinNames(List<UUID> ids, Map<UUID, String> names) {
        if (ids == null || ids.isEmpty()) {
            return "";
        }
        return ids.stream()
                .map(id -> names.getOrDefault(id, id.toString()))
                .collect(Collectors.joining(", "));
    }

    private static String joinLabelNames(List<UUID> ids, Map<UUID, String> names) {
        if (ids == null || ids.isEmpty()) {
            return "";
        }
        return ids.stream()
                .map(id -> names.getOrDefault(id, id.toString()))
                .collect(Collectors.joining(", "));
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    /** One keyset page of enriched rows plus the cursor to continue from. */
    public record IssueBatch(List<ExportIssueRow> rows, UUID nextLastId) {
        static IssueBatch empty() {
            return new IssueBatch(List.of(), null);
        }
    }
}
