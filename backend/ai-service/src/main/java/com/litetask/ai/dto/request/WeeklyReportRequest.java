package com.litetask.ai.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

/**
 * Request body for the weekly report generation operation. Carries caller-supplied
 * summaries of recent project activity and issues used to compose the report.
 */
@Schema(name = "WeeklyReportRequest", description = "Caller-supplied summaries used to compose the weekly report")
public record WeeklyReportRequest(
        @Schema(description = "Recent project activity summary", maxLength = 16000)
        @Size(max = 16000) String activitySummary,

        @Schema(description = "Recent issues summary", maxLength = 8000)
        @Size(max = 8000) String issuesSummary
) {
}
