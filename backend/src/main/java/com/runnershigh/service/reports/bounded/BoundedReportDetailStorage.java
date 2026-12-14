package com.runnershigh.service.reports.bounded;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Separates expiring observations from a published report's immutable daily summary. */
public final class BoundedReportDetailStorage {
    private static final String PERIOD_PATH = "content.supportingFacts.periodMetrics[";
    private final JdbcTemplate jdbc;

    public BoundedReportDetailStorage(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    record Split(Map<String,Object> summary, Map<String,Object> detail) {
        String summaryHash() { return manifestHash(summary); }
        String detailHash() { return manifestHash(detail); }
    }

    public record RawContentSplit(Map<String,Object> summary, Map<String,Object> detail) {}

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("invalid_report_detail_storage");
    }

    private static LinkedHashMap<String,Object> edit(Object value) {
        return new LinkedHashMap<>(object(value));
    }

    /** Only period-level measurements and sentences leave the summary. Finding evidence remains. */
    public static RawContentSplit splitRawContent(Map<String,Object> content) {
        var summary = edit(content);
        var supporting = edit(content.get("supportingFacts"));
        var periods = supporting.put("periodMetrics", List.of());
        var kept = new ArrayList<Map<String,Object>>();
        var removed = new ArrayList<Map<String,Object>>();
        var sentences = records(content.get("sentences"));
        for (int index = 0; index < sentences.size(); index++) {
            var sentence = sentences.get(index);
            if (strings(sentence.get("factPaths")).stream().anyMatch(path -> path.startsWith(PERIOD_PATH))) {
                removed.add(map("index", index, "sentence", sentence));
            } else {
                kept.add(sentence);
            }
        }
        summary.put("supportingFacts", supporting);
        summary.put("sentences", kept);
        return new RawContentSplit(copy(summary), map("periodMetrics", periods, "sentences", removed));
    }

    public static Map<String,Object> restoreRawContent(Map<String,Object> summary, Object raw) {
        var detail = object(raw);
        require(keys(detail, "periodMetrics", "sentences"));
        var content = edit(summary);
        var supporting = edit(summary.get("supportingFacts"));
        var sentences = new ArrayList<>(records(summary.get("sentences")));
        int previous = -1;
        for (var item : records(detail.get("sentences"))) {
            require(keys(item, "index", "sentence") && count(item.get("index"), 0));
            long index = countValue(item.get("index"));
            require(index > previous && index <= sentences.size());
            sentences.add((int) index, object(item.get("sentence")));
            previous = (int) index;
        }
        supporting.put("periodMetrics", detail.get("periodMetrics"));
        content.put("supportingFacts", supporting);
        content.put("sentences", sentences);
        return copy(content);
    }

    static Split split(Object original) {
        var payload = BoundedReportRecords.payload(original);
        var summary = edit(payload);
        var originalManifest = object(payload.get("sourceManifest"));
        summary.put("sourceManifest", map(
                "dataCutoff", originalManifest.get("dataCutoff"),
                "selected", List.of(), "manifestHash", manifestHash(List.of())));

        var detail = new LinkedHashMap<String,Object>();
        detail.put("schemaVersion", 1);
        detail.put("sourceManifest", originalManifest);
        detail.put("timeline", payload.get("timeline"));
        switch ((String) payload.get("sourceKind")) {
            case "interval-v1" -> {
                var facts = edit(payload.get("facts"));
                var statistics = edit(facts.get("summary"));
                detail.put("intervalRefs", facts.put("intervalRefs", List.of()));
                detail.put("periodMetrics", statistics.put("periodMetrics", List.of()));
                facts.put("summary", statistics);
                var segments = new ArrayList<Map<String,Object>>();
                var segmentPeriods = new ArrayList<Object>();
                for (var originalSegment : records(facts.get("policySegments"))) {
                    var segment = edit(originalSegment);
                    var segmentStats = edit(segment.get("summary"));
                    segmentPeriods.add(segmentStats.put("periodMetrics", List.of()));
                    segment.put("summary", segmentStats);
                    segments.add(segment);
                }
                detail.put("segmentPeriods", segmentPeriods);
                facts.put("policySegments", segments);
                summary.put("facts", facts);
                summary.put("timeline", placeholderTimeline());
            }
            case "raw-observations-v1" -> {
                var content = splitRawContent(object(payload.get("content")));
                var facts = edit(payload.get("facts"));
                var input = edit(facts.get("input"));
                detail.put("excludedSources", input.put("excluded", List.of()));
                detail.put("rawContent", content.detail());
                facts.put("input", input);
                summary.put("facts", facts);
                summary.put("content", content.summary());
                summary.put("timeline", null);
            }
            default -> summary.put("timeline", placeholderTimeline());
        }
        return new Split(BoundedReportRecords.payload(summary), copy(detail));
    }

