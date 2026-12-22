package com.litetask.core.application.issue;

import com.litetask.common.mq.MqConstants;
import com.litetask.core.application.consumed.CoreConsumedEventService;
import com.litetask.core.infrastructure.mapper.IssueMapper;
import com.litetask.core.infrastructure.mq.CoreIssueAttachmentMqConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests for the claim-then-delta routing in {@link IssueAttachmentCountService}. The atomic
 * claim+delta transactionality is a Spring concern (not exercisable without a context); these tests
 * pin the gating and routing logic: a claimed event routes to the matching +1/-1 mapper call, and a
 * duplicate (claim=false) applies no delta.
 */
class IssueAttachmentCountServiceTest {

    private CoreConsumedEventService consumedEventService;
    private IssueMapper issueMapper;
    private IssueAttachmentCountService service;

    @BeforeEach
    void setUp() {
        consumedEventService = mock(CoreConsumedEventService.class);
        issueMapper = mock(IssueMapper.class);
        service = new IssueAttachmentCountService(consumedEventService, issueMapper);
    }

    @Test
    void apply_created_incrementsCount() {
        UUID eventId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId),
                eq(CoreIssueAttachmentMqConfig.ISSUE_ATTACHMENT_CONSUMER),
                eq(MqConstants.FILE_ISSUE_ATTACHMENT_CREATED))).thenReturn(true);

        service.apply(eventId, MqConstants.FILE_ISSUE_ATTACHMENT_CREATED, issueId);

        verify(issueMapper).incrementAttachmentCount(issueId);
        verify(issueMapper, never()).decrementAttachmentCount(any());
    }

    @Test
    void apply_deleted_decrementsCount() {
        UUID eventId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        when(consumedEventService.claim(eq(eventId),
                eq(CoreIssueAttachmentMqConfig.ISSUE_ATTACHMENT_CONSUMER),
                eq(MqConstants.FILE_ISSUE_ATTACHMENT_DELETED))).thenReturn(true);

        service.apply(eventId, MqConstants.FILE_ISSUE_ATTACHMENT_DELETED, issueId);

        verify(issueMapper).decrementAttachmentCount(issueId);
        verify(issueMapper, never()).incrementAttachmentCount(any());
    }

    @Test
    void apply_duplicateEvent_skipsDelta() {
        UUID eventId = UUID.randomUUID();
        UUID issueId = UUID.randomUUID();
        when(consumedEventService.claim(any(), any(), any())).thenReturn(false);

        service.apply(eventId, MqConstants.FILE_ISSUE_ATTACHMENT_CREATED, issueId);

        verify(issueMapper, never()).incrementAttachmentCount(any());
        verify(issueMapper, never()).decrementAttachmentCount(any());
    }
}
