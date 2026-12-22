package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.core.domain.issue.IssueAssigneeEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for {@link IssueAssigneeEntity}, persisting the {@code issue_assignees}
 * relation table (one row per assignee of an issue). Extends the BaseMapper CRUD with
 * {@link #selectByIssueIds}, which lists assignee rows for a set of issues without any delete
 * filter (relation table, no soft-delete).
 */
@Mapper
public interface IssueAssigneeMapper extends BaseMapper<IssueAssigneeEntity> {

    /**
     * Lists assignee rows for the given issues (RAG workspace-scope reindex context, blocking issue
     * #3). {@code issue_assignees} is a relation table (no soft-delete), so no delete filter.
     */
    @Select("<script>SELECT * FROM issue_assignees WHERE issue_id IN "
            + "<foreach collection='issueIds' item='iid' open='(' separator=',' close=')'>#{iid}</foreach>"
            + "</script>")
    List<IssueAssigneeEntity> selectByIssueIds(@Param("issueIds") List<UUID> issueIds);
}
