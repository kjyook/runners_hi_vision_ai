package com.runnershigh.service.supervision;

import static com.runnershigh.service.messaging.ObservationMessageBroker.Lane.INTERVAL;
import static com.runnershigh.service.messaging.ObservationMessageBroker.Lane.LIVE;
import static com.runnershigh.service.supervision.SupervisionHttpTest.json;
import static com.runnershigh.service.supervision.SupervisionHttpTest.report;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import com.runnershigh.service.ServiceApplication;
import com.runnershigh.service.messaging.ObservationMessageBroker;
import com.rabbitmq.client.ConnectionFactory;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.servlet.session.cookie.secure=false", "rhv.bootstrap.enabled=false", "rhv.supervision.sweep-enabled=false",
        "rhv.auth.login-max-attempts=10000", "rhv.auth.login-window=1m", "rhv.auth.login-max-tracked-origins=100",
        "rhv.auth.login-max-concurrent=4",
        "rhv.messaging.enabled=true", "rhv.messaging.queue-prefix=live-http-test",
        "rhv.messaging.live-consumers=1", "rhv.study-intervals.enabled=false"
})
class QueuedLiveStatusHttpTest {
    private static final String REPORT_PATH = "/api/supervision/live-status";
    private static final String BROKER_USER = "live-test";
    private static final String BROKER_PASSWORD = "disposable-test-only";
    private static final int AMQP_PORT = 5672;

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("queued_live_http").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone", "UTC").withUrlParam("forceConnectionTimeZoneToSession", "true");

    @Container
    static final GenericContainer<?> RABBIT = new GenericContainer<>(DockerImageName.parse(
            "rabbitmq:4.1.4-management@sha256:294b01e1796a8acede4619f32a1c394fae1f8021e57986ea01aad38dc2a4f502"))
            .withEnv("RABBITMQ_DEFAULT_USER", BROKER_USER).withEnv("RABBITMQ_DEFAULT_PASS", BROKER_PASSWORD)
            .withExposedPorts(AMQP_PORT);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("rhv.messaging.uri", () -> "amqp://%s:%s@%s:%s/%%2f".formatted(
                BROKER_USER, BROKER_PASSWORD, RABBIT.getHost(), RABBIT.getMappedPort(AMQP_PORT)));
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired ObservationMessageBroker broker;
    @Autowired LiveStatusQueue queue;
    @Autowired TestClock clock;
    @Autowired PlatformTransactionManager transactions;
    @MockitoSpyBean SupervisionRepository repository;
    @Value("${local.server.port}") int port;
    private SupervisionHttpTest fixture;
    private SupervisionHttpTest.Client student;

