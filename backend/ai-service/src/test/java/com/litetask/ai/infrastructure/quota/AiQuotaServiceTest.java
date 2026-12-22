package com.litetask.ai.infrastructure.quota;

import com.litetask.ai.config.SseStreamProperties;
import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.infrastructure.quota.AiQuotaService.SseSlotReservation;
import com.litetask.common.ai.ModelProperties;
import com.litetask.common.core.exception.BizException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings({"unchecked", "rawtypes"})
class AiQuotaServiceTest {

    private StringRedisTemplate template;
    private ValueOperations<String, String> ops;
    private ModelProperties props;
    private SseStreamProperties sseProps;
    private AiQuotaService service;

    @BeforeEach
    void setUp() {
        template = mock(StringRedisTemplate.class);
        ops = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(ops);
        props = new ModelProperties();
        props.setDailyQuotaPerUser(3L);
        sseProps = new SseStreamProperties();
        sseProps.setMaxConcurrentPerUser(2);
        sseProps.setMaxConcurrentPerWorkspace(5);
        sseProps.setMaxConcurrentPerProject(3);
        sseProps.setConcurrencyTtl(Duration.ofMinutes(10));
        service = new AiQuotaService(template, props, sseProps);
    }

    // ---- daily quota -----------------------------------------------------------------

    @Test
    void firstCallSetsTtl() {
        when(ops.increment(any())).thenReturn(1L);
        long count = service.acquire(UUID.randomUUID());
        assertEquals(1L, count);
        verify(template, times(1)).expire(any(), eq(25L), eq(TimeUnit.HOURS));
    }

    @Test
    void subsequentCallsDoNotResetTtl() {
        when(ops.increment(any())).thenReturn(2L);
        service.acquire(UUID.randomUUID());
        verify(template, never()).expire(any(), anyLong(), any(TimeUnit.class));
    }

    @Test
    void exceedingQuotaThrows() {
        when(ops.increment(any())).thenReturn(4L);
        assertThrows(BizException.class, () -> service.acquire(UUID.randomUUID()),
                AiErrorCode.AI_QUOTA_EXCEEDED.getMessage());
    }

    @Test
    void zeroQuotaMeansUnlimited() {
        props.setDailyQuotaPerUser(0L);
        when(ops.increment(any())).thenReturn(99999L);
        long count = service.acquire(UUID.randomUUID());
        assertEquals(99999L, count);
    }

    // ---- SSE concurrency (Lua-script paths) -----------------------------------------

