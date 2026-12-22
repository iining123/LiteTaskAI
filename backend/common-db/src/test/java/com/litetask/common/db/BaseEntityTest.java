package com.litetask.common.db;

import com.litetask.common.db.config.MybatisPlusConfig;
import com.litetask.common.db.handler.AuditMetaObjectHandler;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

public class BaseEntityTest {

    @Test
    public void testBaseEntity() {
        BaseEntity entity = new BaseEntity();
        UUID id = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now();

        entity.setId(id);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        assertEquals(id, entity.getId());
        assertEquals(now, entity.getCreatedAt());
        assertEquals(now, entity.getUpdatedAt());
    }

    @Test
    public void testMybatisPlusConfig() {
        MybatisPlusConfig config = new MybatisPlusConfig();
        assertNotNull(config.mybatisPlusInterceptor());
    }

    @Test
    public void testAuditMetaObjectHandler() {
        AuditMetaObjectHandler handler = new AuditMetaObjectHandler(Clock.systemUTC());
        BaseEntity entity = new BaseEntity();
        MetaObject metaObject = SystemMetaObject.forObject(entity);

        handler.insertFill(metaObject);
        assertNotNull(entity.getCreatedAt());
        assertNotNull(entity.getUpdatedAt());

        entity.setUpdatedAt(null);
        handler.updateFill(metaObject);
        assertNotNull(entity.getUpdatedAt());
    }
}
