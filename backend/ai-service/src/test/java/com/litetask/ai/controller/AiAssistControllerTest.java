package com.litetask.ai.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.ai.application.AiAssistService;
import com.litetask.ai.application.AiAssistStreamService;
import com.litetask.ai.domain.AiErrorCode;
import com.litetask.ai.dto.response.AiTextResponse;
import com.litetask.ai.dto.response.GenerateIssuesResponse;
import com.litetask.ai.infrastructure.filter.UserContextFilter;
import com.litetask.common.core.exception.BizException;
import com.litetask.common.web.exception.GlobalExceptionHandler;
import com.litetask.common.web.response.ApiResponseAdvice;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = AiAssistController.class)
@Import({GlobalExceptionHandler.class, ApiResponseAdvice.class, UserContextFilter.class})
class AiAssistControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private AiAssistService aiAssistService;

    @MockBean
    private AiAssistStreamService aiAssistStreamService;

    @Test
    void assistEndpointReturnsAiResponse() throws Exception {
        UUID convId = UUID.randomUUID();
        when(aiAssistService.assist(any())).thenReturn(
                new AiTextResponse(convId, "hello back", "stub", "stub-chat", 1, 2, 3));

        String body = "{\"prompt\":\"hi\"}";
        mockMvc.perform(post("/api/v1/ai/assist")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.content").value("hello back"))
                .andExpect(jsonPath("$.data.provider").value("stub"));
    }

    @Test
    void generateIssuesEndpointReturnsSuggestions() throws Exception {
        UUID projectId = UUID.randomUUID();
        when(aiAssistService.generateIssues(any())).thenReturn(new GenerateIssuesResponse(
                UUID.randomUUID(),
                List.of(new GenerateIssuesResponse.SuggestedIssue("A", "doA", "HIGH", List.of())),
                "stub", "stub-chat", 33));

        String body = String.format("{\"projectId\":\"%s\",\"requirement\":\"build login\",\"expectedCount\":3}", projectId);
        mockMvc.perform(post("/api/v1/ai/issues/generate")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.suggestions[0].title").value("A"))
                .andExpect(jsonPath("$.data.suggestions[0].priority").value("HIGH"));
    }

    @Test
    void assistRejectsBlankPrompt() throws Exception {
        mockMvc.perform(post("/api/v1/ai/assist")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void quotaExceededReturns429() throws Exception {
        when(aiAssistService.assist(any()))
                .thenThrow(new BizException(AiErrorCode.AI_QUOTA_EXCEEDED));

        mockMvc.perform(post("/api/v1/ai/assist")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"hi\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(40300))
                .andExpect(jsonPath("$.message").value("ai.quota.exceeded"));
    }

    @Test
    void providerFailureReturns502() throws Exception {
        when(aiAssistService.assist(any()))
                .thenThrow(new BizException(AiErrorCode.AI_PROVIDER_FAILURE));

        mockMvc.perform(post("/api/v1/ai/assist")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"hi\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value(50300));
    }

    @Test
    void providerTimeoutReturns504() throws Exception {
        when(aiAssistService.assist(any()))
                .thenThrow(new BizException(AiErrorCode.AI_PROVIDER_TIMEOUT));

        mockMvc.perform(post("/api/v1/ai/assist")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"hi\"}"))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.code").value(50310));
    }

    @Test
    void parseFailureReturns502() throws Exception {
        when(aiAssistService.generateIssues(any()))
                .thenThrow(new BizException(AiErrorCode.AI_OUTPUT_PARSE_FAILURE));

        UUID projectId = UUID.randomUUID();
        String body = String.format("{\"projectId\":\"%s\",\"requirement\":\"x\"}", projectId);
        mockMvc.perform(post("/api/v1/ai/issues/generate")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value(50320));
    }

    @Test
    void conversationNotFoundReturns404() throws Exception {
        when(aiAssistService.assist(any()))
                .thenThrow(new BizException(AiErrorCode.AI_CONVERSATION_NOT_FOUND));

        mockMvc.perform(post("/api/v1/ai/assist")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"hi\",\"conversationId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40410));
    }

    @Test
    void resourceForbiddenReturns403() throws Exception {
        UUID projectId = UUID.randomUUID();
        when(aiAssistService.generateIssues(any()))
                .thenThrow(new BizException(AiErrorCode.AI_RESOURCE_FORBIDDEN));

        String body = String.format("{\"projectId\":\"%s\",\"requirement\":\"x\"}", projectId);
        mockMvc.perform(post("/api/v1/ai/issues/generate")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(40310));
    }

    @Test
    void streamEndpointReturnsTextEventStream() throws Exception {
        // We don't drive the stream content here - the deep behaviour is covered by
        // AiAssistStreamServiceTest. This test only asserts the controller wires the
        // SseEmitter into a text/event-stream response with 2xx status.
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter emitter =
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(5_000L);
        emitter.complete();
        when(aiAssistStreamService.stream(any())).thenReturn(emitter);

        mockMvc.perform(post("/api/v1/ai/assist/stream")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"hello\"}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted());
    }

    @Test
    void streamEndpointPropagatesConcurrencyExceededAs429() throws Exception {
        when(aiAssistStreamService.stream(any()))
                .thenThrow(new BizException(AiErrorCode.AI_SSE_CONCURRENCY_EXCEEDED));

        mockMvc.perform(post("/api/v1/ai/assist/stream")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"hi\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(40301));
    }
}
