package com.litetask.ai.rag.infrastructure;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.ai.rag.domain.RagConsumedEventEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for {@code rag.consumed_events}: standard CRUD via {@link BaseMapper} plus
 * {@link #insertIgnore(RagConsumedEventEntity)}, the atomic idempotency-claim insert that RAG
 * consumers use to dedupe redelivered events.
 */
@Mapper
public interface RagConsumedEventMapper extends BaseMapper<RagConsumedEventEntity> {

    /**
     * Atomically claims an event for a consumer via the composite PK {@code (event_id, consumer_name)}.
     * Returns 1 if this caller won the claim, 0 if another invocation already claimed it.
     * {@code ON CONFLICT DO NOTHING} avoids poisoning the surrounding transaction.
     */
    @Insert("INSERT INTO rag.consumed_events (event_id, consumer_name, event_type, consumed_at) "
            + "VALUES (#{eventId}, #{consumerName}, #{eventType}, #{consumedAt}) "
            + "ON CONFLICT (event_id, consumer_name) DO NOTHING")
    int insertIgnore(RagConsumedEventEntity entity);
}
