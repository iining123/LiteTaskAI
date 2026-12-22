package com.litetask.common.mq.config;

import com.fasterxml.jackson.databind.JavaType;
import org.slf4j.MDC;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.DefaultJackson2JavaTypeMapper;
import org.springframework.amqp.support.converter.Jackson2JavaTypeMapper;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.litetask.common.mq.support.MqMdcHelper;

/**
 * Shared RabbitMQ infrastructure beans for all services.
 *
 * <p>Provides the single {@link Jackson2JsonMessageConverter} used on both the
 * publishing and consuming side, the shared {@link MqMdcAdvice} bean, a
 * {@link RabbitTemplate} that copies the current MDC values into outgoing message
 * headers, and a {@link SimpleRabbitListenerContainerFactory} that installs the MDC
 * advice on every container it creates. Per-service {@code ContainerCustomizer}s must
 * compose with that advice via {@link MqContainerAdvice} rather than replace it.
 */
@Configuration
public class RabbitConfig {

    /**
     * Single shared {@link Jackson2JsonMessageConverter} for both publishing and consuming.
     *
     * <p>Outbound messages do <em>not</em> get {@code __TypeId__}/{@code __ContentTypeId__}/{@code
     * __KeyTypeId__} headers — the {@link NoTypeIdMapper} overrides {@code fromJavaType}/{@code
     * fromClass} to no-op. This prevents the cross-service crash where a typed publisher (e.g.
     * identity-service publishing {@code EventEnvelope<PasswordResetPayload>}) writes
     * {@code __TypeId__ = com.litetask.common.mq.EventEnvelope} and the consumer rejects it with
     * {@code "is not in the trusted packages"} before its {@code @RabbitListener(Message)} handler
     * even runs.
     *
     * <p>Inbound: type precedence is {@link Jackson2JavaTypeMapper.TypePrecedence#INFERRED} so the
     * consumer infers the target type from the listener's method parameter (or, for
     * {@code (Message)} listeners, hands the raw body through and lets the listener parse it). The
     * {@code com.litetask.*} trusted package only matters for any pre-existing messages still on the
     * broker that carry the old {@code __TypeId__} header.
     */
    @Bean
    public Jackson2JsonMessageConverter messageConverter() {
        Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter();
        NoTypeIdMapper typeMapper = new NoTypeIdMapper();
        typeMapper.setTypePrecedence(Jackson2JavaTypeMapper.TypePrecedence.INFERRED);
        typeMapper.addTrustedPackages("com.litetask.*", "java.util", "java.lang");
        converter.setJavaTypeMapper(typeMapper);
        return converter;
    }

    /**
     * Shared MDC advice. Exposed as a bean so per-service {@code ContainerCustomizer}s that install a
     * retry advice can combine the two via {@link MqContainerAdvice#applyMdcAndRetry} instead of
     * replacing this one with a bare {@code container.setAdviceChain(retry)} — the latter silently
     * dropped the MDC interceptor and left listeners running with a null {@code userId}/{@code traceId}.
     */
    @Bean
    public MqMdcAdvice mqMdcAdvice() {
        return new MqMdcAdvice();
    }

    /**
     * Rabbit template using the shared converter. A before-publish post-processor
     * copies the current MDC {@code traceId}/{@code userId}/{@code eventId} into the
     * outgoing message headers (see {@link MqMdcHelper#HEADER_TRACE_ID}) so a consumer
     * that takes only the raw {@link Message} can still trace the event.
     */
    @Bean
    @ConditionalOnBean(ConnectionFactory.class)
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(messageConverter());
        template.setBeforePublishPostProcessors((MessagePostProcessor) message -> {
            if (MDC.get("traceId") != null) {
                message.getMessageProperties().setHeader(MqMdcHelper.HEADER_TRACE_ID, MDC.get("traceId"));
            }
            if (MDC.get("userId") != null) {
                message.getMessageProperties().setHeader(MqMdcHelper.HEADER_USER_ID, MDC.get("userId"));
            }
            if (MDC.get("eventId") != null) {
                message.getMessageProperties().setHeader(MqMdcHelper.HEADER_EVENT_ID, MDC.get("eventId"));
            }
            return message;
        });
        return template;
    }

    /**
     * Shared listener-container factory. Copies the shared {@link MqMdcAdvice} onto
     * every container it creates; per-service {@code ContainerCustomizer}s must
     * compose with it via {@link MqContainerAdvice#applyMdcAndRetry} instead of
     * replacing the chain.
     */
    @Bean
    @ConditionalOnBean(ConnectionFactory.class)
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(ConnectionFactory connectionFactory,
                                                                               MqMdcAdvice mqMdcAdvice) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setMessageConverter(messageConverter());
        // Factory copies this chain onto every container it creates (applyCommonOverrides), then runs
        // the per-service ContainerCustomizer. Those customizers must compose with this advice, not
        // replace it — see MqContainerAdvice.applyMdcAndRetry.
        factory.setAdviceChain(mqMdcAdvice);
        return factory;
    }

    /**
     * {@link DefaultJackson2JavaTypeMapper} that suppresses outbound {@code __TypeId__}/{@code
     * __ContentTypeId__}/{@code __KeyTypeId__} headers. The body still serializes to JSON; only the
     * sender-class metadata is dropped, so the receiver isn't bound to know our publisher's class
     * path.
     */
    static final class NoTypeIdMapper extends DefaultJackson2JavaTypeMapper {
        @Override
        public void fromJavaType(JavaType javaType, MessageProperties properties) {
            // intentionally no-op — do not advertise our class to the receiver
        }

        @Override
        public void fromClass(Class<?> clazz, MessageProperties properties) {
            // intentionally no-op
        }
    }
}
