package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.core.domain.user.UserProfileEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for the {@code user_profiles} table, backed by {@link UserProfileEntity}.
 * In addition to {@link BaseMapper} CRUD it provides the bulk by-id profile lookup used to
 * resolve assignee / comment-author display names for the RAG workspace-scope reindex.
 */
@Mapper
public interface UserProfileMapper extends BaseMapper<UserProfileEntity> {

    /**
     * Lists profiles for the given user ids (RAG workspace-scope reindex context, blocking issue #3),
     * to resolve assignee / comment-author display names in bulk. {@code user_profiles} has no
     * soft-delete, so no delete filter.
     */
    @Select("<script>SELECT * FROM user_profiles WHERE user_id IN "
            + "<foreach collection='userIds' item='uid' open='(' separator=',' close=')'>#{uid}</foreach>"
            + "</script>")
    List<UserProfileEntity> selectByUserIds(@Param("userIds") List<UUID> userIds);
}
