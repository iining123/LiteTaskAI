package com.litetask.infra.application.objectcleanup;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.common.db.retention.RetentionProperties;
import com.litetask.infra.domain.file.ObjectCleanupTaskEntity;
import com.litetask.infra.infrastructure.mapper.ObjectCleanupMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link ObjectCleanupService} using a {@link FakeObjectStorageService} (task card
 * E #8) and Mockito stubs for the mapper / transaction-service. Drives the retry, backoff, DEAD,
 * CONFLICT and success paths deterministically with a fixed {@link Clock} - no network, no sleep.
 */
@ExtendWith(MockitoExtension.class)
class ObjectCleanupServiceTest {

    private static final Instant NOW = Instant.parse("2026-07-19T10:00:00Z");

    @Mock private ObjectCleanupMapper mapper;
    @Mock private ObjectCleanupTransactionService txService;

    private FakeObjectStorageService fakeOss;
    private ObjectCleanupService service;
    private ObjectCleanupProperties properties;

    @BeforeEach
    void setUp() {
        fakeOss = new FakeObjectStorageService();
        properties = new ObjectCleanupProperties();
        properties.setMaxRetries(3);
        properties.setBackoffBaseMs(30_000L);
        properties.setBackoffMaxMs(60_000L); // cap small so capping is observable
        properties.setBatchSize(10);
        properties.setLeaseDuration(Duration.ofMinutes(5));
        RetentionClock retentionClock = new RetentionClock(
                Clock.fixed(NOW, ZoneOffset.UTC), new RetentionProperties());
        service = new ObjectCleanupService(mapper, txService, fakeOss, retentionClock, properties);
    }

    // ---- success (#3, #5) ----------------------------------------------------------

    @Test
    void s3Success_finalizesCompletedAndDeletesObject() {
        UUID taskId = UUID.randomUUID();
        ObjectCleanupTaskEntity task = task(taskId, 0);
        fakeOss.seedObject(task.getBucket(), task.getObjectKey());

        service.processOne(task, NOW);

        assertTrue(fakeOss.deleteCalls().contains(task.getBucket() + "/" + task.getObjectKey()));
        assertFalse(fakeOss.isPresent(task.getBucket(), task.getObjectKey()));
        verify(txService).finalizeCompleted(eq(taskId), eq(task.getBucket()), eq(task.getObjectKey()), eq(NOW));
        verify(mapper, never()).markFailed(any(), any(), any(), any(), any());
        verify(mapper, never()).markConflict(any(), any(), any());
    }

    @Test
    void missingObject_treatedAsSuccess() {
        // Object was never seeded (e.g. a previous run already deleted it, or it never existed).
        UUID taskId = UUID.randomUUID();
        ObjectCleanupTaskEntity task = task(taskId, 0);

        service.processOne(task, NOW);

        // deleteObject was called and returned without throwing (missing = success) -> finalize.
        assertEquals(1, fakeOss.deleteCalls().size());
        verify(txService).finalizeCompleted(eq(taskId), eq(task.getBucket()), eq(task.getObjectKey()), eq(NOW));
    }

    // ---- active-binding guard (#4) -------------------------------------------------

    @Test
    void activeBinding_marksConflictAndDoesNotDeleteObject() {
        UUID taskId = UUID.randomUUID();
        ObjectCleanupTaskEntity task = task(taskId, 0);
        fakeOss.seedObject(task.getBucket(), task.getObjectKey());
        when(mapper.countActiveBindingsByObject(task.getBucket(), task.getObjectKey())).thenReturn(2);

        service.processOne(task, NOW);

        verify(mapper).markConflict(eq(taskId), contains("active file_binding exists (2)"), eq(NOW));
        // Object must NOT be deleted while an active binding references it.
        assertTrue(fakeOss.deleteCalls().isEmpty());
        assertTrue(fakeOss.isPresent(task.getBucket(), task.getObjectKey()));
        verify(txService, never()).finalizeCompleted(any(), any(), any(), any());
        verify(mapper, never()).markFailed(any(), any(), any(), any(), any());
    }

    @Test
    void noActiveBinding_proceedsToDelete() {
        UUID taskId = UUID.randomUUID();
        ObjectCleanupTaskEntity task = task(taskId, 0);
        fakeOss.seedObject(task.getBucket(), task.getObjectKey());
        when(mapper.countActiveBindingsByObject(task.getBucket(), task.getObjectKey())).thenReturn(0);

        service.processOne(task, NOW);

        verify(txService).finalizeCompleted(eq(taskId), eq(task.getBucket()), eq(task.getObjectKey()), eq(NOW));
        assertEquals(1, fakeOss.deleteCalls().size());
    }

    // ---- failure: exponential backoff + DEAD (#2, #7) -----------------------------

    @Test
    void s3Failure_marksFailedWithExponentialBackoff() {
        UUID taskId = UUID.randomUUID();
        ObjectCleanupTaskEntity task = task(taskId, 0); // first failure (priorFailures=0)
        fakeOss.failNextNDeletes(1);

        service.processOne(task, NOW);

        ArgumentCaptor<String> status = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Instant> nextRetry = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<String> error = ArgumentCaptor.forClass(String.class);
        verify(mapper).markFailed(eq(taskId), status.capture(), nextRetry.capture(), error.capture(), eq(NOW));

        assertEquals("FAILED", status.getValue());
        // backoff = base * 2^0 = 30s
        assertEquals(NOW.plusMillis(30_000L), nextRetry.getValue());
        assertTrue(error.getValue().contains("StorageException"));
        verify(txService, never()).finalizeCompleted(any(), any(), any(), any());
    }

    @Test
    void s3Failure_belowMaxMarksFailed_aboveMaxMarksDead() {
        // maxRetries=3: DEAD when newRetryCount (>3), i.e. priorFailures >= 3.
        // priorFailures=2 -> newRetryCount=3, 3 > 3 false -> FAILED, backoff = base * 2^2 = 120s (capped 60s).
        UUID failedTaskId = UUID.randomUUID();
        ObjectCleanupTaskEntity failedTask = task(failedTaskId, 2);
        fakeOss.failNextNDeletes(1);
        service.processOne(failedTask, NOW);

        ArgumentCaptor<String> failedStatus = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Instant> failedRetry = ArgumentCaptor.forClass(Instant.class);
        verify(mapper).markFailed(eq(failedTaskId), failedStatus.capture(), failedRetry.capture(), any(), eq(NOW));
        assertEquals("FAILED", failedStatus.getValue());
        assertEquals(NOW.plusMillis(60_000L), failedRetry.getValue()); // 30*4=120 capped to 60

        // priorFailures=3 -> newRetryCount=4, 4 > 3 true -> DEAD, nextRetry=null.
        UUID deadTaskId = UUID.randomUUID();
        ObjectCleanupTaskEntity deadTask = task(deadTaskId, 3);
        fakeOss.failNextNDeletes(1);
        service.processOne(deadTask, NOW);

        ArgumentCaptor<String> deadStatus = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Instant> deadRetry = ArgumentCaptor.forClass(Instant.class);
        verify(mapper).markFailed(eq(deadTaskId), deadStatus.capture(), deadRetry.capture(), any(), eq(NOW));
        assertEquals("DEAD", deadStatus.getValue());
        assertEquals(null, deadRetry.getValue());
    }

    @Test
    void redact_stripsCredentialsFromLastError() {
        UUID taskId = UUID.randomUUID();
        ObjectCleanupTaskEntity task = task(taskId, 0);
        fakeOss.withFailureCredential("wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY").failNextNDeletes(1);

        service.processOne(task, NOW);

        ArgumentCaptor<String> error = ArgumentCaptor.forClass(String.class);
        verify(mapper).markFailed(eq(taskId), any(), any(), error.capture(), eq(NOW));
        String lastError = error.getValue();
        assertTrue(lastError.contains("StorageException"), "error class must be kept for diagnosis");
        assertFalse(lastError.contains("wJalrXUtnFEMI"), "secret-key value must be redacted");
        assertFalse(lastError.contains("AKIAIOSFODNN7EXAMPLE"), "access-key value must be redacted");
        assertTrue(lastError.contains("secret-key=***"), "credential key must be replaced with ***");
    }

    @Test
    void computeBackoff_exponentialThenCapped() {
        properties.setBackoffBaseMs(30_000L);
        properties.setBackoffMaxMs(60_000L);
        assertEquals(NOW.plusMillis(30_000L), service.computeBackoff(0)); // 30 * 2^0
        assertEquals(NOW.plusMillis(60_000L), service.computeBackoff(1)); // 30 * 2^1 = 60 (== cap)
        assertEquals(NOW.plusMillis(60_000L), service.computeBackoff(2)); // 30 * 2^2 = 120 -> capped 60
        assertEquals(NOW.plusMillis(60_000L), service.computeBackoff(9)); // capped
    }

    // ---- enqueue dedup (#6) -------------------------------------------------------

    @Test
    void enqueue_insertsWhenAbsent() {
        when(mapper.insertIgnoreOnConflict(any(), any(), eq("b"), eq("k"), any(), eq(NOW))).thenReturn(1);

        boolean inserted = service.enqueue(UUID.randomUUID(), "b", "k", "FILE_EXPIRED");

        assertTrue(inserted);
        verify(mapper).insertIgnoreOnConflict(any(), any(), eq("b"), eq("k"), eq("FILE_EXPIRED"), eq(NOW));
    }

    @Test
    void enqueue_dedupedWhenObjectAlreadyHasTask() {
        when(mapper.insertIgnoreOnConflict(any(), any(), eq("b"), eq("k"), any(), eq(NOW))).thenReturn(0);

        boolean inserted = service.enqueue(UUID.randomUUID(), "b", "k", "FILE_EXPIRED");

        assertFalse(inserted);
    }

    // ---- processBatch orchestration ----------------------------------------------

    @Test
    void processBatch_claimsAndProcessesEachClaimedTask() {
        ObjectCleanupTaskEntity t1 = task(UUID.randomUUID(), 0);
        ObjectCleanupTaskEntity t2 = task(UUID.randomUUID(), 0);
        fakeOss.seedObject(t1.getBucket(), t1.getObjectKey());
        fakeOss.seedObject(t2.getBucket(), t2.getObjectKey());
        when(txService.claimTasks(eq(NOW), eq(10), eq(Duration.ofMinutes(5))))
                .thenReturn(List.of(t1, t2));

        int processed = service.processBatch();

        assertEquals(2, processed);
        verify(txService).finalizeCompleted(eq(t1.getId()), eq(t1.getBucket()), eq(t1.getObjectKey()), eq(NOW));
        verify(txService).finalizeCompleted(eq(t2.getId()), eq(t2.getBucket()), eq(t2.getObjectKey()), eq(NOW));
    }

    @Test
    void processBatch_nothingClaimedReturnsZero() {
        when(txService.claimTasks(eq(NOW), eq(10), eq(Duration.ofMinutes(5)))).thenReturn(List.of());

        int processed = service.processBatch();

        assertEquals(0, processed);
        // claimTasks was called but returned nothing -> no finalize, no delete attempts.
        verify(txService, never()).finalizeCompleted(any(), any(), any(), any());
        assertTrue(fakeOss.deleteCalls().isEmpty());
    }

    @Test
    void processBatch_failedTaskStillCountsAsProcessed() {
        ObjectCleanupTaskEntity t = task(UUID.randomUUID(), 0);
        fakeOss.failNextNDeletes(1); // S3 fails -> markFailed, not finalize
        when(txService.claimTasks(eq(NOW), eq(10), eq(Duration.ofMinutes(5)))).thenReturn(List.of(t));

        int processed = service.processBatch();

        assertEquals(1, processed); // attempted, even though it failed
        verify(mapper).markFailed(eq(t.getId()), eq("FAILED"), any(), any(), eq(NOW));
        verify(txService, never()).finalizeCompleted(any(), any(), any(), any());
    }

    private static ObjectCleanupTaskEntity task(UUID id, int retryCount) {
        ObjectCleanupTaskEntity t = new ObjectCleanupTaskEntity();
        t.setId(id);
        t.setBucket("test-bucket");
        t.setObjectKey("path/to/object-" + id);
        t.setReason("FILE_EXPIRED");
        t.setStatus("PROCESSING");
        t.setRetryCount(retryCount);
        return t;
    }
}
