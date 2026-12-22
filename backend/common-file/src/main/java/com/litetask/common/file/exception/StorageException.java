package com.litetask.common.file.exception;

/**
 * Unchecked exception raised by {@link com.litetask.common.file.ObjectStorageService}
 * implementations to wrap transport / SDK errors.
 */
public class StorageException extends RuntimeException {

    /**
     * Creates a {@code StorageException} with the given message.
     *
     * @param message detail message describing the storage failure
     */
    public StorageException(String message) {
        super(message);
    }

    /**
     * Creates a {@code StorageException} wrapping the underlying transport / SDK error.
     *
     * @param message detail message describing the storage failure
     * @param cause   the underlying cause of the failure
     */
    public StorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
