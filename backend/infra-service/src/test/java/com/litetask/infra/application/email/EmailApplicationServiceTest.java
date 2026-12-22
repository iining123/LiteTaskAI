package com.litetask.infra.application.email;

import com.litetask.infra.application.consumed.ConsumedEventService;
import com.litetask.infra.domain.email.EmailLogEntity;
import com.litetask.infra.domain.email.EmailLogStatus;
import com.litetask.infra.dto.event.PasswordResetEmailPayload;
import com.litetask.infra.infrastructure.mapper.EmailLogMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class EmailApplicationServiceTest {

    @Mock
    private JavaMailSender javaMailSender;
    @Mock
    private EmailLogMapper emailLogMapper;
    @Mock
    private ConsumedEventService consumedEventService;

    private MailProperties mailProperties;
    private EmailApplicationService service;

    @BeforeEach
    void setUp() {
        mailProperties = new MailProperties();
        mailProperties.setFrom("noreply@litetask.local");
        mailProperties.setResetBaseUrl("http://localhost:3000/reset-password?token=");
        service = new EmailApplicationService(javaMailSender, emailLogMapper, consumedEventService, mailProperties);
    }

    @Test
    void consumePasswordReset_success_sendsLogsAndMarksConsumed() {
        UUID eventId = UUID.randomUUID();
        PasswordResetEmailPayload payload = new PasswordResetEmailPayload(
                "adam@example.com", "reset-token", LocalDateTime.now().plusHours(1));

        when(emailLogMapper.insertSendingOnConflictIgnore(any())).thenAnswer(invocation -> {
            EmailLogEntity entity = invocation.getArgument(0);
            assertEquals("SENDING", entity.getStatus());
            return 1;
        });

        service.consumePasswordReset(eventId, payload);

        ArgumentCaptor<SimpleMailMessage> mailCaptor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(javaMailSender).send(mailCaptor.capture());
        assertEquals("noreply@litetask.local", mailCaptor.getValue().getFrom());
        assertEquals("adam@example.com", mailCaptor.getValue().getTo()[0]);
        assertTrue(mailCaptor.getValue().getText().contains("http://localhost:3000/reset-password?token=reset-token"));

        verify(emailLogMapper).insertSendingOnConflictIgnore(any(EmailLogEntity.class));

        ArgumentCaptor<EmailLogEntity> updateCaptor = ArgumentCaptor.forClass(EmailLogEntity.class);
        verify(emailLogMapper).updateStatus(updateCaptor.capture());
        assertEquals("SUCCESS", updateCaptor.getValue().getStatus());
        assertEquals("PASSWORD_RESET", updateCaptor.getValue().getType());
        assertNotNull(updateCaptor.getValue().getSentAt());

        verify(consumedEventService).markConsumed(eq(eventId), eq("infra-email"), eq("email.password.reset"));
    }

    @Test
    void consumePasswordReset_smtpFailure_logsFailedAndRethrows() {
        UUID eventId = UUID.randomUUID();
        PasswordResetEmailPayload payload = new PasswordResetEmailPayload(
                "adam@example.com", "tok", LocalDateTime.now().plusHours(1));
        when(emailLogMapper.insertSendingOnConflictIgnore(any())).thenReturn(1);
        doThrow(new MailSendException("smtp down")).when(javaMailSender).send(any(SimpleMailMessage.class));

        assertThrows(MailSendException.class, () -> service.consumePasswordReset(eventId, payload));

        ArgumentCaptor<EmailLogEntity> updateCaptor = ArgumentCaptor.forClass(EmailLogEntity.class);
        verify(emailLogMapper).updateStatus(updateCaptor.capture());
        assertEquals("FAILED", updateCaptor.getValue().getStatus());
        assertNotNull(updateCaptor.getValue().getErrorMessage());

        verify(consumedEventService, never()).markConsumed(any(), any(), any());
    }

    @Test
    void consumePasswordReset_duplicateLock_alreadySuccess_isNoOp() {
        UUID eventId = UUID.randomUUID();
        PasswordResetEmailPayload payload = new PasswordResetEmailPayload(
                "adam@example.com", "tok", LocalDateTime.now().plusHours(1));

        when(emailLogMapper.insertSendingOnConflictIgnore(any())).thenReturn(0);
        
        EmailLogEntity existing = new EmailLogEntity();
        existing.setStatus(EmailLogStatus.SUCCESS.name());
        when(emailLogMapper.findActiveByEventId(eventId)).thenReturn(existing);

        service.consumePasswordReset(eventId, payload);

        verifyNoInteractions(javaMailSender);
        verify(emailLogMapper, never()).updateStatus(any());
        verify(consumedEventService, never()).markConsumed(any(), any(), any());
    }

    @Test
    void consumePasswordReset_duplicateLock_activeSending_throws() {
        UUID eventId = UUID.randomUUID();
        PasswordResetEmailPayload payload = new PasswordResetEmailPayload(
                "adam@example.com", "tok", LocalDateTime.now().plusHours(1));

        when(emailLogMapper.insertSendingOnConflictIgnore(any())).thenReturn(0);
        
        EmailLogEntity existing = new EmailLogEntity();
        existing.setStatus(EmailLogStatus.SENDING.name());
        existing.setUpdatedAt(LocalDateTime.now().minusMinutes(1)); // Recent
        when(emailLogMapper.findActiveByEventId(eventId)).thenReturn(existing);

        assertThrows(RuntimeException.class, () -> service.consumePasswordReset(eventId, payload));
    }

    @Test
    void consumePasswordReset_duplicateLock_staleSending_claimsAndSends() {
        UUID eventId = UUID.randomUUID();
        PasswordResetEmailPayload payload = new PasswordResetEmailPayload(
                "adam@example.com", "reset-token", LocalDateTime.now().plusHours(1));

        when(emailLogMapper.insertSendingOnConflictIgnore(any())).thenReturn(0);

        EmailLogEntity existing = new EmailLogEntity();
        existing.setId(UUID.randomUUID());
        existing.setStatus(EmailLogStatus.SENDING.name());
        existing.setUpdatedAt(LocalDateTime.now().minusMinutes(10)); // Stale
        when(emailLogMapper.findActiveByEventId(eventId)).thenReturn(existing);
        
        when(emailLogMapper.claimStaleSendingLock(eq(existing.getId()), any(), any())).thenReturn(1);

        service.consumePasswordReset(eventId, payload);

        ArgumentCaptor<SimpleMailMessage> mailCaptor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(javaMailSender).send(mailCaptor.capture());
        
        ArgumentCaptor<EmailLogEntity> updateCaptor = ArgumentCaptor.forClass(EmailLogEntity.class);
        verify(emailLogMapper).updateStatus(updateCaptor.capture());
        assertEquals("SUCCESS", updateCaptor.getValue().getStatus());
        assertEquals(existing.getId(), updateCaptor.getValue().getId()); // Ensures we reused the ID
    }

    @Test
    void consumePasswordReset_duplicateEventId_isNoOp() {
        UUID eventId = UUID.randomUUID();
        when(consumedEventService.alreadyConsumed(eq(eventId), eq("infra-email"))).thenReturn(true);
        PasswordResetEmailPayload payload = new PasswordResetEmailPayload(
                "adam@example.com", "tok", LocalDateTime.now().plusHours(1));

        service.consumePasswordReset(eventId, payload);

        verifyNoInteractions(javaMailSender);
        verify(emailLogMapper, never()).insertSendingOnConflictIgnore(any());
        verify(emailLogMapper, never()).updateStatus(any());
        verify(consumedEventService, never()).markConsumed(any(), any(), any());
    }
}
