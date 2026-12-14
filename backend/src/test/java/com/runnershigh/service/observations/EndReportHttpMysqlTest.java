package com.runnershigh.service.observations;

import com.runnershigh.service.ServiceApplication;
import com.runnershigh.service.reports.ArchivedReportBrowserFixture;
import com.runnershigh.service.reports.EndReportWork;
import com.runnershigh.service.reports.IntervalReportDevelopmentJob;
import com.runnershigh.service.reports.ReportInputConfiguration;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.retention.StudyRetentionJob;
import static com.runnershigh.service.retention.RetentionPollFixture.pollFacility;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.imageio.ImageIO;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

/** Confirmed END, real RabbitMQ and MySQL, late delivery after an application restart. */
class EndReportHttpMysqlTest extends StudyIntervalHttpFixture {
    private static final String COMMANDS = "/api/study/session/commands";
    private static final String END = "/api/study/session/end";
    private static final String END_RECEIPT = END + "/receipt";
    private static final String REPORTS = "/api/reports/facility/" + DATE;
    private static final String LOCAL_PHOTOS = "/api/local-photos";
    private static final String PHOTO = "end-fixture-local-photo";
    @Container static final GenericContainer<?> RABBIT = new GenericContainer<>(
            "rabbitmq:4.1.4-management@sha256:294b01e1796a8acede4619f32a1c394fae1f8021e57986ea01aad38dc2a4f502")
            .withExposedPorts(5672).withEnv("RABBITMQ_DEFAULT_USER", "ends").withEnv("RABBITMQ_DEFAULT_PASS", "fixture-only");
    @Autowired com.runnershigh.service.shared.StudyAdmissionMetrics admissionMetrics;
    @Autowired com.zaxxer.hikari.HikariDataSource pool;
    @Autowired EndReportWork work;
    @Autowired StudyIntervalWorkBudget intervalBudget;
    @Autowired @Qualifier("studyIntervalBodyBoundary")
    FilterRegistrationBean<StudyIntervalBodyFilter> intervalBodyBoundary;

    @Override boolean retiredSchema() { return true; }

    @BeforeEach
    @Override void seed() {
        for (String table : List.of("rhv_supervision_alert", "rhv_supervision_status_sample", "rhv_supervision_live_state",
                "rhv_report_confirmation", "rhv_report_student_data WHERE record_kind='detail'",
                "rhv_report_student_data WHERE record_kind='student'")) {
            jdbc.update("DELETE FROM " + table);
        }
        super.seed();
    }

    @DynamicPropertySource static void endSettings(DynamicPropertyRegistry properties) {
        overrides().forEach((name, value) -> properties.add(name, () -> value));
        if ("1".equals(System.getenv("RHV_END_REPORT_BURST"))) {
            // Setup uses one policy and two capture events per closing student. Enlarge
            // only the fixture's global storage caps so the burst reaches the measured lanes.
            if (System.getenv("RHV_LIMIT_DB_POOL") != null)
                properties.add("spring.datasource.hikari.maximum-pool-size", () -> System.getenv("RHV_LIMIT_DB_POOL"));
            properties.add("rhv.capture-plan-policies.max-policies", () -> 512);
            properties.add("rhv.capture-plan-policies.max-requests", () -> 512);
            properties.add("rhv.capture-plan-events.max-records", () -> 1024);
        }
    }

    private static Map<String, String> overrides() {
        return Map.ofEntries(Map.entry("spring.flyway.target", "50"), Map.entry("rhv.end-report.enabled", "true"),
                Map.entry("rhv.end-report.poll-delay", "PT1H"), Map.entry("rhv.study-retention.enabled", "true"),
                Map.entry("spring.profiles.active", "interval-report-development"),
                Map.entry("rhv.interval-report-publication.enabled", "true"),
                Map.entry("rhv.study-retention.poll-delay", "PT1H"), Map.entry("server.servlet.session.timeout", "7200h"),
                Map.entry("rhv.messaging.enabled", "true"), Map.entry("rhv.messaging.queue-prefix", "rhv.end-report-fixture"),
                Map.entry("rhv.messaging.retry-delay", "100ms"), Map.entry("rhv.messaging.uri",
                        "amqp://ends:fixture-only@" + RABBIT.getHost() + ":" + RABBIT.getMappedPort(5672)));
    }

