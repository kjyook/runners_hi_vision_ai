package com.runnershigh.service.reports;

import com.runnershigh.service.reports.bounded.BoundedReportDetailStorage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.runnershigh.service.aggregation.AggregationSupport.manifestHash;
import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.reports.ReportLedger.*;

/** Stores time-bucket detail once for the raw bundle and its student shadows. */
public final class LegacyReportDetailStorage {
    private static final Map<String,Object> EXPIRED = map("schemaVersion",1,"status","expired");
    private final JdbcTemplate jdbc;

    public LegacyReportDetailStorage(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    record StudentDetail(Map<String,Object> summary, Map<String,Object> detail) {
        String summaryHash() { return manifestHash(summary); }
        String detailHash() { return detail == null ? null : manifestHash(detail); }
    }

    record Partition(Map<String,Object> summary, List<StudentDetail> students) {
        String summaryHash() { return manifestHash(summary); }
    }

    record Loaded(Map<String,Object> bundle, Set<String> expiredReportIds) {
        Map<String,Object> forTeacher() {
            if (expiredReportIds.isEmpty()) return bundle;
            var documents = records(bundle.get("reports")).stream().map(doc -> {
                if (!expiredReportIds.contains(doc.get("reportId"))) return doc;
                var marked = new LinkedHashMap<>(doc);
                marked.put("timeline", EXPIRED);
                return copy(marked);
            }).toList();
            return withDocuments(bundle, documents);
        }
    }

    private record ReportKey(String reportId, long revision) {
        static ReportKey document(Map<String,Object> document) {
            return new ReportKey(text(document,"reportId"),integer(document,"revision"));
        }
        static ReportKey row(Map<String,Object> row) {
            return new ReportKey(text(row,"report_id"),integer(row,"revision"));
        }
    }

    private static Map<String,Object> withDocuments(Map<String,Object> bundle, List<Map<String,Object>> documents) {
        var result = new LinkedHashMap<>(bundle);
        result.put("reports",documents);
        return copy(result);
    }

    static Partition partition(Map<String,Object> bundle) {
        var students = records(bundle.get("reports")).stream().map(doc -> {
            var summary = new LinkedHashMap<>(doc);
            var timeline = summary.remove("timeline");
            var content = object(doc.get("content"));
            var raw = BoundedReportDetailStorage.splitRawContent(content);
            summary.put("content",raw.summary());
            var periods = records(object(content.get("supportingFacts")).get("periodMetrics"));
            var detail = timeline != null || !periods.isEmpty() ? map("timeline",timeline,"content",raw.detail()) : null;
            return new StudentDetail(ReportRecords.document(summary),detail);
        }).toList();
        return new Partition(ReportRecords.bundle(withDocuments(bundle,
                students.stream().map(StudentDetail::summary).toList())),students);
    }

    private static Map<String,Object> restore(Map<String,Object> summary, Object raw, String detailHash) {
        var detail = object(raw);
        require(keys(detail,"timeline","content") && Objects.equals(manifestHash(detail),detailHash));
        var doc = new LinkedHashMap<>(summary);
        doc.put("content",BoundedReportDetailStorage.restoreRawContent(object(summary.get("content")),detail.get("content")));
        if (detail.get("timeline") != null) doc.put("timeline",detail.get("timeline"));
        return ReportRecords.document(doc);
    }

    Loaded read(ReportJdbcBoundary boundary, Map<String,Object> parentRow, List<Map<String,Object>> students,
            boolean expired) {
        var bundle = bundleRow(parentRow);
        var rowsByKey = verifyShadows(bundle,students);
        Object storedHash = parentRow.get("summary_hash");
        if (storedHash == null) {
            require(students.stream().noneMatch(row -> row.get("summary_hash") != null || row.get("detail_hash") != null));
            if (!expired) return new Loaded(bundle,Set.of());
            var split = partition(bundle);
            return new Loaded(split.summary(), split.students().stream().filter(s -> s.detail() != null)
                    .map(s -> text(s.summary(),"reportId")).collect(java.util.stream.Collectors.toUnmodifiableSet()));
        }
        require(Objects.equals(storedHash,manifestHash(bundle)));
        var expiredIds = new HashSet<String>();
        for (var doc : records(bundle.get("reports"))) {
            var key = ReportKey.document(doc);
            var row = rowsByKey.get(key);
            var detailHash = row.get("detail_hash");
            require(!doc.containsKey("timeline") && records(object(object(doc.get("content")).get("supportingFacts"))
                    .get("periodMetrics")).isEmpty());
            require(Objects.equals(row.get("summary_hash"),manifestHash(doc)) && (detailHash == null || hash(detailHash)));
            if (detailHash != null) expiredIds.add(key.reportId());
        }
        if (expired || expiredIds.isEmpty()) return new Loaded(bundle,Set.copyOf(expiredIds));
        var details = new HashMap<ReportKey,Object>();
        boundary.check();
        for (var row : jdbc.queryForList("""
                SELECT d.report_id,d.revision,d.detail_json FROM rhv_report_student_detail d
                JOIN rhv_report_student s ON s.report_id=d.report_id AND s.revision=d.revision
                WHERE s.facility_id=? AND s.service_date=? AND s.facility_revision=?
                FOR UPDATE
                """,text(parentRow,"facility_id"),text(parentRow,"service_date"),integer(parentRow,"revision"))) {
            require(details.put(ReportKey.row(row),json(text(row,"detail_json"))) == null);
        }
        boundary.check();
        var restored = new ArrayList<Map<String,Object>>();
        for (var summary : records(bundle.get("reports"))) {
            var key = ReportKey.document(summary);
            var detailHash = (String)rowsByKey.get(key).get("detail_hash");
            Object detail = details.remove(key);
            require((detailHash == null) == (detail == null));
            restored.add(detail == null ? summary : restore(summary,detail,detailHash));
        }
        require(details.isEmpty());
        return new Loaded(ReportRecords.bundle(withDocuments(bundle,restored)),Set.of());
    }

    private static Map<ReportKey,Map<String,Object>> verifyShadows(Map<String,Object> bundle,
            List<Map<String,Object>> studentRows) {
        require(studentRows.size() == records(bundle.get("reports")).size());
        var rows = new HashMap<ReportKey,Map<String,Object>>();
        var students = new HashSet<Object>();
        for (var row : studentRows) {
            studentRow(row,bundle);
            require(rows.put(ReportKey.row(row),row) == null && students.add(row.get("student_id")));
        }
        return rows;
    }

    static boolean expiredMarker(Object timeline) {
        return Objects.equals(timeline,EXPIRED);
    }

    static Map<String,Object> expiredTimeline() {
        return EXPIRED;
    }

    /** Caller holds one transaction. A locked bundle and both matching copies are verified before writing. */
    public int splitExisting(int limit) {
        return splitCandidates(null, limit);
    }

    public int splitExisting(String facility, int limit) {
        return splitCandidates(Objects.requireNonNull(facility), limit);
    }

    private int splitCandidates(String facility, int limit) {
        if (limit < 1) throw new IllegalArgumentException("invalid_legacy_report_split_limit");
        try (var boundary = new ReportJdbcBoundary(jdbc)) {
            boundary.check();
            var rows = jdbc.queryForList("""
                    SELECT * FROM rhv_report_bundle
                    WHERE storage_kind='raw-full-v1' AND publication_state='committed' AND summary_hash IS NULL
                      AND (? IS NULL OR facility_id=?)
                    ORDER BY service_date,facility_id,revision LIMIT ? FOR UPDATE SKIP LOCKED
                    """, facility, facility, limit);
            for (var row : rows) splitStoredBundle(boundary,row);
            boundary.check();
            return rows.size();
        }
    }

    private void splitStoredBundle(ReportJdbcBoundary boundary, Map<String,Object> parentRow) {
        boundary.check();
        String facility = text(parentRow,"facility_id");
        String day = text(parentRow,"service_date");
        long revision = integer(parentRow,"revision");
        var bundle = bundleRow(parentRow);
        var students = jdbc.queryForList("""
                SELECT * FROM rhv_report_student
                WHERE facility_id=? AND service_date=? AND facility_revision=?
                ORDER BY student_id FOR UPDATE
                """,facility,day,revision);
        verifyShadows(bundle,students);
        require(students.stream().noneMatch(s -> s.get("summary_hash") != null || s.get("detail_hash") != null));
        var partition = partition(bundle);
        for (var student : partition.students()) {
            var key = ReportKey.document(student.summary());
            if (student.detail() != null) require(jdbc.update("""
                    INSERT INTO rhv_report_student_detail(report_id,revision,detail_json) VALUES(?,?,?)
                    """,key.reportId(),key.revision(),encode(student.detail())) == 1);
            require(jdbc.update("""
                    UPDATE rhv_report_student SET record_json=?,summary_hash=?,detail_hash=?
                    WHERE report_id=? AND revision=? AND summary_hash IS NULL
                    """,encode(student.summary()),student.summaryHash(),student.detailHash(),
                    key.reportId(),key.revision()) == 1);
        }
        require(jdbc.update("""
                UPDATE rhv_report_bundle SET record_json=?,summary_hash=?
                WHERE facility_id=? AND service_date=? AND revision=? AND summary_hash IS NULL
                """,encode(partition.summary()),partition.summaryHash(),facility,day,revision) == 1);
        boundary.check();
    }
}