    @BeforeEach
    void seed() throws Exception {
        clock.set(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        fixture = new SupervisionHttpTest();
        fixture.jdbc = jdbc;
        fixture.encoder = encoder;
        fixture.port = port;
        fixture.seed();
        student = fixture.login("student");
    }

    @Test
    void liveDeliveryIsIndependentAndDoesNotRefreshOnOutOfOrderOrPreviousSessionSamples() throws Exception {
        var other = fixture.login("other");
        broker.publish(INTERVAL, "interval lane backlog".getBytes(StandardCharsets.UTF_8));

        Instant base = clock.instant();
        Map<String, Object> first = report("student", "initial", base.minusSeconds(40), false, null);
        assertEquals(403, fixture.post(other, REPORT_PATH, first).statusCode());
        var response = fixture.post(student, REPORT_PATH, first);
        assertEquals(202, response.statusCode(), response.body());
        assertEquals(Map.of("status", "queued", "reportId", "initial"), json(response));
        await("the initial status", () -> "applied".equals(outcome("initial")));
        assertEquals(202, fixture.post(student, REPORT_PATH, first).statusCode());

        Instant receipt = base.plusSeconds(10);
        clock.set(receipt);
        submit("current", base.minusSeconds(20), false);
        await("the new status", () -> "applied".equals(outcome("current")));
        assertEquals(receipt, sampleReceipt("current"));
        Instant previousLiveReceipt = liveReceipt();

        clock.set(base.plusSeconds(20));
        submit("out-of-order", base.minusSeconds(30), true);
        await("the rejected older sample", () -> "ignored_out_of_order".equals(outcome("out-of-order")));
        assertEquals(previousLiveReceipt, liveReceipt());

        jdbc.update("""
                UPDATE rhv_study_session SET record_json=JSON_SET(record_json,'$.session.updatedAt',?)
                WHERE student_id='student' AND is_current=1
                """, base.minusSeconds(5).toString());
        submit("before-resume", base.minusSeconds(8), true);
        submit("after-resume", base.minusSeconds(1), false);
        await("the post-resume status", () -> "applied".equals(outcome("after-resume")));
        assertEquals("discarded", outcome("before-resume"));
        assertEquals(base, sampleReceipt("initial"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_supervision_alert", Integer.class));

        // Burst of API requests while the interval lane still has a backlog.
        Instant burstStart = clock.instant().minusMillis(100);
        try (var requests = Executors.newVirtualThreadPerTaskExecutor()) {
            var reports = IntStream.range(0, 12).mapToObj(i -> report("student", "burst-" + i,
                    burstStart.plusMillis(i), false, null)).toList();
            var calls = reports.stream().<Callable<Integer>>map(frame ->
                    () -> fixture.post(student, REPORT_PATH, frame).statusCode()).toList();
            var receipts = requests.invokeAll(calls);
            for (int i = 0; i < receipts.size(); i++) {
                int status = receipts.get(i).get();
                if (status == 503) status = fixture.post(student, REPORT_PATH, reports.get(i)).statusCode();
                assertEquals(202, status);
            }
        }
        await("all 12 HTTP deliveries", () -> jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_supervision_status_sample
                WHERE report_id LIKE 'burst-%' AND outcome<>'queued'
                """, Integer.class) == 12);
        assertEquals("burst-11", lastReport());
    }

    @Test
    void originalReceiptSurvivesBrokerOutageAndReplaysBeforeConsumption() throws Exception {
        Instant firstSeen = clock.instant();
        String id = "replayed-after-503";
        var request = report("student", id, firstSeen.minusSeconds(5), false, null);
        queue.close();
        byte[] delayed;
        try {
            assertEquals(0, RABBIT.execInContainer("rabbitmqctl", "stop_app").getExitCode());
            try {
                assertEquals(503, fixture.post(student, REPORT_PATH, request).statusCode());
                assertEquals(firstSeen, sampleReceipt(id));
                assertEquals("queued", outcome(id));
            } finally {
                assertEquals(0, RABBIT.execInContainer("rabbitmqctl", "start_app").getExitCode());
            }
            clock.set(firstSeen.plusSeconds(10));
            assertEquals(202, retryPublish(request));
            clock.set(firstSeen.plusSeconds(20));
            assertEquals(202, fixture.post(student, REPORT_PATH, request).statusCode());
            var changed = report("student", id, firstSeen.minusSeconds(5), true, null);
            assertEquals(409, fixture.post(student, REPORT_PATH, changed).statusCode());
            assertEquals(firstSeen, sampleReceipt(id));
            assertEquals("queued", outcome(id));
            delayed = holdFirstPublication(id);
        } finally {
            queue.start();
        }
        await("redelivery applied after consumer resumes", () -> "applied".equals(outcome(id)));
        broker.publish(LIVE, delayed);
        submit("duplicate-marker", firstSeen.minusSeconds(6), true);
        await("the duplicate was followed by the marker", () -> "ignored_out_of_order".equals(outcome("duplicate-marker")));
        assertEquals(firstSeen, liveReceipt());
        assertEquals(firstSeen, sampleReceipt(id));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM rhv_supervision_status_sample WHERE report_id=?
                """, Integer.class, id));
    }

    @Test
    void switchingMessagingOffAndBackOnPreservesBothKindsOfReceipt() throws Exception {
        Instant firstSeen = clock.instant();
        String pendingId = "pending-when-messaging-disabled";
        var pending = report("student", pendingId, firstSeen.minusSeconds(5), false, null);
        try (var direct = new SpringApplicationBuilder(ServiceApplication.class, ClockConfiguration.class).run(
                "--server.port=0", "--rhv.messaging.enabled=false", "--rhv.study-intervals.enabled=false",
                "--rhv.supervision.sweep-enabled=false", "--rhv.bootstrap.enabled=false",
                "--server.servlet.session.cookie.secure=false",
                "--rhv.auth.login-max-attempts=10000", "--rhv.auth.login-window=1m",
                "--rhv.auth.login-max-tracked-origins=100", "--rhv.auth.login-max-concurrent=4",
                "--spring.datasource.url=" + MYSQL.getJdbcUrl(),
                "--spring.datasource.username=" + MYSQL.getUsername(), "--spring.datasource.password=" + MYSQL.getPassword())) {
            assertTrue(direct.getBeansOfType(LiveStatusQueue.class).isEmpty());
            var directClock = direct.getBean(TestClock.class);
            directClock.set(firstSeen);
            var directHttp = new SupervisionHttpTest();
            directHttp.port = Integer.parseInt(direct.getEnvironment().getRequiredProperty("local.server.port"));
            var directStudent = directHttp.login("student");
            assertEquals(0, RABBIT.execInContainer("rabbitmqctl", "stop_app").getExitCode());
            try {
                assertEquals(503, fixture.post(student, REPORT_PATH, pending).statusCode());
                assertEquals("queued", outcome(pendingId));
                directClock.set(firstSeen.plusSeconds(15));
                var changed = report("student", pendingId, firstSeen.minusSeconds(5), true, null);
                assertEquals(409, directHttp.post(directStudent, REPORT_PATH, changed).statusCode());
                assertEquals("queued", outcome(pendingId));
                var recovered = directHttp.post(directStudent, REPORT_PATH, pending);
                assertEquals(200, recovered.statusCode(), recovered.body());
                assertEquals("applied", json(recovered).get("status"));
                assertEquals(firstSeen, sampleReceipt(pendingId));
                assertEquals(firstSeen, liveReceipt());
                assertEquals("duplicate", json(directHttp.post(directStudent, REPORT_PATH, pending)).get("status"));

                Instant legacyReceipt = firstSeen.plusSeconds(25);
                directClock.set(legacyReceipt);
                var legacy = report("student", "legacy-before-enable", legacyReceipt.minusSeconds(1), false, null);
                assertEquals("applied", json(directHttp.post(directStudent, REPORT_PATH, legacy)).get("status"));
                clock.set(legacyReceipt.plusSeconds(10));
                var enabledReplay = fixture.post(student, REPORT_PATH, legacy);
                assertEquals(200, enabledReplay.statusCode(), enabledReplay.body());
                assertEquals("duplicate", json(enabledReplay).get("status"));
                assertEquals("applied", outcome("legacy-before-enable"));
                assertEquals(legacyReceipt, sampleReceipt("legacy-before-enable"));
                assertEquals(legacyReceipt, liveReceipt());
                assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_supervision_status_sample", Integer.class));
            } finally {
                assertEquals(0, RABBIT.execInContainer("rabbitmqctl", "start_app").getExitCode());
            }
        }
    }

    @Test
    void staleObservationAndElapsedGrantCannotChangeStateWhileWorkerWaitsForTheStudentLock() throws Exception {
        Instant baseline = clock.instant();
        submit("baseline", baseline, false);
        await("baseline applied", () -> "applied".equals(outcome("baseline")));
        clock.set(baseline.plusSeconds(5));
        releaseAfterClockJump("expired-waiting", Duration.ofMinutes(4));
        assertEquals("baseline", lastReport());
        assertEquals(baseline, liveReceipt());

        jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE membership_id='m-student'",
                Timestamp.from(clock.instant().plusSeconds(30)));
        releaseAfterClockJump("grant-expired-waiting", Duration.ofSeconds(45));
        assertEquals("baseline", lastReport());
        assertEquals(baseline, liveReceipt());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_supervision_alert", Integer.class));
    }

    private void releaseAfterClockJump(String id, Duration jump) throws Exception {
        CountDownLatch workerReachedLock = new CountDownLatch(1);
        doAnswer(invocation -> {
            workerReachedLock.countDown();
            return invocation.callRealMethod();
        }).when(repository).lockLive(eq("facility"), eq("student"), eq("session-1"), any());
        var transaction = new TransactionTemplate(transactions);
        transaction.executeWithoutResult(status -> {
            jdbc.queryForObject("""
                    SELECT last_report_id FROM rhv_supervision_live_state
                    WHERE facility_id='facility' AND student_id='student' FOR UPDATE
                    """, String.class);
            try {
                Instant capturedAt = clock.instant();
                submit(id, capturedAt, true);
                assertTrue(workerReachedLock.await(5, TimeUnit.SECONDS), "worker reached the locked state row");
                submit(id, capturedAt, true);
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
            clock.set(clock.instant().plus(jump));
        });
        await("the report is discarded after the lock wait", () -> "discarded".equals(outcome(id)));
    }

    private void submit(String id, Instant capturedAt, boolean phone) throws Exception {
        var response = fixture.post(student, REPORT_PATH, report("student", id, capturedAt, phone, null));
        assertEquals(202, response.statusCode(), response.body());
    }

    private int retryPublish(Map<String, Object> request) throws Exception {
        Instant deadline = Instant.now().plusSeconds(20);
        int result;
        do {
            result = fixture.post(student, REPORT_PATH, request).statusCode();
            if (result != 503) return result;
            Thread.sleep(100);
        } while (Instant.now().isBefore(deadline));
        return result;
    }

    private byte[] holdFirstPublication(String id) throws Exception {
        var factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getMappedPort(AMQP_PORT));
        factory.setUsername(BROKER_USER);
        factory.setPassword(BROKER_PASSWORD);
        try (var connection = factory.newConnection(); var channel = connection.createChannel()) {
            for (;;) {
                var publication = channel.basicGet("live-http-test.live", true);
                assertNotNull(publication, "first publication is waiting for delivery");
                byte[] body = publication.getBody();
                Map<?, ?> pointer = SupervisionHttpTest.JSON.readValue(body, Map.class);
                if (!id.equals(pointer.get("reportId"))) continue;
                assertEquals(Set.of("schemaVersion", "facilityId", "studentId", "reportId", "fingerprint"), pointer.keySet());
                assertEquals(2, pointer.get("schemaVersion"));
                return body;
            }
        }
    }

    private String outcome(String id) {
        return jdbc.queryForObject("SELECT outcome FROM rhv_supervision_status_sample WHERE report_id=?", String.class, id);
    }

    private Instant sampleReceipt(String id) {
        return jdbc.queryForObject("SELECT received_at FROM rhv_supervision_status_sample WHERE report_id=?",
                Timestamp.class, id).toInstant();
    }

    private String lastReport() {
        return jdbc.queryForObject("""
                SELECT last_report_id FROM rhv_supervision_live_state
                WHERE facility_id='facility' AND student_id='student'
                """, String.class);
    }

    private Instant liveReceipt() {
        return Instant.parse(jdbc.queryForObject("""
                SELECT JSON_UNQUOTE(JSON_EXTRACT(snapshot_json,'$.lastReceivedAt'))
                FROM rhv_supervision_live_state WHERE facility_id='facility' AND student_id='student'
                """, String.class));
    }

    private static void await(String state, BooleanSupplier available) throws InterruptedException {
        Instant limit = Instant.now().plus(Duration.ofSeconds(20));
        while (!available.getAsBoolean() && Instant.now().isBefore(limit)) Thread.sleep(50);
        assertTrue(available.getAsBoolean(), state);
    }

    @TestConfiguration
    static class ClockConfiguration {
        @Bean @Primary TestClock liveStatusClock() { return new TestClock(new AtomicReference<>(Instant.now()), ZoneOffset.UTC); }
    }

    private static final class TestClock extends Clock {
        private final AtomicReference<Instant> now;
        private final ZoneId zone;

        private TestClock(AtomicReference<Instant> now, ZoneId zone) {
            this.now = now;
            this.zone = zone;
        }

        void set(Instant instant) { now.set(instant); }
        @Override public Instant instant() { return now.get(); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return new TestClock(now, zone); }
    }
}
