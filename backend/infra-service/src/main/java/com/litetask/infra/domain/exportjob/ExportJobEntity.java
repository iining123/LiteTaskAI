package com.litetask.infra.domain.exportjob;

import com.baomidou.mybatisplus.annotation.TableName;
import com.litetask.common.db.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Persistent record of an async export job. infra-service owns the row (create / status / download)
 * but core-service generates the file and reports back via {@code export.issues.completed/failed};
 * the bucket + object_key populated on completion let the download endpoint stream directly from
 * object storage.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(callSuper = true)
@TableName("export_jobs")
public class ExportJobEntity extends BaseEntity {
    /** ID of the workspace the export belongs to. */
    private UUID workspaceId;
    /** ID of the project being exported. */
    private UUID projectId;
    /** ID of the user who requested the export. */
    private UUID requesterId;
    /** Currently always "ISSUES"; kept as a column to allow other export types later. */
    private String exportType;
    /** "CSV" | "XLSX". */
    private String format;
    /** Serialised {@code ExportFilters} snapshot (String ↔ JSONB column). */
    private String filtersJson;
    /** {@link ExportJobStatus} name. */
    private String status;
    /** Progress indicator for the export. */
    private Integer progress;
    /** Total number of rows to export. */
    private Long totalRows;
    /** Number of rows exported so far. */
    private Long exportedRows;
    /** ID of the generated file asset (set on success). */
    private UUID fileId;
    /** Object-storage bucket holding the exported file. */
    private String bucket;
    /** Object-storage key of the exported file. */
    private String objectKey;
    /** Download filename of the exported file. */
    private String filename;
    /** Size of the exported file in bytes. */
    private Long sizeBytes;
    /** Error detail when the export failed. */
    private String errorMessage;
    /** When the export started. */
    private LocalDateTime startedAt;
    /** When the export finished. */
    private LocalDateTime finishedAt;
}
