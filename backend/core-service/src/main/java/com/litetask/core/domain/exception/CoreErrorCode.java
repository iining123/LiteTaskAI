package com.litetask.core.domain.exception;

import com.litetask.common.core.exception.ErrorCode;
import com.litetask.common.web.exception.HttpStatusAware;
import org.springframework.http.HttpStatus;

/**
 * Core business error codes.
 *
 * <p>Implements {@link HttpStatusAware} so a code can declare the exact HTTP status
 * {@code GlobalExceptionHandler} should surface. The default {@link #getHttpStatus()} returns
 * {@code null}, which lets the handler fall back to its business-code prefix mapping (e.g.
 * {@code 403001 -> 403}, {@code 409001 -> 409}). Only codes whose intended status is NOT
 * representable by the prefix switch override {@link #getHttpStatus()}.
 *
 * <p>{@link #RESOURCE_RESTORE_EXPIRED} is the canonical case: its business code is {@code 410001},
 * but {@code GlobalExceptionHandler.resolveHttpStatus} has no {@code 410} branch and would
 * otherwise fall through to {@link HttpStatus#OK} (HTTP 200 + error body). It therefore overrides
 * {@link #getHttpStatus()} to return {@link HttpStatus#GONE}. The restore-expired tests assert both
 * the real HTTP 410 status AND the {@code 410001} business code, so they do not rely on the
 * {@code 410xxx} prefix being recognized.
 */
public enum CoreErrorCode implements ErrorCode, HttpStatusAware {
    /** Business code {@code 400001}, message "Validation failed": a request failed validation. */
    VALIDATION_FAILED(400001, "Validation failed"),
    /** Business code {@code 401001}, message "Unauthorized": the caller is not authenticated. */
    UNAUTHORIZED(401001, "Unauthorized"),
    /** Business code {@code 403001}, message "Permission denied": the caller is authenticated but lacks permission. */
    FORBIDDEN(403001, "Permission denied"),
    /** Business code {@code 404001}, message "Resource not found": generic resource not found. */
    RESOURCE_NOT_FOUND(404001, "Resource not found"),
    /** Business code {@code 404001}, message "Workspace not found": the referenced workspace does not exist. */
    WORKSPACE_NOT_FOUND(404001, "Workspace not found"),
    /** Business code {@code 404001}, message "Project not found": the referenced project does not exist. */
    PROJECT_NOT_FOUND(404001, "Project not found"),
    /** Business code {@code 404001}, message "User profile not found": the referenced user profile does not exist. */
    USER_PROFILE_NOT_FOUND(404001, "User profile not found"),
    /** Business code {@code 404001}, message "Member not found": the referenced workspace or project member does not exist. */
    MEMBER_NOT_FOUND(404001, "Member not found"),
    /** Business code {@code 404001}, message "Comment not found": the referenced comment does not exist. */
    COMMENT_NOT_FOUND(404001, "Comment not found"),
    /** Business code {@code 409001}, message "Member already exists": the member is already part of the workspace or project. */
    MEMBER_ALREADY_EXISTS(409001, "Member already exists"),
    /** Business code {@code 409001}, message "Project identifier already exists in this workspace": duplicate project identifier. */
    PROJECT_IDENTIFIER_DUPLICATE(409001, "Project identifier already exists in this workspace"),
    /** Business code {@code 400001}, message "Bad request": generic bad request. */
    BAD_REQUEST(400001, "Bad request"),
    // Parent (project / workspace) of a resource being restored is itself soft-deleted, so the
    // child cannot be restored until the parent is restored first. 409 via the 409 prefix.
    /**
     * Business code {@code 409001}, message "Parent resource is deleted; restore the parent first":
     * the parent of a resource being restored is itself soft-deleted.
     */
    PARENT_RESOURCE_DELETED(409001, "Parent resource is deleted; restore the parent first"),
    // The 30-day restore window has expired (now >= purge_after). The 410 prefix is intentionally
    // NOT relied upon (the GlobalExceptionHandler prefix switch has no 410 branch and would default
    // to HTTP 200); this constant overrides HttpStatusAware to return HttpStatus.GONE.
    /**
     * Business code {@code 410001}, message "Resource restore window has expired": the recoverable
     * delete's 30-day restore window has passed. Overrides {@link #getHttpStatus()} to return
     * {@link HttpStatus#GONE}.
     */
    RESOURCE_RESTORE_EXPIRED(410001, "Resource restore window has expired") {
        @Override
        public HttpStatus getHttpStatus() {
            return HttpStatus.GONE;
        }
    };

    private final int code;
    private final String message;

    CoreErrorCode(int code, String message) {
        this.code = code;
        this.message = message;
    }

    @Override
    public int getCode() {
        return code;
    }

    @Override
    public String getMessage() {
        return message;
    }

    /**
     * Default: no explicit HTTP status. {@code GlobalExceptionHandler} falls back to the
     * business-code prefix mapping. Overridden by constants (e.g.
     * {@link #RESOURCE_RESTORE_EXPIRED}) whose status cannot be derived from the prefix.
     */
    @Override
    public HttpStatus getHttpStatus() {
        return null;
    }
}
