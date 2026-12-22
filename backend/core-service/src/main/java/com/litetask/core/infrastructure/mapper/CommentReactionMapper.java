package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.core.domain.comment.CommentReactionEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for {@link CommentReactionEntity}, persisting the {@code comment_reactions}
 * table. One row records a single user's emoji reaction to an issue comment.
 */
@Mapper
public interface CommentReactionMapper extends BaseMapper<CommentReactionEntity> {
}
