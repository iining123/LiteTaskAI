package com.litetask.ai.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.ai.domain.AiConversationEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for the {@code ai_conversations} table, backed by
 * {@link AiConversationEntity}. Provides the standard BaseMapper CRUD, pagination and batch
 * operations; no custom SQL is declared yet.
 */
@Mapper
public interface AiConversationMapper extends BaseMapper<AiConversationEntity> {
}
