package com.runnershigh.service.observations;

import com.runnershigh.service.ServiceApplication;
import com.runnershigh.service.reports.EndReportWork;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.runnershigh.service.aggregation.AggregationSupport.strings;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/** A disposable MySQL trigger pauses the child JVM between the detail INSERT and COMMIT. */
public final class EndReportCrashProcess {
    private static final String PAUSE = "end-report-crash-pause";
    private static final String REACHED = "end-report-crash-detail-written";

    static void killAtDetailInsertAndRestart(JdbcTemplate jdbc, String[] serverArgs, long offset) throws Exception {
        jdbc.execute("""
                CREATE TRIGGER drain_pause_detail AFTER INSERT ON rhv_report_student_data FOR EACH ROW
                BEGIN
                  IF NEW.detail_json IS NOT NULL THEN
                    SET @drain_arrived=GET_LOCK('end-report-crash-detail-written', 0);
                    SET @drain_pause=GET_LOCK('end-report-crash-pause', 90);
                  END IF;
                END
                """);
        try (var parent = Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            assertEquals(1, namedLock(parent, "GET_LOCK(?, 0)", PAUSE));
            try {
                var crashing = start(serverArgs, offset);
                try {
                    await().atMost(Duration.ofSeconds(60)).until(() -> {
                        assertTrue(crashing.isAlive(), "publisher exited before its detail INSERT");
                        return jdbc.queryForObject("SELECT IS_USED_LOCK(?)", Long.class, REACHED) != null;
                    });
                    assertInvisible(jdbc);
                    crashing.destroyForcibly();
                    assertTrue(crashing.waitFor(15, TimeUnit.SECONDS));
                    assertNotEquals(0, crashing.exitValue());
                } finally {
                    stop(crashing);
                }
            } finally {
                assertEquals(1, namedLock(parent, "RELEASE_LOCK(?)", PAUSE));
            }
        } finally {
            jdbc.execute("DROP TRIGGER drain_pause_detail");
        }
        assertInvisible(jdbc);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_study_event WHERE end_report_due_ms IS NOT NULL", Integer.class));
        var restarted = start(serverArgs, offset);
        try {
            assertTrue(restarted.waitFor(60, TimeUnit.SECONDS));
            assertEquals(0, restarted.exitValue());
        } finally {
            stop(restarted);
        }
    }

    private static int namedLock(Connection connection, String function, String name) throws SQLException {
        try (var query = connection.prepareStatement("SELECT " + function)) {
            query.setString(1, name);
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }
    }

    private static void assertInvisible(JdbcTemplate jdbc) {
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_student_data", Integer.class));
    }

    private static Process start(String[] serverArgs, long offset) throws Exception {
        var properties = new TreeMap<String, String>();
        for (var key : System.getProperties().stringPropertyNames()) {
            if (key.startsWith("rhv.") || key.startsWith("server.servlet.")) properties.put(key, System.getProperty(key));
        }
        var packet = encode(map("args", List.of(serverArgs), "properties", properties, "offset", offset));
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx512m",
                "-cp", System.getProperty("endReport.test.classpath"), EndReportCrashProcess.class.getName())
                .redirectOutput(ProcessBuilder.Redirect.INHERIT).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (var input = child.getOutputStream()) {
            input.write(packet.getBytes(StandardCharsets.UTF_8));
        } catch (Exception failure) {
            stop(child);
            throw failure;
        }
        return child;
    }

    private static void stop(Process child) throws InterruptedException {
        if (child.isAlive()) assertTrue(child.destroyForcibly().waitFor(15, TimeUnit.SECONDS));
    }

    public static void main(String[] args) throws Exception {
        var configuration = object(json(new String(System.in.readAllBytes(), StandardCharsets.UTF_8)));
        object(configuration.get("properties")).forEach((name, value) -> System.setProperty(name, (String) value));
        StudyIntervalHttpFixture.SHARED_CLOCK.offset = ((Number) configuration.get("offset")).longValue();
        try (var server = new SpringApplicationBuilder(ServiceApplication.class, StudyIntervalHttpFixture.Clocks.class)
                .run(strings(configuration.get("args")).toArray(String[]::new))) {
            server.getBean(EndReportWork.class).runDue();
        }
    }
}
