package com.litetask.infra.application.notification;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.security.CurrentUser;
import com.litetask.common.security.UserContextHolder;
import com.litetask.common.web.response.PageResult;
import com.litetask.infra.application.consumed.ConsumedEventService;
import com.litetask.infra.domain.exception.InfraErrorCode;
import com.litetask.infra.domain.notification.NotificationEntity;
import com.litetask.infra.dto.event.CommentNotificationPayload;
import com.litetask.infra.dto.event.IssueNotificationPayload;
import com.litetask.infra.dto.response.NotificationResponse;
import com.litetask.infra.infrastructure.mapper.NotificationMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class NotificationApplicationServiceTest {

    @Mock
    private NotificationMapper notificationMapper;
    @Mock
    private ConsumedEventService consumedEventService;

    @InjectMocks
    private NotificationApplicationService service;

    private final UUID userId = UUID.randomUUID();

    /**
     * Lambda update/query wrappers resolve columns from MyBatis-Plus's per-entity {@code TableInfo}
     * cache, which is normally populated when mappers are scanned during context bootstrap. This
     * pure-Mockito test has no such bootstrap, so register {@link NotificationEntity}'s table info
     * once so {@code lambdaUpdate().set(...)} / {@code lambdaQuery().eq(...)} resolve columns.
     */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, NotificationEntity.class);
    }

    @BeforeEach
    void setUp() {
        UserContextHolder.set(new CurrentUser(userId, "user@example.com", "User"));
    }

    @AfterEach
    void tearDown() {
        UserContextHolder.clear();
    }

    @Test
    void consumeIssueAssigned_createsOnePerAssigneeExcludingActor() {
        UUID eventId = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        UUID a1 = UUID.randomUUID();
        UUID a2 = UUID.randomUUID();
        IssueNotificationPayload payload = new IssueNotificationPayload(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), actor,
                "Fix login", "HIGH", UUID.randomUUID(), null, UUID.randomUUID(),
                List.of(a1, a2, actor), List.of());

        service.consumeIssueAssigned(eventId, payload);

        verify(notificationMapper, times(2)).insertOnConflictIgnore(any(NotificationEntity.class));
        verify(consumedEventService).markConsumed(eq(eventId), anyString(), eq("notification.issue.assigned"));

        ArgumentCaptor<NotificationEntity> captor = ArgumentCaptor.forClass(NotificationEntity.class);
        verify(notificationMapper, times(2)).insertOnConflictIgnore(captor.capture());
        List<UUID> receivers = captor.getAllValues().stream().map(NotificationEntity::getReceiverId).toList();
        assertEquals(List.of(a1, a2), receivers);
        assertEquals("ISSUE_ASSIGNED", captor.getAllValues().get(0).getType());
        assertEquals(eventId, captor.getAllValues().get(0).getEventId());
    }

    @Test
    void consumeIssueAssigned_duplicateEventId_isNoOp() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventService.alreadyConsumed(eq(eventId), anyString())).thenReturn(true);

        IssueNotificationPayload payload = new IssueNotificationPayload(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "T", "LOW", UUID.randomUUID(), null, UUID.randomUUID(),
                List.of(UUID.randomUUID()), List.of());

        service.consumeIssueAssigned(eventId, payload);

        verify(notificationMapper, never()).insert(any(NotificationEntity.class));
        verify(notificationMapper, never()).insertOnConflictIgnore(any());
        verify(consumedEventService, never()).markConsumed(any(), any(), any());
    }

    @Test
    void consumeCommentMentioned_notifiesMentionedExcludingActor() {
        UUID eventId = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        UUID mentioned = UUID.randomUUID();
        CommentNotificationPayload payload = new CommentNotificationPayload(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                actor, "please review", List.of(mentioned, actor));

        service.consumeCommentMentioned(eventId, payload);

        ArgumentCaptor<NotificationEntity> captor = ArgumentCaptor.forClass(NotificationEntity.class);
        verify(notificationMapper).insertOnConflictIgnore(captor.capture());
        assertEquals(mentioned, captor.getValue().getReceiverId());
        assertEquals("COMMENT_MENTIONED", captor.getValue().getType());
        assertEquals("COMMENT", captor.getValue().getTargetType());
        verify(consumedEventService).markConsumed(eq(eventId), anyString(), eq("notification.comment.mentioned"));
    }

    @Test
    void consumeIssueStateChanged_notifiesAssignees() {
        UUID eventId = UUID.randomUUID();
        UUID assignee = UUID.randomUUID();
        IssueNotificationPayload payload = new IssueNotificationPayload(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "T", "MED", UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                List.of(assignee), List.of());

        service.consumeIssueStateChanged(eventId, payload);

        verify(notificationMapper).insertOnConflictIgnore(any(NotificationEntity.class));
        verify(consumedEventService).markConsumed(eq(eventId), anyString(), eq("notification.issue.state.changed"));
    }

    @Test
    void listNotifications_returnsPageForCurrentUser() {
        NotificationEntity entity = new NotificationEntity();
        entity.setId(UUID.randomUUID());
        entity.setReceiverId(userId);
        entity.setType("ISSUE_ASSIGNED");
        entity.setReadFlag(false);
        entity.setCreatedAt(LocalDateTime.now());

        Page<NotificationEntity> page = new Page<>(1, 20);
        page.setRecords(List.of(entity));
        page.setTotal(1);
        when(notificationMapper.selectPage(any(Page.class), any())).thenReturn(page);

        PageResult<NotificationResponse> result = service.listNotifications(1, 20);

        assertEquals(1, result.getTotal());
        assertEquals(1, result.getItems().size());
        assertEquals("ISSUE_ASSIGNED", result.getItems().get(0).type());
        assertFalse(result.getItems().get(0).read());
    }

    @Test
    void countUnread_returnsCountForCurrentUser() {
        when(notificationMapper.selectCount(any())).thenReturn(3L);
        assertEquals(3L, service.countUnread());
    }

    @Test
    void markRead_marksUnreadOwnedNotification() {
        UUID notifId = UUID.randomUUID();
        NotificationEntity entity = new NotificationEntity();
        entity.setId(notifId);
        entity.setReceiverId(userId);
        entity.setReadFlag(false);
        when(notificationMapper.selectOne(any())).thenReturn(entity);

        service.markRead(notifId);

        assertTrue(entity.getReadFlag());
        assertNotNull(entity.getReadAt());
        verify(notificationMapper).updateById(entity);
    }

    @Test
    void markRead_alreadyRead_isNoOp() {
        NotificationEntity entity = new NotificationEntity();
        entity.setReceiverId(userId);
        entity.setReadFlag(true);
        when(notificationMapper.selectOne(any())).thenReturn(entity);

        service.markRead(UUID.randomUUID());

        verify(notificationMapper, never()).updateById(any(NotificationEntity.class));
    }

    @Test
    void markRead_notOwnedOrMissing_throws() {
        when(notificationMapper.selectOne(any())).thenReturn(null);
        BizException ex = assertThrows(BizException.class, () -> service.markRead(UUID.randomUUID()));
        assertEquals(InfraErrorCode.NOTIFICATION_NOT_FOUND.getCode(), ex.getErrorCode().getCode());
    }

    @Test
    void markAllRead_updatesAllUnreadForCurrentUser() {
        when(notificationMapper.update(eq(null), any())).thenReturn(5);
        int updated = service.markAllRead();
        assertEquals(5, updated);
    }
}
