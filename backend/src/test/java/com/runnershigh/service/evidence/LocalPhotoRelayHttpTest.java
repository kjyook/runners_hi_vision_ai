package com.runnershigh.service.evidence;

import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.servlet.session.cookie.secure=false",
        "rhv.bootstrap.enabled=false", "rhv.supervision.sweep-enabled=false", "rhv.messaging.enabled=false",
        "rhv.auth.login-max-attempts=10000", "rhv.auth.login-window=1m", "rhv.auth.login-max-tracked-origins=100",
        "rhv.auth.login-max-concurrent=4",
})
class LocalPhotoRelayHttpTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
            .withCommand("--skip-log-bin").withDatabaseName("local_photo_relay").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone", "UTC").withUrlParam("forceConnectionTimeZoneToSession", "true");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("rhv.local-photos.request-ttl", () -> System.getenv("RHV_LOCAL_PHOTO_RELAY_BROWSER_OUTPUT") == null ? "5s" : "18s");
    }

    private static final String API = "/api/local-photos";
    private static final String PASSWORD = "synthetic-relay-fixture";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @Value("${local.server.port}") int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @MockitoSpyBean LocalPhotoRelay relay;

    @Test
    // Close the SSE response while the database-backed HTTP session is still available.
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void onlyTheRequestingAdminAndOriginalConnectedDeviceCanRelayASelectedImage() throws Exception {
        seedDirectory();
        var admin = login("admin");
        var anotherAdminSession = login("admin");
        var teacher = login("teacher");
        var student = login("student");
        var otherBrowser = login("student");
        var device = connect(student);
        var otherDevice = connect(otherBrowser);
        assertThat(otherDevice).isNotEqualTo(device);
        String eventStream = "/device/events?facilityId=facility&studentId=student&deviceId=" + device;
        assertThat(get(HttpClient.newHttpClient(), eventStream).statusCode()).isEqualTo(401);
        assertThat(get(otherBrowser, eventStream).statusCode()).isEqualTo(403);
        assertThat(get(teacher, eventStream).statusCode()).isEqualTo(403);

        var capturedAt = Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.MILLIS);
        seedAlert("alert", "capture", device, capturedAt);
        seedAlert("old", "old-capture", device, Instant.now().minus(Duration.ofDays(7)).minusSeconds(30));
        assertThat(post(teacher, "/requests", selection("alert", "capture")).statusCode()).isEqualTo(403);
        assertThat(post(admin, "/requests", selection("alert", "not-selected")).statusCode()).isEqualTo(404);
        assertThat(post(admin, "/requests", selection("old", "old-capture")).statusCode()).isEqualTo(410);
        assertThat(post(admin, "/requests", Map.of("kind", "alert", "facilityId", "other-facility",
                "studentId", "other-student", "alertId", "alert", "evidenceId", "capture")).statusCode()).isEqualTo(403);

        var id = create(admin);
        assertThat(get(anotherAdminSession, "/requests/" + id + "/view").statusCode()).isEqualTo(404);
        var viewPath = API + "/requests/" + id + "/view";
        var crossSite = admin.send(base(viewPath).header("Sec-Fetch-Site", "cross-site").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertError(crossSite, 403, "forbidden");
        var duplicateSite = admin.send(base(viewPath).header("Sec-Fetch-Site", "same-origin")
                .header("Sec-Fetch-Site", "same-origin").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertError(duplicateSite, 400, "invalid_request");
        assertThat(post(student, "/device/poll", owner(device)).statusCode()).isEqualTo(204);
        var view = view(admin, id);
        awaitOffer(student, device, id);
        assertThat(post(otherBrowser, "/device/poll", owner(otherDevice)).statusCode()).isEqualTo(204);
        assertThat(post(otherBrowser, "/device/poll", owner(device)).statusCode()).isEqualTo(204);
        var photo = jpeg();
        assertThat(upload(otherBrowser, id, photo).statusCode()).isEqualTo(403);
        assertThat(upload(student, id, new byte[] {0, 1, 2, 3}).statusCode()).isEqualTo(422);
        assertThat(upload(student, id, photo).statusCode()).isEqualTo(204);
        var result = view.get(8, TimeUnit.SECONDS);
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.headers().firstValue("Content-Type")).contains("image/jpeg");
        assertThat(result.headers().firstValue("Cross-Origin-Resource-Policy")).contains("same-origin");
        assertThat(result.headers().firstValue("Cache-Control")).hasValueSatisfying(value -> assertThat(value).contains("no-store", "private"));
        assertThat(result.body()).isEqualTo(photo);
        assertThat(upload(student, id, photo).statusCode()).isEqualTo(404);
        verifyQueuedBurst(admin, photo);

        String deniedId = create(admin);
        var denied = view(admin, deniedId);
        awaitOffer(student, device, deniedId);
        assertThat(post(student, "/device/" + deniedId + "/unavailable", Map.of("reason", "permission_required")).statusCode()).isEqualTo(204);
        assertError(denied.get(8, TimeUnit.SECONDS), 409, "permission_required");

        String cancelledId = create(admin);
        var cancelled = view(admin, cancelledId);
        awaitOffer(student, device, cancelledId);
        assertThat(send(admin, "DELETE", API + "/requests/" + cancelledId, null, null, csrf(admin)).statusCode()).isEqualTo(204);
        assertError(cancelled.get(8, TimeUnit.SECONDS), 409, "cancelled");
        assertThat(upload(student, cancelledId, photo).statusCode()).isEqualTo(404);

        String offlineId = create(admin);
        assertError(view(admin, offlineId).get(22, TimeUnit.SECONDS), 504, "device_unavailable");
        assertThat(upload(student, offlineId, photo).statusCode()).isEqualTo(404);

        verifyLiveScope(admin, teacher, student, device, otherBrowser, otherDevice, photo);
        runBrowserIfRequested();

        String revokedId = create(admin);
        var revoked = view(admin, revokedId);
        awaitOffer(student, device, revokedId);
        var reading = new CountDownLatch(1);
        doAnswer(call -> {
            boolean permitted = (boolean) call.callRealMethod();
            if (permitted) reading.countDown();
            return permitted;
        }).when(relay).startUpload(any());
        String path = API + "/device/" + revokedId + "/image";
        String csrf = csrf(student);
        var cookies = student.cookieHandler().orElseThrow().get(URI.create("http://127.0.0.1:" + port + path), Map.of());
        try (var raw = new Socket()) {
            raw.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            raw.setSoTimeout(8_000);
            var headers = new StringBuilder("POST ").append(path).append(" HTTP/1.1\r\n")
                    .append("Host: 127.0.0.1:").append(port).append("\r\n")
                    .append("Content-Type: image/jpeg\r\nContent-Length: ").append(photo.length).append("\r\n")
                    .append("X-CSRF-TOKEN: ").append(csrf).append("\r\nConnection: close\r\n");
            cookies.forEach((name, values) -> values.forEach(value -> headers.append(name).append(": ").append(value).append("\r\n")));
            var writer = raw.getOutputStream();
            writer.write(headers.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
            writer.write(photo, 0, 32);
            writer.flush();
            assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
            jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE membership_id='m-admin'",
                    Timestamp.from(Instant.now().minusSeconds(1)));
            writer.write(photo, 32, photo.length - 32);
            writer.flush();
            var response = new BufferedReader(new InputStreamReader(raw.getInputStream(), StandardCharsets.US_ASCII));
            assertThat(response.readLine()).startsWith("HTTP/1.1 404");
        }
        assertError(revoked.get(8, TimeUnit.SECONDS), 403, "forbidden");
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
                  AND table_name IN ('rhv_evidence_asset','rhv_evidence_request','rhv_local_photo')
                """, Integer.class)).isZero();
    }

    private record BurstPhoto(HttpClient student, String device, String alert, String capture) {}

    private void verifyQueuedBurst(HttpClient admin, byte[] photo) throws Exception {
        var fixtures = new ArrayList<BurstPhoto>();
        var capturedAt = Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.MILLIS);
        for (int deviceNumber = 0; deviceNumber < 5; deviceNumber++) {
            var student = login("student");
            var device = connect(student);
            for (int frame = 0; frame < 2; frame++) {
                String suffix = deviceNumber + "-" + frame;
                var fixture = new BurstPhoto(student, device, "burst-alert-" + suffix, "burst-capture-" + suffix);
                seedAlert(fixture.alert(), fixture.capture(), device, capturedAt);
                fixtures.add(fixture);
            }
        }
        String token = csrf(admin);
        var requests = new ArrayList<CompletableFuture<HttpResponse<byte[]>>>();
        for (var fixture : fixtures) {
            byte[] body = JSON.writeValueAsBytes(selection(fixture.alert(), fixture.capture()));
            requests.add(admin.sendAsync(base(API + "/requests").header("Content-Type", "application/json")
                    .header("X-CSRF-TOKEN", token).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                    HttpResponse.BodyHandlers.ofByteArray()));
        }
        var replies = new HashMap<String, CompletableFuture<HttpResponse<byte[]>>>();
        var requestIds = new HashMap<String, BurstPhoto>();
        for (int i = 0; i < requests.size(); i++) {
            var created = requests.get(i).get(5, TimeUnit.SECONDS);
            assertThat(created.statusCode()).isEqualTo(201);
            String id = field(created, "requestId");
            requestIds.put(id, fixtures.get(i));
            replies.put(id, view(admin, id));
        }
        List<BurstPhoto> devices = List.of(fixtures.get(0), fixtures.get(2), fixtures.get(4), fixtures.get(6), fixtures.get(8));
        var firstOffers = new ArrayList<String>();
        var delivered = new HashSet<String>();
        for (var device : devices.subList(0, 4)) firstOffers.add(awaitBurstOffer(device, requestIds));
        var waitingDevice = devices.getLast();
        assertThat(post(waitingDevice.student(), "/device/poll", owner(waitingDevice.device())).statusCode()).isEqualTo(204);
        var notYetOffered = requestIds.entrySet().stream().filter(entry -> entry.getValue().equals(waitingDevice)).findFirst().orElseThrow();
        assertError(upload(waitingDevice.student(), notYetOffered.getKey(), photo), 409, "offer_pending");
        deliverBurstPhoto(firstOffers.getFirst(), requestIds, replies, delivered, photo);
        String newlyOffered = awaitBurstOffer(waitingDevice, requestIds);
        for (String id : firstOffers.subList(1, 4)) deliverBurstPhoto(id, requestIds, replies, delivered, photo);
        deliverBurstPhoto(newlyOffered, requestIds, replies, delivered, photo);
        for (var device : devices) {
            deliverBurstPhoto(awaitBurstOffer(device, requestIds), requestIds, replies, delivered, photo);
        }
        assertThat(delivered).hasSize(10);
    }

    private String awaitBurstOffer(BurstPhoto device, Map<String, BurstPhoto> requestIds) {
        var id = new java.util.concurrent.atomic.AtomicReference<String>();
        await().pollInterval(Duration.ofMillis(50)).atMost(Duration.ofSeconds(4)).untilAsserted(() -> {
            var offer = post(device.student(), "/device/poll", owner(device.device()));
            assertThat(offer.statusCode()).isEqualTo(200);
            var requestId = field(offer, "requestId");
            assertThat(requestIds.get(requestId).device()).isEqualTo(device.device());
            assertThat(field(offer, "captureId")).isEqualTo(requestIds.get(requestId).capture());
            id.set(requestId);
        });
        return id.get();
    }

    private void deliverBurstPhoto(String id, Map<String, BurstPhoto> requestIds,
            Map<String, CompletableFuture<HttpResponse<byte[]>>> replies, HashSet<String> delivered, byte[] photo) throws Exception {
        assertThat(delivered.add(id)).isTrue();
        assertThat(upload(requestIds.get(id).student(), id, photo).statusCode()).isEqualTo(204);
        var view = replies.get(id).get(5, TimeUnit.SECONDS);
        assertThat(view.statusCode()).isEqualTo(200);
        assertThat(view.body()).isEqualTo(photo);
    }

    private void verifyLiveScope(HttpClient admin, HttpClient teacher, HttpClient student, String device,
            HttpClient otherBrowser, String otherDevice, byte[] photo) throws Exception {
        var selection = Map.of("kind", "live", "facilityId", "facility", "studentId", "student");
        assertError(post(admin, "/requests", selection), 404, "not_found");
        seedActiveSession("session-live", device);
        try {
            assertThat(post(teacher, "/requests", selection).statusCode()).isEqualTo(403);
            assertThat(post(admin, "/requests", Map.of("kind", "live", "facilityId", "other-facility",
                    "studentId", "other-student")).statusCode()).isEqualTo(403);
            var reply = post(admin, "/requests", selection);
            assertThat(reply.statusCode()).isEqualTo(201);
            String id = field(reply, "requestId");
            var view = view(admin, id);
            AtomicReference<String> capturedAt = new AtomicReference<>();
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                var response = post(student, "/device/poll", owner(device));
                assertThat(response.statusCode()).isEqualTo(200);
                var offer = JSON.readTree(response.body());
                assertThat(offer.path("requestId").asText()).isEqualTo(id);
                assertThat(offer.path("window").path("sessionId").asText()).isEqualTo("session-live");
                capturedAt.set(offer.path("window").path("at").asText());
            });
            assertThat(post(otherBrowser, "/device/poll", owner(otherDevice)).statusCode()).isEqualTo(204);
            var change = base(API + "/device/" + id + "/image").header("Content-Type", "image/jpeg")
                    .header("X-CSRF-TOKEN", csrf(student)).header("X-Photo-Captured-At", capturedAt.get())
                    .header("X-Photo-SHA256", java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(photo)))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(photo)).build();
            assertThat(student.send(change, HttpResponse.BodyHandlers.ofByteArray()).statusCode()).isEqualTo(204);
            var shown = view.get(8, TimeUnit.SECONDS);
            assertThat(shown.body()).isEqualTo(photo);
            assertThat(shown.headers().firstValue("X-Photo-Captured-At")).contains(capturedAt.get());
            jdbc.update("UPDATE rhv_study_session SET record_json=JSON_SET(record_json,'$.session.state','paused') WHERE session_id='session-live'");
            assertError(post(admin, "/requests", selection), 404, "not_found");
        } finally {
            jdbc.update("DELETE FROM rhv_study_session WHERE session_id='session-live'");
        }
    }

    private void seedActiveSession(String session, String device) {
        jdbc.update("""
                INSERT INTO rhv_study_session (session_id,facility_id,student_id,revision,record_json,is_current)
                VALUES (?,'facility','student',1,?,TRUE)
                """, session, JSON.writeValueAsString(Map.of("session", Map.of("deviceId", device, "sessionId", session, "state", "active",
                        "updatedAt", Instant.now().minusSeconds(90).truncatedTo(ChronoUnit.MILLIS).toString()))));
    }

    private void runBrowserIfRequested() throws Exception {
        String output = System.getenv("RHV_LOCAL_PHOTO_RELAY_BROWSER_OUTPUT");
        if (output == null) return;
        var out = Path.of(output);
        Files.createDirectories(out);
        var ready = out.resolve("ready.json");
        Files.deleteIfExists(ready);
        var frontend = Path.of("..", "frontend").toRealPath();
        var script = Path.of("src", "test", "browser", "local-photo-relay-rehearsal.mjs").toRealPath();
        var command = new ProcessBuilder(System.getenv("RHV_CHROME_NODE"), script.toString(), frontend.toString(),
                String.valueOf(port), out.toString());
        command.environment().put("RHV_BROWSER_FIXTURE_PASSWORD", PASSWORD);
        var fixture = command.redirectOutput(out.resolve("browser.log").toFile()).redirectErrorStream(true).start();
        try {
            await().atMost(Duration.ofSeconds(45)).until(() -> Files.isRegularFile(ready) || !fixture.isAlive());
            assertThat(ready).exists();
            var photo = JSON.readTree(Files.readString(ready));
            String device = photo.path("deviceId").asText();
            seedAlert("browser-alert", "browser-capture", device, Instant.parse(photo.path("capturedAt").asText()));
            seedActiveSession("session-browser-live", device);
            Timestamp now = Timestamp.from(Instant.now());
            jdbc.update("INSERT INTO rhv_supervision_classroom VALUES ('browser-classroom','facility','Browser Class','active',?,?)", now, now);
            jdbc.update("UPDATE rhv_student SET supervision_classroom_id='browser-classroom',supervision_assigned_at=? WHERE student_id='student'", now);
            boolean compareSse = "1".equals(System.getenv("RHV_LOCAL_PHOTO_RELAY_COMPARE_SSE"));
            assertThat(fixture.waitFor(compareSse ? 160 : 60, TimeUnit.SECONDS)).isTrue();
            assertThat(fixture.exitValue()).isZero();
            if (compareSse) {
                var result = JSON.readTree(Files.readString(out.resolve("browser-result.json")));
                var latency = result.path("latencyComparison");
                assertThat(latency.path("sse").path("samplesMs").size()).isEqualTo(6);
                assertThat(latency.path("polling").path("samplesMs").size()).isEqualTo(6);
                assertThat(latency.path("sseRecoveredMs").isNumber()).isTrue();
            }
        } finally {
            fixture.destroy();
        }
    }

    private void seedDirectory() {
        var password = encoder.encode(PASSWORD);
        var before = Timestamp.from(Instant.now().minus(Duration.ofHours(1)));
        for (String name : new String[] {"admin", "teacher", "student"}) {
            jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)", name, name + ".login", password, before);
        }
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Fixture','active'),('other-facility','Other facility','active')");
        jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','Student','active'),('other-student','other-facility','Other','active')");
        for (String name : new String[] {"admin", "teacher", "student"}) {
            jdbc.update("""
                    INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from)
                    VALUES ('membership',?,?,'facility',?,?,?)
                    """, "m-" + name, name, name.equals("admin") ? "facility_admin" : name, name.equals("student") ? name : null, before);
        }
        jdbc.update("""
                INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from)
                VALUES ('student_assignment','assignment','teacher','facility','student',?)
                """, before);
    }

    private void seedAlert(String alert, String capture, String device, Instant at) {
        String session = "session-" + alert;
        String report = "report-" + alert;
        var timestamp = Timestamp.from(at);
        jdbc.update("""
                INSERT INTO rhv_study_session (session_id,facility_id,student_id,revision,record_json)
                VALUES (?,'facility','student',1,?)
                """, session, JSON.writeValueAsString(Map.of("session", Map.of("deviceId", device, "sessionId", session, "state", "ended"))));
        jdbc.update("""
                INSERT INTO rhv_supervision_status_sample
                    (facility_id,student_id,report_id,session_id,captured_at,received_at,analysis_status,frame_state,evidence_ref,outcome)
                VALUES ('facility','student',?,?,?,?,'ok','PHONE_USAGE',?,'applied')
                """, report, session, timestamp, timestamp, capture);
        jdbc.update("""
                INSERT INTO rhv_supervision_alert
                    (alert_id,facility_id,student_id,session_id,kind,behavior,started_at,confirmed_at,notified,evidence_json,created_at)
                VALUES (?,'facility','student',?,'NON_FOCUS','PHONE_USAGE',?,?,TRUE,?,?)
                """, alert, session, timestamp, timestamp,
                JSON.writeValueAsString(java.util.List.of(Map.of("type", "START", "reportId", report, "evidenceRef", capture, "capturedAt", at.toString()))),
                timestamp);
    }

    private HttpClient login(String account) throws Exception {
        var client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                .connectTimeout(Duration.ofSeconds(5)).build();
        var login = send(client, "POST", "/api/auth/login", ("username=" + account + ".login&password=" + PASSWORD).getBytes(StandardCharsets.UTF_8),
                "application/x-www-form-urlencoded", csrf(client));
        assertThat(login.statusCode()).isEqualTo(204);
        return client;
    }

    private String connect(HttpClient student) throws Exception {
        var scope = Map.<String, Object>of("facilityId", "facility", "studentId", "student", "requestId", UUID.randomUUID().toString());
        var registration = send(student, "POST", "/api/student-devices/register", JSON.writeValueAsBytes(scope), "application/json", csrf(student));
        assertThat(registration.statusCode()).isIn(200, 201);
        String device = field(registration, "deviceId");
        var connect = Map.of("facilityId", "facility", "studentId", "student", "requestId", UUID.randomUUID().toString(), "expectedRegistrationRevision", 1);
        assertThat(send(student, "POST", "/api/student-devices/" + device + "/connect", JSON.writeValueAsBytes(connect),
                "application/json", csrf(student)).statusCode()).isEqualTo(200);
        return device;
    }

    private static Map<String, String> owner(String device) {
        return Map.of("facilityId", "facility", "studentId", "student", "deviceId", device);
    }

    private static Map<String, String> selection(String alert, String capture) {
        return Map.of("kind", "alert", "facilityId", "facility", "studentId", "student", "alertId", alert, "evidenceId", capture);
    }

    private String create(HttpClient client) throws Exception {
        var response = post(client, "/requests", selection("alert", "capture"));
        assertThat(response.statusCode()).isEqualTo(201);
        return field(response, "requestId");
    }

    private void awaitOffer(HttpClient client, String device, String id) {
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
            var offer = post(client, "/device/poll", owner(device));
            assertThat(offer.statusCode()).isEqualTo(200);
            assertThat(field(offer, "requestId")).isEqualTo(id);
            assertThat(field(offer, "captureId")).isEqualTo("capture");
            assertThat(field(offer, "deviceId")).isEqualTo(device);
        });
    }

    private static void assertError(HttpResponse<byte[]> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(field(response, "code")).isEqualTo(code);
    }

    private static byte[] jpeg() throws Exception {
        try (var bytes = new ByteArrayOutputStream()) {
            ImageIO.write(new BufferedImage(3, 3, BufferedImage.TYPE_INT_RGB), "jpeg", bytes);
            return bytes.toByteArray();
        }
    }

    private HttpResponse<byte[]> upload(HttpClient client, String id, byte[] bytes) throws Exception {
        return send(client, "POST", API + "/device/" + id + "/image", bytes, "image/jpeg", csrf(client));
    }

    private CompletableFuture<HttpResponse<byte[]>> view(HttpClient client, String id) {
        return client.sendAsync(base(API + "/requests/" + id + "/view").header("Sec-Fetch-Site", "same-origin")
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> get(HttpClient client, String path) throws Exception {
        return send(client, "GET", API + path, null, null, null);
    }

    private HttpResponse<byte[]> post(HttpClient client, String path, Map<String, ?> body) throws Exception {
        return send(client, "POST", API + path, JSON.writeValueAsBytes(body), "application/json", csrf(client));
    }

    private String csrf(HttpClient client) throws Exception {
        return field(send(client, "GET", "/api/auth/csrf", null, null, null), "token");
    }

    private static String field(HttpResponse<byte[]> response, String name) {
        return JSON.readTree(response.body()).path(name).asText();
    }

    private HttpRequest.Builder base(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(45));
    }

    private HttpResponse<byte[]> send(HttpClient client, String method, String path, byte[] payload, String contentType, String csrf) throws Exception {
        var request = base(path);
        if (contentType != null) request.header("Content-Type", contentType);
        if (csrf != null) request.header("X-CSRF-TOKEN", csrf);
        return client.send(request.method(method, payload == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(payload))
                .build(), HttpResponse.BodyHandlers.ofByteArray());
    }
}
