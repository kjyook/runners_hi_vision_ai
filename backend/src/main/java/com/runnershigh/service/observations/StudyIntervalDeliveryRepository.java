package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.intervals.StudyIntervalSyncWire;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.runnershigh.service.aggregation.AggregationSupport.canonical;
import static com.runnershigh.service.aggregation.AggregationSupport.ms;
import static com.runnershigh.service.messaging.ObservationMessageBroker.Lane.INTERVAL;
import static com.runnershigh.service.observations.ObservationValues.json;
import static com.runnershigh.service.observations.ObservationValues.object;

/** Persists delivery authority and keeps a bounded copy of pending packets for broker recovery. */
final class StudyIntervalDeliveryRepository {
    private static final long RECOVERY_DELAY_MS = Duration.ofSeconds(30).toMillis();
    private static final long RECHECK_CONFIRMED_MS = Duration.ofMinutes(2).toMillis();
    private static final long RECOVERY_RETENTION_MS = Duration.ofDays(1).toMillis();
    private static final long MAX_PENDING_BYTES_PER_STUDENT_DAY = 8L * 1024 * 1024;
    record Recovery(String id, int generation, long due, long expires) {}
    record Backlog(long count, Long oldestReceivedAt) {}
    record Delivery(String id, String hash, String facilityId, String studentId, String deviceId,
            AccountPrincipal actor, String authorityHash, Long publishedAt, Map<String, Object> result, boolean retryable, int generation, boolean staged, boolean requiresGrant) {
        boolean terminal() { return result != null && !retryable; }
        boolean needsPublish(long now) { return publishedAt == null || publishedAt <= publicationCutoff(now); }
        boolean canRefreshAuthority(long now) { return !terminal() && (retryable || needsPublish(now)); }
        boolean ownedBy(AccountPrincipal requestActor, Map<String,Object> scope) {
            return actor.accountId().equals(requestActor.accountId()) && facilityId.equals(scope.get("facilityId"))
                    && studentId.equals(scope.get("studentId")) && deviceId.equals(scope.get("deviceId"));
        }
    }

    private final JdbcTemplate jdbc;
    StudyIntervalDeliveryRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    Delivery reserve(SessionBoundTransactions.Context ctx, AccountPrincipal actor, Map<String,Object> batch,
            String deliveryId, String hash, byte[] payload) {
        ctx.requireJdbc(jdbc);
        var scope = object(batch.get("scope"));
        var current = find(deliveryId);
        if (settledOrStaged(current, actor, scope, hash)) return refreshAuthority(ctx, current, actor, scope, hash);

        String date = (String) object(batch.get("period")).get("serviceDate");
        var facility = scope.get("facilityId");
        var student = scope.get("studentId");
        // Take the student/day guard before inserting or updating any per-delivery row.
        jdbc.update("""
                INSERT INTO rhv_study_sync_control(facility_id,student_id,service_date) VALUES(?,?,?)
                ON DUPLICATE KEY UPDATE student_id=student_id
                """, facility, student, date);
        jdbc.queryForList("""
                SELECT student_id FROM rhv_study_sync_control WHERE facility_id=? AND student_id=? AND service_date=? FOR UPDATE
                """, facility, student, date);
        current = find(deliveryId);
        if (settledOrStaged(current, actor, scope, hash)) return refreshAuthority(ctx, current, actor, scope, hash);
        long size = jdbc.queryForObject("""
                SELECT COALESCE(SUM(OCTET_LENGTH(delivery_recovery_payload)),0)
                FROM rhv_study_interval_delivery WHERE facility_id=? AND student_id=? AND service_date=?
                  AND delivery_recovery_payload IS NOT NULL
                """, Long.class, facility, student, date);
        if (size + payload.length > MAX_PENDING_BYTES_PER_STUDENT_DAY) return null;

        long now = ctx.now().toEpochMilli();
        if (current == null) {
            var window = object(batch.get("window"));
            jdbc.update("""
                    INSERT INTO rhv_study_interval_delivery
                        (delivery_id,interval_revision,account_id,facility_id,student_id,device_id,capture_stream_id,
                         session_id,service_date,window_start_ms,window_end_ms,received_at_ms,submission_hash,
                         delivery_login_id,delivery_auth_version,delivery_issued_at_ms,delivery_session_hash,
                         delivery_recovery_payload,delivery_recovery_due_ms,delivery_recovery_expires_ms)
                    VALUES (?,-1,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    ON DUPLICATE KEY UPDATE delivery_id=delivery_id
                    """, deliveryId, actor.accountId(), facility, student, scope.get("deviceId"),
                    scope.get("captureStreamId"), scope.get("sessionId"), date, ms(window.get("start")),
                    ms(window.get("end")), now, hash, actor.loginId(), actor.authVersion(),
                    actor.issuedAt().toEpochMilli(), ctx.sessionKeyHash(), payload, now + RECOVERY_DELAY_MS,
                    now + RECOVERY_RETENTION_MS);
        } else {
            jdbc.update("""
                    UPDATE rhv_study_interval_delivery
                    SET delivery_recovery_payload=?,delivery_recovery_due_ms=?,delivery_recovery_expires_ms=?
                    WHERE delivery_id=? AND submission_hash=? AND delivery_recovery_payload IS NULL
                      AND (delivery_result_json IS NULL OR delivery_retryable=TRUE)
                    """, payload, now + RECOVERY_DELAY_MS, now + RECOVERY_RETENTION_MS, deliveryId, hash);
        }
        return refreshAuthority(ctx, find(deliveryId), actor, scope, hash);
    }

