package com.litetask.infra.controller;

import com.litetask.common.web.exception.GlobalExceptionHandler;
import com.litetask.common.web.response.ApiResponseAdvice;
import com.litetask.common.web.response.PageResult;
import com.litetask.infra.application.notification.NotificationApplicationService;
import com.litetask.infra.dto.response.NotificationResponse;
import com.litetask.infra.infrastructure.filter.UserContextFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = NotificationController.class)
@Import({GlobalExceptionHandler.class, ApiResponseAdvice.class, UserContextFilter.class})
class NotificationControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private NotificationApplicationService notificationApplicationService;

    private static final String USER_HEADER = "X-User-Id";

    @Test
    void list_returnsPaginatedNotifications() throws Exception {
        NotificationResponse resp = new NotificationResponse(
                UUID.randomUUID(), "ISSUE_ASSIGNED", "You were assigned", "Fix login",
                "ISSUE", UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                false, null, LocalDateTime.now());
        when(notificationApplicationService.listNotifications(eq(1), eq(20)))
                .thenReturn(PageResult.of(List.of(resp), 1, 20, 1L));

        mockMvc.perform(get("/api/v1/notifications?page=1&size=20")
                        .header(USER_HEADER, UUID.randomUUID().toString())
                        .header("X-Username", "user@example.com"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].type").value("ISSUE_ASSIGNED"));
    }

    @Test
    void unreadCount_returnsCount() throws Exception {
        when(notificationApplicationService.countUnread()).thenReturn(3L);

        mockMvc.perform(get("/api/v1/notifications/unread-count")
                        .header(USER_HEADER, UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.count").value(3));
    }

    @Test
    void markRead_invokesService() throws Exception {
        UUID notificationId = UUID.randomUUID();

        mockMvc.perform(patch("/api/v1/notifications/" + notificationId + "/read")
                        .header(USER_HEADER, UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        verify(notificationApplicationService).markRead(eq(notificationId));
    }

    @Test
    void markAllRead_invokesService() throws Exception {
        mockMvc.perform(patch("/api/v1/notifications/read-all")
                        .header(USER_HEADER, UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        verify(notificationApplicationService).markAllRead();
    }
}
