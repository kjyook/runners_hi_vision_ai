package com.runnershigh.service.retention;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** Diagnostic connections only. The uninstrumented timing run does not instantiate this class. */
final class RetentionProfile implements AutoCloseable {
    final SingleConnectionDataSource worker;
    private final Connection workerConnection;
    private final Connection observerConnection;
    private final JdbcTemplate observer;
    private final long thread;
    private final Path output;
    private final String stem;
    private long lastEvent;
    private int poll;
    private int largestChunks;
    private int secondFacilityChunks;
    private final int target;
    private final List<String> plans;
    private final List<String> events = new ArrayList<>();
    private final List<String> chunks = new ArrayList<>();
    private final List<String> planOutput = new ArrayList<>();

    RetentionProfile(HikariDataSource pool, int scale, String variant, int round) throws Exception {
        output = Path.of(System.getProperty("bench.profileDir"));
        Files.createDirectories(output);
        stem = variant + "-" + scale + "-r" + round;
        var spec = System.getProperty("bench.planChunks", "");
        int count = 0;
        for (var entry : spec.split(",")) {
            var pair = entry.split("=");
            if (pair.length == 2 && Integer.parseInt(pair[0]) == scale) count = Integer.parseInt(pair[1]);
        }
        target = count;
        plans = target > 0 ? Files.readAllLines(output.resolve("plan-input-" + scale + ".tsv")) : List.of();
        workerConnection = pool.getConnection();
        observerConnection = pool.getConnection();
        worker = new SingleConnectionDataSource(workerConnection, true);
        observer = new JdbcTemplate(new SingleConnectionDataSource(observerConnection, true));
        thread = new JdbcTemplate(worker).queryForObject("SELECT PS_CURRENT_THREAD_ID()", Long.class);
        observer.update("UPDATE performance_schema.threads SET INSTRUMENTED='NO' WHERE THREAD_ID=PS_CURRENT_THREAD_ID()");
        observer.update("UPDATE performance_schema.setup_consumers SET ENABLED='YES' WHERE NAME IN ('events_statements_current','events_statements_history_long')");
        observer.execute("TRUNCATE TABLE performance_schema.events_statements_summary_by_digest");
        lastEvent = observer.queryForObject("SELECT COALESCE(MAX(EVENT_ID),0) FROM performance_schema.events_statements_history_long WHERE THREAD_ID=?", Long.class, thread);
        events.add("poll\tfacility\tphase\tevent\tms\trowsExamined\trowsAffected\trowsSent\tdigest\tsql");
        chunks.add("poll\tfacility\toutcome\tworkerMs\tchanged\thistoryLength\tphases");
        explain("first");
    }

    private static String singleLine(Object raw) {
        return raw == null ? "" : raw.toString().replaceAll("\\s+", " ").trim();
    }

