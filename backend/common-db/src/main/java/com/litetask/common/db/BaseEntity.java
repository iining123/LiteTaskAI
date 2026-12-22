package com.litetask.common.db;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import lombok.Data;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Base persistence entity for LiteTask tables, providing a client-assigned {@link UUID} primary key
 * and the {@code created_at} / {@code updated_at} audit columns.
 *
 * <p>The id uses {@code IdType.INPUT}: the application supplies the value - neither MyBatis-Plus nor
 * the database generates it. Audit timestamps are filled by {@link AuditMetaObjectHandler} from the
 * shared {@link java.time.Clock} bean (see {@code RetentionClockConfig}) so audit time and the
 * recoverable-delete lifecycle ({@code deleted_at} / {@code purge_after}, managed by the retention
 * subsystem rather than by this class) share one controllable time source.
 */
@Data
public class BaseEntity {
    /** Client-assigned primary key mapped to the Postgres {@code uuid} column by {@link com.litetask.common.db.handler.UuidTypeHandler}; never auto-generated. */
    @TableId(type = IdType.INPUT)
    private UUID id;

    /** Audit timestamp auto-filled on insert by {@link com.litetask.common.db.handler.AuditMetaObjectHandler}. */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    /** Audit timestamp auto-filled on both insert and update by {@link com.litetask.common.db.handler.AuditMetaObjectHandler}. */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
