package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.core.domain.outbox.LocalOutboxEventEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for the {@code local_outbox_events} table, backed by
 * {@link LocalOutboxEventEntity}. Each row is a domain event persisted inside the producing
 * transaction so it can be reliably published to the message bus after commit and retried by
 * {@link com.litetask.core.application.outbox.OutboxEventPublisher}. This interface declares no
 * custom SQL; it relies on the standard {@link BaseMapper} CRUD operations.
 */
@Mapper
public interface LocalOutboxEventMapper extends BaseMapper<LocalOutboxEventEntity> {
}
