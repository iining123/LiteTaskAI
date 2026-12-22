package com.litetask.core.controller;

import com.litetask.core.application.retention.RetentionPurgeBacklogService;
import com.litetask.core.dto.response.PurgeBacklogResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal retention-purge backlog endpoint (plan §16.2). Returns a read-only count of
 * expired-but-not-yet-purged rows per resource type - the dry-run / shadow-check an operator uses
 * before enabling the real purge. It does NOT trigger a purge (no public "run purge" API).
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/internal/api/v1/retention")
@Tag(name = "Core - Internal Retention", description = "Internal retention-purge backlog (service-to-service / ops)")
public class RetentionPurgeController {

    private final RetentionPurgeBacklogService backlogService;

    @GetMapping("/purge/backlog")
    @Operation(summary = "Purge backlog report (dry-run)",
            description = "Read-only count of expired-but-not-yet-purged rows per resource type "
                    + "(deleted_at IS NOT NULL AND purge_after <= now). Does NOT trigger a purge.")
    public PurgeBacklogResponse backlog() {
        return backlogService.backlog();
    }
}
