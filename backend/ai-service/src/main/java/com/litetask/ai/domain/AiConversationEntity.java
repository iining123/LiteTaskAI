package com.litetask.ai.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.UUID;

/**
 * MyBatis-Plus entity mapping the {@code ai_conversations} table. One row per AI
 * conversation thread, owned by a user and optionally scoped to a workspace, project
 * or issue; stores the operation that started it, a display title and opaque metadata.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("ai_conversations")
public class AiConversationEntity extends BaseEntity {
    private UUID workspaceId;
    private UUID projectId;
    private UUID issueId;
    private UUID userId;
    private String operation;
    private String title;
    private String metadataJson;
}
