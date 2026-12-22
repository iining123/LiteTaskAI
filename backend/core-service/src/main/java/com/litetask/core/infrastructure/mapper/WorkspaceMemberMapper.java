package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.core.domain.workspace.WorkspaceMemberEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for the {@code workspace_members} table, backed by
 * {@link WorkspaceMemberEntity}. In addition to {@link BaseMapper} CRUD it provides the
 * email-to-user-id lookup used when resolving identities for membership management.
 */
@Mapper
public interface WorkspaceMemberMapper extends BaseMapper<WorkspaceMemberEntity> {

    /**
     * Resolves a user's UUID from their email (first match).
     *
     * @param email the exact email address to look up
     * @return the matching user id, or {@code null} when no user has that email
     */
    @Select("SELECT id FROM identity.users_auth WHERE email = #{email} LIMIT 1")
    UUID findUserIdByEmail(@Param("email") String email);
}
