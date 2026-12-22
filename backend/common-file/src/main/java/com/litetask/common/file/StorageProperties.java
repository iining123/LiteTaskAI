package com.litetask.common.file;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Object-storage configuration bound to {@code litetask.storage}.
 * <p>
 * {@code type} selects the implementation flavour (kept for documentation / future factory use);
 * the actual client is always built from the {@code s3} block below, which is compatible with
 * MinIO (dev) and AWS S3 (prod).
 */
@Data
@ConfigurationProperties(prefix = "litetask.storage")
public class StorageProperties {

    /** Storage flavour: {@code minio-s3} (dev), {@code seaweedfs-s3} (legacy), or {@code aws-s3}. */
    private String type = "minio-s3";

    /** Connection settings for the S3-compatible client (endpoint, region, credentials, path-style access). */
    private S3 s3 = new S3();

    /** Logical bucket name -> physical bucket name. Missing entries fall back to the key. */
    private Buckets buckets = new Buckets();

    /**
     * Connection settings for the S3-compatible client. The defaults target a local
     * MinIO-compatible store on {@code localhost:9000}.
     */
    @Data
    public static class S3 {
        /** Base URL of the S3-compatible service (MinIO / SeaweedFS in dev, AWS S3 in prod). */
        private String endpoint = "http://localhost:9000";
        /** AWS region used when building the client; required by the SDK even for non-AWS stores. */
        private String region = "us-east-1";
        /**
         * Access key ID. The default {@code "any"} is a placeholder: when the storage type is
         * {@code seaweedfs-s3} it is treated as "no explicit credentials" (anonymous access);
         * all other types always use the configured static credentials.
         */
        private String accessKey = "any";
        /** Secret access key paired with {@code accessKey}. */
        private String secretKey = "any";
        /** Required by MinIO / SeaweedFS; disable for AWS S3 virtual-host style. */
        private boolean pathStyleAccess = true;
        /**
         * Base URL that browsers use to reach the object store, e.g. {@code https://files.example.com}.
         * Presigned URLs are signed for this host. Leave blank when the store is reachable only on
         * an internal network (the Docker stack's {@code http://minio:9000}): downloads are then
         * streamed through the service instead of redirected.
         */
        private String publicEndpoint = "";
    }

    /** Endpoint presigned URLs are signed for: the public endpoint when set, else {@code s3.endpoint}. */
    public String presignEndpoint() {
        return hasText(s3.publicEndpoint) ? s3.publicEndpoint.trim() : s3.endpoint;
    }

    /**
     * Whether a presigned URL can be handed to a browser. True for AWS S3 (public by design) and
     * for any store with an explicit {@code public-endpoint}; false for an internal-only MinIO.
     */
    public boolean presignedUrlsReachableByClients() {
        return "aws-s3".equals(type) || hasText(s3.publicEndpoint);
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    /**
     * Physical bucket names keyed by the logical bucket name used by the application
     * (see {@link StorageProperties#resolveBucket(String)}). Missing entries fall back to the key.
     */
    @Data
    public static class Buckets {
        /** Physical bucket name for the {@code attachments} logical bucket. */
        private String attachments = "litetask-attachments";
        /** Physical bucket name for the {@code icons} logical bucket. */
        private String icons = "litetask-icons";
        /** Physical bucket name for the {@code avatars} logical bucket. */
        private String avatars = "litetask-avatars";
        /** Physical bucket name for the {@code exports} logical bucket. */
        private String exports = "litetask-exports";
        /** Physical bucket name for the {@code rag-documents} logical bucket. */
        private String ragDocuments = "litetask-rag-documents";
        /** Physical bucket name for the {@code temp} logical bucket. */
        private String temp = "litetask-temp";
    }

    /** Resolves a logical bucket name to its configured physical name. */
    public String resolveBucket(String logical) {
        Map<String, String> all = new LinkedHashMap<>();
        all.put("attachments", buckets.attachments);
        all.put("icons", buckets.icons);
        all.put("avatars", buckets.avatars);
        all.put("exports", buckets.exports);
        all.put("rag-documents", buckets.ragDocuments);
        all.put("temp", buckets.temp);
        return all.getOrDefault(logical, logical);
    }

    /** All physical bucket names that should exist on startup. */
    public java.util.Collection<String> allBuckets() {
        return java.util.List.of(
                buckets.attachments, buckets.icons, buckets.avatars,
                buckets.exports, buckets.ragDocuments, buckets.temp);
    }
}
