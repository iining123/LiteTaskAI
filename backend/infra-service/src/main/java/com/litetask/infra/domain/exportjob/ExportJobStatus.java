package com.litetask.infra.domain.exportjob;

/**
 * Lifecycle of an export job.
 *
 * <pre>
 * QUEUED    job created, awaiting core-service consumption of export.issues.requested
 * RUNNING   core-service is generating the file (informational; not strictly required to transition)
 * SUCCESS   file generated and uploaded; bucket + object_key populated
 * FAILED    generation/upload failed (or requester lacked permission); error_message populated
 * CANCELLED cancelled by the requester or an admin (reserved for future use)
 * </pre>
 */
public enum ExportJobStatus {
    QUEUED, RUNNING, SUCCESS, FAILED, CANCELLED;

    public boolean isTerminal() {
        return this == SUCCESS || this == FAILED || this == CANCELLED;
    }
}
