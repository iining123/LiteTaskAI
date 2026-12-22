package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.core.domain.issue.IssueActivityEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for {@link IssueActivityEntity}, persisting the {@code issue_activities}
 * table. Each row records one change made to an issue (who, when, what changed, and the old/new
 * values) so issue history can be reconstructed.
 */
@Mapper
public interface IssueActivityMapper extends BaseMapper<IssueActivityEntity> {
}
