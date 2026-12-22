package com.litetask.ai.infrastructure.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

class AiInvocationLoggerTest {

    @Test
    void failureLogContainsRequiredMetadataAndRedactsSecrets() {
        Logger logger = (Logger) LoggerFactory.getLogger("AI_INVOCATION");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            new AiInvocationLogger().logFailure(AiInvocationEvent.builder()
                            .operation("ISSUES_GENERATE")
                            .provider("openai-compatible")
                            .model("minimax-m3")
                            .latencyMs(42)
                            .jsonParseStatus("failure")
                            .promptDigest("len=100,hash=abc")
                            .build(),
                    "AI_OUTPUT_PARSE_FAILURE",
                    "Authorization: Bearer secret-token api-key=secret-value");

            String message = appender.list.getFirst().getFormattedMessage();
            assertThat(message)
                    .contains("provider=openai-compatible")
                    .contains("model=minimax-m3")
                    .contains("latencyMs=42")
                    .contains("success=false")
                    .contains("jsonParseStatus=failure")
                    .contains("errorMessageSummary=")
                    .doesNotContain("secret-token")
                    .doesNotContain("secret-value");
        } finally {
            logger.detachAppender(appender);
        }
    }
}
