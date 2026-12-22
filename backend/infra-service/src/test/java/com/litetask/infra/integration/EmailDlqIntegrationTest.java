package com.litetask.infra.integration;

import com.litetask.common.mq.MqConstants;
import com.litetask.infra.config.RabbitMQConfig;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.ChannelCallback;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves the retry → DLQ path against a real RabbitMQ broker: a message the {@code EmailConsumer}
 * cannot parse is retried (3 attempts) and then routed to {@code infra.email.dlq} by the queue's
 * dead-letter exchange. Requires Docker (skipped otherwise).
 */
class EmailDlqIntegrationTest extends InfraIntegrationTestBase {

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Test
    void poisonMessage_reachesDlqAfterRetries() throws InterruptedException {
        // Publish a body the EmailConsumer cannot deserialize into an EventEnvelope.
        rabbitTemplate.convertAndSend(
                MqConstants.EMAIL_EXCHANGE,
                MqConstants.PASSWORD_RESET_ROUTING_KEY,
                "this is not json");

        // The retry policy (3 attempts, ~1s + 2s backoff) rejects the message on exhaustion; the
        // queue's x-dead-letter-exchange routes it to the DLQ. Poll the DLQ depth for up to 30s.
        long deadline = System.currentTimeMillis() + 30_000L;
        long dlqDepth = 0;
        while (System.currentTimeMillis() < deadline) {
            Long depth = rabbitTemplate.execute((ChannelCallback<Long>)
                    ch -> ch.messageCount(RabbitMQConfig.EMAIL_DLQ));
            if (depth != null && depth > 0) {
                dlqDepth = depth;
                break;
            }
            Thread.sleep(500);
        }
        assertTrue(dlqDepth > 0, "poison email message should reach the DLQ after retries");
    }
}

