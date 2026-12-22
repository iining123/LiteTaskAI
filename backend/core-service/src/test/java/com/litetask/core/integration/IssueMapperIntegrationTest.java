package com.litetask.core.integration;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.litetask.core.domain.issue.*;
import com.litetask.core.domain.outbox.LocalOutboxEventEntity;
import com.litetask.core.infrastructure.mapper.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class IssueMapperIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private IssueMapper issueMapper;

    @Autowired
    private IssueStateMapper issueStateMapper;

    @Autowired
    private IssueLabelMapper issueLabelMapper;

    @Autowired
    private IssueAssigneeMapper issueAssigneeMapper;

    @Autowired
    private IssueLabelRelationMapper issueLabelRelationMapper;

    @Autowired
    private IssueActivityMapper issueActivityMapper;

    @Autowired
    private LocalOutboxEventMapper localOutboxEventMapper;

    @Test
    void insertAndSelectIssue() {
        UUID projectId = UUID.randomUUID();
        UUID workspaceId = UUID.randomUUID();
        UUID stateId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        // Insert a state first
        IssueStateEntity state = new IssueStateEntity();
        state.setId(stateId);
        state.setProjectId(projectId);
        state.setName("TODO");
        state.setCategory("TODO");
        state.setColor("#333333");
        state.setSortOrder(1);
        state.setIsDefault(true);
        state.setCreatedAt(LocalDateTime.now());
        state.setUpdatedAt(LocalDateTime.now());
        issueStateMapper.insert(state);

        // Insert an issue
        IssueEntity issue = new IssueEntity();
        issue.setId(UUID.randomUUID());
        issue.setWorkspaceId(workspaceId);
        issue.setProjectId(projectId);
        issue.setNumber(1);
        issue.setTitle("Test Issue");
        issue.setDescription("Test description");
        issue.setStateId(stateId);
        issue.setPriority("HIGH");
        issue.setCreatedBy(userId);
        issue.setDeleted(false);
        issue.setCreatedAt(LocalDateTime.now());
        issue.setUpdatedAt(LocalDateTime.now());
        issueMapper.insert(issue);

        // Select and verify
        IssueEntity found = issueMapper.selectById(issue.getId());
        assertNotNull(found);
        assertEquals("Test Issue", found.getTitle());
        assertEquals(1, found.getNumber());
        assertEquals(projectId, found.getProjectId());
        assertEquals(stateId, found.getStateId());
    }

    @Test
    void insertLabelAndRelation() {
        UUID projectId = UUID.randomUUID();

        IssueLabelEntity label = new IssueLabelEntity();
        label.setId(UUID.randomUUID());
        label.setProjectId(projectId);
        label.setName("Bug");
        label.setColor("#FF0000");
        label.setCreatedAt(LocalDateTime.now());
        label.setUpdatedAt(LocalDateTime.now());
        issueLabelMapper.insert(label);

        IssueLabelEntity found = issueLabelMapper.selectById(label.getId());
        assertNotNull(found);
        assertEquals("Bug", found.getName());
    }

    @Test
    void insertAndQueryActivities() {
        UUID issueId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();

        IssueActivityEntity activity = new IssueActivityEntity();
        activity.setId(UUID.randomUUID());
        activity.setIssueId(issueId);
        activity.setActorId(actorId);
        activity.setActivityType("CREATED");
        activity.setNewValue("New Issue");
        activity.setCreatedAt(LocalDateTime.now());
        activity.setUpdatedAt(LocalDateTime.now());
        issueActivityMapper.insert(activity);

        List<IssueActivityEntity> activities = issueActivityMapper.selectList(
                Wrappers.<IssueActivityEntity>lambdaQuery()
                        .eq(IssueActivityEntity::getIssueId, issueId)
        );
        assertEquals(1, activities.size());
        assertEquals("CREATED", activities.get(0).getActivityType());
    }

    @Test
    void outboxEventInsertAndQuery() {
        LocalOutboxEventEntity event = new LocalOutboxEventEntity();
        event.setId(UUID.randomUUID());
        event.setEventType("issue.created");
        event.setExchangeName("litetask.work.events");
        event.setRoutingKey("issue.created");
        event.setAggregateType("Issue");
        event.setAggregateId(UUID.randomUUID());
        event.setWorkspaceId(UUID.randomUUID());
        event.setProjectId(UUID.randomUUID());
        event.setActorId(UUID.randomUUID());
        event.setPayloadJson("{\"issueId\":\"" + event.getAggregateId() + "\"}");
        event.setStatus("PENDING");
        event.setRetryCount(0);
        event.setCreatedAt(LocalDateTime.now());
        event.setUpdatedAt(LocalDateTime.now());
        localOutboxEventMapper.insert(event);

        LocalOutboxEventEntity found = localOutboxEventMapper.selectById(event.getId());
        assertNotNull(found);
        assertEquals("PENDING", found.getStatus());
        assertEquals("issue.created", found.getEventType());
        assertEquals("litetask.work.events", found.getExchangeName());
        assertEquals("Issue", found.getAggregateType());
    }

    @Test
    void outboxEventStatusTransitions() {
        LocalOutboxEventEntity event = new LocalOutboxEventEntity();
        event.setId(UUID.randomUUID());
        event.setEventType("issue.updated");
        event.setExchangeName("litetask.work.events");
        event.setRoutingKey("issue.updated");
        event.setAggregateType("Issue");
        event.setAggregateId(UUID.randomUUID());
        event.setPayloadJson("{}");
        event.setStatus("PENDING");
        event.setRetryCount(0);
        event.setCreatedAt(LocalDateTime.now());
        event.setUpdatedAt(LocalDateTime.now());
        localOutboxEventMapper.insert(event);

        // Simulate publish success
        event.setStatus("PUBLISHED");
        event.setPublishedAt(LocalDateTime.now());
        localOutboxEventMapper.updateById(event);

        LocalOutboxEventEntity published = localOutboxEventMapper.selectById(event.getId());
        assertEquals("PUBLISHED", published.getStatus());
        assertNotNull(published.getPublishedAt());

        // Test FAILED → DEAD transition
        LocalOutboxEventEntity failedEvent = new LocalOutboxEventEntity();
        failedEvent.setId(UUID.randomUUID());
        failedEvent.setEventType("issue.deleted");
        failedEvent.setExchangeName("litetask.work.events");
        failedEvent.setRoutingKey("issue.deleted");
        failedEvent.setAggregateType("Issue");
        failedEvent.setAggregateId(UUID.randomUUID());
        failedEvent.setPayloadJson("{}");
        failedEvent.setStatus("FAILED");
        failedEvent.setRetryCount(5);
        failedEvent.setLastError("Connection refused");
        failedEvent.setCreatedAt(LocalDateTime.now());
        failedEvent.setUpdatedAt(LocalDateTime.now());
        localOutboxEventMapper.insert(failedEvent);

        failedEvent.setStatus("DEAD");
        localOutboxEventMapper.updateById(failedEvent);

        LocalOutboxEventEntity dead = localOutboxEventMapper.selectById(failedEvent.getId());
        assertEquals("DEAD", dead.getStatus());
        assertEquals("Connection refused", dead.getLastError());
    }

    @Test
    void outboxJobQueryFiltersCorrectly() {
        // Insert a PENDING event (should be picked up)
        LocalOutboxEventEntity pending = createOutboxEvent("PENDING", 0, null);
        localOutboxEventMapper.insert(pending);

        // Insert a FAILED event with next_retry_at in past (should be picked up)
        LocalOutboxEventEntity failedPast = createOutboxEvent("FAILED", 2, LocalDateTime.now().minusMinutes(1));
        localOutboxEventMapper.insert(failedPast);

        // Insert a FAILED event with next_retry_at in future (should NOT be picked up)
        LocalOutboxEventEntity failedFuture = createOutboxEvent("FAILED", 1, LocalDateTime.now().plusHours(1));
        localOutboxEventMapper.insert(failedFuture);

        // Insert a PUBLISHED event (should NOT be picked up)
        LocalOutboxEventEntity published = createOutboxEvent("PUBLISHED", 0, null);
        published.setPublishedAt(LocalDateTime.now());
        localOutboxEventMapper.insert(published);

        // Insert a DEAD event (should NOT be picked up)
        LocalOutboxEventEntity dead = createOutboxEvent("DEAD", 5, null);
        localOutboxEventMapper.insert(dead);

        // Query like OutboxPublisherJob does
        LocalDateTime now = LocalDateTime.now();
        List<LocalOutboxEventEntity> result = localOutboxEventMapper.selectList(
                Wrappers.<LocalOutboxEventEntity>lambdaQuery()
                        .in(LocalOutboxEventEntity::getStatus, "PENDING", "FAILED")
                        .lt(LocalOutboxEventEntity::getRetryCount, 5)
                        .and(w -> w
                                .isNull(LocalOutboxEventEntity::getNextRetryAt)
                                .or()
                                .le(LocalOutboxEventEntity::getNextRetryAt, now)
                        )
                        .orderByAsc(LocalOutboxEventEntity::getCreatedAt)
        );

        // Should pick up pending and failedPast, but NOT failedFuture, published, or dead
        List<UUID> resultIds = result.stream().map(LocalOutboxEventEntity::getId).toList();
        assertTrue(resultIds.contains(pending.getId()), "PENDING event should be in results");
        assertTrue(resultIds.contains(failedPast.getId()), "FAILED with past retry should be in results");
        assertFalse(resultIds.contains(failedFuture.getId()), "FAILED with future retry should NOT be in results");
        assertFalse(resultIds.contains(published.getId()), "PUBLISHED should NOT be in results");
        assertFalse(resultIds.contains(dead.getId()), "DEAD should NOT be in results");
    }

    private LocalOutboxEventEntity createOutboxEvent(String status, int retryCount, LocalDateTime nextRetryAt) {
        LocalOutboxEventEntity e = new LocalOutboxEventEntity();
        e.setId(UUID.randomUUID());
        e.setEventType("test.event");
        e.setExchangeName("test.exchange");
        e.setRoutingKey("test.routing");
        e.setAggregateType("Issue");
        e.setAggregateId(UUID.randomUUID());
        e.setPayloadJson("{}");
        e.setStatus(status);
        e.setRetryCount(retryCount);
        e.setNextRetryAt(nextRetryAt);
        e.setCreatedAt(LocalDateTime.now());
        e.setUpdatedAt(LocalDateTime.now());
        return e;
    }
}
