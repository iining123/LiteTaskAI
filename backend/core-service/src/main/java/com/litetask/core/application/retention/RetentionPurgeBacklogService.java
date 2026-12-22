package com.litetask.core.application.retention;

import com.litetask.common.db.retention.RetentionClock;
import com.litetask.core.dto.response.PurgeBacklogResponse;
import com.litetask.core.infrastructure.mapper.RetentionPurgeMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * Read-only purge-backlog report (plan §16.2). Counts expired-but-not-yet-purged rows per resource
 * type so an operator can dry-run / shadow-check before enabling the real purge. Does NOT trigger a
 * purge - it only reads the counts the next run would claim.
 */
@Service
@RequiredArgsConstructor
public class RetentionPurgeBacklogService {

    private final RetentionPurgeMapper retentionPurgeMapper;
    private final RetentionClock retentionClock;

    /**
     * Counts expired-but-not-yet-purged rows per resource type (workspace, project, issue, comment,
     * state, label) as of the current {@link RetentionClock} instant. Read-only: never claims or
     * deletes rows, so it can be used to shadow-check the backlog before real purge is enabled.
     *
     * @return per-type backlog counts plus the {@code now} instant they were computed against
     */
    public PurgeBacklogResponse backlog() {
        Instant now = retentionClock.now();
        return new PurgeBacklogResponse(
                retentionPurgeMapper.countExpiredWorkspaces(now),
                retentionPurgeMapper.countExpiredProjects(now),
                retentionPurgeMapper.countExpiredIssues(now),
                retentionPurgeMapper.countExpiredComments(now),
                retentionPurgeMapper.countExpiredStates(now),
                retentionPurgeMapper.countExpiredLabels(now),
                now);
    }
}
