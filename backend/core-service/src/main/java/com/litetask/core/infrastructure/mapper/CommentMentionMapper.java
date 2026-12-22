package com.litetask.core.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.core.domain.comment.CommentMentionEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * MyBatis-Plus mapper for {@link CommentMentionEntity}, persisting the {@code comment_mentions}
 * table. Maps a mentioned user to a comment (and its parent issue) so {@code @mention}
 * notifications can be routed.
 */
@Mapper
public interface CommentMentionMapper extends BaseMapper<CommentMentionEntity> {
}