    void after(StudyRetentionJob.Result result, long elapsed) {
        poll++;
        String facility;
        try {
            facility = String.valueOf(result.getClass().getMethod("facilityId").invoke(result));
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(failure);
        }
        var phaseNames = List.of("reports", "split_bounded", "split_legacy", "report_details",
                "interval_stats", "student_focus_hours", "connection_renewals", "raw_capture", "raw_orphan");
        int savepoints = 0;
        String phase = "claim";
        var rows = observer.queryForList("""
                SELECT EVENT_ID AS id,SQL_TEXT AS sqlText,DIGEST AS digest,
                       TIMER_WAIT/1000000000 AS ms,ROWS_EXAMINED AS examined,ROWS_AFFECTED AS affected,ROWS_SENT AS sent
                FROM performance_schema.events_statements_history_long
                WHERE THREAD_ID=? AND EVENT_ID>? AND SQL_TEXT IS NOT NULL ORDER BY EVENT_ID
                """, thread, lastEvent);
        for (var row : rows) {
            lastEvent = ((Number) row.get("id")).longValue();
            String sql = singleLine(row.get("sqlText"));
            String verb = sql.toUpperCase(Locale.ROOT);
            if (verb.startsWith("SAVEPOINT")) {
                phase = facility.equals("null") ? "orphan_connection_renewals" : phaseNames.get(savepoints);
                savepoints++;
            }
            if (verb.equals("COMMIT")) phase = "commit";
            events.add(String.join("\t", Integer.toString(poll), facility, phase, Long.toString(lastEvent),
                    singleLine(row.get("ms")), singleLine(row.get("examined")), singleLine(row.get("affected")),
                    singleLine(row.get("sent")), singleLine(row.get("digest")), sql));
            if (verb.startsWith("RELEASE SAVEPOINT")) phase = "queue_or_residual";
        }
        int changed = result.updated().values().stream().mapToInt(Integer::intValue).sum();
        long history = observer.queryForObject("SELECT COUNT FROM information_schema.innodb_metrics WHERE NAME='trx_rseg_history_len'", Long.class);
        chunks.add(String.join("\t", Integer.toString(poll), facility, result.failedPhases().isEmpty()
                ? (changed > 0 ? "progress" : "empty") : "retry", Double.toString(elapsed / 1e6),
                Integer.toString(changed), Long.toString(history), singleLine(result.updated())));
        if (facility.equals("f1") && changed > 0 && ++secondFacilityChunks == 7 && target == 60) {
            explain("f1-before-chunk-8");
        }
        if (facility.equals("f0") && changed > 0) {
            largestChunks++;
            if (largestChunks == target / 2) explain("middle");
            if (largestChunks == target - 1) explain("last");
        }
    }

    private void explain(String label) {
        for (String record : plans) {
            String[] fields = record.split("\t", 2);
            String sql = fields[1];
            if (label.startsWith("f1-")) {
                if (!sql.contains("c.confirmation_id")) continue;
                sql = sql.replace("'f0'", "'f1'");
            }
            boolean select = sql.toUpperCase(Locale.ROOT).startsWith("SELECT ");
            boolean delete = sql.toUpperCase(Locale.ROOT).startsWith("DELETE ");
            if (!select && !delete) throw new IllegalArgumentException("Expected SELECT or DELETE");
            var result = observer.queryForList((select ? "EXPLAIN ANALYZE " : "EXPLAIN FORMAT=TREE ") + sql);
            planOutput.add("=== " + label + " / f0 completed=" + largestChunks + " / " + fields[0] + " ===\n" + sql);
            for (var row : result) planOutput.add(row.values().iterator().next().toString());
        }
    }

    void write() throws IOException {
        writeDigest(observer, output.resolve(stem + "-top10.tsv"));
        Files.write(output.resolve(stem + "-chunks.tsv"), chunks);
        Files.write(output.resolve(stem + "-statements.tsv"), events);
        if (!planOutput.isEmpty()) Files.write(output.resolve(stem + "-plans.txt"), planOutput);
    }

    static void writeDigest(JdbcTemplate jdbc, Path filename) throws IOException {
        var digests = jdbc.queryForList("""
                SELECT DIGEST AS digest,DIGEST_TEXT AS statement,COUNT_STAR AS executions,
                       ROUND(SUM_TIMER_WAIT/1000000000,4) AS ms,SUM_ROWS_EXAMINED AS examined,
                       SUM_ROWS_AFFECTED AS affected,SUM_ROWS_SENT AS sent
                FROM performance_schema.events_statements_summary_by_digest
                WHERE SCHEMA_NAME=DATABASE() ORDER BY SUM_TIMER_WAIT DESC LIMIT 10
                """);
        List<String> top = new ArrayList<>();
        top.add("rank\tdigest\texecutions\tms\trowsExamined\trowsAffected\trowsSent\tstatement");
        int rank = 0;
        for (var row : digests) top.add(String.join("\t", Integer.toString(++rank), singleLine(row.get("digest")),
                singleLine(row.get("executions")), singleLine(row.get("ms")), singleLine(row.get("examined")),
                singleLine(row.get("affected")), singleLine(row.get("sent")), singleLine(row.get("statement"))));
        Files.write(filename, top);
    }

    @Override
    public void close() throws Exception {
        observer.update("UPDATE performance_schema.threads SET INSTRUMENTED='YES' WHERE THREAD_ID=PS_CURRENT_THREAD_ID()");
        observerConnection.close();
        workerConnection.close();
    }
}
