package com.litetask.identity.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.identity.domain.entity.PasswordResetTokenEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for {@link PasswordResetTokenEntity} (table {@code password_reset_tokens}).
 *
 * <p>Provides the standard CRUD operations inherited from {@link BaseMapper}; used to persist and
 * look up single-use password-reset tokens together with their expiry timestamps.
 */
@Mapper
public interface PasswordResetTokenMapper extends BaseMapper<PasswordResetTokenEntity> {
}
