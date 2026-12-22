package com.litetask.infra.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.infra.domain.exportjob.ExportJobEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for {@link ExportJobEntity}, persisted in the {@code export_jobs} table.
 * <p>
 * Tracks CSV export jobs (QUEUED/RUNNING/SUCCESS/FAILED/CANCELLED). The custom methods are the
 * purge-derived-data cleanup path (plan §3.6 / §9.4): they cancel in-flight exports under a purged
 * workspace/project and locate completed exports whose S3 object needs durable cleanup. Raw SQL
 * (no MyBatis-Plus Wrapper) keeps them free of the lambda cache and unit-testable.
 */
@Mapper
public interface ExportJobMapper extends BaseMapper<ExportJobEntity> {

    // --- purge-derived-data cleanup (plan §3.6 / §9.4) ---
    // Raw SQL (no Wrapper) so these run without the MyBatis-Plus lambda cache and are unit-testable.

    /** Cancels QUEUED/RUNNING export jobs under a workspace (idempotent via the status guard). */
    @Update("UPDATE export_jobs SET status = 'CANCELLED', error_message = #{reason}, updated_at = #{updatedAt} "
            + "WHERE workspace_id = #{workspaceId} AND status IN ('QUEUED','RUNNING')")
    int cancelByWorkspace(@Param("workspaceId") UUID workspaceId,
                          @Param("reason") String reason,
                          @Param("updatedAt") LocalDateTime updatedAt);

    /** Cancels QUEUED/RUNNING export jobs under a project (idempotent via the status guard). */
    @Update("UPDATE export_jobs SET status = 'CANCELLED', error_message = #{reason}, updated_at = #{updatedAt} "
            + "WHERE project_id = #{projectId} AND status IN ('QUEUED','RUNNING')")
    int cancelByProject(@Param("projectId") UUID projectId,
                        @Param("reason") String reason,
                        @Param("updatedAt") LocalDateTime updatedAt);

    /** Completed exports under a workspace whose S3 object needs durable cleanup. */
    @Select("SELECT * FROM export_jobs WHERE workspace_id = #{workspaceId} "
            + "AND status = 'SUCCESS' AND bucket IS NOT NULL AND object_key IS NOT NULL")
    List<ExportJobEntity> selectSuccessByWorkspace(@Param("workspaceId") UUID workspaceId);

    /** Completed exports under a project whose S3 object needs durable cleanup. */
    @Select("SELECT * FROM export_jobs WHERE project_id = #{projectId} "
            + "AND status = 'SUCCESS' AND bucket IS NOT NULL AND object_key IS NOT NULL")
    List<ExportJobEntity> selectSuccessByProject(@Param("projectId") UUID projectId);
}
