package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.core.domain.consumed.CoreConsumedEventEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for {@link CoreConsumedEventEntity}, the core-service idempotent-consumption
 * ledger on the {@code consumed_events} table. Extends the BaseMapper CRUD with
 * {@link #insertIgnore}, an atomic idempotency insert that claims an event for a consumer without
 * throwing on a duplicate composite key {@code (event_id, consumer_name)}.
 */
@Mapper
public interface CoreConsumedEventMapper extends BaseMapper<CoreConsumedEventEntity> {

    /**
     * Atomically claims an event for a consumer via the composite PK {@code (event_id, consumer_name)}.
     * Returns 1 if this caller won the claim, 0 if another invocation already claimed it. Using
     * {@code ON CONFLICT DO NOTHING} (instead of an insert that throws on PK conflict) avoids
     * poisoning the surrounding transaction with a {@code DataIntegrityViolationException}.
     */
    @Insert("INSERT INTO consumed_events (event_id, consumer_name, event_type, consumed_at) "
            + "VALUES (#{eventId}, #{consumerName}, #{eventType}, #{consumedAt}) "
            + "ON CONFLICT (event_id, consumer_name) DO NOTHING")
    int insertIgnore(CoreConsumedEventEntity entity);
}
