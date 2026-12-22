package com.litetask.common.mq.config;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.support.converter.AbstractJavaTypeMapper;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the {@code __TypeId__}-stripping behaviour of common-mq's shared
 * {@link Jackson2JsonMessageConverter}. The regression it locks in: identity-service publishing a
 * typed {@code EventEnvelope<PasswordResetPayload>} wrote
 * {@code __TypeId__ = com.litetask.common.mq.EventEnvelope}, and infra-service's listener container
 * rejected it with {@code "not in the trusted packages"} <em>before</em> the {@code (Message)}
 * handler could parse the body manually — so the password-reset email never reached MailHog and the
 * message dead-lettered.
 *
 * <p>The fix is publisher-side: outbound messages no longer carry {@code __TypeId__}/{@code
 * __ContentTypeId__}/{@code __KeyTypeId__}, so consumers never see them and the trusted-packages
 * check is never tripped. (Consumer-side INFERRED precedence is a belt — when the listener adapter
 * sets the method-parameter inferred type, the type-header is ignored anyway — but the suspenders
 * here are simply: don't advertise the type in the first place.)
 *
 * <p>This test deliberately uses a plain {@link Map} payload — common-mq's pom does not pull in
 * {@code jackson-datatype-jsr310}, so a domain class with {@link java.time.LocalDateTime} would
 * fail to serialise in the converter's bundled
 * {@link org.springframework.amqp.support.converter.JacksonUtils#enhancedObjectMapper}. In every
 * service that publishes envelopes (identity, core, ai) Spring Boot puts jsr310 on the classpath so
 * the production path is fine; here we only need to assert header behaviour.
 */
class RabbitConfigTypeIdTest {

    private final Jackson2JsonMessageConverter converter = new RabbitConfig().messageConverter();

    @Test
    void outboundMapPayload_doesNotCarryTypeIdHeaders() {
        Map<String, Object> payload = Map.of("hello", "world");

        Message message = converter.toMessage(payload, new MessageProperties());

        Map<String, Object> headers = message.getMessageProperties().getHeaders();
        assertNull(headers.get(AbstractJavaTypeMapper.DEFAULT_CLASSID_FIELD_NAME),
                "__TypeId__ must not be advertised — receivers shouldn't be bound to publisher's class path");
        assertNull(headers.get(AbstractJavaTypeMapper.DEFAULT_CONTENT_CLASSID_FIELD_NAME));
        assertNull(headers.get(AbstractJavaTypeMapper.DEFAULT_KEY_CLASSID_FIELD_NAME));
        assertNotNull(message.getBody());
        assertTrue(message.getBody().length > 0);
    }

    @Test
    void outboundEnvelopeShapedMap_doesNotCarryTypeIdHeaders() {
        // Simulates what identity-service's AuthEventPublisher serialises: an envelope-shaped object
        // graph (eventType + payload). Before the fix this carried __TypeId__ = EventEnvelope and
        // crashed the infra listener; after the fix, none of the *TypeId* family is set.
        Map<String, Object> envelopeShaped = new LinkedHashMap<>();
        envelopeShaped.put("eventType", "email.password.reset");
        envelopeShaped.put("payload", Map.of("email", "user@example.com", "token", "abc"));

        Message message = converter.toMessage(envelopeShaped, new MessageProperties());

        Map<String, Object> headers = message.getMessageProperties().getHeaders();
        assertFalse(headers.containsKey(AbstractJavaTypeMapper.DEFAULT_CLASSID_FIELD_NAME));
        assertFalse(headers.containsKey(AbstractJavaTypeMapper.DEFAULT_CONTENT_CLASSID_FIELD_NAME));
        assertFalse(headers.containsKey(AbstractJavaTypeMapper.DEFAULT_KEY_CLASSID_FIELD_NAME));
    }
}