    @Test
    void admitsEndBeforeStudyWriteAndRedeliveryReusesTheSameEnd() throws Exception {
        var a = run();
        var end = http.command(a.active().device(), "queued-end", "end", 1, a.active().session());
        try (var connection = Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("SELECT session_id FROM rhv_study_session WHERE session_id=? FOR UPDATE")) {
                lock.setString(1, a.active().session());
                try (var row = lock.executeQuery()) { assertTrue(row.next()); }
                var reply = post(a, END, end);
                assertEquals(202, reply.statusCode(), reply.body());
                assertEquals(map("status", "queued", "commandId", "queued-end"), http.body(reply));
                assertEquals(0, rows("rhv_study_event WHERE command_id='queued-end'"));
            } finally {
                connection.rollback();
            }
        }
        var first = awaitEndReceipt(a, end);
        assertEquals("duplicate", first.get("status"));
        assertEquals("ended", object(object(first.get("snapshot")).get("session")).get("state"));
        assertEquals(202, post(a, END, end).statusCode());
        assertEquals(first.get("eventId"), awaitEndReceipt(a, end).get("eventId"));
        assertEquals(1, rows("rhv_study_event WHERE command_id='queued-end' AND end_report_due_ms IS NOT NULL"));
    }

    private Map<String, Object> awaitEndReceipt(Run run, Map<String, Object> end) throws Exception {
        for (int attempt = 0; attempt < 80; attempt++) {
            var reply = post(run, END_RECEIPT, end);
            if (reply.statusCode() == 200) return http.body(reply);
            assertTrue(reply.statusCode() == 202 || reply.statusCode() == 503, reply.body());
            Thread.sleep(100);
        }
        throw new AssertionError("Queued END did not settle");
    }

    @Test
    void endReportWaitingForFacilityLockRechecksDetailExpiry() throws Exception {
        var active = run();
        var end = http.command(active.active().device(), "cutoff-end", "end", 1, active.active().session());
        assertEquals(202, post(active, END, end).statusCode());
        awaitEndReceipt(active, end);
        var expiry = DATE.plusDays(31).atTime(2, 0).toInstant(KST);
        long originalOffset = clock.offset;
        try (var workers = Executors.newSingleThreadExecutor();
             var connection = Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (var stmt = connection.prepareStatement(
                        "SELECT facility_id FROM rhv_facility WHERE facility_id='facility' FOR UPDATE");
                     var locked = stmt.executeQuery()) {
                    assertTrue(locked.next());
                }
                clock.advanceTo(expiry.minusSeconds(60).toEpochMilli());
                var publication = workers.submit(work::runDue);
                // Observe the job's actual SQL wait before advancing the clock.
                boolean waiting = false;
                for (int attempt = 0; attempt < 100 && !waiting; attempt++) {
                    waiting = Boolean.TRUE.equals(jdbc.queryForObject("""
                            SELECT EXISTS(SELECT 1 FROM information_schema.PROCESSLIST
                                WHERE DB=DATABASE() AND ID<>CONNECTION_ID()
                                AND INFO LIKE 'SELECT facility_id,status FROM rhv_facility WHERE facility_id=%FOR SHARE')
                            """, Boolean.class));
                    if (!waiting) Thread.sleep(30);
                }
                assertTrue(waiting, "the END worker did not reach its facility lock");
                clock.advanceTo(expiry.toEpochMilli());
                connection.commit();
                publication.get(10, TimeUnit.SECONDS);
                assertEquals(0, published());
                assertEquals(1, rows("rhv_study_event WHERE command_id='cutoff-end' AND end_report_due_ms IS NULL"));
            } finally {
                connection.rollback();
            }
        } finally {
            clock.offset = originalOffset;
        }
    }

    @Test
    void anAcceptedEndCannotApplyAfterItsLoginIsRevoked() throws Exception {
        var a = run();
        var client = a.active().client();
        var end = http.command(a.active().device(), "logout-end", "end", 1, a.active().session());
        String csrf = http.csrf(client);
        try (var connection = Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("SELECT session_id FROM rhv_study_session WHERE session_id=? FOR UPDATE")) {
                lock.setString(1, a.active().session());
                try (var row = lock.executeQuery()) { assertTrue(row.next()); }
                var accepted = http.send(client, "POST", END, canonical(end), csrf, "application/json");
                assertEquals(202, accepted.statusCode(), accepted.body());
                assertEquals(204, http.send(client, "POST", "/api/auth/logout", null, csrf, null).statusCode());
            } finally {
                connection.rollback();
            }
        }
        boolean drained = false;
        for (int attempt = 0; attempt < 15; attempt++) {
            var result = RABBIT.execInContainer("rabbitmqctl", "-q", "list_queues", "name", "messages");
            if (result.getExitCode() == 0 && result.getStdout().lines().anyMatch(
                    line -> line.strip().matches("rhv\\.end-report-fixture\\.end\\s+0"))) {
                drained = true;
                break;
            }
            Thread.sleep(100);
        }
        assertTrue(drained, "the revoked queued command must settle");
        assertEquals(0, rows("rhv_study_event WHERE command_id='logout-end'"));
    }

    @Test
    void confirmedEndWaitsThenPublishesOnlyItsStudentAndCorrectsAfterRestart() throws Exception {
        insertAccount("admin", "facility_admin");
        jdbc.update("""
                INSERT INTO rhv_access_grant(grant_kind,assignment_id,account_id,facility_id,student_id,valid_from)
                VALUES ('student_assignment','end-assignment','teacher','facility','student',?)
                """, Timestamp.from(Instant.now().minusSeconds(60)));
        var teacher = http.login("teacher");
        var a = run();
        var other = startStudent(http, "other");
        var prior = prepare(a, MODEL);
        var last = mutable(finishCapture(a, "http-plan", "late-terminal"));
        last.put("candidates", List.of(map("evidenceId", PHOTO, "captureId", "end-fixture-local-capture",
                "contentHash", "d".repeat(64), "byteSize", 100, "mimeType", "image/jpeg",
                "capturedAt", iso(a.anchor()), "reason", "phone_interaction_observed", "episodeKey", "end-fixture-local")));
        var end = http.command(a.active().device(), "end-one", "end", 1, a.active().session());
        assertEquals(202, post(a, END, end).statusCode());
        assertEquals("duplicate", awaitEndReceipt(a, end).get("status"));

        work.runDue();
        var waiting = current(http, teacher);
        assertEquals("processing", waiting.get("status"));
        assertNull(waiting.get("revision"));
        assertEquals(0, published());
        assertEquals(0L, rows("rhv_study_event WHERE student_id='other' AND end_report_date IS NOT NULL"));
        try (var browser = launchBrowser()) {
            if (browser != null) browser.await("pending-visible");
            clock.advanceTo(clock.millis() + 121_000);
            work.runDue();
            var limited = current(http, teacher);
            assertEquals("limited", limited.get("status"));
            assertEquals(1L, countValue(limited.get("revision")));
            String reportId = (String) limited.get("reportId");
            String reportPath = REPORTS + "/students/student/" + reportId + "/revisions/";
            String confirmation = "/api/reports/facility/students/student/" + reportId + "/revisions/1/confirmation";
            var first = getTimeline(http, teacher, reportPath + "1");
            assertEquals("no-data-v1", object(first.get("document")).get("sourceKind"));
            assertTrue(strings(object(object(first.get("document")).get("facts")).get("limitations"))
                    .contains("final_interval_unavailable"));
            assertEquals(200, http.send(teacher, "POST", confirmation, null, http.csrf(teacher), null).statusCode());
            if (browser != null) browser.await("limited-visible");

            // A freshly constructed service instance sees exactly the same durable END and first revision.
            try (var restarted = new SpringApplicationBuilder(ServiceApplication.class, Clocks.class).run(restartArgs())) {
                var bridge = new CaptureClockHttpIntegrationTest();
                bridge.port = Integer.parseInt(restarted.getEnvironment().getRequiredProperty("local.server.port"));
                var worker = restarted.getBean(EndReportWork.class);
                assertTrue(restarted.getBeansOfType(IntervalReportDevelopmentJob.class).isEmpty());
                assertNotEquals(http.port, bridge.port);
                var late = envelope(a, last, List.of(last), prior, "end-delivery-one");
                sendEventually(bridge, a.active().client(), late);
                worker.runDue();
                assertEquals(2L, countValue(current(bridge, teacher).get("revision")));
                var corrected = getTimeline(bridge, teacher, reportPath + "2");
                assertEquals(1L, observed(corrected));
                assertFalse(strings(object(object(corrected.get("document")).get("facts")).get("limitations"))
                        .contains("final_interval_unavailable"), "the earlier verified STOP must close the late final interval");
                assertEquals(a.anchor() + 2_000, jdbc.queryForObject("""
                        SELECT occurred_at_ms FROM rhv_capture_plan_event
                        WHERE plan_id='http-plan' AND event_kind='stop'
                            AND JSON_UNQUOTE(JSON_EXTRACT(receipt_json,'$.verification'))='verified'
                        """, Long.class).longValue());
                assertEquals(first.get("document"), getTimeline(bridge, teacher, reportPath + "1").get("document"));
                assertEquals("confirmed", get(bridge, teacher, confirmation).get("status"));
                assertEquals("duplicate", bridge.body(bridge.post(a.active().client(), COMMANDS, end)).get("status"));
                assertEquals(403, bridge.send(other.client(), "GET", reportPath + "2", null, null, null).statusCode());
                worker.runDue();
                assertEquals(2, published());

                var second = nextPlan(a.active());
                var b = mutable(finishCapture(second, "second-plan", "second-terminal"));
                records(b.get("runs")).getFirst().put("code", 81); // Same valid frame, with phone use observed.
                var summary = object(b.get("summary"));
                summary.put("jointStudyObservation", ratio(0, 1));
                object(summary.get("metrics")).put("phone_interaction", ratio(1, 1));
                var periodMetric = records(summary.get("periodMetrics")).getFirst();
                object(periodMetric.get("metrics")).put("phone_interaction", ratio(1, 1));
                periodMetric.put("positiveStudyObservations", 0);
                var bPrepared = prepare(second, MODEL);
                sendEventually(bridge, second.active().client(), envelope(second, b, List.of(b), bPrepared, "end-delivery-two"));
                worker.runDue();
                assertEquals(2, published(), "an active second session cannot update the report");
                var nextEnd = http.command(second.active().device(), "end-two", "end", 3, second.active().session());
                var closed = bridge.post(second.active().client(), COMMANDS, nextEnd);
                assertEquals(200, closed.statusCode(), closed.body());
                worker.runDue();
                assertEquals(3L, countValue(current(bridge, teacher).get("revision")));
                assertEquals(2L, observed(get(bridge, teacher, reportPath + "3")));
                var frozen = object(corrected.get("document")).get("dayTimeline");
                assertNotNull(frozen);
                assertEquals(frozen, object(getTimeline(bridge, teacher, reportPath + "2").get("document")).get("dayTimeline"));
                assertEquals(0, rows("rhv_report_student_data WHERE end_event_id IS NOT NULL AND student_id='other'"));
                if (browser != null) {
                    browser.provideStudent(second.active(), iso(second.anchor()));
                    browser.complete();
                }
                verifyTimelinePhoto(bridge, teacher, second.active(), other, reportId, reportPath);
                verifyOverlappingRequests(bridge, worker, second.active(), other, reportId, reportPath);
                verifyReportWithUnavailableTimelineSource(bridge, teacher, reportId, reportPath);
                verifiesRetention(restarted.getBean(StudyRetentionJob.class), bridge, reportPath, confirmation);
            }
        }
    }

    @Test
    void drainReadsANewClockForTheNextBatch() throws Exception {
        queueReadyEnds(33);
        long later = clock.millis() + 60_000;
        assertEquals(1, jdbc.update("UPDATE rhv_study_event SET end_report_due_ms=? WHERE command_id='drain-end-32'", later));
        drainWhileFacilityLocked(List.of(work), () -> clock.advanceTo(later + 1));
        assertDrained(33);
    }

    @Test
    void drainKeepsPollingWhenSixOneStudentBatchesBecomeReadyInSequence() throws Exception {
        queueReadyEnds(6);
        assertEquals(5, jdbc.update("""
                UPDATE rhv_study_event SET end_report_due_ms=?
                WHERE end_report_date IS NOT NULL AND command_id<>'drain-end-0'
                """, clock.millis() + TimeUnit.HOURS.toMillis(1)));
        // Each committed report makes exactly one new END visible to the next due query.
        jdbc.execute("""
                CREATE TRIGGER drain_wake_next AFTER INSERT ON rhv_report_student_data FOR EACH ROW
                BEGIN
                  IF NEW.end_event_id IS NOT NULL THEN
                    UPDATE rhv_study_event SET end_report_due_ms=occurred_at_ms
                    WHERE command_id=CONCAT('drain-end-', CAST(SUBSTRING(NEW.student_id, 7) AS UNSIGNED) + 1);
                  END IF;
                END
                """);
        try {
            work.runDue();
            assertEquals(List.of("drain-0", "drain-1", "drain-2", "drain-3", "drain-4", "drain-5"),
                    jdbc.queryForList("""
                            SELECT student_id FROM rhv_report_student_data
                            WHERE end_event_id IS NOT NULL ORDER BY row_id
                            """, String.class));
            assertDrained(6);
        } finally {
            jdbc.execute("DROP TRIGGER drain_wake_next");
        }
    }

    @Test
    void drainReturnsAfter128AttemptsAndLeavesTheRemainderReady() throws Exception {
        queueReadyEnds(129);
        work.runDue();
        assertEquals(128, published());
        assertEquals(List.of("drain-end-128"), jdbc.queryForList(
                "SELECT command_id FROM rhv_study_event WHERE end_report_due_ms<=?", String.class, clock.millis()));
        work.runDue();
        assertDrained(129);
    }

    @Test
    void drainDefersPersistentFailureOncePerInvocationAndMakesProgress() throws Exception {
        queueReadyEnds(2);
        // A failed INSERT rolls the InnoDB transaction back. This disposable counter must survive it.
        jdbc.execute("CREATE TABLE drain_failures (attempts INT NOT NULL) ENGINE=MyISAM");
        try {
            jdbc.update("INSERT INTO drain_failures VALUES (0)");
            jdbc.execute("""
                    CREATE TRIGGER drain_reject_one BEFORE INSERT ON rhv_report_student_data FOR EACH ROW
                    BEGIN
                      IF NEW.student_id='drain-0' THEN
                        UPDATE drain_failures SET attempts=attempts+1;
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='drain fixture rejection';
                      END IF;
                    END
                    """);
            try {
                // The retry becomes eligible before the first batch returns.
                drainWhileFacilityLocked(List.of(work), () -> clock.advanceTo(clock.millis() + 11_000));
                assertEquals(1, jdbc.queryForObject("SELECT attempts FROM drain_failures", Integer.class));
                assertEquals(1, rows("rhv_report_student_data WHERE student_id='drain-1' AND end_event_id IS NOT NULL"));
                assertEquals(1, rows("rhv_study_event WHERE command_id='drain-end-0' AND end_report_due_ms IS NOT NULL"));
                for (int expected = 2; expected <= 3; expected++) {
                    clock.advanceTo(clock.millis() + 10_100);
                    work.runDue();
                    assertEquals(expected, jdbc.queryForObject("SELECT attempts FROM drain_failures", Integer.class));
                    assertEquals(1, published());
                }
                work.runDue();
                assertEquals(3, jdbc.queryForObject("SELECT attempts FROM drain_failures", Integer.class));
            } finally {
                jdbc.execute("DROP TRIGGER drain_reject_one");
            }
        } finally {
            jdbc.execute("DROP TABLE drain_failures");
        }
        clock.advanceTo(clock.millis() + 10_100);
        work.runDue();
        assertDrained(2);
    }

    @Test
    void drainWaitsForFinalIntervalWithoutConsumingItTwice() throws Exception {
        queueReadyEnds(1);
        var active = run();
        var config = prepare(active, MODEL);
        var last = finishCapture(active, "http-plan", "drain-last");
        endSession(active, "drain-waiting", 1);
        // The final-interval timeout passes after the due rows were selected.
        drainWhileFacilityLocked(List.of(work), () -> clock.advanceTo(clock.millis() + 121_000));
        assertEquals(1, published());
        assertEquals(1, rows("rhv_study_event WHERE command_id='drain-waiting' AND end_report_due_ms IS NOT NULL"));
        sendEventually(http, active.active().client(), envelope(active, last, List.of(last), config, "late-delivery"));
        work.runDue();
        assertDrained(2);
        assertEquals(1, rows("rhv_report_student_data WHERE student_id='student' AND source_kind='interval-v1'"));
    }

    @Test
    void drainPublishesTwoPendingEndsForOneStudentInOrder() throws Exception {
        var first = run();
        var firstConfig = prepare(first, MODEL);
        var firstWindow = finishCapture(first, "http-plan", "first-window");
        sendEventually(http, first.active().client(), envelope(first, firstWindow, List.of(firstWindow), firstConfig, "first-delivery"));
        endSession(first, "first-end", 1);
        var second = nextPlan(first.active());
        var secondConfig = prepare(second, MODEL);
        var secondWindow = finishCapture(second, "second-plan", "second-window");
        sendEventually(http, second.active().client(), envelope(second, secondWindow, List.of(secondWindow), secondConfig, "second-delivery"));
        endSession(second, "second-end", 3);
        assertEquals(0, published());
        work.runDue();
        assertEquals(List.of("first-end", "second-end"), jdbc.queryForList("""
                SELECT e.command_id FROM rhv_report_student_data r JOIN rhv_study_event e
                ON r.end_event_id=e.event_id ORDER BY r.revision
                """, String.class));
        assertDrained(2);
    }

    @Test
    void drainOnTwoServersPublishesTheSameDueEventOnlyOnce() throws Exception {
        try (var second = new SpringApplicationBuilder(ServiceApplication.class, Clocks.class).run(restartArgs())) {
            assertNotEquals(http.port, Integer.parseInt(second.getEnvironment().getRequiredProperty("local.server.port")));
            queueReadyEnds(1);
            // Both independent workers must have selected the sole due END before either can publish.
            drainWhileFacilityLocked(List.of(work, second.getBean(EndReportWork.class)), () -> {});
            assertDrained(1);
        }
    }

    @Test
    void drainRecoversAnUncommittedDetailAfterTheServerJvmIsKilled() throws Exception {
        queueReadyEnds(1);
        EndReportCrashProcess.killAtDetailInsertAndRestart(jdbc, restartArgs(), clock.offset);
        assertDrained(1);
        work.runDue();
        assertDrained(1);
    }

    private void queueReadyEnds(int count) throws Exception {
        for (int i = 0; i < count; i++) {
            String student = "drain-" + i;
            insertAccount(student, "student");
            var active = startStudent(http, student);
            var command = new LinkedHashMap<>(http.command(active.device(), "drain-end-" + i, "end", 1, active.session()));
            command.put("studentId", student);
            var closed = http.post(active.client(), COMMANDS, command);
            assertEquals(200, closed.statusCode(), closed.body());
        }
        // These sessions have no observations. They become publishable after the normal wait expires.
        clock.advanceTo(clock.millis() + 121_000);
        assertEquals(count, rows("rhv_study_event WHERE end_report_date IS NOT NULL AND end_report_due_ms IS NOT NULL"));
    }

    private void endSession(Run session, String commandId, int revision) throws Exception {
        var active = session.active();
        var closed = http.post(active.client(), COMMANDS, http.command(active.device(), commandId, "end", revision, active.session()));
        assertEquals(200, closed.statusCode(), closed.body());
    }

    private void assertDrained(int expected) {
        assertEquals(expected, published());
        assertEquals(expected, rows("rhv_report_student_detail"));
        assertEquals(expected, rows("rhv_study_event WHERE end_report_date IS NOT NULL AND end_report_due_ms IS NULL"));
        assertEquals(expected, jdbc.queryForObject("SELECT COUNT(DISTINCT end_event_id) FROM rhv_report_student_data", Integer.class));
        assertEquals(0, rows("rhv_study_event WHERE end_report_due_ms IS NOT NULL"));
    }

    private void drainWhileFacilityLocked(List<EndReportWork> workers, Runnable whenSelected) throws Exception {
        try (var exec = Executors.newFixedThreadPool(workers.size());
             var connection = Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            connection.setAutoCommit(false);
            var calls = new ArrayList<Future<?>>();
            try (var stmt = connection.prepareStatement("SELECT facility_id FROM rhv_facility WHERE facility_id='facility' FOR UPDATE");
                 var locked = stmt.executeQuery()) {
                assertTrue(locked.next());
                for (var worker : workers) calls.add(exec.submit(worker::runDue));
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(15)).until(() ->
                        workers.size() == jdbc.queryForObject("""
                                SELECT COUNT(*) FROM information_schema.PROCESSLIST
                                WHERE DB=DATABASE() AND ID<>CONNECTION_ID()
                                  AND INFO LIKE 'SELECT facility_id,status FROM rhv_facility WHERE facility_id=%FOR SHARE'
                                """, Integer.class));
                whenSelected.run();
            } finally {
                connection.rollback();
            }
            for (var call : calls) call.get(30, TimeUnit.SECONDS);
        }
    }

    private record Closing(CaptureClockHttpIntegrationTest.Active device, String csrf,
            Map<String,Object> end, Map<String,Object> interval) {}
    private record LiveFixture(CaptureClockHttpIntegrationTest.Active device, String csrf, String student) {}
    private record PublishedEnd(String id, long recordedAt) {}
    private record BatchIdentity(String batchId, String intervalId, long revision, String hash) {
        static BatchIdentity from(Map<String, Object> submission) {
            var batch = object(submission.get("batch"));
            return new BatchIdentity((String) batch.get("batchId"), (String) batch.get("intervalId"),
                    countValue(batch.get("revision")), StudyIntervalWire.contentHash(batch));
        }
    }

    private static final class Rejections {
        private final java.util.Queue<Long> first202Ms = new java.util.concurrent.ConcurrentLinkedQueue<>();
        private final java.util.Queue<Long> all202Ms = new java.util.concurrent.ConcurrentLinkedQueue<>();
        private final AtomicInteger total = new AtomicInteger();
        private final AtomicInteger firstAttempt = new AtomicInteger();
        private final Map<String, Integer> reasons = new ConcurrentSkipListMap<>();
        private final Map<String, Integer> transportFailures = new ConcurrentSkipListMap<>();

        void record(IOException failure) {
            transportFailures.merge(failure.getClass().getSimpleName(), 1, Integer::sum);
        }

        void record(Map<String, Object> result, int attempt) {
            total.incrementAndGet();
            if (attempt == 0) firstAttempt.incrementAndGet();
            var reason = result.containsKey("batch") ? object(result.get("batch")).get("reason")
                    : result.getOrDefault("reason", result.getOrDefault("code", "unknown"));
            reasons.merge(String.valueOf(reason), 1, Integer::sum);
        }

        Map<String, Object> summary() {
            return map("firstAttempt503", firstAttempt.get(), "total503", total.get(), "byResponseReason", reasons,
                    "transportFailures", transportFailures);
        }
    }
    private record BurstPhoto(CaptureClockHttpIntegrationTest.Client admin, String adminCsrf,
            CaptureClockHttpIntegrationTest.Active device, String deviceCsrf,
            Map<String, Object> selection, Map<String, Object> owner, byte[] jpeg) {}

    @Test
    @EnabledIfEnvironmentVariable(named = "RHV_END_REPORT_BURST", matches = "1")
    void measuresAClassEndingWhileBothQueuesAreActive() throws Exception {
        int studentCount = Integer.parseInt(System.getenv().getOrDefault("RHV_END_REPORT_BURST_STUDENTS", "40"));
        assertTrue(studentCount >= 8 && studentCount <= 256, "use 8 to 256 synthetic students");
        var closing = new ArrayList<Closing>();
        var liveStudents = new ArrayList<LiveFixture>();
        String directory = System.getenv("RHV_LIMIT_FIXTURE_DIR");
        var fixture = directory == null ? null : new IntervalLimitFixture(Path.of(directory), studentCount);
        if (fixture != null && fixture.prepared()) {
            var frozen = fixture.restore(MYSQL);
            clock.offset = countValue(frozen.get("clockMs")) - System.currentTimeMillis();
            for (var row : records(frozen.get("closing"))) {
                closing.add(new Closing(IntervalLimitFixture.device(http,row), (String)row.get("csrf"),
                        object(row.get("end")), object(row.get("interval"))));
            }
            for (var row : records(frozen.get("live"))) {
                liveStudents.add(new LiveFixture(IntervalLimitFixture.device(http,row), (String)row.get("csrf"),
                        (String)row.get("student")));
            }
        } else {
            prepareLimitStudents(studentCount, closing, liveStudents);
            if (fixture != null) {
                var students = closing.stream().map(c -> map("device", c.device().device(), "session", c.device().session(),
                        "cookies", IntervalLimitFixture.cookies(c.device().client()), "csrf", c.csrf(), "end", c.end(),
                        "interval", c.interval())).toList();
                var live = liveStudents.stream().map(c -> map("device", c.device().device(), "session", c.device().session(),
                        "cookies", IntervalLimitFixture.cookies(c.device().client()), "csrf", c.csrf(), "student", c.student())).toList();
                fixture.save(MYSQL, map("clockMs", clock.millis(), "closing", students, "live", live));
            }
        }
        if (fixture != null) {
            // Open the per-student HTTP connections equally after building or restoring the synthetic data.
            for (var row : closing) http.csrf(row.device().client());
            for (var row : liveStudents) http.csrf(row.device().client());
        }
        var photos = "1".equals(System.getenv("RHV_END_REPORT_BURST_PHOTOS")) ? preparePhotoBurst() : List.<BurstPhoto>of();

        var start = new CountDownLatch(1);
        var endBusy = new Rejections();
        var intervalBusy = new Rejections();
        var intervalReceiptBusy = new Rejections();
        var liveBusy = new Rejections();
        var maxActiveIntervalSubmissions = new AtomicInteger();
        var submissionPermits = submissionPermits();
        int submissionLimit = intervalBudget.submissionLimit();
        var photoEmptyPolls = new AtomicInteger();
        var attempts = new ArrayList<Callable<Long>>();
        for (var row : closing) {
            attempts.add(() -> {
                return postWithRetry(row.device().client(), row.csrf(), END, row.end(), 202, endBusy).elapsedMs();
            });
            attempts.add(() -> {
                // Release each student's final batch with the same burst of END commands.
                var sent = postWithRetry(row.device().client(), row.csrf(), SYNC, row.interval(), 202, intervalBusy);
                awaitIntervalReceipt(row, sent.reply(), intervalReceiptBusy);
                return sent.elapsedMs();
            });
        }
        for (var row : liveStudents) attempts.add(() -> {
            var live = map("schemaVersion", 1, "facilityId", "facility", "studentId", row.student(),
                    "deviceId", row.device().device(), "sessionId", row.device().session(), "reportId", row.student() + "-report",
                    "capturedAt", iso(clock.millis()), "analysis", "ok", "evidenceRef", null,
                    "factors", map("person_visible", "yes", "phone_interaction", "no", "head_down", "no",
                            "reading_or_writing", "yes", "desk_resting", "no"));
            return postWithRetry(row.device().client(), row.csrf(), "/api/supervision/live-status", live, 202, liveBusy).elapsedMs();
        });
        for (var photo : photos) attempts.add(() -> {
            return relayBurstPhoto(photo, photoEmptyPolls);
        });

        List<Long> completed;
        var reportLatencyByEnd = new LinkedHashMap<String, Long>();
        long elapsed;
        boolean comparing = "measure".equals(System.getenv("RHV_LIMIT_COMPARISON"));
        Map<String, Object> server = Map.of();
        try (var probe = comparing ? new IntervalLimitProbe(pool, MYSQL, RABBIT, intervalBudget, submissionPermits) : null;
             var requests = Executors.newVirtualThreadPerTaskExecutor();
             var scheduler = Executors.newScheduledThreadPool(2)) {
            var ready = new CountDownLatch(attempts.size());
            var jobs = attempts.stream().map(task -> requests.submit(() -> {
                ready.countDown();
                start.await();
                return task.call();
            })).toList();
            scheduler.scheduleWithFixedDelay(work::runDue, 0, 1, TimeUnit.SECONDS);
            scheduler.scheduleWithFixedDelay(() -> maxActiveIntervalSubmissions.accumulateAndGet(
                    submissionLimit - submissionPermits.availablePermits(), Math::max), 0, 2, TimeUnit.MILLISECONDS);
            long started;
            try {
                assertTrue(ready.await(10, TimeUnit.SECONDS), "all clients must reach the start gate");
            } finally {
                if (probe != null) probe.start();
                started = System.nanoTime();
                start.countDown();
            }
            long deadline = started + TimeUnit.SECONDS.toNanos(90);
            // Observe from a separate connection while requests and the report scheduler are active.
            // The stored publication timestamp is the input cutoff, which precedes the report commit.
            while (reportLatencyByEnd.size() < studentCount && System.nanoTime() < deadline) {
                for (var job : jobs) if (job.state() == Future.State.FAILED) job.get();
                var visible = jdbc.query("""
                        SELECT DISTINCT e.event_id,e.occurred_at_ms
                        FROM rhv_report_student_data r
                        JOIN rhv_study_event e ON e.event_id=r.end_event_id AND e.event_revision=1
                        WHERE r.record_kind='student'
                        """, (row, index) -> new PublishedEnd(row.getString(1), row.getLong(2)));
                long observedAt = clock.millis();
                for (var end : visible) reportLatencyByEnd.putIfAbsent(end.id(), observedAt - end.recordedAt());
                if (reportLatencyByEnd.size() < studentCount) Thread.sleep(100);
            }
            completed = new ArrayList<>(jobs.size());
            for (var job : jobs) completed.add(job.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
            elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            if (probe != null) server = probe.finish();
        }
        var endLatency = new ArrayList<Long>();
        var intervalLatency = new ArrayList<Long>();
        for (int i = 0; i < studentCount; i++) {
            endLatency.add(completed.get(2 * i));
            intervalLatency.add(completed.get(2 * i + 1));
        }
        var reportLatency = List.copyOf(reportLatencyByEnd.values());
        var counters = admissionMetrics.getCounts();
        System.out.println("BURST_503_GATE " + canonical(map("server", counters, "submit", intervalBusy.total.get(),
                "receipt", intervalReceiptBusy.total.get(), "end", endBusy.total.get())));
        if (System.getenv("RHV_LIMIT_COMPARISON") != null) {
            for (var entry : Map.of("submit", intervalBusy, "receipt", intervalReceiptBusy, "end", endBusy).entrySet()) {
                long serverTotal = counters.entrySet().stream().filter(c -> c.getKey().startsWith(entry.getKey() + "."))
                        .mapToLong(Map.Entry::getValue).sum();
                assertEquals(entry.getValue().total.get(), serverTotal, entry.getKey() + " HTTP 503 count mismatch");
            }
        }
        long largestIntervalBody = closing.stream().mapToLong(row ->
                canonical(row.interval()).getBytes(StandardCharsets.UTF_8).length).max().orElseThrow();
        System.out.println("END_BURST_RESULT " + canonical(map("students", studentCount, "liveReports", liveStudents.size(),
                "published", reportLatency.size(), "wallMs", elapsed, "endP95Ms", p95(endLatency),
                "intervalAdmissionP95Ms", p95(intervalLatency), "reportP95Ms", p95(reportLatency),
                "reportMaxMs", reportLatency.stream().mapToLong(Long::longValue).max().orElse(-1),
                "intervalHttpLimit", submissionLimit, "intervalHttpPeakSampled", maxActiveIntervalSubmissions.get(),
                "largestIntervalBodyBytes", largestIntervalBody, "end503", endBusy.summary(), "interval503", intervalBusy.summary(),
                "intervalReceipt503", intervalReceiptBusy.summary(), "live503", liveBusy.summary())));
        if (comparing) {
            var record = map("students", studentCount, "limit", submissionLimit, "slotsPeak2ms", maxActiveIntervalSubmissions.get(),
                    "maxBodyBytes", largestIntervalBody, "intervalPayloadSha256", sha256(canonical(closing.stream().map(Closing::interval).toList())), "server", server, "reasons503", counters,
                    "submit503", intervalBusy.summary(), "end503", endBusy.summary(), "receipt503", intervalReceiptBusy.summary(),
                    "live503", liveBusy.summary(), "intervalFirst202Ms", List.copyOf(intervalBusy.first202Ms),
                    "intervalAll202Ms", List.copyOf(intervalBusy.all202Ms), "endAcceptedMs", endLatency, "reportMs", reportLatency,
                    "liveAcceptedMs", completed.subList(2 * studentCount, 2 * studentCount + liveStudents.size()));
            Files.writeString(Path.of(System.getenv("RHV_LIMIT_OUTPUT")), ObservationValues.encode(record));
        }
        if (!photos.isEmpty()) {
            var photoLatency = completed.subList(2 * studentCount + liveStudents.size(), completed.size());
            assertEquals(photos.size(), photoLatency.size());
            System.out.println("END_BURST_PHOTO_RESULT " + canonical(map("completed", photoLatency.size(),
                    "relayP95Ms", p95(photoLatency), "emptyPolls", photoEmptyPolls.get())));
        }

        assertEquals(studentCount, reportLatency.size());
        if (studentCount <= 64 && !comparing) {
            assertEquals(0, endBusy.total.get(), "The reference END burst must be accepted on the first attempt");
            assertEquals(0, intervalBusy.total.get(), "The reference interval burst must be accepted on the first attempt");
            assertEquals(0, intervalReceiptBusy.total.get(), "Interval receipts must be served during the reference burst");
        }
        assertTrue(reportLatency.stream().allMatch(latency -> latency >= 0), "committed reports must follow their END records");
        assertBurstPersistence(closing);
        assertEquals(liveStudents.size(), rows("rhv_supervision_status_sample WHERE report_id LIKE 'burst-live-%' AND outcome='applied'"));
        assertEquals(0, rows("rhv_study_interval_delivery WHERE delivery_recovery_payload IS NOT NULL"));
        var first = closing.getFirst();
        var duplicate = http.post(first.device().client(), COMMANDS, first.end());
        assertEquals("duplicate", http.body(duplicate).get("status"));
        work.runDue();
        assertEquals(studentCount, published());
        // Simulate lost device responses: send the same frozen payload again after it has committed.
        for (var row : closing) {
            var replay = http.send(row.device().client(), "POST", SYNC, canonical(row.interval()), row.csrf(), "application/json");
            assertTrue(replay.statusCode() == 200 || replay.statusCode() == 201, replay.body());
            assertIntervalReceipt(row, replay);
        }
        assertBurstPersistence(closing);
        System.out.println("END_BURST_INTEGRITY " + canonical(map("students", studentCount, "intervalReplays", closing.size(),
                "missingOrDuplicateIntervals", 0, "missingOrDuplicateEndReports", 0)));
    }

    private void prepareLimitStudents(int studentCount, List<Closing> closing, List<LiveFixture> liveStudents) throws Exception {
        for (int i = 0; i < studentCount; i++) {
            String student = "burst-student-" + i;
            insertAccount(student, "student");
            var capture = prepareBurstCapture(student);
            var interval = finishCapture(capture, student + "-plan", student + "-final");
            var command = new LinkedHashMap<>(http.command(capture.active().device(),
                    student + "-end", "end", 1, capture.active().session()));
            command.put("studentId", student);
            closing.add(new Closing(capture.active(), http.csrf(capture.active().client()), command,
                    map("schemaVersion", 1, "batch", interval, "recentState", null)));
        }
        for (int i = 0; i < 4; i++) {
            String student = "burst-live-" + i;
            insertAccount(student, "student");
            var device = startStudent(http, student);
            liveStudents.add(new LiveFixture(device, http.csrf(device.client()), student));
        }
    }

    private void assertBurstPersistence(List<Closing> closing) {
        var expectedBatches = new LinkedHashMap<String, BatchIdentity>();
        var expectedEnds = new LinkedHashMap<String, String>();
        for (var row : closing) {
            String student = (String) row.end().get("studentId");
            expectedBatches.put(student, BatchIdentity.from(row.interval()));
            expectedEnds.put(student, (String) row.end().get("commandId"));
        }
        var storedBatches = new LinkedHashMap<String, BatchIdentity>();
        jdbc.query("SELECT student_id, batch_id, interval_id, interval_revision, content_hash FROM rhv_study_interval_revision", row -> {
            assertNull(storedBatches.put(row.getString(1), new BatchIdentity(row.getString(2), row.getString(3), row.getLong(4), row.getString(5))),
                    "a student must have exactly one final interval");
        });
        assertEquals(expectedBatches, storedBatches);
        var storedEnds = new LinkedHashMap<String, String>();
        jdbc.query("""
                SELECT e.student_id, e.command_id, r.revision, r.no_data, r.student_id
                FROM rhv_study_event e
                LEFT JOIN rhv_report_student_data r ON r.end_event_id=e.event_id AND r.record_kind='student'
                WHERE e.event_revision=1 AND e.command_id LIKE 'burst-student-%-end'
                """, row -> {
            String student = row.getString(1);
            assertEquals(student, row.getString(5), "the END must have a report owned by the same student");
            assertEquals(1, row.getLong(3), "the final interval must be present at first publication");
            assertFalse(row.getBoolean(4), "the report must include its initial observation");
            assertNull(storedEnds.put(student, row.getString(2)), "a student must have exactly one END and publication");
        });
        assertEquals(expectedEnds, storedEnds);
    }

    private Semaphore submissionPermits() {
        return (Semaphore) Objects.requireNonNull(ReflectionTestUtils.getField(intervalBodyBoundary.getFilter(), "submissionPermits"));
    }

    private void awaitIntervalReceipt(Closing row, HttpResponse<String> accepted, Rejections receiptBusy) throws Exception {
        if (accepted.statusCode() == 200 || accepted.statusCode() == 201) {
            assertIntervalReceipt(row, accepted);
            return;
        }
        assertEquals(BatchIdentity.from(row.interval()).batchId(), http.body(accepted).get("batchId"));
        String location = accepted.headers().firstValue("Location").orElseThrow();
        assertEquals(BASE + "/deliveries/" + StudyIntervalQueue.deliveryId(row.interval()), location);
        for (int check = 0; check < 60; check++) {
            try {
                var receipt = http.send(row.device().client(), "GET", location, null, null, null);
                if (receipt.statusCode() == 200) {
                    assertIntervalReceipt(row, receipt);
                    return;
                }
                assertTrue(receipt.statusCode() == 202 || receipt.statusCode() == 503, receipt.body());
                if (receipt.statusCode() == 503) receiptBusy.record(http.body(receipt), check);
            } catch (IOException failure) {
                receiptBusy.record(failure);
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Final observation has not committed: " + BatchIdentity.from(row.interval()).batchId());
    }

    private void assertIntervalReceipt(Closing row, HttpResponse<String> response) {
        var body = object(http.body(response).get("batch"));
        assertTrue(member(body.get("status"), "accepted", "duplicate"), response.body());
        var receipt = object(body.get("receipt"));
        assertEquals(BatchIdentity.from(row.interval()),
                new BatchIdentity((String) receipt.get("batchId"), (String) receipt.get("intervalId"),
                        countValue(receipt.get("revision")), (String) receipt.get("contentHash")));
    }

    private List<BurstPhoto> preparePhotoBurst() throws Exception {
        String secondFacility = "burst-neighbor";
        String adminId = "burst-photo-admin";
        jdbc.update("INSERT INTO rhv_facility VALUES (?,'Neighbor fixture','active')", secondFacility);
        insertAccount(adminId, "facility_admin");
        jdbc.update("""
                INSERT INTO rhv_access_grant(grant_kind,membership_id,account_id,facility_id,role,valid_from)
                VALUES ('membership','burst-neighbor-admin',?,?,'facility_admin',?)
                """, adminId, secondFacility, Timestamp.from(Instant.now().minusSeconds(60)));
        var admin = http.login(adminId);
        var adminCsrf = http.csrf(admin);
        byte[] jpeg;
        try (var bytes = new ByteArrayOutputStream()) {
            assertTrue(ImageIO.write(new BufferedImage(3, 3, BufferedImage.TYPE_INT_RGB), "jpeg", bytes));
            jpeg = bytes.toByteArray();
        }
        var photos = new ArrayList<BurstPhoto>();
        for (int index = 0; index < 10; index++) {
            String facility = index < 5 ? "facility" : secondFacility;
            String student = "burst-photo-student-" + index;
            String reportId = "photo-source-" + index, captureId = "photo-capture-" + index, alertId = "photo-alert-" + index;
            insertAccount(student, "student", facility);
            var device = startStudent(http, student, facility);
            var capturedAt = Timestamp.from(clock.instant());
            jdbc.update("""
                    INSERT INTO rhv_supervision_status_sample(facility_id,student_id,report_id,session_id,
                        captured_at,received_at,analysis_status,frame_state,evidence_ref,outcome)
                    VALUES (?,?,?,?,?,?,'ok','PHONE_USAGE',?,'applied')
                    """, facility, student, reportId, device.session(), capturedAt, capturedAt, captureId);
            jdbc.update("""
                    INSERT INTO rhv_supervision_alert(alert_id,facility_id,student_id,session_id,kind,behavior,
                        started_at,confirmed_at,notified,evidence_json,created_at)
                    VALUES (?,?,?,?,'NON_FOCUS','PHONE_USAGE',?,?,TRUE,?,?)
                    """, alertId, facility, student, device.session(), capturedAt, capturedAt,
                    canonical(List.of(map("type", "START", "reportId", reportId, "evidenceRef", captureId,
                            "capturedAt", iso(capturedAt.getTime())))), capturedAt);
            photos.add(new BurstPhoto(admin, adminCsrf, device, http.csrf(device.client()),
                    map("kind", "alert", "facilityId", facility, "studentId", student, "alertId", alertId, "evidenceId", captureId),
                    map("facilityId", facility, "studentId", student, "deviceId", device.device()), jpeg));
        }
        return photos;
    }

    private long relayBurstPhoto(BurstPhoto photo, AtomicInteger emptyPolls) throws Exception {
        long started = System.nanoTime();
        var created = http.send(photo.admin(), "POST", LOCAL_PHOTOS + "/requests", canonical(photo.selection()),
                photo.adminCsrf(), "application/json");
        assertEquals(201, created.statusCode(), created.body());
        var id = http.body(created).get("requestId");
        var viewer = photo.admin().http().sendAsync(photoRequest("/requests/" + id + "/view").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        try {
            for (int i = 0; i < 60; i++) {
                var offer = http.send(photo.device().client(), "POST", LOCAL_PHOTOS + "/device/poll", canonical(photo.owner()),
                        photo.deviceCsrf(), "application/json");
                if (offer.statusCode() == 204) {
                    emptyPolls.incrementAndGet();
                    Thread.sleep(150);
                    continue;
                }
                assertEquals(200, offer.statusCode(), offer.body());
                assertEquals(id, http.body(offer).get("requestId"));
                assertEquals(photo.selection().get("evidenceId"), http.body(offer).get("captureId"));
                var upload = photo.device().client().http().send(photoRequest("/device/" + id + "/image")
                        .header("Content-Type", "image/jpeg").header("X-CSRF-TOKEN", photo.deviceCsrf())
                        .POST(HttpRequest.BodyPublishers.ofByteArray(photo.jpeg())).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(204, upload.statusCode(), upload.body());
                var image = viewer.get(10, TimeUnit.SECONDS);
                assertEquals(200, image.statusCode(), "Photo relay view");
                assertEquals("image/jpeg", image.headers().firstValue("Content-Type").orElseThrow());
                assertArrayEquals(photo.jpeg(), image.body());
                return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            }
            throw new AssertionError("The photo request was not offered");
        } finally {
            if (viewer.cancel(true)) {
                http.send(photo.admin(), "DELETE", LOCAL_PHOTOS + "/requests/" + id, null, photo.adminCsrf(), null);
            }
        }
    }

    private HttpRequest.Builder photoRequest(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + LOCAL_PHOTOS + path))
                .timeout(Duration.ofSeconds(20));
    }

    private Run prepareBurstCapture(String student) throws Exception {
        var active = startStudent(http, student);
        var bind = new LinkedHashMap<>(http.issue(active, student + "-stream"));
        bind.put("studentId", student);
        var issued = http.post(active.client(), "/api/observations/capture-streams", bind);
        assertEquals(200, issued.statusCode(), issued.body());
        String stream = (String) object(http.body(issued).get("binding")).get("captureStreamId");
        var probe = new LinkedHashMap<>(http.probeRequest(active, stream, student + "-probe"));
        probe.put("studentId", student);
        var response = http.post(active.client(), CaptureClockHttpIntegrationTest.PROBE, probe);
        assertEquals(200, response.statusCode(), response.body());
        var sample = new CaptureClockHttpIntegrationTest.ClockRun(active, stream, probe,
                object(http.body(response).get("challenge")), http.wall(), http.mono());
        return startPlan(sample, student + "-clock", student + "-policy", student + "-plan", SHORT_WINDOW_END_MS);
    }

    private record TimedReply(long elapsedMs, HttpResponse<String> reply) {}

    private TimedReply postWithRetry(CaptureClockHttpIntegrationTest.Client client, String csrf,
            String path, Object body, int expected, Rejections busy) throws Exception {
        long started = System.nanoTime();
        String packet = canonical(body);
        boolean ending = END.equals(path);
        var endBackoff = List.of(150, 350, 750, 1500, 3000, 5000);
        boolean interval = SYNC.equals(path);
        int maxAttempts = ending ? endBackoff.size() + 1 : interval ? 12 : 25;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                var reply = http.send(client, "POST", path, packet, csrf, "application/json");
                int status = reply.statusCode();
                if (status == expected || interval && (status == 200 || status == 201)) {
                    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                    if (status == 202) {
                        busy.all202Ms.add(elapsed);
                        if (attempt == 0) busy.first202Ms.add(elapsed);
                    }
                    return new TimedReply(elapsed, reply);
                }
                assertEquals(503, status, reply.body());
                busy.record(http.body(reply), attempt);
            } catch (IOException failure) {
                busy.record(failure);
            }
            if (attempt + 1 < maxAttempts) {
                // Keep the original submission and its identifiers. Interval retries use the local
                // device's 5s delay, with small harness jitter to separate simultaneous clients.
                int wait = ending ? endBackoff.get(attempt) : interval ? 5000 : 80;
                int spread = ending ? Math.max(120, wait / 3) : 160;
                Thread.sleep(wait + ThreadLocalRandom.current().nextInt(spread));
            }
        }
        throw new AssertionError("Transient back-pressure did not clear for " + path + ": " + canonical(busy.summary()));
    }

    private static long p95(List<Long> times) {
        return times.isEmpty() ? -1 : times.stream().sorted().toList().get((times.size() * 95 + 99) / 100 - 1);
    }

    private void verifyTimelinePhoto(CaptureClockHttpIntegrationTest bridge, CaptureClockHttpIntegrationTest.Client teacher,
            CaptureClockHttpIntegrationTest.Active original, CaptureClockHttpIntegrationTest.Active other,
            String reportId, String reportPath) throws Exception {
        var admin = bridge.login("admin");
        var detail = getTimeline(bridge, admin, reportPath + "3");
        var document = new LinkedHashMap<>(object(detail.get("document")));
        var day = records(document.remove("dayTimeline"));
        assertEquals(document, get(bridge, admin, reportPath + "3").get("document"),
                "a client without the view header must receive the previous exact shape");
        assertEquals(object(object(detail.get("header")).get("period")).get("start"), day.getFirst().get("start"));
        assertEquals(object(object(detail.get("header")).get("period")).get("end"), day.getLast().get("end"));
        var observed = records(object(getTimeline(bridge, admin, reportPath + "3", true).get("document")).get("dayTimeline"));
        var normal = observed.stream().filter(part -> "normal".equals(part.get("status")) && Boolean.TRUE.equals(part.get("photo")))
                .findFirst().orElseThrow();
        var selected = observed.stream().filter(part -> List.of("phone_interaction_observed").equals(part.get("observations")))
                .findFirst().orElseThrow();
        assertEquals("unknown", selected.get("status"), "a single phone observation is selectable without a management finding");
        assertNotEquals(normal.get("index"), selected.get("index"), "sessions remain separate on the same device");
        var request = map("kind", "observation", "facilityId", "facility", "studentId", "student", "serviceDate", DATE.toString(),
                "reportId", reportId, "revision", 3, "segment", selected.get("index"), "at", selected.get("start"));
        assertEquals(403, bridge.post(teacher, "/api/local-photos/requests", request).statusCode());
        var unobserved = new LinkedHashMap<>(request);
        unobserved.put("segment", normal.get("index"));
        unobserved.put("at", normal.get("start"));
        assertEquals(404, bridge.post(admin, "/api/local-photos/requests", unobserved).statusCode());
        var outside = new LinkedHashMap<>(request);
        outside.put("at", selected.get("end"));
        assertEquals(404, bridge.post(admin, "/api/local-photos/requests", outside).statusCode());
        var created = bridge.post(admin, "/api/local-photos/requests", request);
        assertEquals(201, created.statusCode(), created.body());
        String ticket = (String) bridge.body(created).get("requestId");
        var jpeg = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "jpeg", jpeg));
        byte[] bytes = jpeg.toByteArray();
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        String url = "http://127.0.0.1:" + bridge.port + "/api/local-photos";
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var view = HttpRequest.newBuilder(URI.create(url + "/requests/" + ticket + "/view")).timeout(Duration.ofSeconds(10)).GET().build();
            var received = pool.submit(() -> admin.http().send(view, HttpResponse.BodyHandlers.ofByteArray()));
            var poll = map("facilityId", "facility", "studentId", "student", "deviceId", original.device());
            assertEquals(204, bridge.post(other.client(), "/api/local-photos/device/poll", poll).statusCode());
            HttpResponse<String> offer = null;
            for (int attempt = 0; attempt < 30; attempt++) {
                offer = bridge.post(original.client(), "/api/local-photos/device/poll", poll);
                if (offer.statusCode() != 204) break;
                Thread.sleep(30);
            }
            assertNotNull(offer);
            assertEquals(200, offer.statusCode(), offer.body());
            var window = object(bridge.body(offer).get("window"));
            assertEquals(original.session(), window.get("sessionId"));
            assertEquals(selected.get("start"), window.get("start"));
            assertEquals(selected.get("end"), window.get("end"));
            String csrf = bridge.csrf(original.client());
            String imageUrl = url + "/device/" + ticket + "/image";
            String from = (String) window.get("start"), to = (String) window.get("end");
            assertEquals(403, sendTimelineImage(other.client(), imageUrl, bridge.csrf(other.client()), from, digest, bytes));
            assertEquals(422, sendTimelineImage(original.client(), imageUrl, csrf, to, digest, bytes));
            assertEquals(422, sendTimelineImage(original.client(), imageUrl, csrf, from, "0".repeat(64), bytes));
            assertEquals(204, sendTimelineImage(original.client(), imageUrl, csrf, from, digest, bytes));
            var result = received.get(10, TimeUnit.SECONDS);
            assertEquals(200, result.statusCode());
            assertEquals(window.get("start"), result.headers().firstValue("X-Photo-Captured-At").orElseThrow());
            assertArrayEquals(bytes, result.body());
        }
    }

    private static int sendTimelineImage(CaptureClockHttpIntegrationTest.Client client, String url, String csrf,
            String capturedAt, String digest, byte[] bytes) throws Exception {
        var image = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "image/jpeg").header("X-CSRF-TOKEN", csrf)
                .header("X-Photo-Captured-At", capturedAt).header("X-Photo-SHA256", digest)
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        return client.http().send(image, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private void verifyReportWithUnavailableTimelineSource(CaptureClockHttpIntegrationTest bridge,
            CaptureClockHttpIntegrationTest.Client teacher, String reportId, String reportPath) throws Exception {
        var report = object(getTimeline(bridge, teacher, reportPath + "3").get("document"));
        var source = records(object(report.get("sourceManifest")).get("selected")).getFirst();
        var segment = records(report.get("dayTimeline")).stream()
                .filter(entry -> Boolean.TRUE.equals(entry.get("photo"))).findFirst().orElseThrow();
        // A restored publication may have its original report sidecar but lack an interval source.
        assertEquals(1, jdbc.update("DELETE FROM rhv_study_interval_revision WHERE row_id=?", source.get("rowId")));
        var available = getTimeline(bridge, teacher, reportPath + "3");
        assertEquals(2L, observed(available));
        assertFalse(object(available.get("document")).containsKey("dayTimeline"));
        var admin = bridge.login("admin");
        var selection = map("kind", "timeline", "facilityId", "facility", "studentId", "student", "serviceDate", DATE.toString(),
                "reportId", reportId, "revision", 3, "segment", segment.get("index"), "at", segment.get("start"));
        assertEquals(404, bridge.post(admin, "/api/local-photos/requests", selection).statusCode());
    }

    private void verifyOverlappingRequests(CaptureClockHttpIntegrationTest bridge, EndReportWork worker,
            CaptureClockHttpIntegrationTest.Active ended, CaptureClockHttpIntegrationTest.Active other,
            String reportId, String reportPath) throws Exception {
        insertAccount("live", "student");
        var admin = bridge.login("admin");
        var tracking = startStudent(bridge, "live");
        var started = bridge.post(ended.client(), COMMANDS, http.command(ended.device(), "third-start", "start", 4, null));
        assertEquals(200, started.statusCode(), started.body());
        String session = (String) bridge.body(started).get("sessionId");
        var firstEnd = http.command(ended.device(), "third-end", "end", 5, session);
        var otherEnd = new LinkedHashMap<>(http.command(other.device(), "other-end", "end", 1, other.session()));
        otherEnd.put("studentId", "other");
        var live = map("schemaVersion", 1, "facilityId", "facility", "studentId", "live", "sessionId", tracking.session(),
                "deviceId", tracking.device(), "reportId", "end-fixture-live", "capturedAt", iso(clock.millis()), "analysis", "ok",
                "factors", map("person_visible", "yes", "phone_interaction", "no", "head_down", "no",
                        "reading_or_writing", "yes", "desk_resting", "no"), "evidenceRef", null);
        var photo = map("kind", "report", "facilityId", "facility", "studentId", "student", "serviceDate", DATE.toString(),
                "reportId", reportId, "revision", 3, "evidenceId", PHOTO);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var responses = pool.invokeAll(List.<Callable<HttpResponse<String>>>of(
                    () -> bridge.post(ended.client(), COMMANDS, firstEnd),
                    () -> bridge.post(other.client(), COMMANDS, otherEnd),
                    () -> bridge.post(tracking.client(), "/api/supervision/live-status", live),
                    () -> bridge.post(admin, "/api/local-photos/requests", photo)));
            int[] status = {200, 200, 202, 201};
            for (int i = 0; i < status.length; i++) {
                var response = responses.get(i).get(20, TimeUnit.SECONDS);
                assertEquals(status[i], response.statusCode(), response.body());
            }
            String id = (String) bridge.body(responses.getLast().get()).get("requestId");
            var viewer = pool.submit(() -> bridge.send(admin, "GET", "/api/local-photos/requests/" + id + "/view", null, null, null));
            var device = map("facilityId", "facility", "studentId", "student", "deviceId", ended.device());
            HttpResponse<String> offered = null;
            for (int attempt = 0; attempt < 20; attempt++) {
                offered = bridge.post(ended.client(), "/api/local-photos/device/poll", device);
                if (offered.statusCode() != 204) break;
                Thread.sleep(30);
            }
            assertNotNull(offered);
            assertEquals(200, offered.statusCode(), offered.body());
            assertEquals(id, bridge.body(offered).get("requestId"));
            assertEquals(PHOTO, bridge.body(offered).get("evidenceId"));
            assertEquals(204, bridge.send(admin, "DELETE", "/api/local-photos/requests/" + id,
                    null, bridge.csrf(admin), null).statusCode());
            var cancelled = viewer.get(5, TimeUnit.SECONDS);
            assertEquals(409, cancelled.statusCode(), cancelled.body());
            assertEquals("cancelled", bridge.body(cancelled).get("code"));
        }
        for (int i = 0; i < 100 && rows("rhv_supervision_status_sample WHERE report_id='end-fixture-live'") == 0; i++) {
            Thread.sleep(30);
        }
        assertEquals("applied", jdbc.queryForObject("""
                SELECT outcome FROM rhv_supervision_status_sample WHERE report_id='end-fixture-live'
                """, String.class));
        clock.advanceTo(clock.millis() + 121_000);
        worker.runDue();
        var items = records(get(bridge, admin, REPORTS + "/end-reports").get("items"));
        assertEquals(List.of("other", "student"), items.stream().map(item -> item.get("studentId")).toList());
        assertEquals(1L, countValue(items.getFirst().get("revision")));
        assertEquals(4L, countValue(items.getLast().get("revision")));
        assertEquals(2L, observed(get(bridge, admin, reportPath + "4")));
        assertEquals(0, rows("rhv_report_student_data WHERE end_event_id IS NOT NULL AND student_id='live'"));
    }

    private void insertAccount(String id, String role) {
        insertAccount(id, role, "facility");
    }

    private void insertAccount(String id, String role, String facility) {
        var valid = Timestamp.from(Instant.now().minusSeconds(60));
        jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)",
                id, id + ".login", CaptureClockHttpIntegrationTest.passwordHash, valid);
        String student = "student".equals(role) ? id : null;
        if (student != null) jdbc.update("INSERT INTO rhv_student VALUES (?,?,?,'active')", student, facility, student);
        jdbc.update("""
                INSERT INTO rhv_access_grant(grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from)
                VALUES ('membership',?,?,?,?,?,?)
                """, "membership-" + id, id, facility, role, student, valid);
    }

    private ChromeProbe launchBrowser() throws Exception {
        if (!"1".equals(System.getenv("RHV_END_REPORT_CHROME"))) return null;
        var legacyDate = DATE.minusDays(1);
        publishHistoricalFixture(legacyDate.toString());
        var root = Path.of("..").toAbsolutePath().normalize();
        var output = Path.of(Objects.requireNonNull(System.getenv("RHV_END_REPORT_CHROME_OUTPUT"))).toAbsolutePath();
        Files.createDirectories(output);
        for (String name : List.of("pending-visible", "limited-visible", "result.json", "failed.png", "failed-dom.txt")) {
            Files.deleteIfExists(output.resolve(name));
        }
        var command = new ProcessBuilder(Objects.requireNonNull(System.getenv("RHV_CHROME_NODE")),
                root.resolve("backend/src/test/browser/end-report-chrome.mjs").toString(), root.resolve("frontend").toString(),
                Integer.toString(port), DATE.toString(), legacyDate.toString(), output.toString());
        // The synthetic student is supplied after the second study session.
        // Keep Vite alive when the fixture pipe reaches EOF after startup.
        command.environment().put("CI", "true");
        command.environment().put("RHV_BROWSER_FIXTURE_PASSWORD", CaptureClockHttpIntegrationTest.PASSWORD);
        var process = command.redirectErrorStream(true).redirectOutput(output.resolve("process.log").toFile()).start();
        return new ChromeProbe(process, output);
    }

    private void publishHistoricalFixture(String date) {
        var today = records(registry().get("entries")).getFirst();
        var historical = new LinkedHashMap<>(period());
        for (String key : List.of("start", "end")) {
            historical.put(key, iso(ms(historical.get(key)) - 86_400_000));
        }
        historical.put("serviceDate", date);
        var cutoff = historical.get("end");
        var schedule = map("period", historical, "firstDataCutoff", cutoff,
                "supplementDataCutoff", iso(ms(cutoff) + 14_400_000));
        var config = new ReportInputConfiguration(schedule, today.get("aggregationPolicy"), null);
        var student = map("studentId", "student", "facilityId", "facility", "displayName", "Student",
                "status", "active", "teacherAccountIds", List.of());
        var roster = map("status", "ready", "facilityId", "facility", "snapshotId", "old-snapshot",
                "rosterVersion", "legacy-v1", "scopeKey", "fixture", "effectiveAt", cutoff, "generatedAt", cutoff,
                "totalCount", 1, "offset", 0, "limit", 100, "nextOffset", null, "items", List.of(student));
        var input = map("period", historical, "window", pick(historical, "start", "end"), "dataCutoff", cutoff,
                "rosterPages", List.of(roster), "sessions", map("status", "available", "receivedAt", cutoff,
                "completeFrom", historical.get("start"), "events", List.of(), "activeConfirmations", List.of()),
                "plans", List.of(), "captures", List.of(), "observations", List.of(), "context", List.of(),
                "policy", config.aggregationPolicy());
        ArchivedReportBrowserFixture.seed(jdbc, clock, config, input);
    }

    private record ChromeProbe(Process process, Path output) implements AutoCloseable {
        void provideStudent(CaptureClockHttpIntegrationTest.Active original, String capturedAt) throws Exception {
            var cookies = original.client().cookies().getCookieStore().getCookies().stream()
                    .filter(cookie -> !cookie.hasExpired())
                    .map(cookie -> map("name", cookie.getName(), "value", cookie.getValue(),
                            "path", cookie.getPath() == null ? "/" : cookie.getPath()))
                    .toList();
            // Fixture-only credentials stay in the process pipe and out of the retained browser artifacts.
            try (var input = process.getOutputStream()) {
                input.write(encode(map("deviceId", original.device(), "sessionId", original.session(),
                        "capturedAt", capturedAt, "cookies", cookies)).getBytes(StandardCharsets.UTF_8));
            }
        }

        void await(String phase) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            while (process.isAlive() && !Files.exists(output.resolve(phase)) && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertTrue(Files.exists(output.resolve(phase)), () -> "Chrome did not reach " + phase + " (" + output + ")");
        }
        void complete() throws Exception {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "Chrome verification timed out");
            assertEquals(0, process.exitValue(), () -> "Chrome verification failed in " + output);
            assertEquals("pass", object(json(Files.readString(output.resolve("result.json")))).get("status"));
        }
        @Override public void close() throws InterruptedException {
            if (process.isAlive()) {
                process.destroy();
                if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
            }
        }
    }

    private void verifiesRetention(StudyRetentionJob retention, CaptureClockHttpIntegrationTest bridge,
            String reportPath, String confirmation) throws Exception {
        long originalOffset = clock.offset;
        try {
            clock.advanceTo(DATE.plusDays(32).atTime(3, 0).toInstant(KST).toEpochMilli());
            assertTrue(pollFacility(retention, "facility").failedPhases().isEmpty());
            var reader = bridge.login("teacher");
            var result = object(getTimeline(bridge, reader, reportPath + "3").get("document"));
            assertEquals("expired", result.get("timelineStatus"));
            assertNull(result.get("timeline"));
            assertFalse(result.containsKey("dayTimeline"));
            assertEquals(2L, observed(map("document", result)));
            assertEquals("confirmed", get(bridge, reader, confirmation).get("status"));
            assertEquals(0, rows("rhv_report_student_detail"));

            clock.advanceTo(DATE.plusDays(92).atTime(3, 0).toInstant(KST).toEpochMilli());
            assertTrue(pollFacility(retention, "facility").failedPhases().isEmpty());
            assertTrue(pollFacility(retention, "facility").failedPhases().isEmpty());
            reader = bridge.login("teacher");
            assertEquals(404, bridge.send(reader, "GET", reportPath + "3", null, null, null).statusCode());
            assertEquals(404, bridge.send(reader, "GET", confirmation, null, null, null).statusCode());
            assertEquals(0, published());
            assertEquals(0, rows("rhv_report_confirmation"));
        } finally {
            clock.offset = originalOffset;
        }
    }

    private static String[] restartArgs() {
        var settings = new LinkedHashMap<String, String>();
        for (String entry : StudyIntervalHttpFixture.class.getAnnotation(SpringBootTest.class).properties()) {
            int equal = entry.indexOf('=');
            settings.put(entry.substring(0, equal), entry.substring(equal + 1));
        }
        settings.putAll(overrides());
        settings.put("server.port", "0");
        settings.put("spring.datasource.url", MYSQL.getJdbcUrl());
        settings.put("spring.datasource.username", MYSQL.getUsername());
        settings.put("spring.datasource.password", MYSQL.getPassword());
        settings.put("rhv.study-intervals.policy-registry-json", encode(registry()));
        settings.put("rhv.observation-intake.model-registry-json", encode(map("schemaVersion",1,
                "registryVersion","http-model-registry-v1","entries",List.of(map("model",MODEL,"compatibility","compatible")))));
        return settings.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
    }

    private CaptureClockHttpIntegrationTest.Active startStudent(CaptureClockHttpIntegrationTest app, String student) throws Exception {
        return startStudent(app, student, "facility");
    }

    private CaptureClockHttpIntegrationTest.Active startStudent(CaptureClockHttpIntegrationTest app, String student, String facility) throws Exception {
        var client = app.login(student);
        var registration = app.post(client, "/api/student-devices/register", map("facilityId", facility,
                "studentId", student, "requestId", student + "-device"));
        assertTrue(registration.statusCode() == 200 || registration.statusCode() == 201, registration.body());
        String device = (String) app.body(registration).get("deviceId");
        assertEquals(200, app.post(client, "/api/student-devices/" + device + "/connect", map("facilityId", facility,
                "studentId", student, "requestId", student + "-connection", "expectedRegistrationRevision", 1)).statusCode());
        var cmd = new LinkedHashMap<>(app.command(device, student + "-start", "start", 0, null));
        cmd.put("facilityId", facility);
        cmd.put("studentId", student);
        var started = app.post(client, COMMANDS, cmd);
        assertEquals(200, started.statusCode(), started.body());
        return new CaptureClockHttpIntegrationTest.Active(client, device, (String) app.body(started).get("sessionId"));
    }

    private Run nextPlan(CaptureClockHttpIntegrationTest.Active previous) throws Exception {
        var next = http.post(previous.client(), COMMANDS, http.command(previous.device(), "second-start", "start", 2, null));
        assertEquals(200, next.statusCode(), next.body());
        var active = new CaptureClockHttpIntegrationTest.Active(previous.client(), previous.device(),
                (String) http.body(next).get("sessionId"));
        var bind = new LinkedHashMap<>(http.issue(active, "second-stream"));
        bind.put("sessionRevision", 3L);
        var issued = http.post(active.client(), "/api/observations/capture-streams", bind);
        assertEquals(200, issued.statusCode(), issued.body());
        String stream = (String) object(http.body(issued).get("binding")).get("captureStreamId");
        var probe = http.probeRequest(active, stream, "second-probe");
        var response = http.post(active.client(), CaptureClockHttpIntegrationTest.PROBE, probe);
        var attempt = new CaptureClockHttpIntegrationTest.ClockRun(active, stream, probe,
                object(http.body(response).get("challenge")), http.wall(), http.mono());
        return startPlan(attempt, "second-clock", "second-policy", "second-plan", SHORT_WINDOW_END_MS);
    }

    private Map<String, Object> finishCapture(Run run, String plan, String name) throws Exception {
        long stopped = run.anchor() + 2000;
        clock.advanceTo(stopped + 500);
        var event = new LinkedHashMap<>(planEvent(run, plan, "stop", stopped));
        event.putAll(map("reason", "user_stopped", "captureEnabled", true));
        var stop = post(run, "/api/observations/capture-plan-events", event);
        assertEquals(201, stop.statusCode(), stop.body());
        assertEquals("verified", object(http.body(stop).get("receipt")).get("verification"));
        var batch = mutable(batch(run, name, run.anchor(), stopped));
        object(batch.get("scope")).put("planId", plan);
        return StudyIntervalWire.batch(batch);
    }

    private void sendEventually(CaptureClockHttpIntegrationTest bridge, CaptureClockHttpIntegrationTest.Client client,
            Object input) throws Exception {
        for (int i = 0; i < 80; i++) {
            var response = bridge.post(client, SYNC, input);
            if (response.statusCode() == 200 || response.statusCode() == 201) {
                assertTrue(member(object(bridge.body(response).get("batch")).get("status"), "accepted", "duplicate"),
                        response.body());
                return;
            }
            assertEquals(202, response.statusCode(), response.body());
            Thread.sleep(50);
        }
        fail("queued interval did not commit");
    }

    private Map<String, Object> current(CaptureClockHttpIntegrationTest app, CaptureClockHttpIntegrationTest.Client teacher)
            throws Exception {
        var items = records(get(app, teacher, REPORTS + "/end-reports").get("items"));
        assertEquals(List.of("student"), items.stream().map(item -> item.get("studentId")).toList());
        return items.getFirst();
    }

    private static Map<String, Object> get(CaptureClockHttpIntegrationTest app, CaptureClockHttpIntegrationTest.Client client,
            String path) throws Exception {
        var response = app.send(client, "GET", path, null, null, null);
        assertEquals(200, response.statusCode(), response.body());
        return app.body(response);
    }

    private static Map<String,Object> getTimeline(CaptureClockHttpIntegrationTest app, CaptureClockHttpIntegrationTest.Client client,
            String path) throws Exception {
        return getTimeline(app, client, path, false);
    }

    private static Map<String,Object> getTimeline(CaptureClockHttpIntegrationTest app, CaptureClockHttpIntegrationTest.Client client,
            String path, boolean showObservations) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port + path))
                .timeout(Duration.ofSeconds(15)).header("X-RHV-Report-View", "day-timeline-v1");
        if (showObservations) request.header("X-RHV-Report-Observations", "1");
        var response = client.http().send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.headers().allValues("Vary").stream().anyMatch(value -> value.contains("X-RHV-Report-View")));
        return app.body(response);
    }
    private static long observed(Map<String, Object> detail) {
        var facts = object(object(detail.get("document")).get("facts"));
        return countValue(object(object(facts.get("summary")).get("counts")).get("observationsReceived"));
    }
    private long published() { return rows("rhv_report_student_data WHERE end_event_id IS NOT NULL"); }
}
