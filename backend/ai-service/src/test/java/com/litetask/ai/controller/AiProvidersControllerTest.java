package com.litetask.ai.controller;

import com.litetask.ai.config.ModelCapabilityResolver;
import com.litetask.common.ai.ModelCapability;
import com.litetask.common.web.response.ApiResponseAdvice;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = AiProvidersController.class)
@Import(ApiResponseAdvice.class)
class AiProvidersControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private ModelCapabilityResolver capabilityResolver;

    @Test
    void currentProviderDoesNotExposeSecrets() throws Exception {
        when(capabilityResolver.current()).thenReturn(new ModelCapability(
                "ollama",
                "http://localhost:11434/v1",
                "gemma4-e2b-128k",
                131072,
                4096,
                Duration.ofSeconds(180),
                true,
                false,
                "ollama-local"
        ));

        mockMvc.perform(get("/api/v1/ai/providers/current"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.provider").value("ollama"))
                .andExpect(jsonPath("$.data.baseUrl").value("http://localhost:11434/v1"))
                .andExpect(jsonPath("$.data.chatModel").value("gemma4-e2b-128k"))
                .andExpect(jsonPath("$.data.contextWindow").value(131072))
                .andExpect(jsonPath("$.data.profile").value("ollama-local"))
                .andExpect(content().string(not(containsString("apiKey"))))
                .andExpect(content().string(not(containsString("api-key"))))
                .andExpect(content().string(not(containsString("Authorization"))))
                .andExpect(content().string(not(containsString("secret"))));
    }
}
