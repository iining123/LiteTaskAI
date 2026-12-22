package com.litetask.ai.config;

import com.litetask.common.ai.ModelProperties;
import com.litetask.ai.rag.RagProperties;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * Wires Spring AI primitives that ai-service exposes to the rest of the codebase:
 *
 * <ul>
 *   <li>{@link ChatClient.Builder}: lets feature modules customize advisors, options or system
 *       prompts on a per-call basis without sharing a single mutable {@link ChatClient}.</li>
 *   <li>{@link ChatClient}: the primary, shared client used by {@code ChatInvocationService}
 *       for the basic chat / generate / breakdown / summarize / weekly-report endpoints.</li>
 * </ul>
 *
 * The underlying {@link ChatModel} is provided by Spring AI starters
 * (OpenAI / Ollama). In tests we replace the {@code ChatModel} bean directly so all of these
 * derived beans automatically point at the stub.
 */
@Configuration
@EnableConfigurationProperties({AiProviderProperties.class, SseStreamProperties.class, RagProperties.class})
public class AiChatClientConfig {

    /**
     * A {@link ChatClient.Builder} pre-loaded with the default chat options derived from
     * {@link ModelProperties#getMaxOutputTokens()}. Feature modules call {@code .build()}
     * to materialize their own client with extra advisors / options.
     */
    @Bean
    public ChatClient.Builder chatClientBuilder(ChatModel chatModel, ModelProperties modelProperties) {
        ChatOptions defaults = ChatOptions.builder()
                .maxTokens(modelProperties.getMaxOutputTokens())
                .build();
        return ChatClient.builder(chatModel).defaultOptions(defaults);
    }

    /**
     * The primary shared {@link ChatClient}. Marked {@link Primary} so injection sites that
     * just type {@code ChatClient} (e.g. {@code ChatInvocationService}) continue to work.
     */
    @Bean
    @Primary
    public ChatClient chatClient(ChatClient.Builder builder) {
        return builder.build();
    }
}
