package com.litetask.ai.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.ai.domain.AiUsageLogEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for the {@code ai_usage_logs} table, backed by {@link AiUsageLogEntity}.
 * Provides the standard BaseMapper CRUD, pagination and batch operations; no custom SQL is
 * declared yet.
 */
@Mapper
public interface AiUsageLogMapper extends BaseMapper<AiUsageLogEntity> {
}
