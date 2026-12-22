package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.core.domain.comment.IssueSubscriberEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for the {@code issue_subscribers} table, backed by
 * {@link IssueSubscriberEntity}. Relies on the standard {@link BaseMapper} CRUD operations; the
 * table's {@code UNIQUE(issue_id, user_id)} constraint makes re-subscribing an issue idempotent.
 */
@Mapper
public interface IssueSubscriberMapper extends BaseMapper<IssueSubscriberEntity> {
}
