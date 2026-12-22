# RabbitMQ Topology

# Overview

This document summarises how RabbitMQ is currently used in the LiteTask backend. It is used for asynchronous communication between services. 

There are two main ways that events are published:

Outbox pattern:
  First, core-service stores an event in core.local_outbox_events. Then, a background job publishes the event to RabbitMQ.

AFTER_COMMIT publishing:
  First, the local database transaction commit. Then, identity-service and some parts of infra-service publish an event.



## Main Exchanges

| Exchange | Type | Producer | Consumer | Main purpose |
|----------|------|----------|----------|--------------|
| `email.exchange` | topic | identity, infra | infra | Sending email-related events|
| `notification.exchange` | topic | core | infra |Creating user notifications |
| `work.event.exchange` | topic | core | core , ai  |Resource lifecycle events |
| `rag.exchange` | topic | core, infra, ai | ai | RAG indexing and deletion|
| `export.exchange` | topic | infra , core | core , infra | Issue export requests and results |

### Email events

The main email routing key is:

email.password.reset

First, a password reset request is created. Then identity-service publishes this event. infra-service consumes the event and sends the email.

### Notification events

Notification events are published by core-service and consumed by infra-service.
Examples include:

| Routing key | Purpose |
|-------------|---------|
| `notification.comment.mentioned` | Notify users mentioned in a comment |
| `notification.issue.assigned` | Notify users assigned to an issue |
| `notification.issue.state.changed` | Notify users when an issue changes state |

The notification queue uses the binding key: notification.#
In this way, a consumer can receive different notification events at the same exchange.

### RAG events

RAG events are mainly consumed by ai-service.
Examples include:

| Routing key | Meaning |
|-------------|---------|
| `rag.issue.index` |Index an issue |
| `rag.issue.delete` |Remove an issue from the vector store |
| `rag.comment.index` | Index a comment|
| `rag.comment.delete` |Remove a comment |
| `rag.document.index` | Index a project document|
| `rag.document.delete` | Remove a project document|
| `rag.document.indexed` |Report that indexing succeeded|
| `rag.document.failed` | Report that indexing failed|

### Resource lifecycle events

When a workspace, project, issue, or comment is deleted, restored, or permanently purged, core-service publishes a lifecycle event.

Examples include:

workspace.deleted
workspace.restored
workspace.purged

project.deleted
project.restored
project.purged

issue.deleted
issue.restored
issue.purged

These events help other services keep their own data consistent.

### Export events

Main routing keys are as follows:

| Routing key | Meaning |
|-------------|---------|
| `export.issues.requested` | Start an issue export |
| `export.issues.started`   | Export processing has started |
| `export.issues.completed` | Export completed successfully |
| `export.issues.failed`    | Export failed |


## Retry, DLQ, and idempotency

### Retry and failure handling

Under the current configuration, failed messages will be retried multiple times. Each retry will increase delay time. If the failure persists, the message will be rejected. Then it will be sent to the corresponding dead letter queue (DLQ).

### Idempotency

RabbitMQ may deliver the same message more than once.  Consumers record handled events in a consumed_events table. Before processing an event, the consumer checks whether the same event has already been handled by that consumer.  This may reduce duplicate processing.

### Outbox

core-service uses the Outbox pattern for its cross-service business events.
This event is stored in the core.local_outbox_events table. It is within the same database transaction as the related business changes. The OutboxPublisherJob then publishes the pending events to RabbitMQ.

A simplified status flow is:

PENDING -> PUBLISHED
        -> FAILED
        -> DEAD
If publishing fails, the row keeps retry information. This design reduces the risk that the database change succeeds but the related RabbitMQ event is lost.

