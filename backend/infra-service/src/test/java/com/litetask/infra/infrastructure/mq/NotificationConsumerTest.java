package com.litetask.infra.infrastructure.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.litetask.common.mq.EventEnvelope;
import com.litetask.infra.application.notification.NotificationApplicationService;
import com.litetask.infra.dto.event.CommentNotificationPayload;
import com.litetask.infra.dto.event.IssueNotificationPayload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.core.Message;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class NotificationConsumerTest {

    @Mock
    private NotificationApplicationService notificationApplicationService;

    private final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private NotificationConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new NotificationConsumer(objectMapper, notificationApplicationService);
    }

    @Test
    void handle_issueAssigned_dispatchesParsedPayload() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        IssueNotificationPayload payload = new IssueNotificationPayload(
                issueId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Fix login", "HIGH", UUID.randomUUID(), null, UUID.randomUUID(),
                List.of(UUID.randomUUID()), List.of());
        byte[] body = objectMapper.writeValueAsBytes(
                new EventEnvelope<>(eventId, "notification.issue.assigned", LocalDateTime.now(), payload));

        consumer.handle(new Message(body));

        verify(notificationApplicationService).consumeIssueAssigned(eq(eventId),
                argThat(p -> p != null && issueId.equals(p.issueId())));
    }

    @Test
    void handle_commentMentioned_dispatches() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID commentId = UUID.randomUUID();
        CommentNotificationPayload payload = new CommentNotificationPayload(
                commentId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), "hey", List.of(UUID.randomUUID()));
        byte[] body = objectMapper.writeValueAsBytes(
                new EventEnvelope<>(eventId, "notification.comment.mentioned", LocalDateTime.now(), payload));

        consumer.handle(new Message(body));

        verify(notificationApplicationService).consumeCommentMentioned(eq(eventId),
                argThat(p -> p != null && commentId.equals(p.commentId())));
    }

    @Test
    void handle_unsupportedEventType_isIgnoredWithoutThrowing() throws Exception {
        byte[] body = objectMapper.writeValueAsBytes(
                new EventEnvelope<>(UUID.randomUUID(), "notification.unknown", LocalDateTime.now(),
                        objectMapper.createObjectNode().put("x", 1)));

        consumer.handle(new Message(body));

        verifyNoInteractions(notificationApplicationService);
    }

    @Test
    void handle_malformedBody_throwsForRetryDlq() {
        assertThrows(NotificationConsumer.AmqpConsumeException.class,
                () -> consumer.handle(new Message("{not json".getBytes())));
        verifyNoInteractions(notificationApplicationService);
    }
}
