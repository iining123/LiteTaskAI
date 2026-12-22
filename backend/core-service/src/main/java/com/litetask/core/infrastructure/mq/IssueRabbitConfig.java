package com.litetask.core.infrastructure.mq;

import com.litetask.common.mq.MqConstants;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Declares the shared {@link TopicExchange} beans that core-service's RabbitMQ integration publishes
 * to and consumes from: work events, notifications, RAG indexing, export jobs, and file/attachment
 * events. All are declared durable and non-auto-delete so they survive broker restarts; several are
 * also declared by other services under the same name, and RabbitMQ dedupes the identical
 * declarations. The work/notification/rag exchange names are defined here, while the export and file
 * exchanges reference {@link MqConstants} to stay in sync with the constants the routing keys and
 * queue names are built from.
 */
@Configuration
public class IssueRabbitConfig {
    public static final String WORK_EVENT_EXCHANGE = "work.event.exchange";
    public static final String NOTIFICATION_EXCHANGE = "notification.exchange";
    public static final String RAG_EXCHANGE = "rag.exchange";
    public static final String EXPORT_EXCHANGE = MqConstants.EXPORT_EXCHANGE;
    public static final String FILE_EXCHANGE = MqConstants.FILE_EXCHANGE;

    /**
     * Durable, non-auto-delete topic exchange for work-event outbox messages — the default
     * destination in {@link com.litetask.core.application.outbox.OutboxEventPublisher} for event
     * types not mapped to a more specific exchange.
     */
    @Bean
    public TopicExchange workEventExchange() {
        return new TopicExchange(WORK_EVENT_EXCHANGE, true, false);
    }

    /**
     * Durable, non-auto-delete topic exchange for notification outbox events ({@code notification.*}
     * event types published via {@link com.litetask.core.application.outbox.OutboxEventPublisher}).
     */
    @Bean
    public TopicExchange notificationExchange() {
        return new TopicExchange(NOTIFICATION_EXCHANGE, true, false);
    }

    /**
     * Durable, non-auto-delete topic exchange for RAG indexing outbox events ({@code rag.*} event
     * types published via {@link com.litetask.core.application.outbox.OutboxEventPublisher}).
     */
    @Bean
    public TopicExchange ragExchange() {
        return new TopicExchange(RAG_EXCHANGE, true, false);
    }

    /** Export exchange — core publishes completion/failure here, infra publishes requests here. */
    @Bean
    public TopicExchange exportExchange() {
        return new TopicExchange(EXPORT_EXCHANGE, true, false);
    }

    /** File exchange — infra publishes file.issue_attachment.* here, core consumes to update counts. */
    @Bean
    public TopicExchange fileExchange() {
        return new TopicExchange(FILE_EXCHANGE, true, false);
    }
}