    private static boolean settledOrStaged(Delivery record, AccountPrincipal actor, Map<String,Object> scope, String hash) {
        return record != null && (record.terminal() || record.staged()
                || !record.hash().equals(hash) || !record.ownedBy(actor, scope));
    }

    private Delivery refreshAuthority(SessionBoundTransactions.Context ctx, Delivery record, AccountPrincipal actor,
            Map<String,Object> scope, String hash) {
        long now = ctx.now().toEpochMilli();
        String authorityHash = ctx.sessionKeyHash();
        boolean authorityUnchanged = record.authorityHash().equals(authorityHash)
                && record.actor().authVersion() == actor.authVersion()
                && record.actor().loginId().equals(actor.loginId());
        if ((authorityUnchanged && !record.requiresGrant()) || !record.canRefreshAuthority(now)
                || !record.hash().equals(hash) || !record.ownedBy(actor, scope)) return record;

        jdbc.update("""
                UPDATE rhv_study_interval_delivery
                SET delivery_login_id=?,delivery_auth_version=?,delivery_issued_at_ms=?,delivery_session_hash=?,
                    delivery_published_at_ms=NULL,delivery_generation=delivery_generation+1,
                    delivery_recovery_due_ms=IF(delivery_recovery_requires_grant,LEAST(delivery_recovery_expires_ms,?),delivery_recovery_due_ms),
                    delivery_recovery_requires_grant=FALSE
                WHERE delivery_id=? AND submission_hash=? AND delivery_generation=?
                    AND account_id=? AND facility_id=? AND student_id=? AND device_id=?
                    AND (delivery_result_json IS NULL OR delivery_retryable=TRUE)
                    AND (delivery_retryable=TRUE OR delivery_published_at_ms IS NULL OR delivery_published_at_ms<=?)
                """, actor.loginId(), actor.authVersion(), actor.issuedAt().toEpochMilli(), authorityHash, now + RECOVERY_DELAY_MS,
                record.id(), hash, record.generation(), actor.accountId(), scope.get("facilityId"), scope.get("studentId"),
                scope.get("deviceId"), publicationCutoff(now));
        return find(record.id());
    }

    List<Recovery> due(long now) {
        return jdbc.query("""
                SELECT delivery_id,delivery_generation,delivery_recovery_due_ms,delivery_recovery_expires_ms
                FROM rhv_study_interval_delivery
                WHERE delivery_recovery_due_ms<=? AND delivery_recovery_expires_ms>?
                ORDER BY delivery_recovery_due_ms,row_id LIMIT 8
                """, (rs, row) -> new Recovery(rs.getString(1), rs.getInt(2), rs.getLong(3), rs.getLong(4)), now, now);
    }

    boolean claim(Recovery recovery, long now) {
        return jdbc.update("""
                UPDATE rhv_study_interval_delivery SET delivery_recovery_due_ms=?
                WHERE delivery_id=? AND delivery_generation=? AND delivery_recovery_due_ms=?
                  AND delivery_recovery_expires_ms>?
                """, Math.min(now + RECOVERY_DELAY_MS, recovery.expires()), recovery.id(), recovery.generation(),
                recovery.due(), now) == 1;
    }

    byte[] recoveryPayload(Recovery recovery) {
        return jdbc.query("""
                SELECT delivery_recovery_payload FROM rhv_study_interval_delivery
                WHERE delivery_id=? AND delivery_generation=? AND delivery_recovery_payload IS NOT NULL
                """, (rs, row) -> rs.getBytes(1), recovery.id(), recovery.generation()).stream().findFirst().orElse(null);
    }

