package com.litetask.infra.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.infra.domain.consumed.ConsumedEventEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for {@link ConsumedEventEntity}, persisted in the {@code consumed_events} table.
 * <p>
 * Records which consumers have already handled which events, backing exactly-once processing in the
 * MQ consumers: {@link #insertIgnore} is the atomic claim (composite PK
 * {@code (event_id, consumer_name)}) that lets a consumer skip work already performed by itself or
 * another instance. The claim runs inside the consumer's transactional work, so a failure that rolls
 * that transaction back also undoes the claim and a redelivery re-claims the event.
 */
@Mapper
public interface ConsumedEventMapper extends BaseMapper<ConsumedEventEntity> {

    /**
     * Atomically claims an event for a consumer via the composite PK {@code (event_id, consumer_name)}.
     * Returns 1 if this caller won the claim, 0 if another instance already claimed it. Using
     * {@code ON CONFLICT DO NOTHING} (instead of an insert that throws on PK conflict) avoids
     * poisoning the surrounding transaction with a {@code DataIntegrityViolationException}.
     */
    @Insert("INSERT INTO consumed_events (event_id, consumer_name, event_type, consumed_at) "
            + "VALUES (#{eventId}, #{consumerName}, #{eventType}, #{consumedAt}) "
            + "ON CONFLICT (event_id, consumer_name) DO NOTHING")
    int insertIgnore(ConsumedEventEntity entity);
}
