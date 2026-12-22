package com.litetask.infra.application.exportjob;

import java.io.InputStream;

/**
 * Result of an export download request — the object byte stream plus the metadata the controller
 * needs to set response headers. The stream is opened against the exports bucket and the caller is
 * responsible for closing it.
 */
public record ExportDownloadResult(
        InputStream stream,
        String filename,
        String contentType,
        long size
) {}
