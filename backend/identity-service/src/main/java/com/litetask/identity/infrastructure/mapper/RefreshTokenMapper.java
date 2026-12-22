package com.litetask.identity.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.identity.domain.entity.RefreshTokenEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for {@link RefreshTokenEntity} (table {@code refresh_tokens}).
 *
 * <p>Provides the standard CRUD operations inherited from {@link BaseMapper}; used to persist and
 * revoke refresh-token hashes during token refresh and logout.
 */
@Mapper
public interface RefreshTokenMapper extends BaseMapper<RefreshTokenEntity> {
}