    int discardExpired(long now) {
        return jdbc.update("""
                UPDATE rhv_study_interval
                SET delivery_recovery_payload=NULL,delivery_recovery_due_ms=NULL,delivery_recovery_expires_ms=NULL,
                    delivery_recovery_requires_grant=FALSE,delivery_published_at_ms=NULL,delivery_generation=delivery_generation+1
                WHERE interval_revision=-1 AND delivery_recovery_expires_ms<=?
                ORDER BY delivery_recovery_expires_ms,row_id LIMIT 500
                """, now);
    }

    Backlog pending() {
        return jdbc.queryForObject("""
                SELECT COUNT(*), MIN(received_at_ms) FROM rhv_study_interval_delivery
                WHERE delivery_recovery_due_ms IS NOT NULL
                """, (rs, row) -> new Backlog(rs.getLong(1), rs.getObject(2, Long.class)));
    }

    private static long publicationCutoff(long now) { return now - INTERVAL.messageTtl().toMillis(); }

    Delivery find(String id) {
        return jdbc.query("""
                SELECT delivery_id,submission_hash,facility_id,student_id,device_id,account_id,delivery_login_id,
                       delivery_auth_version,delivery_issued_at_ms,delivery_session_hash,
                       delivery_published_at_ms,delivery_result_json,delivery_retryable,delivery_generation,
                       delivery_recovery_due_ms IS NOT NULL AS staged,delivery_recovery_requires_grant
                  FROM rhv_study_interval_delivery WHERE delivery_id=?
                """, (row, index) -> {
            String body = row.getString("delivery_result_json");
            return new Delivery(row.getString("delivery_id"), row.getString("submission_hash"), row.getString("facility_id"),
                    row.getString("student_id"), row.getString("device_id"),
                    new AccountPrincipal(row.getString("account_id"), row.getString("delivery_login_id"),
                            row.getLong("delivery_auth_version"), Instant.ofEpochMilli(row.getLong("delivery_issued_at_ms"))),
                    row.getString("delivery_session_hash"), row.getObject("delivery_published_at_ms", Long.class),
                    body == null ? null : StudyIntervalSyncWire.result(json(body)), row.getBoolean("delivery_retryable"), row.getInt("delivery_generation"), row.getBoolean("staged"), row.getBoolean("delivery_recovery_requires_grant"));
        }, id).stream().findFirst().orElse(null);
    }

    void confirmed(Delivery record, long now) {
        jdbc.update("""
                UPDATE rhv_study_interval_delivery SET delivery_published_at_ms=?,
                    delivery_recovery_due_ms=LEAST(delivery_recovery_expires_ms,?)
                WHERE delivery_id=? AND delivery_generation=?
                    AND (delivery_result_json IS NULL OR delivery_retryable=TRUE)
                """, now, now + RECHECK_CONFIRMED_MS, record.id(), record.generation());
    }

    void recovered(Recovery record, long now) {
        // A scheduler replay does not confirm the student's original HTTP admission.
        jdbc.update("""
                UPDATE rhv_study_interval_delivery
                SET delivery_recovery_due_ms=LEAST(delivery_recovery_expires_ms,?)
                WHERE delivery_id=? AND delivery_generation=? AND delivery_recovery_payload IS NOT NULL
                """, now + RECHECK_CONFIRMED_MS, record.id(), record.generation());
    }

    void settle(Delivery record, Map<String,Object> result, boolean retryable, boolean requiresGrant, long now) {
        long retryAt = now + (requiresGrant ? RECOVERY_RETENTION_MS : RECOVERY_DELAY_MS);
        jdbc.update("""
                UPDATE rhv_study_interval_delivery SET delivery_result_json=?,delivery_retryable=?,delivery_published_at_ms=NULL,
                    delivery_generation=delivery_generation+1,
                    delivery_recovery_payload=IF(?,delivery_recovery_payload,NULL),
                    delivery_recovery_due_ms=IF(?,LEAST(delivery_recovery_expires_ms,?),NULL),
                    delivery_recovery_expires_ms=IF(?,delivery_recovery_expires_ms,NULL),
                    delivery_recovery_requires_grant=?
                WHERE delivery_id=? AND submission_hash=? AND delivery_generation=?
                    AND (delivery_result_json IS NULL OR delivery_retryable=TRUE)
                """, canonical(result), retryable, retryable, retryable, retryAt, retryable, requiresGrant,
                record.id(), record.hash(), record.generation());
    }
}
