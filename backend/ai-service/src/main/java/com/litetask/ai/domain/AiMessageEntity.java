package com.litetask.ai.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.UUID;

/**
 * MyBatis-Plus entity mapping the {@code ai_messages} table. One row per message in an AI
 * conversation; records the role, a content digest for safe logging and the raw content
 * persisted in the database.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("ai_messages")
public class AiMessageEntity extends BaseEntity {
    private UUID conversationId;
    /** USER / ASSISTANT / SYSTEM */
    private String role;
    /** Hash digest of the message content; never log raw content. */
    private String contentDigest;
    private Integer contentLength;
    /** Raw content stored in DB only; logging always goes through AiLogSanitizer. */
    private String content;
    private String metadataJson;
}
