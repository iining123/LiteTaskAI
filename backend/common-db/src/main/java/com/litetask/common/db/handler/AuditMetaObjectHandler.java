package com.litetask.common.db.handler;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import org.apache.ibatis.reflection.MetaObject;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;

/**
 * Fills {@code created_at} / {@code updated_at} on {@link com.litetask.common.db.BaseEntity}
 * using the shared {@link Clock} bean (see {@code RetentionClockConfig}), so audit timestamps and
 * recoverable-delete lifecycle timestamps ({@code deleted_at} / {@code purge_after}) share one
 * controllable time source.
 *
 * <p>The Clock is UTC in production, so {@code LocalDateTime.now(clock)} yields a UTC LocalDateTime
 * that matches how the legacy {@code TIMESTAMP} audit columns store instants. The Java field type
 * on {@code BaseEntity} is unchanged - this is a time-source unification, not a column-type
 * migration.
 */
@Component
public class AuditMetaObjectHandler implements MetaObjectHandler {

    private final Clock clock;

    public AuditMetaObjectHandler(Clock clock) {
        this.clock = clock;
    }

    /**
     * Stamps {@code createdAt} and {@code updatedAt} on insert with {@code LocalDateTime.now(clock)}.
     */
    @Override
    public void insertFill(MetaObject metaObject) {
        LocalDateTime now = LocalDateTime.now(clock);
        if (metaObject.hasSetter("createdAt")) {
            this.setFieldValByName("createdAt", now, metaObject);
        }
        if (metaObject.hasSetter("updatedAt")) {
            this.setFieldValByName("updatedAt", now, metaObject);
        }
    }

    /**
     * Re-stamps only {@code updatedAt} on update; {@code createdAt} is left untouched.
     */
    @Override
    public void updateFill(MetaObject metaObject) {
        if (metaObject.hasSetter("updatedAt")) {
            this.setFieldValByName("updatedAt", LocalDateTime.now(clock), metaObject);
        }
    }
}
