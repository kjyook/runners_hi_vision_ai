package com.runnershigh.service.observations;

import com.rabbitmq.client.ConnectionFactory;
import com.runnershigh.service.ServiceApplication;
import com.runnershigh.service.intervals.StudyIntervalSyncWire;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.messaging.ObservationMessageBroker;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;

import static com.runnershigh.service.aggregation.AggregationSupport.canonical;
import static com.runnershigh.service.aggregation.AggregationSupport.sha256;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real JSON/HTTP, MySQL, quorum delivery, pause/restart and worker read-after-commit. */
class StudyIntervalQueueHttpMysqlTest extends StudyIntervalHttpFixture {
    private static final String PREFIX = "rhv.interval-fixture";
    private static final int RABBIT_PORT = 5672;
    @Container static final GenericContainer<?> RABBIT = new GenericContainer<>(
            "rabbitmq:4.1.4-management@sha256:294b01e1796a8acede4619f32a1c394fae1f8021e57986ea01aad38dc2a4f502")
            .withExposedPorts(RABBIT_PORT).withEnv("RABBITMQ_DEFAULT_USER", "interval")
            .withEnv("RABBITMQ_DEFAULT_PASS", "fixture-only");
    @Autowired StudyIntervalQueue queue;
    @Autowired ObservationMessageBroker broker;

    @DynamicPropertySource
    static void queueSettings(DynamicPropertyRegistry registry) {
        registry.add("spring.flyway.target", () -> "49");
        registry.add("rhv.messaging.enabled", () -> true);
        registry.add("rhv.messaging.queue-prefix", () -> PREFIX);
        registry.add("rhv.messaging.interval-consumers", () -> 2);
        registry.add("rhv.devices.receipt-ttl", () -> "1s");
        registry.add("rhv.messaging.retry-delay", () -> "100ms");
        registry.add("rhv.messaging.interval-recovery.poll-delay", () -> "PT1H");
        registry.add("rhv.study-intervals.delivery-expiry.poll-delay", () -> "PT1H");
        registry.add("rhv.messaging.uri", StudyIntervalQueueHttpMysqlTest::uri);
    }

    static String uri() {
        return "amqp://interval:fixture-only@" + RABBIT.getHost() + ":" + RABBIT.getMappedPort(RABBIT_PORT);
    }

    @Override boolean retiredSchema() { return true; }

