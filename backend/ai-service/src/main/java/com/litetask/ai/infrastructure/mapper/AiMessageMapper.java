package com.litetask.ai.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.ai.domain.AiMessageEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for the {@code ai_messages} table, backed by {@link AiMessageEntity}.
 * Provides the standard BaseMapper CRUD, pagination and batch operations; no custom SQL is
 * declared yet.
 */
@Mapper
public interface AiMessageMapper extends BaseMapper<AiMessageEntity> {
}
