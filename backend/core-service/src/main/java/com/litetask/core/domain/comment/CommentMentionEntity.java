package com.litetask.core.domain.comment;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.UUID;

/**
 * Mention of a user within an issue comment. Maps the {@code comment_mentions} table and links the
 * mentioned user to the comment (and its parent issue) so {@code @mention} notifications can be routed.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("comment_mentions")
public class CommentMentionEntity extends BaseEntity {
    /** ID of the comment that contains the mention. */
    private UUID commentId;
    /** ID of the issue the mentioned comment belongs to. */
    private UUID issueId;
    /** ID of the user being mentioned. */
    private UUID mentionedUserId;
}
