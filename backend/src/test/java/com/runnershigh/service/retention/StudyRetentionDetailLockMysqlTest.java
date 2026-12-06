package com.runnershigh.service.retention;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.runnershigh.service.observations.ObservationValues;
import com.runnershigh.service.observations.StudentNavIntervalReader;
import com.runnershigh.service.studentnav.DayStatsService;
import com.runnershigh.service.studentnav.NavFrameSource;
import com.runnershigh.service.studentnav.NavRepository;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

@Testcontainers
class StudyRetentionDetailLockMysqlTest {
    private static final int BATCH = 64;
    private static final String HASH = "0".repeat(64);

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer(
            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("retention_detail_locks")
            .withUsername("test").withPassword("test-only");

    @Test
    void ninetyDayBatchFinishesWhileAnotherFacilitiesThirtyDayDetailDeletesAreUncommitted() {
        var data = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
        Flyway.configure().dataSource(data).target("49").load().migrate();
        var jdbc = new JdbcTemplate(data);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        var stats = new DayStatsService(new NavRepository(jdbc),
                new NavFrameSource(new StudentNavIntervalReader(jdbc)), Clock.systemUTC());
        var cleanup = new StudyRetentionCleanup(jdbc, BATCH, stats);

        tx.executeWithoutResult(status -> {
            for (var facility : List.of("a", "b")) {
                jdbc.update("INSERT INTO rhv_facility VALUES (?,?,'active')", facility, facility);
            }
            // Alternate the two facilities' physical rows. Both workers will delete many disjoint keys.
            for (int i = 0; i < BATCH; i++) {
                reportWithDetail(jdbc, "a", "a-" + i, "2026-10-01");
                reportWithDetail(jdbc, "b", "b-" + i, "2026-07-01");
            }
            reportWithDetail(jdbc, "a", "keep-a", "2026-11-30");
            reportWithDetail(jdbc, "b", "keep-b", "2026-11-30");
        });

        var keys = jdbc.queryForList("""
                SELECT row_id FROM rhv_report_student_data WHERE record_kind='detail' AND report_id LIKE 'a-%'
                """, Long.class);
        assertEquals(BATCH, keys.size());
        var plan = jdbc.queryForList("EXPLAIN " + StudyRetentionCleanup.DELETE_SELECTED_DETAILS,
                ObservationValues.encode(keys));
        var physicalTable = plan.stream().filter(row -> "d".equals(row.get("table"))).findFirst().orElseThrow();
        assertEquals("PRIMARY", physicalTable.get("key"), plan::toString);
        assertEquals("eq_ref", physicalTable.get("type"), plan::toString);

        try (var secondWorker = Executors.newSingleThreadExecutor()) {
            tx.executeWithoutResult(first -> {
                assertEquals(BATCH, cleanup.expireReportDetails("a", "2026-10-31"));
                var processed = secondWorker.submit(() -> tx.execute(second -> {
                    jdbc.execute("SET SESSION innodb_lock_wait_timeout=3");
                    return cleanup.expireReports("b", "2026-08-31");
                }));
                assertEquals(BATCH, assertDoesNotThrow(() -> processed.get(15, TimeUnit.SECONDS)));
            });
        }
        assertEquals(List.of("keep-a", "keep-b"),
                jdbc.queryForList("SELECT report_id FROM rhv_report_student_detail ORDER BY report_id", String.class));
        assertEquals(2 * (BATCH + 1), jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student", Integer.class));
    }

    private static void reportWithDetail(JdbcTemplate jdbc, String facility, String id, String date) {
        jdbc.update("""
                INSERT INTO rhv_report_student_data(report_id,revision,facility_id,service_date,student_id,record_json,
                    payload_schema,source_kind,payload_hash,summary_hash,detail_hash,semantic_hash,end_event_id,
                    end_input_hash,end_published_at_ms)
                VALUES (?,1,?,?,'s','{}','bounded-student-payload-v1','interval-v1',?,?,?,?,?,?,1)
                """, id, facility, date, HASH, HASH, HASH, HASH, "end-" + id, HASH);
        jdbc.update("INSERT INTO rhv_report_student_detail VALUES (?,1,'{}')", id);
    }
}
