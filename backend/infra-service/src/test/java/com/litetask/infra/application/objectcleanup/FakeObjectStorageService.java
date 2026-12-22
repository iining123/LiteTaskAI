package com.litetask.infra.application.objectcleanup;

import com.litetask.common.file.ObjectStorageService;
import com.litetask.common.file.exception.StorageException;

import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * In-memory {@link ObjectStorageService} for the ObjectCleanupService unit tests (task card E #8).
 *
 * <p>Behaves like a real S3 store for the operations the cleanup job exercises:
 * <ul>
 *   <li>{@link #deleteObject} removes the object if present and is a no-op (success) if absent -
 *       matching {@code S3ObjectStorageService}'s "404 = success" idempotency (task card E #3).</li>
 *   <li>{@link #failNextNDeletes} makes the next N deletes throw {@link StorageException}, so the
 *       retry / exponential-backoff / DEAD paths can be driven deterministically without a network.</li>
 *   <li>{@link #deleteCalls} records every delete attempt (including failed ones) so tests can assert
 *       "deleteObject was never called" for the active-binding conflict path.</li>
 * </ul>
 * The other interface methods are not used by the cleanup job and throw {@link UnsupportedOperationException}
 * to surface accidental coupling.
 */
public class FakeObjectStorageService implements ObjectStorageService {

    private final Set<String> existing = new HashSet<>();
    private final List<String> deleteCalls = new ArrayList<>();
    private int failNextDeletes = 0;
    /** Credential-looking text injected into the failure message to verify redaction (#7); null = none. */
    private String failureCredential = null;

    public void seedObject(String bucket, String key) {
        existing.add(key(bucket, key));
    }

    public boolean isPresent(String bucket, String key) {
        return existing.contains(key(bucket, key));
    }

    public FakeObjectStorageService failNextNDeletes(int n) {
        this.failNextDeletes = n;
        return this;
    }

    /** Sets a credential-looking substring to inject into subsequent failure messages (redaction test). */
    public FakeObjectStorageService withFailureCredential(String cred) {
        this.failureCredential = cred;
        return this;
    }

    public List<String> deleteCalls() {
        return deleteCalls;
    }

    @Override
    public void putObject(String bucket, String key, InputStream content, long size, String contentType) {
        existing.add(key(bucket, key));
    }

    @Override
    public InputStream getObject(String bucket, String key) {
        throw new UnsupportedOperationException("not used by the object-cleanup job");
    }

    @Override
    public void deleteObject(String bucket, String key) {
        deleteCalls.add(key(bucket, key));
        if (failNextDeletes > 0) {
            failNextDeletes--;
            String msg = "simulated S3 failure for bucket=" + bucket + " key=" + key;
            if (failureCredential != null) {
                msg = msg + " access-key=AKIAIOSFODNN7EXAMPLE secret-key=" + failureCredential;
            }
            throw new StorageException(msg);
        }
        existing.remove(key(bucket, key)); // missing object = no-op success
    }

    @Override
    public boolean objectExists(String bucket, String key) {
        return existing.contains(key(bucket, key));
    }

    @Override
    public URI generatePresignedGetUrl(String bucket, String key, Duration duration) {
        throw new UnsupportedOperationException("not used by the object-cleanup job");
    }

    @Override
    public boolean bucketExists(String bucket) {
        return true;
    }

    @Override
    public void createBucket(String bucket) {
        // no-op
    }

    private static String key(String bucket, String key) {
        return bucket + "/" + key;
    }
}
