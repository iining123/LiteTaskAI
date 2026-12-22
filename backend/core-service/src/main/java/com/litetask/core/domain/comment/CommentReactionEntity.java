package com.litetask.core.domain.comment;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.UUID;

/**
 * A single user's emoji reaction to an issue comment. Maps the {@code comment_reactions} table; one
 * row records that {@code userId} reacted to {@code commentId} with the given {@code emoji}.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("comment_reactions")
public class CommentReactionEntity extends BaseEntity {
    /** ID of the comment being reacted to. */
    private UUID commentId;
    /** ID of the user who reacted. */
    private UUID userId;
    /** Emoji used for the reaction. */
    private String emoji;
}
