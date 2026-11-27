package com.runnershigh.service.reports;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

/** Seeds the stored format that old migrations preserved, using the real legacy renderer. */
public final class ArchivedReportBrowserFixture {
    private ArchivedReportBrowserFixture() {}

    public static void seed(JdbcTemplate jdbc, Clock clock, ReportInputConfiguration config, Map<String, Object> input) {
        var memory = new ReportPublicationEngineTest.Memory();
        try (var calls = new ReportEvidenceCalls(1)) {
            var evidence = new ReportPublicationEngine.Evidence() {
                public Object resolveMetadata(List<Map<String, Object>> data, ReportEvidenceCalls.Cancellation cancellation) {
                    throw new AssertionError("unexpected legacy photo metadata");
                }
                public Object dispatch(List<Map<String, Object>> data, ReportEvidenceCalls.Cancellation cancellation) {
                    throw new AssertionError("unexpected legacy photo dispatch");
                }
            };
            var engine = new ReportPublicationEngine(new ReportPublicationEngine.Ports(clock, query -> {
                config.requireRequest(query);
                return input;
            }, memory, evidence), calls);
            var result = engine.run(map("schedule", config.schedule(), "slot", "first_22", "evidencePolicy", null));
            assertEquals("published", result.get("status"), result.toString());
            var bundle = ReportRecords.bundle(result.get("bundle"));
            var slot = ReportRecords.slot(memory.slots.values().iterator().next());
            var facility = config.period().get("facilityId");
            var date = config.period().get("serviceDate");
            var head = object(bundle.get("facility"));
            var metadata = object(bundle.get("metadata"));
            jdbc.update("INSERT INTO rhv_report_day(facility_id,service_date,latest_revision) VALUES (?,?,1)", facility, date);
            jdbc.update("""
                    INSERT INTO rhv_report_bundle(facility_id,service_date,revision,facility_report_id,
                        policy_hash,semantic_hash,data_cutoff_ms,published_at_ms,record_json)
                    VALUES (?,?,1,?,?,?,?,?,?)
                    """, facility, date, head.get("facilityReportId"), metadata.get("policyHash"),
                    metadata.get("inputSemanticHash"), ms(head.get("dataCutoff")), ms(head.get("publishedAt")), encode(bundle));
            for (var report : records(bundle.get("reports"))) {
                jdbc.update("""
                        INSERT INTO rhv_report_student(report_id,revision,facility_id,service_date,facility_revision,student_id,record_json)
                        VALUES (?,?,?,?,1,?,?)
                        """, report.get("reportId"), report.get("revision"), facility, date,
                        object(report.get("facts")).get("studentId"), encode(report));
            }
            jdbc.update("""
                    INSERT INTO rhv_report_slot(facility_id,service_date,slot,facility_revision,record_json)
                    VALUES (?,?,?,1,?)
                    """, facility, date, slot.get("slot"), encode(slot));
        }
    }
}
