package com.litetask.common.file;

import com.litetask.common.file.exception.StorageException;
import lombok.RequiredArgsConstructor;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;

import java.io.InputStream;
import java.net.URI;
import java.time.Duration;

/**
 * S3-compatible {@link ObjectStorageService} backed by the AWS SDK v2 {@link S3Client}.
 * Works against MinIO, SeaweedFS S3 Gateway, and AWS S3 — only configuration differs.
 */
@RequiredArgsConstructor
public class S3ObjectStorageService implements ObjectStorageService {

    private final S3Client s3Client;
    private final S3Presigner s3Presigner;

    @Override
    public void putObject(String bucket, String key, InputStream content, long size, String contentType) {
        try {
            PutObjectRequest request = PutObjectRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .contentType(contentType)
                    .build();
            // Stream the payload instead of buffering it, so large documents do not blow the heap.
            s3Client.putObject(request, RequestBody.fromInputStream(content, size));
        } catch (Exception e) {
            throw new StorageException("S3 putObject failed for bucket=" + bucket + " key=" + key, e);
        }
    }

    @Override
    public InputStream getObject(String bucket, String key) {
        try {
            GetObjectRequest request = GetObjectRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .build();
            return s3Client.getObject(request);
        } catch (Exception e) {
            throw new StorageException("S3 getObject failed for bucket=" + bucket + " key=" + key, e);
        }
    }

    @Override
    public void deleteObject(String bucket, String key) {
        try {
            DeleteObjectRequest request = DeleteObjectRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .build();
            s3Client.deleteObject(request);
        } catch (S3Exception e) {
            // Missing object is a no-op for delete idempotency.
            if (e.statusCode() == 404) {
                return;
            }
            throw new StorageException("S3 deleteObject failed for bucket=" + bucket + " key=" + key, e);
        } catch (Exception e) {
            throw new StorageException("S3 deleteObject failed for bucket=" + bucket + " key=" + key, e);
        }
    }

    @Override
    public URI generatePresignedGetUrl(String bucket, String key, Duration duration) {
        try {
            GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                    .signatureDuration(duration)
                    .getObjectRequest(b -> b.bucket(bucket).key(key))
                    .build();
            PresignedGetObjectRequest presigned = s3Presigner.presignGetObject(presignRequest);
            return presigned.url().toURI();
        } catch (Exception e) {
            throw new StorageException("S3 presign failed for bucket=" + bucket + " key=" + key, e);
        }
    }

    @Override
    public boolean bucketExists(String bucket) {
        try {
            s3Client.headBucket(HeadBucketRequest.builder().bucket(bucket).build());
            return true;
        } catch (S3Exception e) {
            // 404 means the bucket does not exist; other status codes are real failures.
            if (e.statusCode() == 404) {
                return false;
            }
            throw new StorageException("S3 headBucket failed for bucket=" + bucket, e);
        } catch (Exception e) {
            throw new StorageException("S3 headBucket failed for bucket=" + bucket, e);
        }
    }

    @Override
    public boolean objectExists(String bucket, String key) {
        try {
            s3Client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
            return true;
        } catch (S3Exception e) {
            // 404 means the object does not exist; other status codes are real failures.
            if (e.statusCode() == 404) {
                return false;
            }
            throw new StorageException("S3 headObject failed for bucket=" + bucket + " key=" + key, e);
        } catch (Exception e) {
            throw new StorageException("S3 headObject failed for bucket=" + bucket + " key=" + key, e);
        }
    }

    @Override
    public void createBucket(String bucket) {
        // Idempotent: skip the create call when the bucket already exists. This avoids
        // backend-specific "bucket already owned by you" errors.
        if (bucketExists(bucket)) {
            return;
        }
        try {
            s3Client.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
        } catch (Exception e) {
            // Race: another node may have created it concurrently — treat as success.
            if (bucketExists(bucket)) {
                return;
            }
            throw new StorageException("S3 createBucket failed for bucket=" + bucket, e);
        }
    }
}
