package com.litetask.common.file;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class StoragePropertiesTest {

    @Test
    public void presignEndpoint_internalMinio_notReachableByClients() {
        StorageProperties properties = new StorageProperties();
        properties.getS3().setEndpoint("http://minio:9000");

        assertEquals("http://minio:9000", properties.presignEndpoint());
        assertFalse(properties.presignedUrlsReachableByClients());
    }

    @Test
    public void presignEndpoint_publicEndpointWins() {
        StorageProperties properties = new StorageProperties();
        properties.getS3().setEndpoint("http://minio:9000");
        properties.getS3().setPublicEndpoint(" https://files.example.com ");

        assertEquals("https://files.example.com", properties.presignEndpoint());
        assertTrue(properties.presignedUrlsReachableByClients());
    }

    @Test
    public void presignedUrls_awsS3_reachableWithoutPublicEndpoint() {
        StorageProperties properties = new StorageProperties();
        properties.setType("aws-s3");

        assertTrue(properties.presignedUrlsReachableByClients());
    }

    @Test
    public void storageProperties_nestedBindingAndResolveBucket() {
        StorageProperties properties = new StorageProperties();
        properties.setType("aws-s3");
        properties.getS3().setEndpoint("http://s3.local:8333");
        properties.getS3().setRegion("ap-southeast-2");
        properties.getS3().setAccessKey("ak");
        properties.getS3().setSecretKey("sk");
        properties.getS3().setPathStyleAccess(false);
        properties.getBuckets().setAttachments("prod-attachments");
        properties.getBuckets().setRagDocuments("prod-rag");

        assertEquals("aws-s3", properties.getType());
        assertEquals("http://s3.local:8333", properties.getS3().getEndpoint());
        assertEquals("ap-southeast-2", properties.getS3().getRegion());
        assertFalse(properties.getS3().isPathStyleAccess());

        // resolveBucket maps logical names to configured physical names, fallback to the key.
        assertEquals("prod-attachments", properties.resolveBucket("attachments"));
        assertEquals("prod-rag", properties.resolveBucket("rag-documents"));
        assertEquals("litetask-icons", properties.resolveBucket("icons"));
        assertEquals("unknown", properties.resolveBucket("unknown"));

        assertEquals(6, properties.allBuckets().size());
    }

    @Test
    public void putObject_delegatesUsingInputStreamRequestBody() {
        S3Client s3Client = mock(S3Client.class);
        S3Presigner presigner = mock(S3Presigner.class);
        S3ObjectStorageService service = new S3ObjectStorageService(s3Client, presigner);

        byte[] data = "hello".getBytes(StandardCharsets.UTF_8);
        InputStream input = new ByteArrayInputStream(data);
        service.putObject("bucket", "key", input, data.length, "text/plain");

        verify(s3Client).putObject(any(PutObjectRequest.class), any(RequestBody.class));
    }

    @Test
    public void getObject_returnsClientStream() {
        S3Client s3Client = mock(S3Client.class);
        S3Presigner presigner = mock(S3Presigner.class);
        S3ObjectStorageService service = new S3ObjectStorageService(s3Client, presigner);

        @SuppressWarnings("unchecked")
        ResponseInputStream<GetObjectResponse> stream = mock(ResponseInputStream.class);
        when(s3Client.getObject(any(GetObjectRequest.class))).thenReturn(stream);

        assertSame(stream, service.getObject("bucket", "key"));
    }

    @Test
    public void deleteObject_isIdempotentOn404() {
        S3Client s3Client = mock(S3Client.class);
        S3Presigner presigner = mock(S3Presigner.class);
        S3ObjectStorageService service = new S3ObjectStorageService(s3Client, presigner);

        S3Exception notFound = (S3Exception) S3Exception.builder().statusCode(404).build();
        doThrow(notFound).when(s3Client).deleteObject(any(DeleteObjectRequest.class));

        // 404 must not surface as an error — delete is idempotent.
        assertDoesNotThrow(() -> service.deleteObject("bucket", "key"));
    }

    @Test
    public void bucketExists_trueWhenHeadSucceeds_falseOn404() {
        S3Client s3Client = mock(S3Client.class);
        S3Presigner presigner = mock(S3Presigner.class);
        S3ObjectStorageService service = new S3ObjectStorageService(s3Client, presigner);

        when(s3Client.headBucket(any(HeadBucketRequest.class))).thenReturn(null);
        assertTrue(service.bucketExists("bucket"));

        S3Exception notFound = (S3Exception) S3Exception.builder().statusCode(404).build();
        doThrow(notFound).when(s3Client).headBucket(any(HeadBucketRequest.class));
        assertFalse(service.bucketExists("missing"));
    }

    @Test
    public void createBucket_skipsWhenAlreadyExists() {
        S3Client s3Client = mock(S3Client.class);
        S3Presigner presigner = mock(S3Presigner.class);
        S3ObjectStorageService service = new S3ObjectStorageService(s3Client, presigner);

        // Bucket exists -> no create call.
        when(s3Client.headBucket(any(HeadBucketRequest.class))).thenReturn(null);
        service.createBucket("bucket");
        verify(s3Client, never()).createBucket(any(CreateBucketRequest.class));
    }

    @Test
    public void createBucket_createsWhenMissing() {
        S3Client s3Client = mock(S3Client.class);
        S3Presigner presigner = mock(S3Presigner.class);
        S3ObjectStorageService service = new S3ObjectStorageService(s3Client, presigner);

        S3Exception notFound = (S3Exception) S3Exception.builder().statusCode(404).build();
        when(s3Client.headBucket(any(HeadBucketRequest.class))).thenThrow(notFound);
        service.createBucket("bucket");
        verify(s3Client).createBucket(any(CreateBucketRequest.class));
    }

    @Test
    public void generatePresignedGetUrl_returnsPresignedUri() throws Exception {
        S3Client s3Client = mock(S3Client.class);
        S3Presigner presigner = mock(S3Presigner.class);
        S3ObjectStorageService service = new S3ObjectStorageService(s3Client, presigner);

        PresignedGetObjectRequest presigned = mock(PresignedGetObjectRequest.class);
        when(presigned.url()).thenReturn(URI.create("http://s3.local/bucket/key?signed=1").toURL());
        when(presigner.presignGetObject(any(GetObjectPresignRequest.class))).thenReturn(presigned);

        URI url = service.generatePresignedGetUrl("bucket", "key", Duration.ofMinutes(5));
        assertEquals("http://s3.local/bucket/key?signed=1", url.toString());
    }
}
