package com.litetask.ai.rag.infrastructure;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.ai.rag.domain.RagIndexJobEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

/**
 * MyBatis-Plus mapper for {@code rag.rag_index_jobs}: standard CRUD via {@link BaseMapper} plus
 * bounded cleanup of expired terminal job rows ({@code INDEXED}/{@code DEAD}).
 */
@Mapper
public interface RagIndexJobMapper extends BaseMapper<RagIndexJobEntity> {

    /** Bounded deletion of terminal operational history; live STARTED/FAILED retries are retained. */
    @Delete("WITH expired AS (SELECT id FROM rag.rag_index_jobs "
            + "WHERE status IN ('INDEXED', 'DEAD') AND updated_at < #{cutoff} "
            + "ORDER BY updated_at LIMIT #{limit}) "
            + "DELETE FROM rag.rag_index_jobs j USING expired e WHERE j.id = e.id")
    int deleteExpiredTerminal(@Param("cutoff") LocalDateTime cutoff, @Param("limit") int limit);
}
