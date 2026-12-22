package com.litetask.common.web;

import com.litetask.common.core.exception.BizException;
import com.litetask.common.core.exception.CommonErrorCode;
import com.litetask.common.web.config.CommonWebAutoConfiguration;
import com.litetask.common.web.response.ApiResponse;
import com.litetask.common.web.response.PageResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;

import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = CommonWebTest.TestController.class)
@Import({CommonWebAutoConfiguration.class, CommonWebTest.TestController.class})
public class CommonWebTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    public void testSuccessResponse() throws Exception {
        mockMvc.perform(get("/test/success"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(0)))
                .andExpect(jsonPath("$.message", is("success")))
                .andExpect(jsonPath("$.data.hello", is("world")))
                .andExpect(jsonPath("$.traceId", notNullValue()))
                .andExpect(header().exists("X-Trace-Id"));
    }

    @Test
    public void testBizExceptionHandling() throws Exception {
        // BizException now propagates the ErrorCode's mapped HTTP status (BAD_REQUEST -> 400).
        mockMvc.perform(get("/test/error"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code", is(CommonErrorCode.BAD_REQUEST.getCode())))
                .andExpect(jsonPath("$.message", is("Bad Request")))
                .andExpect(jsonPath("$.traceId", notNullValue()));
    }

    @Test
    public void testDtoAutoWrapping() throws Exception {
        mockMvc.perform(get("/test/dto"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(0)))
                .andExpect(jsonPath("$.message", is("success")))
                .andExpect(jsonPath("$.data.key", is("value")))
                .andExpect(jsonPath("$.traceId", notNullValue()));
    }

    @Test
    public void testStringAutoWrapping() throws Exception {
        mockMvc.perform(get("/test/string"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is(0)))
                .andExpect(jsonPath("$.message", is("success")))
                .andExpect(jsonPath("$.data", is("raw-string-data")))
                .andExpect(jsonPath("$.traceId", notNullValue()));
    }

    @Test
    public void testPageResult() {
        PageResult<String> result = PageResult.of(Collections.singletonList("item"), 1, 10, 15);
        org.junit.jupiter.api.Assertions.assertEquals(1, result.getPage());
        org.junit.jupiter.api.Assertions.assertEquals(10, result.getSize());
        org.junit.jupiter.api.Assertions.assertEquals(15, result.getTotal());
        org.junit.jupiter.api.Assertions.assertEquals(2, result.getTotalPages());
        org.junit.jupiter.api.Assertions.assertTrue(result.isHasNext());
    }

    @RestController
    static class TestController {
        @GetMapping("/test/success")
        public ApiResponse<?> success() {
            return ApiResponse.success(Collections.singletonMap("hello", "world"));
        }

        @GetMapping("/test/error")
        public ApiResponse<?> error() {
            throw new BizException(CommonErrorCode.BAD_REQUEST);
        }

        @GetMapping("/test/dto")
        public Object getDto() {
            return Collections.singletonMap("key", "value");
        }

        @GetMapping("/test/string")
        public String getString() {
            return "raw-string-data";
        }
    }

    @SpringBootApplication(scanBasePackages = "com.litetask.common.web")
    static class TestApplication {
    }
}
