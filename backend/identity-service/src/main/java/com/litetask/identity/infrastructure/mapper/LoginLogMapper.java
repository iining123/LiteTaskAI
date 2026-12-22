package com.litetask.identity.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.identity.domain.entity.LoginLogEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for {@link LoginLogEntity} (table {@code login_logs}).
 *
 * <p>Provides the standard CRUD operations inherited from {@link BaseMapper}; used to persist one row
 * per login attempt (status e.g. {@code SUCCESS} / {@code FAILURE}) for the login audit trail.
 */
@Mapper
public interface LoginLogMapper extends BaseMapper<LoginLogEntity> {
}
