package com.litetask.infra.application.file;

import java.io.InputStream;
import java.net.URI;

/**
 * Outcome of a download request. The controller branches on the concrete type:
 * {@link StreamDownload} for small files proxied through infra-service, {@link PresignedDownload}
 * (HTTP 302) for large files downloaded directly from object storage.
 */
public sealed interface DownloadResult permits DownloadResult.StreamDownload, DownloadResult.PresignedDownload {

    /** Stream the object bytes through the service. */
    record StreamDownload(InputStream stream, String filename, String contentType, long size) implements DownloadResult {}

    /** Redirect the client to a short-lived presigned URL. */
    record PresignedDownload(URI uri) implements DownloadResult {}
}
