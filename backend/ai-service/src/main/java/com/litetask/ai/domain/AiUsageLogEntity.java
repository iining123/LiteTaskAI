package com.litetask.ai.domain;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.UUID;

/**
 * MyBatis-Plus entity mapping the {@code ai_usage_logs} table. One row per AI call,
 * recording the caller and scope ids, the operation, provider/model used, token counts,
 * latency and success / error outcome.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("ai_usage_logs")
public class AiUsageLogEntity extends BaseEntity {
    private UUID userId;
    private UUID workspaceId;
    private UUID projectId;
    private UUID conversationId;
    private String traceId;
    private String operation;
    private String provider;
    private String model;
    private Integer promptTokens;
    private Integer completionTokens;
    private Integer totalTokens;
    private Long latencyMs;
    private Boolean success;
    private String errorCode;
    private String errorMessage;
}
