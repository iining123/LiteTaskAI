package com.litetask.infra.application.consumed;

import com.litetask.infra.domain.consumed.ConsumedEventEntity;
import com.litetask.infra.infrastructure.mapper.ConsumedEventMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ConsumedEventServiceTest {

    @Mock
    private ConsumedEventMapper consumedEventMapper;

    @InjectMocks
    private ConsumedEventService service;

    @Test
    void alreadyConsumed_true_whenCountPositive() {
        when(consumedEventMapper.selectCount(any())).thenReturn(2L);
        assertTrue(service.alreadyConsumed(UUID.randomUUID(), "infra-notification"));
    }

    @Test
    void alreadyConsumed_false_whenZero() {
        when(consumedEventMapper.selectCount(any())).thenReturn(0L);
        assertFalse(service.alreadyConsumed(UUID.randomUUID(), "infra-notification"));
    }

    @Test
    void alreadyConsumed_nullArgs_returnsFalseWithoutQuery() {
        assertFalse(service.alreadyConsumed(null, "infra-notification"));
        verifyNoInteractions(consumedEventMapper);
    }

    @Test
    void markConsumed_insertsEntityWithEventType() {
        UUID eventId = UUID.randomUUID();
        service.markConsumed(eventId, "infra-email", "email.password.reset");

        ArgumentCaptor<ConsumedEventEntity> captor = ArgumentCaptor.forClass(ConsumedEventEntity.class);
        verify(consumedEventMapper).insertIgnore(captor.capture());
        ConsumedEventEntity saved = captor.getValue();
        assertEquals(eventId, saved.getEventId());
        assertEquals("infra-email", saved.getConsumerName());
        assertEquals("email.password.reset", saved.getEventType());
        assertNotNull(saved.getConsumedAt());
    }

    @Test
    void claim_trueWhenInsertWins() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventMapper.insertIgnore(any())).thenReturn(1);
        assertTrue(service.claim(eventId, "infra-notification", "notification.issue.assigned"));
    }

    @Test
    void claim_falseWhenInsertNoOps_onConcurrentDuplicate() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventMapper.insertIgnore(any())).thenReturn(0);
        assertFalse(service.claim(eventId, "infra-notification", "notification.issue.assigned"));
    }

    @Test
    void claim_falseForNullArgs_withoutHittingDb() {
        assertFalse(service.claim(null, "infra-notification", "x"));
        verifyNoInteractions(consumedEventMapper);
    }

    @Test
    void markProcessed_commonMqContract_defaultsEventType() {
        service.markProcessed(UUID.randomUUID(), "infra-notification");
        ArgumentCaptor<ConsumedEventEntity> captor = ArgumentCaptor.forClass(ConsumedEventEntity.class);
        verify(consumedEventMapper).insertIgnore(captor.capture());
        assertEquals("UNKNOWN", captor.getValue().getEventType());
    }
}
