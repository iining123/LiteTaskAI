package com.litetask.ai.controller;

import com.litetask.ai.AiApplication;
import com.litetask.ai.application.AiPermissionService;
import com.litetask.ai.infrastructure.client.AiCoreClient;
import com.litetask.ai.infrastructure.filter.UserContextFilter;
import com.litetask.ai.infrastructure.mapper.AiConversationMapper;
import com.litetask.ai.infrastructure.mapper.AiMessageMapper;
import com.litetask.ai.infrastructure.mapper.AiUsageLogMapper;
import com.litetask.ai.testsupport.RagTestSupport;
import com.litetask.ai.testsupport.StubChatModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Captures the real bytes emitted by {@code POST /api/v1/ai/assist/stream} so we can
 * assert event order ({@code metadata} → {@code delta...} → {@code done}) and the
 * exact JSON payload of each event. Uses a full Spring context with a {@link StubChatModel}
 * pinned via {@code @Primary} so no real provider is contacted.
 * <p>
 * The async-dispatch dance is required because {@link org.springframework.web.servlet.mvc.method.annotation.SseEmitter}
 * goes through Spring's async request lifecycle: the initial POST returns immediately and
 * the SSE bytes are flushed only after the emitter completes.
 */
@SpringBootTest(
        classes = AiApplication.class,
        properties = {
                "spring.autoconfigure.exclude=" +
                        "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration," +
                        "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration," +
                        "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration," +
                        "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration," +
                        "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration," +
                        "com.litetask.common.redis.config.CommonRedisAutoConfiguration," +
                        "com.litetask.common.file.config.CommonFileAutoConfiguration," +
                        "org.springframework.ai.vectorstore.pgvector.autoconfigure.PgVectorStoreAutoConfiguration",
                // Tighter timeout so the timeout test does not stall.
                "litetask.ai.sse.timeout=10s"
        }
)
@Import({AiAssistStreamControllerSseTest.TestBeans.class, RagTestSupport.class})
class AiAssistStreamControllerSseTest {

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private UserContextFilter userContextFilter;

    private MockMvc mockMvc;

    @Autowired
    private StubChatModel stubChatModel;

    @MockBean
    private AiConversationMapper aiConversationMapper;
    @MockBean
    private AiMessageMapper aiMessageMapper;
    @MockBean
    private AiUsageLogMapper aiUsageLogMapper;
    @MockBean
    private StringRedisTemplate stringRedisTemplate;
    @MockBean
    private AiCoreClient aiCoreClient;
    @MockBean
    private AiPermissionService aiPermissionService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // Stub state is shared across tests via the Spring singleton; reset every time.
        stubChatModel.resetStreamState();

        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                // webAppContextSetup does not auto-pick up @Component Filter beans; we wire
                // the user-context filter explicitly so the X-User-Id header lands in
                // UserContextHolder and prepareStream resolves the caller correctly.
                .addFilters(userContextFilter)
                .build();

        // Quota Redis: every increment returns 1 (under cap), every Lua script returns 1
        // (under cap). The exact return is irrelevant - we only need quota acquire to pass.
        ValueOperations<String, String> ops = org.mockito.Mockito.mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(ops);
        when(ops.increment(any())).thenReturn(1L);
        when(stringRedisTemplate.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                any(java.util.List.class), any(), any())).thenReturn(1L);
        when(stringRedisTemplate.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                any(java.util.List.class))).thenReturn(0L);

        // Mappers are no-op (we don't care about their return values for the SSE byte test).
        when(aiConversationMapper.insert(any(com.litetask.ai.domain.AiConversationEntity.class))).thenReturn(1);
        when(aiMessageMapper.insert(any(com.litetask.ai.domain.AiMessageEntity.class))).thenReturn(1);
        when(aiUsageLogMapper.insert(any(com.litetask.ai.domain.AiUsageLogEntity.class))).thenReturn(1);

        // Permission service: every check passes. The default mock would already return null
        // for void methods so this is just for clarity.
        doNothing().when(aiPermissionService).requireProjectAccess(any());
        when(aiPermissionService.requireCurrentUser()).thenReturn(UUID.randomUUID());
    }

    @Test
    void streamEmitsMetadataDeltaDoneInOrderWithExpectedPayload() throws Exception {
        stubChatModel.streamChunks("Hello", " world", "!");

        MvcResult mvcResult = mockMvc.perform(post("/api/v1/ai/assist/stream")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"hello\"}"))
                .andReturn();

        // If async didn't start, the controller threw synchronously and the body holds the
        // error envelope. Surface the body in the assertion to make diagnosis trivial.
        if (mvcResult.getRequest().getAsyncContext() == null) {
            throw new AssertionError("async not started; status=" + mvcResult.getResponse().getStatus()
                    + " body=" + mvcResult.getResponse().getContentAsString());
        }

        // Wait for the emitter's async work to finish, then dispatch and capture bytes.
        mockMvc.perform(asyncDispatch(mvcResult))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM));

        String body = mvcResult.getResponse().getContentAsString();
        // Events are written by SseEmitter as `event:NAME\ndata:PAYLOAD\n\n` blocks.
        assertThat(body).contains("event:metadata");
        assertThat(body).contains("event:delta");
        assertThat(body).contains("event:done");
        // metadata MUST precede the first delta, and done MUST come last.
        int idxMetadata = body.indexOf("event:metadata");
        int idxFirstDelta = body.indexOf("event:delta");
        int idxDone = body.indexOf("event:done");
        assertThat(idxMetadata).isGreaterThanOrEqualTo(0);
        assertThat(idxFirstDelta).isGreaterThan(idxMetadata);
        assertThat(idxDone).isGreaterThan(idxFirstDelta);
        // Exactly three delta events from streamChunks("Hello", " world", "!").
        long deltaCount = body.lines().filter(l -> l.equals("event:delta")).count();
        assertThat(deltaCount).isEqualTo(3L);
        // Each delta payload must carry a `text` field; "Hello" / " world" / "!" must appear.
        assertThat(body).contains("\"text\":\"Hello\"");
        assertThat(body).contains("\"text\":\" world\"");
        assertThat(body).contains("\"text\":\"!\"");
        // done payload includes finishReason and totalChars (Hello + " world" + "!" = 12).
        assertThat(body).contains("\"finishReason\":\"stop\"");
        assertThat(body).contains("\"totalChars\":12");
        assertThat(body).contains("\"deltaCount\":3");
    }

    @Test
    void streamEmitsErrorEventOnUpstreamFailureAndDoesNotEmitDone() throws Exception {
        stubChatModel.streamError(new RuntimeException("provider down"));

        MvcResult mvcResult = mockMvc.perform(post("/api/v1/ai/assist/stream")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"hello\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(mvcResult))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM));

        String body = mvcResult.getResponse().getContentAsString();
        assertThat(body).contains("event:metadata");
        assertThat(body).contains("event:error");
        assertThat(body).doesNotContain("event:done");
        assertThat(body).contains("\"errorCode\":\"AI_PROVIDER_FAILURE\"");
    }

    /**
     * Provides a stub ChatModel for the SSE pipeline. Marked @Primary so it overrides
     * the OpenAI auto-configured bean. The chat client + chat client builder are still
     * built by AiChatClientConfig but on top of this stub.
     */
    @TestConfiguration
    static class TestBeans {
        @Bean
        @Primary
        public ChatModel chatModel() {
            return new StubChatModel();
        }

        // Expose the typed StubChatModel so tests can configure chunks / errors per-test.
        @Bean
        public StubChatModel stubChatModel(ChatModel chatModel) {
            return (StubChatModel) chatModel;
        }
    }
}
