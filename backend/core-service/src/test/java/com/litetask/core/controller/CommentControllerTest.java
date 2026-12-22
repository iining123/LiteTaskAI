package com.litetask.core.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.litetask.common.web.exception.GlobalExceptionHandler;
import com.litetask.common.web.response.ApiResponseAdvice;
import com.litetask.common.web.response.PageResult;
import com.litetask.core.application.comment.CommentApplicationService;
import com.litetask.core.dto.request.AddReactionRequest;
import com.litetask.core.dto.request.CreateCommentRequest;
import com.litetask.core.dto.request.UpdateCommentRequest;
import com.litetask.core.dto.response.CommentResponse;
import com.litetask.core.infrastructure.filter.UserContextFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = CommentController.class)
@Import({GlobalExceptionHandler.class, ApiResponseAdvice.class, UserContextFilter.class})
public class CommentControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private CommentApplicationService commentApplicationService;

    @Test
    public void createComment_success() throws Exception {
        UUID issueId = UUID.randomUUID();
        UUID authorId = UUID.randomUUID();

        CreateCommentRequest req = new CreateCommentRequest("hello world", Collections.emptyList());

        CommentResponse resp = new CommentResponse(
                UUID.randomUUID(), issueId,
                new CommentResponse.AuthorVO(authorId, "Tester"),
                "hello world", Collections.emptyList(), Collections.emptyList(),
                LocalDateTime.now(), LocalDateTime.now()
        );
        when(commentApplicationService.createComment(eq(issueId), any(CreateCommentRequest.class))).thenReturn(resp);

        mockMvc.perform(post("/api/v1/issues/" + issueId + "/comments")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .header("X-Username", "user@example.com")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.content").value("hello world"));
    }

    @Test
    public void createComment_blankContent_returns400() throws Exception {
        UUID issueId = UUID.randomUUID();
        CreateCommentRequest req = new CreateCommentRequest("   ", Collections.emptyList());

        mockMvc.perform(post("/api/v1/issues/" + issueId + "/comments")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .header("X-Username", "user@example.com")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("Content")));

        verifyNoInteractions(commentApplicationService);
    }

    @Test
    public void listComments_success() throws Exception {
        UUID issueId = UUID.randomUUID();
        when(commentApplicationService.listComments(eq(issueId), eq(1), eq(20)))
                .thenReturn(PageResult.of(Collections.emptyList(), 1, 20, 0L));

        mockMvc.perform(get("/api/v1/issues/" + issueId + "/comments")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .header("X-Username", "user@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(0));
    }

    @Test
    public void updateComment_blankContent_returns400() throws Exception {
        UUID commentId = UUID.randomUUID();
        UpdateCommentRequest req = new UpdateCommentRequest("   ");

        mockMvc.perform(patch("/api/v1/comments/" + commentId)
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .header("X-Username", "user@example.com")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("Content")));

        verifyNoInteractions(commentApplicationService);
    }

    @Test
    public void addReaction_blankEmoji_returns400() throws Exception {
        UUID commentId = UUID.randomUUID();
        AddReactionRequest req = new AddReactionRequest("   ");

        mockMvc.perform(post("/api/v1/comments/" + commentId + "/reactions")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .header("X-Username", "user@example.com")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("Emoji")));

        verifyNoInteractions(commentApplicationService);
    }

    @Test
    public void addReaction_success() throws Exception {
        UUID commentId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        when(commentApplicationService.addReaction(eq(commentId), any(AddReactionRequest.class)))
                .thenReturn(new CommentResponse.ReactionVO(userId, "Tester", "+1", LocalDateTime.now()));

        mockMvc.perform(post("/api/v1/comments/" + commentId + "/reactions")
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .header("X-Username", "user@example.com")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new AddReactionRequest("+1"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.emoji").value("+1"));
    }

    @Test
    public void removeReaction_success() throws Exception {
        UUID commentId = UUID.randomUUID();

        mockMvc.perform(delete("/api/v1/comments/" + commentId + "/reactions?emoji=" + java.net.URLEncoder.encode("+1", java.nio.charset.StandardCharsets.UTF_8))
                        .header("X-User-Id", UUID.randomUUID().toString())
                        .header("X-Username", "user@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
    }
}
