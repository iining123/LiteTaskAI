package com.litetask.infra.infrastructure.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.infra.application.email.EmailApplicationService;
import com.litetask.infra.dto.event.PasswordResetEmailPayload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class EmailConsumerTest {

    @Mock
    private EmailApplicationService emailApplicationService;

    private final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private EmailConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new EmailConsumer(objectMapper, emailApplicationService);
    }

    @Test
    void handle_passwordReset_dispatchesParsedPayload() throws Exception {
        UUID eventId = UUID.randomUUID();
        PasswordResetEmailPayload payload = new PasswordResetEmailPayload(
                "adam@example.com", "reset-token", LocalDateTime.now().plusHours(1));
        byte[] body = objectMapper.writeValueAsBytes(
                new EventEnvelope<>(eventId, "email.password.reset", LocalDateTime.now(), payload));

        consumer.handle(new Message(body));

        verify(emailApplicationService).consumePasswordReset(eq(eventId),
                argThat(p -> p != null && "adam@example.com".equals(p.email()) && "reset-token".equals(p.token())));
    }

    @Test
    void handle_unsupportedEventType_isIgnored() throws Exception {
        byte[] body = objectMapper.writeValueAsBytes(
                new EventEnvelope<>(UUID.randomUUID(), "email.unknown", LocalDateTime.now(),
                        objectMapper.createObjectNode().put("x", 1)));

        consumer.handle(new Message(body));

        verifyNoInteractions(emailApplicationService);
    }

    @Test
    void handle_malformedBody_throwsForRetryDlq() {
        assertThrows(NotificationConsumer.AmqpConsumeException.class,
                () -> consumer.handle(new Message("not json".getBytes())));
    }
}
