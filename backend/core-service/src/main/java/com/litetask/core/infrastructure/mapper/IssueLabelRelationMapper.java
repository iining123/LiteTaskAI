package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.core.domain.issue.IssueLabelRelationEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for {@link IssueLabelRelationEntity}, persisting the
 * {@code issue_label_relations} relation table (one row per label applied to an issue). Extends
 * the BaseMapper CRUD with {@link #selectByIssueIds}, which lists relation rows for a set of issues
 * without any delete filter.
 */
@Mapper
public interface IssueLabelRelationMapper extends BaseMapper<IssueLabelRelationEntity> {

    /**
     * Lists label-relation rows for the given issues (RAG workspace-scope reindex context, blocking
     * issue #3). {@code issue_label_relations} is a relation table (no soft-delete); a soft-deleted
     * label's relation is still present, but the label itself is filtered at the label-name lookup.
     */
    @Select("<script>SELECT * FROM issue_label_relations WHERE issue_id IN "
            + "<foreach collection='issueIds' item='iid' open='(' separator=',' close=')'>#{iid}</foreach>"
            + "</script>")
    List<IssueLabelRelationEntity> selectByIssueIds(@Param("issueIds") List<UUID> issueIds);
}
