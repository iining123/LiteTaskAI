package com.litetask.infra.infrastructure.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.litetask.infra.domain.email.EmailLogEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * MyBatis-Plus mapper for {@link EmailLogEntity}, persisted in the {@code email_logs} table.
 * <p>
 * Tracks the send lifecycle of every email. Event-driven sends are deduped at the database via the
 * partial unique index {@code uniq_email_logs_idempotency} (see {@link #insertSendingOnConflictIgnore});
 * {@link #claimStaleSendingLock} reclaims logs stuck in SENDING past a staleness threshold so a
 * crashed send can be resumed.
 */
@Mapper
public interface EmailLogMapper extends BaseMapper<EmailLogEntity> {

    /**
     * Inserts a SENDING email log, atomically no-op'ing on the partial unique index
     * {@code uniq_email_logs_idempotency (event_id) WHERE status IN ('SUCCESS', 'SENDING')} so concurrent duplicate
     * processing records at most one sending or success per event. FAILED logs are updated in-place.
     *
     * <p>Timestamps are set by the caller — the {@code AuditMetaObjectHandler} only applies to
     * MyBatis-Plus insert methods, not raw {@code @Insert}.
     */
    @Insert("INSERT INTO email_logs (id, to_email, subject, body, type, status, error_message, "
            + "event_id, sent_at, created_at, updated_at) "
            + "VALUES (#{id}, #{toEmail}, #{subject}, #{body}, #{type}, #{status}, #{errorMessage}, "
            + "#{eventId}, #{sentAt}, #{createdAt}, #{updatedAt}) "
            + "ON CONFLICT (event_id) WHERE status IN ('SUCCESS', 'SENDING') DO NOTHING")
    int insertSendingOnConflictIgnore(EmailLogEntity entity);

    /** Updates the status of one email log (and its error message / sent-at fields) in place. */
    @Update("UPDATE email_logs SET status = #{status}, error_message = #{errorMessage}, sent_at = #{sentAt}, updated_at = #{updatedAt} WHERE id = #{id}")
    int updateStatus(EmailLogEntity entity);

    /**
     * Returns one SUCCESS or SENDING email log for {@code eventId} (dedupe probe), or {@code null}
     * if none exists.
     */
    @Select("SELECT * FROM email_logs WHERE event_id = #{eventId} AND status IN ('SUCCESS', 'SENDING') LIMIT 1")
    EmailLogEntity findActiveByEventId(@Param("eventId") UUID eventId);

    /**
     * Reclaims a SENDING email log that has not progressed since {@code staleThreshold}: stamps
     * {@code updated_at} to {@code now} and returns 1 if reclaimed, 0 if the row was already past
     * SENDING or was updated more recently (no-op).
     */
    @Update("UPDATE email_logs SET updated_at = #{now} WHERE id = #{id} AND status = 'SENDING' AND updated_at <= #{staleThreshold}")
    int claimStaleSendingLock(@Param("id") UUID id, @Param("staleThreshold") LocalDateTime staleThreshold, @Param("now") LocalDateTime now);
}
