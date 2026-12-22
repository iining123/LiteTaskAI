package com.litetask.common.file.config;

import com.litetask.common.file.ObjectStorageService;
import com.litetask.common.file.S3ObjectStorageService;
import com.litetask.common.file.StorageProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;

/**
 * Auto-configuration exposing the common-file object-storage beans to the rest of the application.
 * <p>
 * Binds {@link StorageProperties} under the {@code litetask.storage} prefix and provides an AWS SDK v2
 * {@link S3Client}, an {@link S3Presigner}, and the single {@link ObjectStorageService}
 * (an {@link S3ObjectStorageService}) used by business code. Both SDK clients are built from the same
 * endpoint, region, path-style setting, and credentials.
 * <p>
 * Credential selection is flavour-dependent: when the type is {@code seaweedfs-s3} with no explicit
 * credentials (the default access/secret key {@code "any"}), anonymous S3 access is used; every other
 * combination uses the configured static credentials. A {@link BucketInitializer} runner creates all
 * configured buckets on startup, best-effort.
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(StorageProperties.class)
@RequiredArgsConstructor
public class CommonFileAutoConfiguration {

    private final StorageProperties properties;

    /** Builds the credentials provider for the configured storage flavour. */
    private AwsCredentialsProvider credentialsProvider() {
        StorageProperties.S3 s3 = properties.getS3();
        boolean explicitCredentials = hasText(s3.getAccessKey()) && hasText(s3.getSecretKey())
                && !"any".equals(s3.getAccessKey());
        if (!"seaweedfs-s3".equals(properties.getType()) || explicitCredentials) {
            return StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(s3.getAccessKey(), s3.getSecretKey()));
        }
        log.info("Object storage type='{}' with no explicit credentials — using anonymous S3 access "
                + "(suitable for legacy SeaweedFS S3 Gateway without identity config).", properties.getType());
        return AnonymousCredentialsProvider.create();
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    @Bean
    public S3Client s3Client() {
        StorageProperties.S3 s3 = properties.getS3();
        S3Configuration serviceConfig = S3Configuration.builder()
                .pathStyleAccessEnabled(s3.isPathStyleAccess())
                .build();
        return S3Client.builder()
                .endpointOverride(URI.create(s3.getEndpoint()))
                .region(Region.of(s3.getRegion()))
                .credentialsProvider(credentialsProvider())
                .serviceConfiguration(serviceConfig)
                .build();
    }

    @Bean
    public S3Presigner s3Presigner() {
        StorageProperties.S3 s3 = properties.getS3();
        S3Configuration serviceConfig = S3Configuration.builder()
                .pathStyleAccessEnabled(s3.isPathStyleAccess())
                .build();
        // Sign for the host the browser will call; the signature covers the Host header, so the
        // internal endpoint cannot simply be rewritten afterwards.
        return S3Presigner.builder()
                .endpointOverride(URI.create(properties.presignEndpoint()))
                .region(Region.of(s3.getRegion()))
                .credentialsProvider(credentialsProvider())
                .serviceConfiguration(serviceConfig)
                .build();
    }

    @Bean
    public ObjectStorageService objectStorageService(S3Client s3Client, S3Presigner s3Presigner) {
        return new S3ObjectStorageService(s3Client, s3Presigner);
    }

    /**
     * Ensures every configured bucket exists. Best-effort: if the object store is unreachable at
     * startup the application still boots — buckets are created lazily on first write failure in
     * practice, and this only logs a warning.
     */
    @Bean
    public BucketInitializer bucketInitializer(ObjectStorageService objectStorageService) {
        return new BucketInitializer(objectStorageService, properties);
    }

    /**
     * Application runner that creates every bucket configured in {@link StorageProperties} at
     * startup. Best-effort: bucket creation failures are logged as warnings and do not stop the
     * application from booting.
     */
    @Slf4j
    @RequiredArgsConstructor
    public static class BucketInitializer implements org.springframework.boot.ApplicationRunner {
        private final ObjectStorageService objectStorageService;
        private final StorageProperties properties;

        @Override
        public void run(org.springframework.boot.ApplicationArguments args) {
            for (String bucket : properties.allBuckets()) {
                try {
                    objectStorageService.createBucket(bucket);
                    log.info("Ensured object-storage bucket exists: {}", bucket);
                } catch (Exception e) {
                    log.warn("Could not ensure bucket '{}' exists at startup (continuing): {}", bucket, e.getMessage());
                }
            }
        }
    }
}
