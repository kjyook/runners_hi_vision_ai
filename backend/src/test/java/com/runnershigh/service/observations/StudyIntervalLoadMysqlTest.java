package com.runnershigh.service.observations;

import com.runnershigh.service.intervals.*;
import com.runnershigh.service.observations.load.*;
import com.runnershigh.service.reports.*;
import com.runnershigh.service.roster.MysqlRosterHistoryRepository;
import com.zaxxer.hikari.HikariDataSource;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.annotation.*;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.*;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Opt-in synthetic replay with genuine HTTP authority. No browser, actual inference, OS photo or
 * production SLA claim.
 */
@EnabledIfEnvironmentVariable(named = "RHV_DEVICE_FIRST_LOAD", matches = "1")
@Testcontainers
@Import(StudyIntervalLoadMysqlTest.Configuration.class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StudyIntervalLoadMysqlTest {
    @Container
    static final MySQLContainer MYSQL =
            new MySQLContainer(
                            "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
                    .withCommand("--skip-log-bin", "--information-schema-stats-expiry=0")
                    .withDatabaseName("study_interval_load")
                    .withUsername("test")
                    .withPassword("fixture-only")
                    .withUrlParam("connectionTimeZone", "UTC")
                    .withUrlParam("forceConnectionTimeZoneToSession", "true");

    static String setting(String name, String fallback) {
        return System.getenv().getOrDefault(name, fallback);
    }

    static final int STUDENTS = Integer.parseInt(setting("RHV_LOAD_STUDENTS", "1")),
            CADENCE = Integer.parseInt(setting("RHV_LOAD_CADENCE_SECONDS", "20")),
            CONCURRENCY = Integer.parseInt(setting("RHV_LOAD_CONCURRENCY", "1"));
    static final long
            DURATION = Long.parseLong(setting("RHV_LOAD_DURATION_SECONDS", "28800")) * 1000,
            UNCERTAINTY = 10000;
    static final int REQUEST_BUDGET = 8;
    static final int MAX_SYNC_ATTEMPTS = 12;
    static final String SYNC_ROUTE = "/api/study-intervals/sync";
    static final List<String> SERVER_PHOTO_TABLES =
            List.of(
                    "rhv_evidence_local",
                    "rhv_evidence_asset",
                    "rhv_evidence_request",
                    "rhv_interval_evidence_day",
                    "rhv_interval_evidence_selection",
                    "rhv_report_evidence_selection",
                    "rhv_report_evidence_intent");
    static final String MODE = setting("RHV_LOAD_MODE", "compact"),
            SUPPLEMENT = setting("RHV_LOAD_SUPPLEMENT", "unchanged");
    static final boolean RETRY_BURST = "1".equals(setting("RHV_LOAD_RETRY_BURST", "0"));
    static final LocalDate DAY = LocalDate.now(ZoneOffset.UTC).plusDays(1);
    static final long MIDNIGHT = DAY.atStartOfDay().toInstant(ZoneOffset.ofHours(9)).toEpochMilli(),
            ANCHOR = MIDNIGHT + 13 * 3600000 + 59 * 60000 + 1,
            END = ANCHOR + DURATION,
            FIRST = MIDNIGHT + 22 * 3600000,
            SECOND = FIRST + 4 * 3600000;
    static final Map<String, Object> MODEL = StudyIntervalHttpMysqlTest.MODEL;
    static final ReplayClock CLOCK = new ReplayClock();
    static volatile LoadDataSourceMetrics METRICS;

    static Map<String, Object> period() {
        return map(
                "facilityId",
                "facility",
                "serviceDate",
                DAY.toString(),
                "start",
                iso(MIDNIGHT),
                "end",
                iso(FIRST),
                "timezone",
                "Asia/Seoul",
                "dayPolicyVersion",
                "load-day-v1");
    }

    static Map<String, Object> quality() {
        return map(
                "minPresenceObservations",
                1,
                "minReceivedCoverage",
                0.5,
                "minPresenceCoverage",
                0.5,
                "minDistinctPeriods",
                1);
    }

    static Map<String, Object> registry() {
        return map(
                "schemaVersion",
                1,
                "version",
                "load-policy-v1",
                "entries",
                List.of(
                        map(
                                "schedule",
                                map(
                                        "period",
                                        period(),
                                        "firstDataCutoff",
                                        iso(FIRST),
                                        "supplementDataCutoff",
                                        iso(SECOND)),
                                "aggregationPolicy",
                                map(
                                        "version",
                                        "load-aggregate-v1",
                                        "scope",
                                        "day",
                                        "mode",
                                        "research",
                                        "modelQuality",
                                        "unverified",
                                        "qualityEvidenceRef",
                                        null,
                                        "periodMinutes",
                                        30,
                                        "maxExpectedSlots",
                                        10000,
                                        "quality",
                                        quality(),
                                        "focus",
                                        null,
                                        "attention",
                                        null),
                                "evidencePolicy",
                                null,
                                "recentAnalysisPolicy",
                                map(
                                        "quality",
                                        quality(),
                                        "qualityApproved",
                                        false,
                                        "attention",
                                        null,
                                        "absence",
                                        null))));
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        for (String property :
                StudyIntervalHttpMysqlTest.class.getAnnotation(SpringBootTest.class).properties()) {
            int split = property.indexOf('=');
            String value = property.substring(split + 1);
            r.add(property.substring(0, split), () -> value);
        }
        r.add("spring.datasource.url", MYSQL::getJdbcUrl);
        r.add("spring.datasource.username", MYSQL::getUsername);
        r.add("spring.datasource.password", MYSQL::getPassword);
        r.add("rhv.study-intervals.policy-registry-json", () -> encode(registry()));
        r.add(
                "rhv.observation-intake.model-registry-json",
                () ->
                        encode(
                                map(
                                        "schemaVersion",
                                        1,
                                        "registryVersion",
                                        "load-model-v1",
                                        "entries",
                                        List.of(
                                                map(
                                                        "model",
                                                        MODEL,
                                                        "compatibility",
                                                        "compatible")))));
        for (String key :
                List.of(
                        "rhv.devices.connection-lease",
                        "rhv.capture-streams.binding-ttl",
                        "rhv.capture-clock.profile-validity")) r.add(key, () -> "24h");
        r.add("rhv.interval-report-publication.enabled", () -> "false");
        r.add("rhv.evidence.enabled", () -> "false");
        r.add("rhv.interval-evidence.enabled", () -> "false");
        r.add("rhv.study-intervals.max-concurrent-requests", () -> REQUEST_BUDGET);
        int fixtureCohortCapacity = Math.max(100, 2 * STUDENTS);
        r.add("rhv.capture-plan-policies.max-policies", () -> fixtureCohortCapacity);
        r.add("rhv.capture-plan-policies.max-requests", () -> fixtureCohortCapacity);
        r.add("rhv.capture-plan-events.max-records", () -> 2 * fixtureCohortCapacity);
        r.add("rhv.capture-plan-events.max-report-rows", () -> 2 * fixtureCohortCapacity);
        r.add("server.servlet.session.timeout", () -> "72h");
        r.add(
                "rhv.observation-intake.max-audit-records",
                () -> String.valueOf(Math.max(100000, STUDENTS * 1440 * 4)));
        r.add(
                "rhv.capture-settings.registry-json",
                () ->
                        encode(
                                map(
                                        "schemaVersion",
                                        1,
                                        "version",
                                        "load-settings-v1",
                                        "facilities",
                                        List.of(
                                                map(
                                                        "facilityId",
                                                        "facility",
                                                        "capture",
                                                        map(
                                                                "version",
                                                                "load-sampling-v1",
                                                                "analysisScheduleVersion",
                                                                "load-analysis-v1",
                                                                "cadenceMs",
                                                                CADENCE * 1000,
                                                                "maxLatenessMs",
                                                                500,
                                                                "frameTimeoutMs",
                                                                5000,
                                                                "processingTimeoutMs",
                                                                10000,
                                                                "mimeType",
                                                                "image/jpeg",
                                                                "targetScope",
                                                                "assigned_study_place"),
                                                        "storage",
                                                        map(
                                                                "version",
                                                                "load-retention-v1",
                                                                "retentionDays",
                                                                7,
                                                                "maxLocalImageBytes",
                                                                100000000,
                                                                "minFreeBytes",
                                                                0,
                                                                "maxTransferGraceMs",
                                                                5000),
                                                        "camera",
                                                        map(
                                                                "width",
                                                                640,
                                                                "height",
                                                                480,
                                                                "jpegQuality",
                                                                0.8),
                                                        "delivery",
                                                        map(
                                                                "maxRecords",
                                                                5000,
                                                                "maxPayloadBytes",
                                                                16777216,
                                                                "maxAttempts",
                                                                10,
                                                                "retryDelayMs",
                                                                5000,
                                                                "entryTtlMs",
                                                                86400000,
                                                                "ackRetentionMs",
                                                                3600000,
                                                                "leaseMs",
                                                                30000,
                                                                "pollMs",
                                                                1000),
                                                        "maintenanceIntervalMs",
                                                        3600000)))));
    }

    static final class ReplayClock extends Clock {
        volatile long offset = MIDNIGHT + 13 * 3600000 - System.currentTimeMillis();

        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        public Clock withZone(ZoneId zone) {
            return this;
        }

        public Instant instant() {
            return Instant.now().plusMillis(offset);
        }

        synchronized void advance(long at) {
            offset += Math.max(0, at - instant().toEpochMilli());
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Configuration {
        @Bean
        @Primary
        ReplayClock loadClock() {
            return CLOCK;
        }

        @Bean
        static BeanPostProcessor loadDataSourceMetrics() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name)
                        throws BeansException {
                    if (bean instanceof HikariDataSource source) {
                        METRICS = new LoadDataSourceMetrics(source);
                        return METRICS;
                    }
                    return bean;
                }
            };
        }
    }

    @Value("${local.server.port}")
    int port;

    @Autowired org.springframework.context.ApplicationContext context;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MysqlObservationRepository observations;
    @Autowired MysqlStudyIntervalRepository intervals;
    @Autowired MysqlCapturePlanEventRepository plans;
    @Autowired StudyIntervalPolicyRegistry policies;
    final Map<String, Long> httpCounts = new ConcurrentSkipListMap<>(),
            requestBytes = new ConcurrentSkipListMap<>(),
            responseBytes = new ConcurrentSkipListMap<>(),
            latencies = new ConcurrentSkipListMap<>();
    final Map<String, Map<String, Long>> latencyMillisHistogram = new ConcurrentSkipListMap<>();
    final Map<String, Long> latencyMaxNanos = new ConcurrentSkipListMap<>();
    final Map<Integer, ConcurrentSkipListMap<Long, Long>> syncAttemptLatencyMillis =
            new ConcurrentSkipListMap<>();
    final ConcurrentSkipListMap<Long, Long> logicalSyncLatencyMillis =
            new ConcurrentSkipListMap<>();
    final List<Map<String, Object>> timings = new ArrayList<>();
    volatile long hotDeadline = Long.MAX_VALUE;
    final AtomicInteger maxPoolPending = new AtomicInteger(),
            maxPoolActive = new AtomicInteger(),
            httpInFlight = new AtomicInteger(),
            maxHttpInFlight = new AtomicInteger();
    final AtomicLong maxUsedHeap = new AtomicLong();
    final LongAdder actualRawObservations = new LongAdder(),
            actualCompactObservations = new LongAdder();

    record Client(CookieManager cookies, String csrf) {}

    record Run(
            String student,
            Client client,
            String device,
            String session,
            String stream,
            Map<String, Object> policy,
            Map<String, Object> clock,
            String plan,
            Map<String, Object> scope) {}

    Map<String, Object> body(HttpResponse<String> response) {
        return object(json(response.body()));
    }

    HttpResponse<String> send(
            Client client, String method, String route, Object payload, int expected)
            throws Exception {
        HttpResponse<String> response =
                exchange(
                        client,
                        method,
                        route,
                        payload == null ? null : encode(payload),
                        "application/json");
        assertEquals(expected, response.statusCode(), route + " " + response.body());
        return response;
    }

    // Reuse a transport so hundreds of authenticated clients do not each consume a selector and a
    // connection pool.
    // Cookie jars and CSRF tokens remain independent per synthetic student.
    private HttpClient http = newTransport();

    private static HttpClient newTransport() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    HttpResponse<String> exchange(
            Client client, String method, String route, String text, String contentType)
            throws Exception {
        if (System.nanoTime() > hotDeadline)
            throw new IllegalStateException("resource_time_budget_exhausted");
        String key = method + " " + route.split("\\?")[0];
        URI uri = URI.create("http://127.0.0.1:" + port + route);
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30));
        client.cookies
                .get(uri, Map.of())
                .forEach((name, values) -> values.forEach(value -> request.header(name, value)));
        if (client.csrf != null) request.header("X-CSRF-TOKEN", client.csrf);
        if (text != null) request.header("Content-Type", contentType);
        HttpResponse<String> response;
        maxHttpInFlight.accumulateAndGet(httpInFlight.incrementAndGet(), Math::max);
        long at = System.nanoTime();
        try {
            response =
                    http.send(
                            request.method(
                                            method,
                                            text == null
                                                    ? HttpRequest.BodyPublishers.noBody()
                                                    : HttpRequest.BodyPublishers.ofString(text))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
        } finally {
            httpInFlight.decrementAndGet();
        }
        long elapsed = System.nanoTime() - at;
        client.cookies.put(uri, response.headers().map());
        if (SYNC_ROUTE.equals(route)) {
            syncAttemptLatencyMillis
                    .computeIfAbsent(response.statusCode(), status -> new ConcurrentSkipListMap<>())
                    .merge(TimeUnit.NANOSECONDS.toMillis(elapsed), 1L, Long::sum);
        }
        maxUsedHeap.accumulateAndGet(
                Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory(), Math::max);
        httpCounts.merge(key + " status=" + response.statusCode(), 1L, Long::sum);
        requestBytes.merge(
                key,
                text == null ? 0L : (long) text.getBytes(StandardCharsets.UTF_8).length,
                Long::sum);
        responseBytes.merge(
                key, (long) response.body().getBytes(StandardCharsets.UTF_8).length, Long::sum);
        latencies.merge(key, elapsed, Long::sum);
        latencyMillisHistogram
                .computeIfAbsent(key, k -> new ConcurrentSkipListMap<>())
                .merge(Long.toString(elapsed / 1000000), 1L, Long::sum);
        latencyMaxNanos.merge(key, elapsed, Math::max);
        if (METRICS.underlying() instanceof HikariDataSource pool
                && pool.getHikariPoolMXBean() != null) {
            maxPoolActive.accumulateAndGet(
                    pool.getHikariPoolMXBean().getActiveConnections(), Math::max);
            maxPoolPending.accumulateAndGet(
                    pool.getHikariPoolMXBean().getThreadsAwaitingConnection(), Math::max);
        }
        return response;
    }

    Map<String, Object> sync(Client client, String exactBody, boolean duplicateRound)
            throws Exception {
        long started = System.nanoTime();
        for (int attempt = 0; attempt < MAX_SYNC_ATTEMPTS; attempt++) {
            var response = exchange(client, "POST", SYNC_ROUTE, exactBody, "application/json");
            if (response.statusCode() != 503) {
                if (duplicateRound) {
                    assertEquals(200, response.statusCode(), response.body());
                } else if (attempt == 0 || response.statusCode() != 200) {
                    assertEquals(201, response.statusCode(), response.body());
                }
                var result = StudyIntervalSyncWire.result(body(response));
                String recent = (String) object(result.get("recentState")).get("status");
                if (!"deferred".equals(recent)) {
                    assertTrue(Set.of("accepted", "duplicate").contains(recent), response.body());
                    logicalSyncLatencyMillis.merge(
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                            1L,
                            Long::sum);
                    return result;
                }
            }
            // Even when the base receipt has already been committed, a retry reuses the exact
            // bytes.
            if (attempt + 1 < MAX_SYNC_ATTEMPTS) {
                long backoff = 25L << Math.min(attempt, 5);
                Thread.sleep(backoff + Math.floorMod(exactBody.hashCode(), 25));
            }
        }
        throw new IllegalStateException("sync_retry_budget_exhausted");
    }

    private static Map<String, Object> latencyStats(SortedMap<Long, Long> histogram) {
        long samples = histogram.values().stream().mapToLong(Long::longValue).sum();
        if (samples == 0) return map("samples", 0);
        long p50 = (samples + 1) / 2;
        long p95 = (samples * 95 + 99) / 100;
        long p99 = (samples * 99 + 99) / 100;
        long seen = 0;
        var result = new LinkedHashMap<String, Object>();
        result.put("samples", samples);
        for (var entry : histogram.entrySet()) {
            seen += entry.getValue();
            if (seen >= p50) result.putIfAbsent("p50MillisFloor", entry.getKey());
            if (seen >= p95) result.putIfAbsent("p95MillisFloor", entry.getKey());
            if (seen >= p99) result.putIfAbsent("p99MillisFloor", entry.getKey());
        }
        result.put("maxMillisFloor", histogram.lastKey());
        return result;
    }

    private Map<String, Object> syncLatencies() {
        var byStatus = new TreeMap<String, Object>();
        syncAttemptLatencyMillis.forEach(
                (status, histogram) ->
                        byStatus.put(String.valueOf(status), latencyStats(histogram)));
        return map(
                "attemptByHttpStatus",
                byStatus,
                "logicalSuccessIncludingBackoff",
                latencyStats(logicalSyncLatencyMillis),
                "scope",
                "nearest-rank buckets in whole milliseconds; logical duration excludes queue wait"
                    + " and payload generation");
    }

    private void resetHttpMeasurements() {
        httpCounts.clear();
        requestBytes.clear();
        responseBytes.clear();
        latencies.clear();
        latencyMillisHistogram.clear();
        latencyMaxNanos.clear();
        syncAttemptLatencyMillis.clear();
        logicalSyncLatencyMillis.clear();
        maxHttpInFlight.set(0);
        maxPoolActive.set(0);
        maxPoolPending.set(0);
    }

    Client login(String student) throws Exception {
        var cookies = new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER);
        String csrf =
                (String)
                        body(send(new Client(cookies, null), "GET", "/api/auth/csrf", null, 200))
                                .get("token");
        String form =
                "username="
                        + student
                        + ".login&password="
                        + java.net.URLEncoder.encode(
                                CaptureClockHttpIntegrationTest.PASSWORD, StandardCharsets.UTF_8);
        long at = System.nanoTime();
        var response =
                exchange(
                        new Client(cookies, csrf),
                        "POST",
                        "/api/auth/login",
                        form,
                        "application/x-www-form-urlencoded");
        timings.add(map("kind", "login", "actualNanos", System.nanoTime() - at));
        assertEquals(204, response.statusCode(), "synthetic login did not establish a session");
        var logged = new Client(cookies, null);
        String next = (String) body(send(logged, "GET", "/api/auth/csrf", null, 200)).get("token");
        return new Client(cookies, next);
    }

    Map<String, Object> command(
            String student, String device, String kind, String session, long revision) {
        return map(
                "schemaVersion",
                1,
                "facilityId",
                "facility",
                "studentId",
                student,
                "deviceId",
                device,
                "clientInstanceId",
                "tab",
                "commandId",
                UUID.randomUUID().toString(),
                "kind",
                kind,
                "expectedRevision",
                revision,
                "sessionId",
                session);
    }

    Run prepare(String student) throws Exception {
        var client = login(student);
        String device =
                (String)
                        body(send(
                                        client,
                                        "POST",
                                        "/api/student-devices/register",
                                        map(
                                                "facilityId",
                                                "facility",
                                                "studentId",
                                                student,
                                                "requestId",
                                                UUID.randomUUID().toString()),
                                        201))
                                .get("deviceId");
        send(
                client,
                "POST",
                "/api/student-devices/" + device + "/connect",
                map(
                        "facilityId",
                        "facility",
                        "studentId",
                        student,
                        "requestId",
                        UUID.randomUUID().toString(),
                        "expectedRegistrationRevision",
                        1),
                200);
        String session =
                (String)
                        body(send(
                                        client,
                                        "POST",
                                        "/api/study/session/commands",
                                        command(student, device, "start", null, 0),
                                        200))
                                .get("sessionId");
        var issued =
                body(
                        send(
                                client,
                                "POST",
                                "/api/observations/capture-streams",
                                map(
                                        "schemaVersion",
                                        1,
                                        "requestId",
                                        UUID.randomUUID().toString(),
                                        "facilityId",
                                        "facility",
                                        "studentId",
                                        student,
                                        "deviceId",
                                        device,
                                        "sessionId",
                                        session,
                                        "sessionRevision",
                                        1,
                                        "clientInstanceId",
                                        "tab"),
                                200));
        String stream = (String) object(issued.get("binding")).get("captureStreamId");
        double sentMono = System.nanoTime() / 1e6 + CLOCK.offset;
        String sentWall = iso(CLOCK.instant().toEpochMilli());
        var probed =
                send(
                        client,
                        "POST",
                        CaptureClockHttpIntegrationTest.PROBE,
                        map(
                                "schemaVersion",
                                1,
                                "requestId",
                                UUID.randomUUID().toString(),
                                "facilityId",
                                "facility",
                                "studentId",
                                student,
                                "deviceId",
                                device,
                                "captureStreamId",
                                stream,
                                "clientClockGeneration",
                                "generation",
                                "clientSentWallAt",
                                sentWall,
                                "clientSentMonoMs",
                                sentMono),
                        200);
        String receivedWall = iso(CLOCK.instant().toEpochMilli());
        double receivedMono = System.nanoTime() / 1e6 + CLOCK.offset;
        var challenge = object(body(probed).get("challenge"));
        var committed =
                send(
                        client,
                        "POST",
                        CaptureClockHttpIntegrationTest.COMMIT,
                        map(
                                "schemaVersion",
                                1,
                                "requestId",
                                UUID.randomUUID().toString(),
                                "facilityId",
                                "facility",
                                "studentId",
                                student,
                                "deviceId",
                                device,
                                "captureStreamId",
                                stream,
                                "challengeId",
                                challenge.get("challengeId"),
                                "nonce",
                                challenge.get("nonce"),
                                "clientClockGeneration",
                                "generation",
                                "clientReceivedWallAt",
                                receivedWall,
                                "clientReceivedMonoMs",
                                receivedMono),
                        200);
        var measured = object(body(committed).get("measurement"));
        var policy =
                object(
                        body(send(
                                        client,
                                        "POST",
                                        "/api/observations/capture-plan-policies",
                                        map(
                                                "schemaVersion",
                                                1,
                                                "requestId",
                                                UUID.randomUUID().toString(),
                                                "facilityId",
                                                "facility",
                                                "studentId",
                                                student,
                                                "deviceId",
                                                device,
                                                "captureStreamId",
                                                stream),
                                        200))
                                .get("policy"));
        assertTrue(
                ms(policy.get("issuedAt")) + UNCERTAINTY < ANCHOR,
                "provisioning exceeded reserved setup span");
        assertTrue(ms(measured.get("validUntil")) > END + UNCERTAINTY);
        assertTrue(ms(policy.get("validUntil")) > END + UNCERTAINTY);
        return new Run(
                student,
                client,
                device,
                session,
                stream,
                policy,
                measured,
                "plan-" + student,
                map(
                        "facilityId",
                        "facility",
                        "studentId",
                        student,
                        "deviceId",
                        device,
                        "sessionId",
                        session,
                        "captureStreamId",
                        stream,
                        "planId",
                        "plan-" + student,
                        "policyReceiptId",
                        policy.get("policyReceiptId")));
    }

    Map<String, Object> reading(Run r, long at) {
        return map(
                "capturedAt",
                iso(at),
                "generation",
                r.clock.get("clientClockGeneration"),
                "observedMonotonicMs",
                ((Number) r.clock.get("clientReceivedMonoMs")).doubleValue()
                        + at
                        - ms(r.clock.get("estimatedServerAtClientReceive")),
                "clockSyncId",
                r.clock.get("clockSyncId"),
                "clockUncertaintyMs",
                UNCERTAINTY);
    }

    void event(Run r, String kind, long at) throws Exception {
        CLOCK.advance(at + UNCERTAINTY + 25);
        var p =
                new LinkedHashMap<>(
                        pick(
                                r.policy,
                                "schemaVersion",
                                "facilityId",
                                "studentId",
                                "deviceId",
                                "sessionId",
                                "sessionRevision",
                                "clientInstanceId",
                                "captureStreamId",
                                "bindingRevision",
                                "settingsVersion",
                                "policyReceiptId",
                                "policyHash"));
        var capture = object(r.policy.get("capture"));
        p.putAll(
                map(
                        "planId",
                        r.plan,
                        "kind",
                        kind,
                        "samplingPolicyVersion",
                        capture.get("version"),
                        "analysisScheduleVersion",
                        capture.get("analysisScheduleVersion"),
                        "cadenceMs",
                        CADENCE * 1000,
                        "reading",
                        reading(r, at)));
        if (kind.equals("stop")) p.putAll(map("reason", "user_stopped", "captureEnabled", true));
        var response = send(r.client, "POST", "/api/observations/capture-plan-events", p, 201);
        assertEquals("verified", object(body(response).get("receipt")).get("verification"));
    }

    Map<String, Object> intervalPolicy(Run r) {
        var c = object(r.policy.get("capture"));
        return map(
                "aggregationVersion",
                "load-aggregate-v1",
                "samplingPolicyVersion",
                c.get("version"),
                "analysisScheduleVersion",
                c.get("analysisScheduleVersion"),
                "cadenceMs",
                CADENCE * 1000,
                "qualityPeriodMinutes",
                30,
                "model",
                MODEL);
    }

    Map<String, Object> batch(Run r, int index, long left, long right, Integer firstCode) {
        return StudyIntervalLoadReplay.batch(
                r.scope,
                period(),
                intervalPolicy(r),
                map("clockSyncId", r.clock.get("clockSyncId"), "clockUncertaintyMs", UNCERTAINTY),
                r.student + "-" + index,
                ANCHOR,
                left,
                right,
                firstCode);
    }

    Map<String, Object> rawObservation(Run r, long ordinal, int revision, int code) {
        return map(
                "scope",
                pick(r.scope, "facilityId", "studentId", "deviceId"),
                "submission",
                map(
                        "schemaVersion",
                        1,
                        "observationId",
                        "observation-" + r.student + "-" + ordinal + "-r" + revision,
                        "captureId",
                        "capture-" + r.student + "-" + ordinal,
                        "analysisRevision",
                        revision,
                        "analyzedAt",
                        iso(CLOCK.instant().toEpochMilli()),
                        "inferenceStatus",
                        "success",
                        "factors",
                        StudyIntervalWire.factors(code),
                        "failureReason",
                        null,
                        "model",
                        MODEL,
                        "focus",
                        null));
    }

    void raw(Run r, long ordinal) throws Exception {
        long at = ANCHOR + ordinal * CADENCE * 1000;
        CLOCK.advance(at + UNCERTAINTY + 25);
        var c = object(r.policy.get("capture"));
        var capture =
                map(
                        "schemaVersion",
                        1,
                        "captureId",
                        "capture-" + r.student + "-" + ordinal,
                        "captureSequence",
                        ordinal,
                        "facilityId",
                        "facility",
                        "studentId",
                        r.student,
                        "deviceId",
                        r.device,
                        "sessionId",
                        r.session,
                        "capturedAt",
                        iso(at),
                        "captureStreamId",
                        r.stream,
                        "capturePurpose",
                        "study_analysis",
                        "samplingPolicyVersion",
                        c.get("version"),
                        "analysisScheduleVersion",
                        c.get("analysisScheduleVersion"),
                        "analysisSlotId",
                        r.plan + "_" + ordinal,
                        "analysisEligibility",
                        "eligible",
                        "clockSyncId",
                        r.clock.get("clockSyncId"),
                        "clockUncertaintyMs",
                        UNCERTAINTY,
                        "targetScope",
                        "assigned_study_place",
                        "imageRef",
                        null);
        var stored =
                object(
                        body(send(r.client, "POST", "/api/observations/captures", capture, 201))
                                .get("record"));
        assertEquals("matched", stored.get("associationStatus"));
        assertEquals("verified", stored.get("timeTrust"));
        var observed =
                object(
                        body(send(
                                        r.client,
                                        "POST",
                                        "/api/observations/analyses",
                                        rawObservation(
                                                r,
                                                ordinal,
                                                1,
                                                StudyIntervalLoadReplay.code(
                                                        ordinal * CADENCE * 1000L)),
                                        201))
                                .get("record"));
        assertEquals("compatible", object(observed.get("revision")).get("compatibility"));
        actualRawObservations.increment();
    }

    Map<String, Object> reportLimits() {
        return map(
                "pageSize",
                Math.min(STUDENTS, 50),
                "maxMembers",
                Math.max(10, STUDENTS),
                "payloadBytes",
                2000000,
                "maxMemberAttempts",
                2,
                "maxJobAttempts",
                5,
                "leaseMs",
                60000,
                "maxPagesPerTurn",
                30,
                "rosterHistoryRows",
                1000,
                "rosterEntryBytes",
                1000000,
                "rosterTotalBytes",
                16000000,
                "directoryRows",
                Math.max(1000, STUDENTS * 20),
                "maxCaptureBindings",
                Math.max(100, STUDENTS * 2),
                "maxSessionIds",
                Math.max(100, STUDENTS * 2),
                "maxJdbcRows",
                10000);
    }

    IntervalReportDevelopmentJob job() {
        var e = records(registry().get("entries")).getFirst();
        return new IntervalReportDevelopmentJob(
                jdbc,
                transactions,
                observations,
                intervals,
                plans,
                policies,
                CLOCK,
                encode(
                        map(
                                "schemaVersion",
                                1,
                                "version",
                                "load-jobs-v1",
                                "limits",
                                reportLimits(),
                                "entries",
                                List.of(
                                        map(
                                                "jobId",
                                                "load-report-job",
                                                "validFrom",
                                                iso(MIDNIGHT),
                                                "validUntil",
                                                iso(SECOND + 3600000),
                                                "schedule",
                                                e.get("schedule"),
                                                "aggregationPolicy",
                                                e.get("aggregationPolicy"),
                                                "evidencePolicy",
                                                null,
                                                "sessionCatalogCompleteFrom",
                                                iso(MIDNIGHT))))),
                Duration.ofSeconds(1));
    }

    void anchorRoster() {
        var config = policies.forFacilityDate("facility", DAY.toString()).report();
        var registry =
                new ReportJobRegistry(
                        "load-jobs-v1",
                        List.of(
                                map(
                                        "jobId",
                                        "load-report-job",
                                        "facilityId",
                                        "facility",
                                        "serviceDate",
                                        DAY.toString(),
                                        "policyHash",
                                        config.policyHash(),
                                        "validFrom",
                                        iso(MIDNIGHT),
                                        "validUntil",
                                        iso(SECOND + 3600000))));
        new ReportJobTransactions(jdbc, transactions, CLOCK, () -> registry)
                .execute(
                        "facility",
                        DAY.toString(),
                        c -> {
                            new MysqlRosterHistoryRepository(jdbc).anchorForJob(c);
                            return null;
                        });
    }

    Map<String, Object> databaseSnapshot() throws Exception {
        METRICS.phase("diagnostics");
        var counts = new TreeMap<String, Object>();
        for (var row :
                jdbc.queryForList(
                        "SELECT TABLE_NAME FROM information_schema.TABLES WHERE"
                            + " TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'")) {
            String table = (String) row.get("TABLE_NAME");
            if (table.matches("[A-Za-z_0-9]+"))
                counts.put(
                        table,
                        jdbc.queryForObject("SELECT COUNT(*) FROM `" + table + "`", Long.class));
        }
        var payloadBytes = new TreeMap<String, Object>();
        for (var col :
                jdbc.queryForList(
                        "SELECT TABLE_NAME,COLUMN_NAME FROM information_schema.COLUMNS WHERE"
                            + " TABLE_SCHEMA=DATABASE() AND DATA_TYPE IN"
                            + " ('longtext','mediumtext','text','json','mediumblob','blob','longblob')")) {
            String table = (String) col.get("TABLE_NAME"), column = (String) col.get("COLUMN_NAME");
            if (counts.containsKey(table) && column.matches("[A-Za-z_0-9]+"))
                payloadBytes.put(
                        table + "." + column,
                        jdbc.queryForObject(
                                "SELECT COALESCE(SUM(OCTET_LENGTH(`"
                                        + column
                                        + "`)),0) FROM `"
                                        + table
                                        + "`",
                                Long.class));
        }
        var packed =
                jdbc.queryForList(
                        "SELECT SUM(canonical_bytes)"
                            + " canonical_bytes,SUM(OCTET_LENGTH(packed_payload)) packed_bytes FROM"
                            + " rhv_study_interval_revision");
        var stats =
                jdbc.queryForList(
                        "SELECT TABLE_NAME,TABLE_ROWS,DATA_LENGTH,INDEX_LENGTH,DATA_FREE FROM"
                            + " information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'");
        var waits =
                jdbc.queryForList(
                        "SHOW GLOBAL STATUS WHERE Variable_name IN"
                            + " ('Innodb_row_lock_current_waits','Innodb_row_lock_time','Innodb_row_lock_waits')");
        var disk = MYSQL.execInContainer("du", "-k", "/var/lib/mysql/study_interval_load");
        var photos = new TreeMap<String, Object>();
        for (String table : SERVER_PHOTO_TABLES) {
            assertEquals(
                    0L, counts.get(table), table + " must remain empty with local-photo policy");
            photos.put(table, 0L);
        }
        return map(
                "rows",
                counts,
                "serverPhotoRows",
                photos,
                "actualPayloadColumnBytes",
                payloadBytes,
                "compactPayload",
                packed,
                "tableIndexEstimates",
                stats,
                "ownedSchemaAllocatedKiBCommand",
                map(
                        "exit",
                        disk.getExitCode(),
                        "stdout",
                        disk.getStdout(),
                        "stderr",
                        disk.getStderr()),
                "innodbGlobalLockCounters",
                waits,
                "logBin",
                jdbc.queryForList("SHOW VARIABLES LIKE 'log_bin'"),
                "serverPhotoBodyBytesSent",
                0,
                "localPhotoBytes",
                "outside this metadata-only HTTP replay",
                "binlogCost",
                "unmeasured; --skip-log-bin fixture");
    }

    Map<String, Object> immutableIntakeState() {
        return map(
                "roots",
                        jdbc.queryForList(
                                "SELECT"
                                    + " interval_id,latest_revision,latest_hash,source_min_ordinal,source_max_ordinal"
                                    + " FROM rhv_study_interval_root ORDER BY interval_id"),
                "revisions",
                        jdbc.queryForList(
                                "SELECT"
                                    + " row_id,interval_id,interval_revision,batch_id,content_hash,received_at_ms,canonical_bytes,SHA2(packed_payload,256)"
                                    + " packed_hash FROM rhv_study_interval_revision ORDER BY"
                                    + " row_id"),
                "dayCounters",
                        jdbc.queryForList(
                                "SELECT"
                                    + " facility_id,student_id,service_date,interval_count,revision_count,stored_bytes,recent_receipt_count"
                                    + " FROM rhv_study_sync_control WHERE student_id<>'' ORDER BY"
                                    + " facility_id,student_id,service_date"),
                "recentReceipts",
                        jdbc.queryForList(
                                "SELECT snapshot_id,content_hash,received_at_ms FROM"
                                    + " rhv_study_recent ORDER BY snapshot_id"),
                "latestRecent",
                        jdbc.queryForList(
                                "SELECT"
                                    + " facility_id,student_id,snapshot_id,as_of_ms,canonical_bytes,SHA2(packed_payload,256)"
                                    + " packed_hash,stale FROM rhv_study_recent WHERE current_payload=1 ORDER BY"
                                    + " facility_id,student_id"));
    }

    void retryBurst(
            List<Run> clients,
            Map<String, String> envelopes,
            Map<String, Map<String, Object>> firstReplies,
            Map<String, Object> result)
            throws Exception {
        METRICS.phase("retry-verify-before");
        var before = immutableIntakeState();
        long offset = CLOCK.offset;
        assertEquals(STUDENTS, envelopes.size());
        assertEquals(STUDENTS, firstReplies.size());
        resetHttpMeasurements();
        assertEquals(0, httpInFlight.get(), "do not reconnect a transport with requests in flight");
        http.close();
        http = newTransport();
        METRICS.phase("retry-burst");
        long at = System.nanoTime();
        var acknowledged = new LongAdder();
        Map<String, Object> scheduling;
        try (var slots = new StudyIntervalLoadReplay.Slots(CONCURRENCY, STUDENTS)) {
            for (int round = 0; round < 3; round++)
                slots.run(
                        clients,
                        r -> {
                            var duplicate = sync(r.client, envelopes.get(r.student), true);
                            var first = firstReplies.get(r.student);
                            assertEquals("duplicate", object(duplicate.get("batch")).get("status"));
                            assertEquals(
                                    "duplicate",
                                    object(duplicate.get("recentState")).get("status"));
                            assertEquals(
                                    object(first.get("batch")).get("receipt"),
                                    object(duplicate.get("batch")).get("receipt"));
                            assertEquals(
                                    object(first.get("recentState")).get("receipt"),
                                    object(duplicate.get("recentState")).get("receipt"));
                            acknowledged.increment();
                        });
            scheduling = slots.snapshot();
        }
        long elapsed = System.nanoTime() - at;
        var measured =
                map(
                        "actualElapsedNanos",
                        elapsed,
                        "httpCounts",
                        new TreeMap<>(httpCounts),
                        "requestBodyBytes",
                        new TreeMap<>(requestBytes),
                        "responseBodyBytes",
                        new TreeMap<>(responseBytes),
                        "sumHttpLatencyNanos",
                        new TreeMap<>(latencies),
                        "latencyMillisHistogramFloor",
                        new TreeMap<>(latencyMillisHistogram),
                        "maxLatencyNanos",
                        new TreeMap<>(latencyMaxNanos),
                        "sql",
                        METRICS.snapshot(),
                        "clientScheduling",
                        scheduling,
                        "syncLatency",
                        syncLatencies(),
                        "maxClientHttpInFlight",
                        maxHttpInFlight.get(),
                        "maxPoolActiveAtRequestCompletion",
                        maxPoolActive.get(),
                        "maxPoolPendingAtRequestCompletion",
                        maxPoolPending.get());
        METRICS.phase("retry-verify-after");
        var after = immutableIntakeState();
        assertEquals(
                before,
                after,
                "duplicate requests preserve unique roots, revisions, original receipts, latest"
                    + " cache and byte/contribution counters");
        assertEquals(
                offset,
                CLOCK.offset,
                "no virtual slot/clock advance during retries; real elapsed time still passes");
        assertEquals(3L * STUDENTS, acknowledged.sum());
        assertEquals(0, httpInFlight.get());
        assertTrue(maxHttpInFlight.get() <= CONCURRENCY);
        result.put(
                "retryBurst",
                map(
                        "rounds",
                        3,
                        "students",
                        STUDENTS,
                        "acknowledgementsVerified",
                        acknowledged.sum(),
                        "exactEnvelopeReused",
                        true,
                        "originalIndependentReceiptsUnchanged",
                        true,
                        "reconnectedHttpTransport",
                        true,
                        "currentGrantCheckedByGenuineHttp",
                        true,
                        "noExplicitVirtualClockAdvance",
                        true,
                        "clockScope",
                        "same final virtual slot and immutable envelope; offset clock continues"
                            + " with real elapsed time",
                        "inputLedgerBefore",
                        before,
                        "inputLedgerAfter",
                        after,
                        "inputLedgerHashBefore",
                        manifestHash(before),
                        "inputLedgerHashAfter",
                        manifestHash(after),
                        "uniqueContributionsUnchanged",
                        true,
                        "metrics",
                        measured));
    }

    @Test
    void pairedReplayThroughGenuineHttpAndMeasuredDataSource() throws Exception {
        assertTrue(STUDENTS >= 1 && STUDENTS <= 1000);
        assertTrue(CONCURRENCY >= 1 && CONCURRENCY <= 64);
        assertTrue(CADENCE == 20 || CADENCE == 60);
        assertTrue(DURATION > 0 && DURATION <= 28800000);
        assertTrue(Set.of("raw", "compact").contains(MODE));
        assertTrue(Set.of("unchanged", "changed").contains(SUPPLEMENT));
        if (RETRY_BURST) assertEquals("compact", MODE);
        assertNotNull(METRICS);
        assertTrue(
                context.getBeansOfType(IntervalReportDevelopmentJob.class).isEmpty(),
                "automatic report worker must be absent during measured intake");
        Path output =
                Path.of(
                                setting(
                                        "RHV_LOAD_OUTPUT",
                                        Path.of(
                                                        "..",
                                                        ".local",
                                                        "wi07-load",
                                                        MODE + "-" + CADENCE + "-" + STUDENTS)
                                                .toString()))
                        .toAbsolutePath()
                        .normalize();
        Files.createDirectories(output);
        var result = new LinkedHashMap<String, Object>();
        var clients = new ArrayList<Run>();
        long began = System.nanoTime();
        Throwable failure = null;
        try {
            METRICS.phase("provision");
            long seedAt = System.nanoTime();
            String password = encoder.encode(CaptureClockHttpIntegrationTest.PASSWORD);
            var before = Timestamp.from(Instant.ofEpochMilli(MIDNIGHT - 60000));
            jdbc.update("INSERT INTO rhv_facility VALUES('facility','Synthetic load','active')");
            for (int i = 0; i <= STUDENTS; i++) {
                String id = i == 0 ? "teacher" : "load-s-" + i;
                boolean teacher = i == 0;
                jdbc.update(
                        "INSERT INTO rhv_account VALUES(?,?,?,'active',1,?)",
                        id,
                        id + ".login",
                        password,
                        before);
                if (!teacher)
                    jdbc.update("INSERT INTO rhv_student VALUES(?,'facility',?,'active')", id, id);
                jdbc.update(
                        "INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,'facility',?,?,?,NULL)",
                        "membership-" + id,
                        id,
                        teacher ? "teacher" : "student",
                        teacher ? null : id,
                        before);
                if (!teacher)
                    jdbc.update(
                            "INSERT INTO rhv_access_grant"
                                + " (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until)"
                                + " VALUES('student_assignment',?,'teacher','facility',?,?,NULL)",
                            "assignment-" + id,
                            id,
                            before);
            }
            result.put(
                    "resourcesBefore",
                    map(
                            "maxHeap",
                            Runtime.getRuntime().maxMemory(),
                            "freeOutputDisk",
                            Files.getFileStore(output).getUsableSpace(),
                            "processors",
                            Runtime.getRuntime().availableProcessors()));
            result.put("seedNanos", System.nanoTime() - seedAt);
            for (int i = 1; i <= STUDENTS; i++) clients.add(prepare("load-s-" + i));
            result.put("provisionSql", METRICS.snapshot());
            for (var r : clients) event(r, "start", ANCHOR);
            anchorRoster();
            var beforeDb = databaseSnapshot();
            result.put("before", beforeDb);
            result.put(
                    "setupHttp",
                    map(
                            "counts",
                            new TreeMap<>(httpCounts),
                            "requestBodyBytes",
                            new TreeMap<>(requestBytes),
                            "responseBodyBytes",
                            new TreeMap<>(responseBytes),
                            "timings",
                            new ArrayList<>(timings)));
            resetHttpMeasurements();
            maxUsedHeap.set(0);
            METRICS.phase("intake-" + MODE);
            long hot = System.nanoTime();
            hotDeadline =
                    hot
                            + Duration.ofSeconds(
                                            Long.parseLong(setting("RHV_LOAD_MAX_SECONDS", "1800")))
                                    .toNanos();
            var windows = StudyIntervalLoadReplay.windows(ANCHOR, END, MIDNIGHT);
            long perStudent = (DURATION + CADENCE * 1000 - 1) / (CADENCE * 1000);
            var lastBatches = new ConcurrentHashMap<String, Map<String, Object>>();
            var finalEnvelopes = new ConcurrentHashMap<String, String>();
            var firstReplies = new ConcurrentHashMap<String, Map<String, Object>>();
            var scheduling = new LinkedHashMap<String, Object>();
            try (var slots = new StudyIntervalLoadReplay.Slots(CONCURRENCY, STUDENTS)) {
                if (MODE.equals("raw")) {
                    for (long ordinal = 0; ordinal < perStudent; ordinal++) {
                        long selected = ordinal;
                        CLOCK.advance(ANCHOR + ordinal * CADENCE * 1000 + UNCERTAINTY + 25);
                        slots.run(clients, r -> raw(r, selected));
                    }
                } else {
                    var recentSources = new ConcurrentHashMap<String, List<Map<String, Object>>>();
                    var prepared = new HashMap<String, Map<String, Object>>();
                    for (var r : clients)
                        prepared.put(
                                r.student,
                                body(
                                        send(
                                                r.client,
                                                "POST",
                                                "/api/study-intervals/prepare",
                                                map(
                                                        "schemaVersion",
                                                        1,
                                                        "facilityId",
                                                        "facility",
                                                        "studentId",
                                                        r.student,
                                                        "deviceId",
                                                        r.device,
                                                        "model",
                                                        MODEL),
                                                200)));
                    for (int index = 0; index < windows.size(); index++) {
                        var w = windows.get(index);
                        CLOCK.advance(w[1] + UNCERTAINTY + 25);
                        int selected = index;
                        slots.run(
                                clients,
                                r -> {
                                    var b = batch(r, selected, w[0], w[1], null);
                                    lastBatches.putIfAbsent(r.student, b);
                                    var sources =
                                            recentSources.computeIfAbsent(
                                                    r.student, k -> new ArrayList<>());
                                    sources.add(
                                            map(
                                                    "batch",
                                                    b,
                                                    "contentHash",
                                                    StudyIntervalWire.contentHash(b)));
                                    if (sources.size() > 2) sources.removeFirst();
                                    var p = prepared.get(r.student);
                                    var snapshot =
                                            StudyIntervalSyncWire.buildRecent(
                                                    map(
                                                            "snapshotId",
                                                            "recent-" + r.student + "-" + selected,
                                                            "scope",
                                                            pick(
                                                                    r.scope,
                                                                    "facilityId",
                                                                    "studentId",
                                                                    "deviceId"),
                                                            "policyHash",
                                                            p.get("policyHash")),
                                                    sources,
                                                    object(p.get("policy"))
                                                            .get("recentAnalysisPolicy"));
                                    String exactBody =
                                            encode(
                                                    map(
                                                            "schemaVersion",
                                                            1,
                                                            "batch",
                                                            b,
                                                            "recentState",
                                                            snapshot));
                                    var accepted = sync(r.client, exactBody, false);
                                    if (RETRY_BURST) {
                                        finalEnvelopes.put(r.student, exactBody);
                                        firstReplies.put(r.student, accepted);
                                    }
                                    String intervalStatus =
                                            (String) object(accepted.get("batch")).get("status");
                                    assertTrue(
                                            Set.of("accepted", "duplicate")
                                                    .contains(intervalStatus));
                                    actualCompactObservations.add(
                                            countValue(
                                                    object(object(b.get("summary")).get("counts"))
                                                            .get("observationsReceived")));
                                });
                    }
                }
                scheduling.putAll(slots.snapshot());
            }
            assertEquals(0, httpInFlight.get(), "all client HTTP must settle before STOP");
            for (var r : clients) {
                event(r, "stop", END);
                send(
                        r.client,
                        "POST",
                        "/api/study/session/commands",
                        command(r.student, r.device, "end", r.session, 1),
                        200);
            }
            hotDeadline = Long.MAX_VALUE;
            result.put(
                    "hotPath",
                    map(
                            "actualElapsedNanos",
                            System.nanoTime() - hot,
                            "httpCounts",
                            new TreeMap<>(httpCounts),
                            "requestBodyBytes",
                            new TreeMap<>(requestBytes),
                            "responseBodyBytes",
                            new TreeMap<>(responseBytes),
                            "sumHttpLatencyNanos",
                            new TreeMap<>(latencies),
                            "latencyMillisHistogramFloor",
                            new TreeMap<>(latencyMillisHistogram),
                            "maxLatencyNanos",
                            new TreeMap<>(latencyMaxNanos),
                            "sql",
                            METRICS.snapshot(),
                            "actuallyAcceptedObservations",
                            MODE.equals("raw")
                                    ? actualRawObservations.sum()
                                    : actualCompactObservations.sum(),
                            "plannedObservations",
                            perStudent * STUDENTS,
                            "actualBasicWindowsPerStudent",
                            windows.size(),
                            "concurrency",
                            CONCURRENCY,
                            "clientScheduling",
                            scheduling,
                            "syncLatency",
                            syncLatencies(),
                            "maxClientHttpInFlight",
                            maxHttpInFlight.get(),
                            "maxPoolActiveAtRequestCompletion",
                            maxPoolActive.get(),
                            "maxPoolPendingAtRequestCompletion",
                            maxPoolPending.get(),
                            "admissionInternalQueue",
                            "not instrumented; server workbudget has no measurement port; statuses"
                                + " recorded, no invented zero"));
            assertTrue(maxHttpInFlight.get() <= CONCURRENCY);
            assertEquals(
                    httpCounts.values().stream().mapToLong(Long::longValue).sum(),
                    latencyMillisHistogram.values().stream()
                            .flatMap(m -> m.values().stream())
                            .mapToLong(Long::longValue)
                            .sum(),
                    "every completed HTTP response has exactly one latency sample");
            METRICS.phase("verify-intake");
            assertEquals(
                    perStudent * STUDENTS,
                    MODE.equals("raw")
                            ? actualRawObservations.sum()
                            : actualCompactObservations.sum());
            assertEquals(
                    MODE.equals("raw") ? perStudent * STUDENTS : 0,
                    jdbc.queryForObject("SELECT COUNT(*) FROM rhv_capture", Long.class));
            assertEquals(
                    MODE.equals("compact") ? windows.size() * STUDENTS : 0,
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM rhv_study_interval_revision", Long.class));
            result.put("afterIntake", databaseSnapshot());
            if (RETRY_BURST) retryBurst(clients, finalEnvelopes, firstReplies, result);
            CLOCK.advance(FIRST + 1000);
            var job = job();
            result.put("first22", LoadReportTiming.run("first22", job::runDue, jdbc, METRICS));
            var firstDoc =
                    jdbc.queryForList(
                            "SELECT report_id,revision,payload_hash,record_json FROM"
                                + " rhv_report_student WHERE facility_revision=1 ORDER BY"
                                + " student_id");
            assertEquals(
                    STUDENTS, firstDoc.size(), "22:00 publication must include the entire cohort");
            if (SUPPLEMENT.equals("changed")) {
                var r = clients.getFirst();
                CLOCK.advance(FIRST + 2000);
                METRICS.phase("late-semantic-correction");
                if (MODE.equals("raw"))
                    send(
                            r.client,
                            "POST",
                            "/api/observations/analyses",
                            rawObservation(r, 0, 2, 242),
                            201);
                else {
                    var old = lastBatches.get(r.student);
                    var w = object(old.get("window"));
                    var corrected = batch(r, 0, ms(w.get("start")), ms(w.get("end")), 242);
                    corrected = new LinkedHashMap<>(corrected);
                    corrected.putAll(
                            map(
                                    "revision",
                                    2,
                                    "batchId",
                                    "corrected-" + r.student,
                                    "previousRevisionHash",
                                    StudyIntervalWire.contentHash(old)));
                    send(
                            r.client,
                            "POST",
                            "/api/study-intervals",
                            StudyIntervalWire.batch(corrected),
                            201);
                }
            }
            CLOCK.advance(SECOND + 1000);
            result.put(
                    "supplement02",
                    LoadReportTiming.run("supplement02-" + SUPPLEMENT, job::runDue, jdbc, METRICS));
            assertEquals(
                    firstDoc,
                    jdbc.queryForList(
                            "SELECT report_id,revision,payload_hash,record_json FROM"
                                + " rhv_report_student WHERE facility_revision=1 ORDER BY"
                                + " student_id"));
            assertEquals(
                    SUPPLEMENT.equals("unchanged") ? 1L : 2L,
                    jdbc.queryForObject(
                            "SELECT COUNT(*) FROM rhv_report_bundle WHERE"
                                + " publication_state='committed'",
                            Long.class));
            assertEquals(
                    SUPPLEMENT.equals("unchanged") ? 0L : STUDENTS,
                    jdbc.queryForObject(
                            """
                            SELECT COUNT(*) FROM rhv_report_student s
                            JOIN rhv_report_bundle b ON b.facility_id=s.facility_id AND b.service_date=s.service_date
                             AND b.revision=s.facility_revision
                            WHERE s.facility_revision=2 AND b.publication_state='committed'
                            """,
                            Long.class));
            result.put("firstPublishedReportUnchanged", true);
            result.put("afterReports", databaseSnapshot());
            result.put("status", "complete");
        } catch (Throwable stopped) {
            failure = stopped;
            result.put("status", "failed_or_partial");
            result.put("failure", stopped.toString());
            result.put(
                    "actuallyAcceptedObservationsBeforeFailure",
                    MODE.equals("raw")
                            ? actualRawObservations.sum()
                            : actualCompactObservations.sum());
            result.put(
                    "actualHttpBeforeFailure",
                    map(
                            "counts",
                            new TreeMap<>(httpCounts),
                            "requestBodyBytes",
                            new TreeMap<>(requestBytes),
                            "responseBodyBytes",
                            new TreeMap<>(responseBytes),
                            "sql",
                            METRICS.snapshot()));
            try {
                result.put("databaseAtFailure", databaseSnapshot());
            } catch (Exception | AssertionError diagnostic) {
                result.put("failureDiagnosticsUnavailable", diagnostic.toString());
            }
        } finally {
            hotDeadline = Long.MAX_VALUE;
            result.put(
                    "automaticReportWorker",
                    map(
                            "registeredBeans",
                            context.getBeansOfType(IntervalReportDevelopmentJob.class).size(),
                            "enabledProperty",
                            false,
                            "activeProfiles",
                            Arrays.asList(context.getEnvironment().getActiveProfiles()),
                            "scope",
                            "manual job only after intake snapshot; observer"
                                + " verification/diagnostic SQL has separate phases"));
            result.put("semanticVector", StudyIntervalLoadReplay.semanticVector());
            result.put("source", setting("RHV_LOAD_SOURCE_SHA", "unrecorded"));
            result.put("mode", MODE);
            result.put("students", STUDENTS);
            result.put("cadenceSeconds", CADENCE);
            result.put("clientConcurrency", CONCURRENCY);
            result.put("retryBurstEnabled", RETRY_BURST);
            result.put("virtualDurationSeconds", DURATION / 1000);
            result.put("actualRunNanos", System.nanoTime() - began);
            result.put(
                    "dataset",
                    map(
                            "codes",
                            List.of(84, 117, 121, 242),
                            "blockSeconds",
                            120,
                            "model",
                            MODEL,
                            "anchor",
                            iso(ANCHOR),
                            "stop",
                            iso(END),
                            "scope",
                            "synthetic labels; genuine matched/verified protocol; no actual"
                                + " inference or production SLA"));
            result.put(
                    "resources",
                    map(
                            "java",
                            System.getProperty("java.version"),
                            "os",
                            System.getProperty("os.name"),
                            "processors",
                            Runtime.getRuntime().availableProcessors(),
                            "maxHeap",
                            Runtime.getRuntime().maxMemory(),
                            "maxUsedHeapAtHttpCompletion",
                            maxUsedHeap.get(),
                            "rssPeak",
                            "unmeasured unless caller supplies external sampler",
                            "allocatedHeap",
                            Runtime.getRuntime().totalMemory(),
                            "freeHeap",
                            Runtime.getRuntime().freeMemory(),
                            "freeOutputDisk",
                            Files.getFileStore(output).getUsableSpace(),
                            "poolSize",
                            5,
                            "serverAdmissionBudget",
                            REQUEST_BUDGET,
                            "competition",
                            "exclusive heavy slot required; caller records actual owner"));
            Files.writeString(output.resolve("actual-http-summary.json"), encode(result));
            http.close();
        }
        if (failure != null) {
            if (failure instanceof Exception e) throw e;
            if (failure instanceof Error e) throw e;
            throw new IllegalStateException(failure);
        }
    }
}
