package com.litetask.identity.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.identity.domain.entity.UsersAuthEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for {@link UsersAuthEntity} (table {@code users_auth}).
 *
 * <p>Provides the standard CRUD operations inherited from {@link BaseMapper} for the user
 * authentication records (email, password hash, display name, status) that back registration,
 * login, and profile flows.
 */
@Mapper
public interface UsersAuthMapper extends BaseMapper<UsersAuthEntity> {
}