    @Test
    void sseAcquireSucceedsWhenAllScopesUnderCap() {
        // First call (user) returns 1, second (workspace) returns 1, third (project) returns 1.
        when(template.execute(any(RedisScript.class), any(List.class), any(), any()))
                .thenReturn(1L, 1L, 1L);

        SseSlotReservation res = service.acquireSseSlots(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        assertEquals(3, res.acquiredKeys().size());
        // Keys must be ordered user -> workspace -> project.
        assertTrue(res.acquiredKeys().get(0).contains(":user:"));
        assertTrue(res.acquiredKeys().get(1).contains(":ws:"));
        assertTrue(res.acquiredKeys().get(2).contains(":project:"));
    }

    @Test
    void sseAcquireUserOnlyWhenWorkspaceAndProjectAreNull() {
        when(template.execute(any(RedisScript.class), any(List.class), any(), any()))
                .thenReturn(1L);

        SseSlotReservation res = service.acquireSseSlots(UUID.randomUUID(), null, null);
        assertEquals(1, res.acquiredKeys().size());
        assertTrue(res.acquiredKeys().get(0).contains(":user:"));
        // Only the user key was scripted.
        verify(template, times(1)).execute(any(RedisScript.class), any(List.class), any(), any());
    }

    @Test
    void sseAcquireRollsBackUserWhenWorkspaceOverCap() {
        // First execute: user acquire returns 1. Second: workspace acquire returns -1
        // (over cap, Lua already DECRed). The user key must be rolled back via release script.
        when(template.execute(any(RedisScript.class), any(List.class), any(), any()))
                .thenReturn(1L, -1L);

        UUID userId = UUID.randomUUID();
        UUID wsId = UUID.randomUUID();
        BizException ex = assertThrows(BizException.class,
                () -> service.acquireSseSlots(userId, wsId, null));
        assertEquals(AiErrorCode.AI_SSE_CONCURRENCY_EXCEEDED, ex.getErrorCode());

        // Two acquire calls with VARARGS, plus one release script call (single-key form).
        verify(template, times(2)).execute(any(RedisScript.class), any(List.class), any(), any());
        verify(template, atLeast(1)).execute(any(RedisScript.class), any(List.class));
    }

    @Test
    void sseAcquireOverUserCapDoesNotTouchWorkspaceOrProject() {
        when(template.execute(any(RedisScript.class), any(List.class), any(), any()))
                .thenReturn(-1L);

        BizException ex = assertThrows(BizException.class,
                () -> service.acquireSseSlots(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()));
        assertEquals(AiErrorCode.AI_SSE_CONCURRENCY_EXCEEDED, ex.getErrorCode());
        // Only the user-scope acquire ran; workspace/project never executed.
        verify(template, times(1)).execute(any(RedisScript.class), any(List.class), any(), any());
        // Nothing acquired, so nothing to release.
        verify(template, never()).execute(any(RedisScript.class), any(List.class));
    }

    @Test
    void sseReleaseRunsAtomicLuaPerAcquiredKey() {
        when(template.execute(any(RedisScript.class), any(List.class), any(), any()))
                .thenReturn(1L, 1L);
        when(template.execute(any(RedisScript.class), any(List.class)))
                .thenReturn(0L);

        SseSlotReservation res = service.acquireSseSlots(
                UUID.randomUUID(), UUID.randomUUID(), null);
        service.releaseSseSlots(res);

        // Release script invoked once per acquired key (user + workspace).
        verify(template, times(2)).execute(any(RedisScript.class), any(List.class));
    }

    @Test
    void sseReleaseSwallowsRedisFailure() {
        when(template.execute(any(RedisScript.class), any(List.class), any(), any()))
                .thenReturn(1L);
        when(template.execute(any(RedisScript.class), any(List.class)))
                .thenThrow(new RuntimeException("redis down"));

        SseSlotReservation res = service.acquireSseSlots(UUID.randomUUID(), null, null);
        // Must not bubble - releases on terminal SSE callbacks must always be safe.
        service.releaseSseSlots(res);
    }

    @Test
    void sseAcquireFailOpenWhenScriptThrows() {
        // Redis script blew up - we treat the slot as unenforced rather than blocking the
        // request. The reservation has no acquiredKeys so release is a no-op.
        when(template.execute(any(RedisScript.class), any(List.class), any(), any()))
                .thenThrow(new RuntimeException("redis down"));

        SseSlotReservation res = service.acquireSseSlots(UUID.randomUUID(), null, null);
        assertEquals(0, res.acquiredKeys().size());
    }

    @Test
    void sseAcquireSkipsWorkspaceWhenWorkspaceCapIsZero() {
        sseProps.setMaxConcurrentPerWorkspace(0);
        when(template.execute(any(RedisScript.class), any(List.class), any(), any()))
                .thenReturn(1L, 1L);

        SseSlotReservation res = service.acquireSseSlots(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        // Only user + project keys.
        assertEquals(2, res.acquiredKeys().size());
        assertTrue(res.acquiredKeys().get(0).contains(":user:"));
        assertTrue(res.acquiredKeys().get(1).contains(":project:"));
    }

    @Test
    void sseAcquireRejectsNullUserId() {
        assertThrows(BizException.class,
                () -> service.acquireSseSlots(null, null, null),
                AiErrorCode.AI_RESOURCE_FORBIDDEN.getMessage());
    }
}
