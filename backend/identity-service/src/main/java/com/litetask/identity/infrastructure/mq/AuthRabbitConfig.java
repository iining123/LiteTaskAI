package com.litetask.identity.infrastructure.mq;

import com.litetask.common.mq.MqConstants;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Declares the RabbitMQ topology identity-service uses to publish auth events.
 *
 * <p>Defines the durable email {@link TopicExchange}, the queue that receives email events, and their
 * binding. Exchange, queue, and routing-key names come from {@link MqConstants} so consumers in other
 * services share the same topology. identity-service declares the queue itself so password-reset events
 * published before the consumer has ever started are buffered rather than dropped.
 */
@Configuration
public class AuthRabbitConfig {
    public static final String EMAIL_EXCHANGE = MqConstants.EMAIL_EXCHANGE;
    public static final String PASSWORD_RESET_ROUTING_KEY = MqConstants.PASSWORD_RESET_ROUTING_KEY;

    /**
     * Declares the durable, non-auto-delete email {@link TopicExchange}.
     *
     * @return the topic exchange all email-related events are published to
     */
    @Bean
    public TopicExchange emailExchange() {
        return new TopicExchange(EMAIL_EXCHANGE, true, false);
    }

    /**
     * Declares {@link MqConstants#EMAIL_QUEUE} and binds it to {@link #emailExchange()} with
     * {@link MqConstants#EMAIL_BINDING_PATTERN}. The consumer (infra-service) declares the same
     * queue + binding; RabbitMQ merges identical declarations. identity declares it too so that a
     * password-reset event published before infra-service has ever started is routed into the
     * queue instead of being silently dropped by the topic exchange. The DLX arguments must match
     * infra-service's declaration exactly.
     */
    @Bean
    public Queue emailQueue() {
        return QueueBuilder.durable(MqConstants.EMAIL_QUEUE)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", "infra.email.dlq")
                .build();
    }

    @Bean
    public Binding emailBinding() {
        return BindingBuilder.bind(emailQueue())
                .to(emailExchange())
                .with(MqConstants.EMAIL_BINDING_PATTERN);
    }
}

