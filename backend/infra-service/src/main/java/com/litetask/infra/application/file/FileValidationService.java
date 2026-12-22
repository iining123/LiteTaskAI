package com.litetask.infra.application.file;

import com.litetask.common.core.exception.BizException;
import com.litetask.infra.domain.exception.InfraErrorCode;
import com.litetask.infra.domain.file.FileCategory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

/**
 * Validates uploaded files per {@link FileCategory}: size limits, MIME allow-lists, forbidden
 * extensions and path-traversal sanitization. Also computes the sha256 digest used for
 * deduplication and auditing.
 * <p>
 * Limits follow the project plan: default 20MB, project document 50MB, avatar/icon 5MB.
 */
@Service
public class FileValidationService {

    private static final long MB = 1024L * 1024L;
    private static final long DEFAULT_MAX = 20L * MB;
    private static final long DOCUMENT_MAX = 50L * MB;
    private static final long IMAGE_MAX = 5L * MB;

    /** Forbidden everywhere, regardless of category. */
    private static final Set<String> FORBIDDEN_EXTENSIONS = Set.of(
            "exe", "bat", "sh", "jar", "class", "dll", "com", "cmd", "ps1", "scr", "vbs");

    private static final Set<String> IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "webp");
    private static final Set<String> IMAGE_MIME = Set.of("image/png", "image/jpeg", "image/webp");

    private static final Set<String> DOCUMENT_EXTENSIONS = Set.of("txt", "md", "markdown", "pdf", "docx");
    private static final Set<String> DOCUMENT_MIME = Set.of(
            "text/plain", "text/markdown", "application/pdf",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document");

    /** Result of validation — carries everything the upload pipeline needs. */
    public record ValidatedFile(
            /** Sanitized basename, with any directory path stripped. */
            String filename,
            /** Effective content type (declared by the client or inferred from the extension). */
            String contentType,
            /** Payload size in bytes. */
            long size,
            /** Hex-encoded SHA-256 of the payload, used for dedup and auditing. */
            String sha256,
            /** Full payload bytes, kept in memory for the object-storage write. */
            byte[] content
    ) {}

    /**
     * Validates a multipart upload against the category's size/MIME/extension rules, sanitizes the
     * filename (path-traversal hardening) and computes the payload's sha256 digest.
     *
     * @param file the multipart upload payload
     * @param category the {@link FileCategory} governing the limits
     * @return the validated file with the sanitized filename, effective content type, size, sha256
     *         and full payload bytes
     * @throws BizException on empty/oversize payload, forbidden or disallowed extension, MIME
     *         mismatch, invalid filename, or read failure
     */
    public ValidatedFile validate(MultipartFile file, FileCategory category) {
        if (file == null || file.isEmpty()) {
            throw new BizException(InfraErrorCode.VALIDATION_FAILED, "Uploaded file is empty");
        }

        long size = file.getSize();
        validateSize(category, size);

        String rawName = file.getOriginalFilename();
        String filename = sanitizeFilename(rawName);
        String extension = extensionOf(filename);

        validateExtension(category, extension);

        String declaredType = file.getContentType();
        String effectiveType = resolveContentType(category, declaredType, extension);
        validateMimeType(category, effectiveType, extension);

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "Failed to read uploaded file");
        }
        if (bytes.length != size) {
            // Defensive: multipart size hint must match actual payload.
            size = bytes.length;
            validateSize(category, size);
        }
        String sha256 = sha256Hex(bytes);

        return new ValidatedFile(filename, effectiveType, size, sha256, bytes);
    }

    void validateSize(FileCategory category, long size) {
        long limit = switch (category) {
            case PROJECT_DOCUMENT -> DOCUMENT_MAX;
            case AVATAR, ICON -> IMAGE_MAX;
            default -> DEFAULT_MAX;
        };
        if (size <= 0) {
            throw new BizException(InfraErrorCode.VALIDATION_FAILED, "Uploaded file is empty");
        }
        if (size > limit) {
            throw new BizException(InfraErrorCode.FILE_TOO_LARGE,
                    "File size " + size + " exceeds limit " + limit + " for category " + category);
        }
    }

    String sanitizeFilename(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            throw new BizException(InfraErrorCode.FILENAME_INVALID, "Filename is missing");
        }
        // Path-traversal hardening: reject control chars and traversal sequences, then strip any path.
        if (rawName.indexOf('\0') >= 0 || rawName.contains("..")) {
            throw new BizException(InfraErrorCode.FILENAME_INVALID, "Filename contains illegal characters");
        }
        String name = rawName.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        if (name.isBlank() || name.equals(".") || name.equals("..")) {
            throw new BizException(InfraErrorCode.FILENAME_INVALID, "Filename is invalid");
        }
        return name;
    }

    private void validateExtension(FileCategory category, String extension) {
        if (FORBIDDEN_EXTENSIONS.contains(extension)) {
            throw new BizException(InfraErrorCode.FORBIDDEN_EXTENSION, "Extension ." + extension + " is not allowed");
        }
        Set<String> allowed = switch (category) {
            case AVATAR, ICON -> IMAGE_EXTENSIONS;
            case PROJECT_DOCUMENT -> DOCUMENT_EXTENSIONS;
            default -> null; // unrestricted beyond the forbidden set
        };
        if (allowed != null && !allowed.contains(extension)) {
            throw new BizException(InfraErrorCode.FORBIDDEN_EXTENSION,
                    "Extension ." + extension + " is not allowed for category " + category);
        }
    }

    /**
     * Resolves the effective content type. Browsers sometimes send {@code application/octet-stream}
     * (or nothing) for types they do not know; in that case we infer from the extension so that
     * document/avatar MIME checks remain meaningful.
     */
    private String resolveContentType(FileCategory category, String declared, String extension) {
        if (declared != null && !declared.isBlank() && !"application/octet-stream".equalsIgnoreCase(declared)) {
            return declared.toLowerCase();
        }
        return inferMime(extension);
    }

    private void validateMimeType(FileCategory category, String contentType, String extension) {
        Set<String> allowed = switch (category) {
            case AVATAR, ICON -> IMAGE_MIME;
            case PROJECT_DOCUMENT -> DOCUMENT_MIME;
            default -> null;
        };
        if (allowed == null) {
            return;
        }
        if (contentType == null || !allowed.contains(contentType.toLowerCase())) {
            throw new BizException(InfraErrorCode.INVALID_MIME_TYPE,
                    "MIME type " + contentType + " is not allowed for category " + category);
        }
    }

    private String extensionOf(String filename) {
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return "";
        }
        return filename.substring(dot + 1).toLowerCase();
    }

    private String inferMime(String extension) {
        return switch (extension) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "txt" -> "text/plain";
            case "md", "markdown" -> "text/markdown";
            case "pdf" -> "application/pdf";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            default -> "application/octet-stream";
        };
    }

    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new BizException(InfraErrorCode.STORAGE_ERROR, "SHA-256 unavailable");
        }
    }

    /** Generates the multipart filename for a freshly generated id (used by object-key factory tests). */
    public static String suffixedName(UUID id, String filename) {
        return id + "-" + filename;
    }
}