    static Map<String,Object> restore(Map<String,Object> summary, Object raw, String expectedPayloadHash) {
        var detail = object(raw);
        require(count(detail.get("schemaVersion"), 1) && countValue(detail.get("schemaVersion")) == 1);
        var payload = edit(summary);
        payload.put("timeline", detail.get("timeline"));
        payload.put("sourceManifest", detail.get("sourceManifest"));
        switch ((String) summary.get("sourceKind")) {
            case "interval-v1" -> {
                require(keys(detail, "schemaVersion", "timeline", "sourceManifest", "intervalRefs",
                        "periodMetrics", "segmentPeriods"));
                var facts = edit(summary.get("facts"));
                var statistics = edit(facts.get("summary"));
                statistics.put("periodMetrics", detail.get("periodMetrics"));
                facts.put("summary", statistics);
                facts.put("intervalRefs", detail.get("intervalRefs"));
                var segments = records(facts.get("policySegments"));
                require(detail.get("segmentPeriods") instanceof List<?>);
                var segmentPeriods = (List<?>) detail.get("segmentPeriods");
                require(segments.size() == segmentPeriods.size());
                var restored = new ArrayList<Map<String,Object>>();
                for (int index = 0; index < segments.size(); index++) {
                    var segment = edit(segments.get(index));
                    var segmentStats = edit(segment.get("summary"));
                    segmentStats.put("periodMetrics", segmentPeriods.get(index));
                    segment.put("summary", segmentStats);
                    restored.add(segment);
                }
                facts.put("policySegments", restored);
                payload.put("facts", facts);
            }
            case "raw-observations-v1" -> {
                require(keys(detail, "schemaVersion", "timeline", "sourceManifest", "excludedSources", "rawContent"));
                var facts = edit(summary.get("facts"));
                var input = edit(facts.get("input"));
                input.put("excluded", detail.get("excludedSources"));
                facts.put("input", input);
                payload.put("facts", facts);
                payload.put("content", restoreRawContent(object(summary.get("content")), detail.get("rawContent")));
            }
            default -> require(keys(detail, "schemaVersion", "timeline", "sourceManifest"));
        }
        var restored = BoundedReportRecords.payload(payload);
        require(manifestHash(restored).equals(expectedPayloadHash));
        return restored;
    }

    static Map<String,Object> placeholderTimeline() {
        return map("schemaVersion", 2, "resolution", "interval-v1", "status", "limited", "entries", List.of());
    }

    void insertDetail(String reportId, long revision, Split split) {
        requireTransaction();
        require(jdbc.update("""
                INSERT INTO rhv_report_student_detail(report_id, revision, detail_json)
                VALUES (?, ?, ?)
                """, reportId, revision, encode(split.detail())) == 1);
    }

    /** Converts a bounded set of existing payloads in the caller's transaction. */
    public int splitExisting(int limit) {
        return splitCandidates(null, limit);
    }

    public int splitExisting(String facility, int limit) {
        return splitCandidates(Objects.requireNonNull(facility), limit);
    }

    private int splitCandidates(String facility, int limit) {
        if (limit < 1) throw new IllegalArgumentException("invalid_report_detail_batch");
        requireTransaction();
        var rows = jdbc.queryForList("""
                SELECT report_id, revision, facility_id, service_date, facility_revision, student_id,
                       source_kind, payload_hash, record_json
                FROM rhv_report_student
                WHERE payload_schema = ? AND summary_hash IS NULL
                AND (? IS NULL OR facility_id=?)
                ORDER BY report_id, revision
                LIMIT ? FOR UPDATE SKIP LOCKED
                """, BoundedReportPreparation.PAYLOAD_SCHEMA, facility, facility, limit);
        for (var row : rows) {
            var payload = BoundedReportRecords.payload(parsed(row.get("record_json")));
            var target = object(payload.get("target"));
            require(Objects.equals(target.get("reportId"), row.get("report_id"))
                    && Objects.equals(target.get("revision"), row.get("revision"))
                    && Objects.equals(target.get("facilityId"), row.get("facility_id"))
                    && Objects.equals(target.get("serviceDate"), row.get("service_date"))
                    && Objects.equals(target.get("facilityRevision"), row.get("facility_revision"))
                    && Objects.equals(target.get("studentId"), row.get("student_id"))
                    && Objects.equals(payload.get("sourceKind"), row.get("source_kind"))
                    && manifestHash(payload).equals(row.get("payload_hash")));
            var split = split(payload);
            restore(split.summary(), split.detail(), (String) row.get("payload_hash"));
            String reportId = (String) row.get("report_id");
            long revision = countValue(row.get("revision"));
            insertDetail(reportId, revision, split);
            require(jdbc.update("""
                    UPDATE rhv_report_student
                    SET record_json = ?, summary_hash = ?, detail_hash = ?
                    WHERE report_id = ? AND revision = ? AND summary_hash IS NULL
                    """, encode(split.summary()), split.summaryHash(), split.detailHash(), reportId, revision) == 1);
        }
        return rows.size();
    }

    private void requireTransaction() {
        require(TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                && TransactionSynchronizationManager.hasResource(Objects.requireNonNull(jdbc.getDataSource())));
    }

    private static Object parsed(Object value) {
        if (value instanceof byte[] bytes) return json(bytes);
        require(value instanceof String);
        return json((String) value);
    }
}
