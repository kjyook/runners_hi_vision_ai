package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.intervals.StudyIntervalSyncWire;
import java.time.Instant;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.runnershigh.service.aggregation.AggregationSupport.canonical;
import static com.runnershigh.service.aggregation.AggregationSupport.ms;
import static com.runnershigh.service.messaging.ObservationMessageBroker.Lane.INTERVAL;
import static com.runnershigh.service.observations.ObservationValues.json;
import static com.runnershigh.service.observations.ObservationValues.object;

/** Persists authority and delivery state. The RabbitMQ packet holds the immutable observation payload. */
final class StudyIntervalDeliveryRepository {
    record Delivery(String id, String hash, String facilityId, String studentId, String deviceId,
            AccountPrincipal actor, String authorityHash, Long publishedAt, Map<String, Object> result, boolean retryable, int generation) {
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

    Delivery reserve(SessionBoundTransactions.Context ctx, AccountPrincipal actor, Map<String,Object> batch, String deliveryId, String hash) {
        ctx.requireJdbc(jdbc);
        var scope = object(batch.get("scope"));
        var current = find(deliveryId);
        if (current != null) return refreshAuthority(ctx, current, actor, scope, hash);
        var window = object(batch.get("window"));
        jdbc.update("""
                INSERT INTO rhv_study_interval_delivery
                    (delivery_id,interval_revision,account_id,facility_id,student_id,device_id,capture_stream_id,
                     session_id,service_date,window_start_ms,window_end_ms,received_at_ms,submission_hash,
                     delivery_login_id,delivery_auth_version,delivery_issued_at_ms,delivery_session_hash)
                VALUES (?,-1,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE delivery_id=delivery_id
                """, deliveryId, actor.accountId(), scope.get("facilityId"), scope.get("studentId"), scope.get("deviceId"),
                scope.get("captureStreamId"), scope.get("sessionId"), object(batch.get("period")).get("serviceDate"),
                ms(window.get("start")), ms(window.get("end")), ctx.now().toEpochMilli(), hash, actor.loginId(),
                actor.authVersion(), actor.issuedAt().toEpochMilli(), ctx.sessionKeyHash());
        return refreshAuthority(ctx, find(deliveryId), actor, scope, hash);
    }

    private Delivery refreshAuthority(SessionBoundTransactions.Context ctx, Delivery record, AccountPrincipal actor,
            Map<String,Object> scope, String hash) {
        long now = ctx.now().toEpochMilli();
        String authorityHash = ctx.sessionKeyHash();
        boolean authorityUnchanged = record.authorityHash().equals(authorityHash)
                && record.actor().authVersion() == actor.authVersion()
                && record.actor().loginId().equals(actor.loginId());
        if (authorityUnchanged || !record.canRefreshAuthority(now)
                || !record.hash().equals(hash) || !record.ownedBy(actor, scope)) return record;

        jdbc.update("""
                UPDATE rhv_study_interval_delivery
                SET delivery_login_id=?,delivery_auth_version=?,delivery_issued_at_ms=?,delivery_session_hash=?,
                    delivery_published_at_ms=NULL,delivery_generation=delivery_generation+1
                WHERE delivery_id=? AND submission_hash=? AND delivery_generation=?
                    AND account_id=? AND facility_id=? AND student_id=? AND device_id=?
                    AND (delivery_result_json IS NULL OR delivery_retryable=TRUE)
                    AND (delivery_retryable=TRUE OR delivery_published_at_ms IS NULL OR delivery_published_at_ms<=?)
                """, actor.loginId(), actor.authVersion(), actor.issuedAt().toEpochMilli(), authorityHash,
                record.id(), hash, record.generation(), actor.accountId(), scope.get("facilityId"), scope.get("studentId"),
                scope.get("deviceId"), publicationCutoff(now));
        return find(record.id());
    }

    private static long publicationCutoff(long now) { return now - INTERVAL.messageTtl().toMillis(); }

    Delivery find(String id) {
        return jdbc.query("""
                SELECT delivery_id,submission_hash,facility_id,student_id,device_id,account_id,delivery_login_id,
                       delivery_auth_version,delivery_issued_at_ms,delivery_session_hash,
                       delivery_published_at_ms,delivery_result_json,delivery_retryable,delivery_generation
                  FROM rhv_study_interval_delivery WHERE delivery_id=?
                """, (row, index) -> {
            String body = row.getString("delivery_result_json");
            return new Delivery(row.getString("delivery_id"), row.getString("submission_hash"), row.getString("facility_id"),
                    row.getString("student_id"), row.getString("device_id"),
                    new AccountPrincipal(row.getString("account_id"), row.getString("delivery_login_id"),
                            row.getLong("delivery_auth_version"), Instant.ofEpochMilli(row.getLong("delivery_issued_at_ms"))),
                    row.getString("delivery_session_hash"), row.getObject("delivery_published_at_ms", Long.class),
                    body == null ? null : StudyIntervalSyncWire.result(json(body)), row.getBoolean("delivery_retryable"), row.getInt("delivery_generation"));
        }, id).stream().findFirst().orElse(null);
    }

    void confirmed(Delivery record, long now) {
        jdbc.update("""
                UPDATE rhv_study_interval_delivery SET delivery_published_at_ms=?
                WHERE delivery_id=? AND submission_hash=? AND delivery_generation=?
                    AND (delivery_result_json IS NULL OR delivery_retryable=TRUE)
                """, now, record.id(), record.hash(), record.generation());
    }

    void settle(Delivery record, Map<String,Object> result, boolean retryable) {
        jdbc.update("""
                UPDATE rhv_study_interval_delivery SET delivery_result_json=?,delivery_retryable=?,delivery_published_at_ms=NULL,
                    delivery_generation=delivery_generation+1
                WHERE delivery_id=? AND submission_hash=? AND delivery_generation=?
                    AND (delivery_result_json IS NULL OR delivery_retryable=TRUE)
                """, canonical(result), retryable, record.id(), record.hash(), record.generation());
    }
}
