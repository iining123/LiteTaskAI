package com.litetask.common.file;

import java.io.InputStream;
import java.net.URI;
import java.time.Duration;

/**
 * Abstraction over an S3-compatible object store (MinIO in dev, AWS S3 in prod).
 * <p>
 * Business code must depend only on this interface so the concrete object-storage implementation
 * can be swapped via configuration without touching call-sites.
 */
public interface ObjectStorageService {

    /**
     * Uploads an object. The {@code size} hint lets the SDK stream the content without buffering
     * the whole payload into the heap (important for large documents).
     */
    void putObject(String bucket, String key, InputStream content, long size, String contentType);

    /** Returns a stream over the stored object. Callers MUST close the returned stream. */
    InputStream getObject(String bucket, String key);

    /** Deletes an object. Missing objects are treated as success (idempotent). */
    void deleteObject(String bucket, String key);

    /**
     * Returns {@code true} when the object exists (S3 {@code HeadObject}). Used by the recoverable
     * delete restore path to confirm the object is still present before reviving the metadata: a
     * restore that points at a missing object would create an un-downloadable shell row.
     *
     * <p>A 404 resolves to {@code false}; any other storage failure propagates as a
     * {@link com.litetask.common.file.exception.StorageException}.
     */
    boolean objectExists(String bucket, String key);

    /** Generates a short-lived presigned GET URL that grants direct download access. */
    URI generatePresignedGetUrl(String bucket, String key, Duration duration);

    /** Returns {@code true} when the bucket exists and is accessible. */
    boolean bucketExists(String bucket);

    /** Creates the bucket if it does not already exist. */
    void createBucket(String bucket);
}
