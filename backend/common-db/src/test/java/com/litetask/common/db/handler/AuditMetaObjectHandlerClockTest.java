package com.litetask.common.db.handler;

import com.litetask.common.db.BaseEntity;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Verifies {@link AuditMetaObjectHandler} derives {@code created_at} / {@code updated_at} from the
 * injected {@link Clock} (not the machine wall clock) using a fixed Clock, with no sleeping.
 */
class AuditMetaObjectHandlerClockTest {

    private static final Instant FIXED = Instant.parse("2026-01-15T12:30:45.123456789Z");

    private final Clock clock = Clock.fixed(FIXED, ZoneOffset.UTC);
    private final LocalDateTime expectedUtc = LocalDateTime.now(clock);

    @Test
    void insertFillStampsCreatedAtAndUpdatedAtFromClock() {
        AuditMetaObjectHandler handler = new AuditMetaObjectHandler(clock);
        BaseEntity entity = new BaseEntity();
        MetaObject metaObject = SystemMetaObject.forObject(entity);

        handler.insertFill(metaObject);

        assertEquals(expectedUtc, entity.getCreatedAt(),
                "insertFill must set createdAt from the injected Clock (UTC)");
        assertEquals(expectedUtc, entity.getUpdatedAt(),
                "insertFill must set updatedAt from the injected Clock (UTC)");
    }

    @Test
    void updateFillStampsUpdatedAtFromClockAndDoesNotTouchCreatedAt() {
        AuditMetaObjectHandler handler = new AuditMetaObjectHandler(clock);
        LocalDateTime originalCreatedAt = LocalDateTime.parse("2025-01-01T00:00:00");
        BaseEntity entity = new BaseEntity();
        entity.setCreatedAt(originalCreatedAt);
        MetaObject metaObject = SystemMetaObject.forObject(entity);

        handler.updateFill(metaObject);

        assertEquals(expectedUtc, entity.getUpdatedAt(),
                "updateFill must set updatedAt from the injected Clock (UTC)");
        assertEquals(originalCreatedAt, entity.getCreatedAt(),
                "updateFill must not touch createdAt");
    }

    @Test
    void fillIsDeterministicUnderFixedClock() {
        AuditMetaObjectHandler handler = new AuditMetaObjectHandler(clock);

        BaseEntity first = new BaseEntity();
        BaseEntity second = new BaseEntity();
        handler.insertFill(SystemMetaObject.forObject(first));
        handler.insertFill(SystemMetaObject.forObject(second));

        assertNotNull(first.getCreatedAt());
        // A fixed Clock advances zero time between calls, so both rows get identical timestamps -
        // the property the shared-Clock design relies on for deterministic boundary tests.
        assertEquals(first.getCreatedAt(), second.getCreatedAt());
        assertEquals(first.getUpdatedAt(), second.getUpdatedAt());
    }
}