    @Test
    void brokerConfirmationAndLostReplyNeverClaimCommitAndRedeliveryPreservesReceipts() throws Exception {
        queue.stop();
        var run = run();
        var policy = prepare(run, MODEL);
        var original = batch(run, "queued-base", run.anchor(), run.anchor() + 2000);
        clock.advanceTo(run.anchor() + 2500);
        var input = envelope(run, original, List.of(original), policy, "queued-recent");
        var reply = post(run, SYNC, input);
        assertEquals(202, reply.statusCode(), reply.body());
        var queued = StudyIntervalSyncWire.queued(http.body(reply));
        assertEquals(original.get("batchId"), queued.get("batchId"));
        assertEquals(sha256(canonical(input)), queued.get("submissionHash"));
        assertEquals(0, rows("rhv_study_interval_revision"));

        // Discard the original HTTP reply and retry the exact immutable request while waiting.
        var repeated = post(run, SYNC, input);
        assertEquals(202, repeated.statusCode(), repeated.body());
        assertEquals(queued, StudyIntervalSyncWire.queued(http.body(repeated)));
        assertEquals(1, rows("rhv_study_interval_delivery"));
        var changed = mutable(input);
        object(changed.get("batch")).put("limitations", List.of("changed"));
        var conflict = post(run, SYNC, changed);
        assertEquals(409, conflict.statusCode(), conflict.body());
        assertEquals("content_conflict", object(http.body(conflict).get("batch")).get("reason"));

        var factory = new ConnectionFactory();
        factory.setUri(uri());
        try (var connection = factory.newConnection(); var consumer = connection.createChannel()) {
            var delivery = consumer.basicGet(PREFIX + ".interval", false);
            assertNotNull(delivery);
            assertEquals(2, delivery.getProps().getDeliveryMode());
            assertEquals(canonical(input), new String(delivery.getBody(), StandardCharsets.UTF_8));
            assertNull(consumer.basicGet(PREFIX + ".interval", false));
            // The consumer connection closes with the delivery still unacknowledged.
        }
        // Broker restart also preserves the unacknowledged quorum message.
        assertEquals(0, RABBIT.execInContainer("rabbitmqctl", "stop_app").getExitCode());
        try {
            var another = batch(run, "until-broker-recovers", run.anchor(), run.anchor() + 2000);
            var unavailable = post(run, BASE, another);
            assertEquals(503, unavailable.statusCode(), unavailable.body());
            assertEquals("retryable_error", http.body(unavailable).get("status"));
        } finally {
            assertEquals(0, RABBIT.execInContainer("rabbitmqctl", "start_app").getExitCode());
        }
        queue.start();
        var committed = settle(run, input);
        assertEquals(201, committed.statusCode(), committed.body());
        var result = StudyIntervalSyncWire.result(http.body(committed));
        assertEquals("accepted", object(result.get("recentState")).get("status"));
        broker.publish(ObservationMessageBroker.Lane.INTERVAL, canonical(input).getBytes(StandardCharsets.UTF_8));
        var duplicate = settle(run, input);
        assertEquals(result, StudyIntervalSyncWire.result(http.body(duplicate)));
        assertEquals(1, rows("rhv_study_interval_revision"));
        assertEquals(1, rows("rhv_study_recent"));

        // An independently delivered, out-of-order correction waits for its actual predecessor.
        var first = batch(run, "predecessor", run.anchor()+20_000, run.anchor()+22_000);
        clock.advanceTo(run.anchor()+22_500);
        var correction = mutable(first);
        correction.putAll(map("batchId","before-parent", "revision",2, "previousRevisionHash",StudyIntervalWire.contentHash(first)));
        var second = map("schemaVersion", 1, "batch", correction, "recentState", null);
        assertEquals(202, post(run, SYNC, second).statusCode());
        await(() -> rows("rhv_study_interval_delivery WHERE delivery_retryable=TRUE") == 1);
        assertEquals(1, rows("rhv_study_interval_revision"));
        var predecessor = map("schemaVersion", 1, "batch", first, "recentState", null);
        assertEquals(202, post(run, SYNC, predecessor).statusCode());
        assertEquals(201, settle(run, predecessor).statusCode());
        // First poll may surface the saved dependency failure while the same bytes are re-enqueued.
        var fixed = settle(run, second);
        assertEquals(201, fixed.statusCode(), fixed.body());
        assertEquals(3, rows("rhv_study_interval_revision"));
        assertEquals(2, rows("rhv_study_interval_root"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"unconfirmed-manual", "unconfirmed-scheduler", "confirmed-scheduler"})
    void pendingPacketUsesFreshAuthorizedDeviceGrantAfterLogoutAndBrokerRecovery(String scenario) throws Exception {
        boolean confirmed = "confirmed-scheduler".equals(scenario);
        var run = run();
        var batch = batch(run, "fresh-grant", run.anchor(), run.anchor() + 2000);
        clock.advanceTo(run.anchor() + 2500);
        var input = map("schemaVersion", 1, "batch", batch, "recentState", null);
        String device = run.active().device();
        var oldClient = run.active().client();
        var deviceProof = oldClient.cookies().getCookieStore().getCookies().stream()
                .filter(cookie -> "RHV_DEVICE_LOCAL".equals(cookie.getName())).findFirst().orElseThrow();
        queue.stop();
        boolean rabbitStopped = false;
        try {
            if (confirmed) {
                assertEquals(202, post(run, SYNC, input).statusCode());
                var factory = new ConnectionFactory();
                factory.setUri(uri());
                try (var connection = factory.newConnection(); var channel = connection.createChannel()) {
                    assertNotNull(channel.basicGet(PREFIX + ".interval", true));
                }
            } else {
                assertEquals(0, RABBIT.execInContainer("rabbitmqctl", "stop_app").getExitCode());
                rabbitStopped = true;
                var unavailable = post(run, SYNC, input);
                assertEquals(503, unavailable.statusCode(), unavailable.body());
                assertEquals("retryable_error", object(http.body(unavailable).get("batch")).get("status"));
            }
            var original = jdbc.queryForMap("""
                    SELECT received_at_ms,delivery_session_hash,delivery_published_at_ms FROM rhv_study_interval_delivery
                    """);
            assertEquals(confirmed, original.get("delivery_published_at_ms") != null);
            var disconnected = http.post(oldClient, "/api/student-devices/" + device + "/disconnect",
                    map("facilityId", "facility", "studentId", "student", "requestId", "disconnect-after-outage",
                            "expectedRegistrationRevision", 1, "expectedConnectionRevision", 1));
            assertEquals(200, disconnected.statusCode(), disconnected.body());
            assertEquals(204, http.send(oldClient, "POST", "/api/auth/logout", null, http.csrf(oldClient), null).statusCode());

            // Let the configured one-second control receipts expire before the real reconnect runs device cleanup.
            clock.advanceTo(clock.millis() + 2_000);
            var fresh = http.login("student");
            fresh.cookies().getCookieStore().add(URI.create("http://127.0.0.1:" + port), deviceProof);
            var connected = http.post(fresh, "/api/student-devices/" + device + "/connect",
                    map("facilityId", "facility", "studentId", "student", "requestId", "reconnect-after-outage",
                            "expectedRegistrationRevision", 1));
            assertEquals(200, connected.statusCode(), connected.body());
            assertEquals(0L, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM rhv_device_connection_version WHERE is_current AND auth_session_key=?
                    """, Long.class, original.get("delivery_session_hash")));
            assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM SPRING_SESSION WHERE SHA2(SESSION_ID,256)=?",
                    Long.class, original.get("delivery_session_hash")));

            if (rabbitStopped) {
                assertEquals(0, RABBIT.execInContainer("rabbitmqctl", "start_app").getExitCode());
                rabbitStopped = false;
            }
            if (!"unconfirmed-manual".equals(scenario)) {
                jdbc.update("UPDATE rhv_study_interval_delivery SET delivery_recovery_due_ms=?", clock.millis());
                queue.recover();
            } else {
                // Simulate a broker delivery arriving after its publisher confirmation was lost.
                broker.publish(ObservationMessageBroker.Lane.INTERVAL, canonical(input).getBytes(StandardCharsets.UTF_8));
            }
            queue.start();
            await(() -> rows("rhv_study_interval_delivery WHERE delivery_retryable=TRUE AND delivery_recovery_requires_grant"
                    + " AND delivery_recovery_due_ms=delivery_recovery_expires_ms") == 1);
            queue.stop();
            assertEquals(0, rows("rhv_study_interval_revision"));
            var path = "/api/study-intervals/deliveries/" + StudyIntervalQueue.deliveryId(input);
            var waiting = http.send(fresh, "GET", path, null, null, null);
            assertEquals(200, waiting.statusCode(), waiting.body());
            assertEquals("retry_submission", http.body(waiting).get("status"));
            var admitted = http.post(fresh, SYNC, input);
            assertEquals(0, rows("rhv_study_interval_delivery WHERE delivery_recovery_requires_grant"));
            assertEquals(202, admitted.statusCode(), admitted.body());
            assertEquals("queued", http.body(admitted).get("status"));
            var refreshed = jdbc.queryForMap("""
                    SELECT received_at_ms,delivery_session_hash,delivery_generation FROM rhv_study_interval_delivery
                    """);
            assertEquals(original.get("received_at_ms"), refreshed.get("received_at_ms"));
            assertTrue(!Objects.equals(original.get("delivery_session_hash"), refreshed.get("delivery_session_hash")));
            assertEquals(2L, ((Number) refreshed.get("delivery_generation")).longValue());
            queue.start();
            var recovered = new Run(new CaptureClockHttpIntegrationTest.Active(fresh, device, run.active().session()),
                    run.policy(), run.clock(), run.anchor(), run.uncertainty());
            var committed = settle(recovered, input);
            assertEquals(201, committed.statusCode(), committed.body());
            assertEquals(http.body(committed), http.body(settle(recovered, input)));
            assertEquals(1, rows("rhv_study_interval_revision"));
        } finally {
            if (rabbitStopped) RABBIT.execInContainer("rabbitmqctl", "start_app");
            queue.start();
        }
    }

    @Test
    void confirmedPacketSurvivesMoreThanTwentyTransientFailuresWithoutClientPolling() throws Exception {
        var run = run();
        var batch = batch(run, "retry-beyond-twenty", run.anchor(), run.anchor() + 2000);
        clock.advanceTo(run.anchor() + 2500);
        queue.stop();
        var attempts = new AtomicInteger();
        try (var listener = broker.consume(ObservationMessageBroker.Lane.INTERVAL, body -> {
            if (attempts.incrementAndGet() <= 25) throw new ObservationMessageBroker.Retry("transient fixture outage");
            queue.apply(body);
        })) {
            var admitted = post(run, SYNC, map("schemaVersion", 1, "batch", batch, "recentState", null));
            assertEquals(202, admitted.statusCode(), admitted.body());
            await(() -> rows("rhv_study_interval_delivery WHERE delivery_result_json IS NOT NULL") == 1);
            assertEquals(26, attempts.get());
            assertEquals(1, rows("rhv_study_interval_revision"));
        } finally {
            queue.start();
        }
    }

    @Test
    void recoversConfirmedPacketWithoutClientRetryAndCleansExpiredStaging() throws Exception {
        queue.stop();
        var run = run();
        var batch = batch(run, "lost-confirmed", run.anchor(), run.anchor() + 2000);
        clock.advanceTo(run.anchor() + 2500);
        var input = map("schemaVersion", 1, "batch", batch, "recentState", null);
        var factory = new ConnectionFactory();
        factory.setUri(uri());
        try (var connection = factory.newConnection(); var channel = connection.createChannel()) {
            assertEquals(202, post(run, SYNC, input).statusCode());
            var lost = channel.basicGet(PREFIX + ".interval", true);
            assertNotNull(lost);
            assertArrayEquals(canonical(input).getBytes(StandardCharsets.UTF_8), lost.getBody());
            assertEquals(1, rows("rhv_study_interval_delivery WHERE delivery_recovery_payload IS NOT NULL"));
            jdbc.update("UPDATE rhv_study_interval_delivery SET delivery_recovery_due_ms=?", clock.millis());
            queue.recover();
            assertEquals(1, channel.queueDeclarePassive(PREFIX + ".interval").getMessageCount());
            queue.start();
            await(() -> rows("rhv_study_interval_revision") == 1
                    && rows("rhv_study_interval_delivery WHERE delivery_recovery_payload IS NOT NULL") == 0);

            queue.stop();
            var other = batch(run, "expired-staging", run.anchor(), run.anchor() + 2000);
            var second = post(run, SYNC, map("schemaVersion", 1, "batch", other, "recentState", null));
            assertEquals(202, second.statusCode(), second.body());
            assertNotNull(channel.basicGet(PREFIX + ".interval", true));
            jdbc.update("""
                    UPDATE rhv_study_interval_delivery SET delivery_recovery_due_ms=?,delivery_recovery_expires_ms=?
                    WHERE delivery_recovery_payload IS NOT NULL
                    """, clock.millis(), clock.millis());
            queue.recover();
            assertEquals(0, channel.queueDeclarePassive(PREFIX + ".interval").getMessageCount());
            assertEquals(1, rows("rhv_study_interval_delivery WHERE delivery_recovery_payload IS NOT NULL"));
            expiresWithMessagingDisabled();
            assertEquals(0, rows("rhv_study_interval_delivery WHERE delivery_recovery_due_ms IS NOT NULL"));
            assertEquals(0, rows("rhv_study_interval_delivery WHERE delivery_recovery_payload IS NOT NULL"));
            assertEquals(1, rows("rhv_study_interval_revision"));
        } finally {
            queue.start();
        }
    }

    private void expiresWithMessagingDisabled() throws Exception {
        var settings = new LinkedHashMap<String, String>();
        for (String entry : StudyIntervalHttpFixture.class.getAnnotation(SpringBootTest.class).properties()) {
            int separator = entry.indexOf('=');
            settings.put(entry.substring(0, separator), entry.substring(separator + 1));
        }
        settings.put("server.port", "0");
        settings.put("spring.flyway.target", "49");
        settings.put("spring.datasource.url", MYSQL.getJdbcUrl());
        settings.put("spring.datasource.username", MYSQL.getUsername());
        settings.put("spring.datasource.password", MYSQL.getPassword());
        settings.put("rhv.study-intervals.policy-registry-json", encode(registry()));
        settings.put("rhv.messaging.enabled", "false");
        settings.put("rhv.study-intervals.delivery-expiry.poll-delay", "PT0.2S");
        var args = settings.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        try (var direct = new SpringApplicationBuilder(ServiceApplication.class, Clocks.class).run(args)) {
            assertTrue(direct.getBeansOfType(StudyIntervalQueue.class).isEmpty());
            await(() -> rows("rhv_study_interval_delivery WHERE delivery_recovery_payload IS NOT NULL") == 0);
        }
    }

    @Test
    void reportsCommitThroughAnAuthorizedReadWithoutAnotherPost() throws Exception {
        queue.stop();
        var run = run();
        var batch = batch(run, "receipt-read", run.anchor(), run.anchor() + 2000);
        clock.advanceTo(run.anchor() + 2500);
        try {
            var admitted = post(run, SYNC, map("schemaVersion", 1, "batch", batch, "recentState", null));
            assertEquals(202, admitted.statusCode(), admitted.body());
            String path = admitted.headers().firstValue("Location").orElseThrow();
            assertTrue(path.matches("/api/study-intervals/deliveries/[a-f0-9]{64}"));
            var client = run.active().client();
            var queued = http.send(client, "GET", path, null, null, null);
            assertEquals(202, queued.statusCode(), queued.body());
            assertEquals("pending", http.body(queued).get("status"));
            assertEquals(0, rows("rhv_study_interval_revision"));
            assertEquals(1, rows("rhv_study_interval_delivery"));
            assertEquals(404, http.send(http.login("other"), "GET", path, null, null, null).statusCode());
            assertEquals(403, http.send(http.login("student"), "GET", path, null, null, null).statusCode());
            assertEquals(400, http.send(client, "GET", path + "?unexpected=1", null, null, null).statusCode());
            queue.start();
            await(() -> rows("rhv_study_interval_delivery WHERE delivery_result_json IS NOT NULL") == 1);
            var complete = http.send(client, "GET", path, null, null, null);
            assertEquals(200, complete.statusCode(), complete.body());
            var result = StudyIntervalSyncWire.result(http.body(complete));
            assertEquals(batch.get("batchId"), object(object(result.get("batch")).get("receipt")).get("batchId"));
            assertEquals(0, rows("rhv_study_interval_delivery WHERE delivery_recovery_payload IS NOT NULL"));
        } finally {
            queue.start();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RHV_INTERVAL_QUEUE_CHROME", matches = "1")
    void nativeIndexedDbKeepsQueuedPacketAcrossPageReloadUntilMySqlCommits() throws Exception {
        queue.stop();
        var run = run();
        var batch = batch(run, "chrome", run.anchor(), run.anchor() + 2000);
        clock.advanceTo(run.anchor() + 2500);
        var root = Path.of("..").toAbsolutePath().normalize();
        var output = Path.of(Objects.requireNonNull(System.getenv("RHV_INTERVAL_QUEUE_CHROME_OUTPUT")));
        Files.createDirectories(output);
        Files.deleteIfExists(output.resolve("queued"));
        Files.deleteIfExists(output.resolve("committed.json"));
        Files.writeString(output.resolve("input.json"), canonical(map("now", clock.millis(),
                "submission", map("schemaVersion", 1, "batch", batch, "recentState", null))));
        var browser = new ProcessBuilder(Objects.requireNonNull(System.getenv("RHV_CHROME_NODE")),
                root.resolve("backend/src/test/browser/interval-queue-chrome.mjs").toString(),
                root.resolve("frontend").toString(), Integer.toString(port), output.toString())
                .redirectErrorStream(true).redirectOutput(output.resolve("browser.log").toFile());
        var cookies = run.active().client().cookies().getCookieStore().getCookies().stream()
                .map(cookie -> map("name", cookie.getName(), "value", cookie.getValue())).toList();
        browser.environment().put("RHV_INTERVAL_QUEUE_BROWSER_COOKIES", canonical(cookies));
        var process = browser.start();
        try {
            for (int attempt = 0; attempt < 300 && !Files.exists(output.resolve("queued")) && process.isAlive(); attempt++) {
                Thread.sleep(100);
            }
            assertTrue(Files.exists(output.resolve("queued")), "Browser did not observe 202: see browser.log");
            assertEquals(0, rows("rhv_study_interval_revision"));
            queue.start();
            assertTrue(process.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), "See browser.log");
            var receipt = StudyIntervalWire.receipt(json(Files.readString(output.resolve("committed.json"))));
            assertEquals(batch.get("batchId"), receipt.get("batchId"));
            assertEquals(1, rows("rhv_study_interval_revision"));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private HttpResponse<String> settle(Run run, Map<String,Object> input) throws Exception {
        for (int i = 0; i < 300; i++) {
            var response = post(run, SYNC, input);
            if (response.statusCode() != 202 && response.statusCode() != 503) return response;
            Thread.sleep(100);
        }
        throw new AssertionError("Interval never reached a committed or permanently failed outcome");
    }

    private static void await(BooleanSupplier predicate) throws InterruptedException {
        for (int i = 0; i < 300; i++) {
            if (predicate.getAsBoolean()) return;
            Thread.sleep(100);
        }
        fail("The broker worker did not finish the expected MySQL update");
    }
}
