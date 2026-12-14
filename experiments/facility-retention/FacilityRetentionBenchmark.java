package com.runnershigh.service.retention;

import static com.runnershigh.service.observations.ObservationValues.map;

import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import com.runnershigh.service.observations.StudentNavIntervalReader;
import com.runnershigh.service.reports.ReportInputConfiguration;
import com.runnershigh.service.reports.ReportJobRegistry;
import com.runnershigh.service.reports.ReportJobTransactions;
import com.runnershigh.service.reports.bounded.EndReportStorage;
import com.runnershigh.service.studentnav.DayStatsService;
import com.runnershigh.service.studentnav.NavFrameSource;
import com.runnershigh.service.studentnav.NavRepository;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.mysql.MySQLContainer;

/** Cross-revision harness. Run against one checkout's actual job, migrations and report publisher at a time. */
public final class FacilityRetentionBenchmark {
    private static final int[] EXPIRED = {480, 250, 120, 80, 64, 32, 16, 8};
    private static final List<Integer> WORKER_COUNTS = List.of(1, 2, 4);
    private static final int PRESERVED_PER_FACILITY = 4;
    private static final int PUBLISH_COUNT = 24;
    private static final Instant NOW = Instant.parse("2026-12-05T03:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String TODAY = "2026-12-05", STALE = "2026-08-01";
    private static final String HASH = "0".repeat(64);
    private static final String IMAGE = "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902";

    private record Publication(String student, String event, long sequence, long end,
            ReportInputConfiguration config, ReportJobTransactions boundary, String facility) {}

    private record Scenario(int scale, int batch, int workers, String variant) {}
    private record PublicationTiming(long startedAt, double durationMs) {}

    private static StudyRetentionJob job(String mode, int batch, JdbcTemplate jdbc,
            PlatformTransactionManager manager, Clock jobClock) throws Exception {
        var days = new DayStatsService(new NavRepository(jdbc), new NavFrameSource(new StudentNavIntervalReader(jdbc)), CLOCK);
        var policy = new StudyRetentionPolicy(true);
        if (mode.equals("baseline")) {
            var cleanup = StudyRetentionCleanup.class
                    .getDeclaredConstructor(JdbcTemplate.class, PlatformTransactionManager.class, int.class, DayStatsService.class)
                    .newInstance(jdbc, manager, batch, days);
            return StudyRetentionJob.class.getDeclaredConstructor(StudyRetentionCleanup.class, StudyRetentionPolicy.class, Clock.class)
                    .newInstance(cleanup, policy, jobClock);
        }
        var queueType = Class.forName("com.runnershigh.service.retention.StudyRetentionQueue");
        var queue = queueType.getDeclaredConstructor(JdbcTemplate.class, PlatformTransactionManager.class).newInstance(jdbc, manager);
        var cleanup = StudyRetentionCleanup.class.getDeclaredConstructor(JdbcTemplate.class, int.class, DayStatsService.class)
                .newInstance(jdbc, batch, days);
        return StudyRetentionJob.class.getDeclaredConstructor(queueType, StudyRetentionCleanup.class, StudyRetentionPolicy.class, Clock.class)
                .newInstance(queue, cleanup, policy, jobClock);
    }

    private static List<Publication> seed(JdbcTemplate j, DataSourceTransactionManager tx, int scale) {
        j.update("insert into rhv_account values ('bench','bench','unused','active',1,'2026-01-01 00:00:00.000')");
        j.update("insert into rhv_device_enrollment values ('bench',?,'2026-01-01','2027-01-01',null)", HASH);
        j.execute("create table bench_digits(n int primary key)");
        j.update("insert into bench_digits values(0),(1),(2),(3),(4),(5),(6),(7),(8),(9)");
        j.execute("""
                create table bench_nums as
                select a.n*1000+b.n*100+c.n*10+d.n n
                from bench_digits a cross join bench_digits b cross join bench_digits c cross join bench_digits d
                """);
        List<Publication> jobs = new ArrayList<>();
        for (int i = 0; i<EXPIRED.length; i++) {
            String f = "f" + i;
            j.update("insert into rhv_facility values (?,?,'active')", f, f);
            int expired = EXPIRED[i] * scale;
            int total = expired + PRESERVED_PER_FACILITY;
            j.update("insert into rhv_student select concat(?,n),?,concat('student',n),'active' from bench_nums where n<?", f+"s", f, total);
            j.update("""
                    insert into rhv_report_student_data(report_id,revision,facility_id,service_date,student_id,
                        record_json,payload_schema,source_kind,payload_hash,summary_hash,detail_hash,semantic_hash,
                        end_event_id,end_input_hash,end_published_at_ms)
                    select concat(?,n),1,?,if(n<?,?,?),concat(?,n),'{}','bounded-student-payload-v1','interval-v1',
                        ?,?,?,?,concat(?,n),?,1 from bench_nums where n<?
                    """, f+"r", f, expired, STALE, TODAY, f+"s", HASH, HASH, HASH, HASH, f+"end", HASH, total);
            j.update("insert into rhv_report_student_detail select concat(?,n),1,'{}' from bench_nums where n<?", f+"r", total);
            j.update("insert into rhv_report_confirmation select concat(?,n),1,'bench',concat(?,n),1 from bench_nums where n<?",
                    f+"r", f+"confirm", total);
        }
        for (int i = 0; i<PUBLISH_COUNT; i++) {
            String f = "f" + i % EXPIRED.length;
            String s = "pub-s" + i;
            String dev = "pub-d" + i;
            String session = "pub-session" + i;
            String event = "pub-e" + i;
            long end = NOW.minusSeconds(240).toEpochMilli();
            j.update("insert into rhv_student values (?,?,?,'active')", s, f, s);
            j.update("insert into rhv_device_registration values (?,'bench','bench',?,?,?,1,'2026-01-01','2027-01-01',null)", dev, f, s, "pub-reg" + i);
            j.update("insert into rhv_study_session(session_id,facility_id,student_id) values(?,?,?)", session, f, s);
            j.update("""
                     insert into rhv_study_event(event_id,event_revision,session_id,sequence,facility_id,student_id,device_id,
                       provenance,occurred_at_ms,received_at_ms,record_json,command_id,account_id,command_device_id,
                       applied_revision,command_json,end_report_date,end_report_due_ms)
                     values (?,1,?,1,?,?,?,'study_command',?,?,'{"kind":"end"}',?,'bench',?,1,'{}',?,?)
                     """, event, session, f, s, dev, end, end, "pub-command" + i, dev, TODAY, end);
            long seq = j.queryForObject("select report_source_seq from rhv_study_event where event_id=?", Long.class, event);
            var period = map("facilityId", f, "serviceDate", TODAY, "start", "2026-12-04T15:00:00.000Z", "end", "2026-12-05T13:00:00.000Z",
                    "timezone", "Asia/Seoul", "dayPolicyVersion", "bench-day-v1");
            var quality = map("minPresenceObservations", 1, "minReceivedCoverage", 0.5, "minPresenceCoverage", 0.5, "minDistinctPeriods", 1);
            var config = new ReportInputConfiguration(map("period", period, "firstDataCutoff", period.get("end"),
                    "supplementDataCutoff", "2026-12-05T17:00:00.000Z"), map("version", "bench-v1", "scope", "day", "mode", "research",
                    "modelQuality", "unverified", "qualityEvidenceRef", null, "periodMinutes", 30, "maxExpectedSlots", 10000,
                    "quality", quality, "focus", null, "attention", null), null);
            var registry = new ReportJobRegistry("bench-v1", List.of(map("facilityId", f, "serviceDate", TODAY, "jobId", "pub-job" + i,
                    "policyHash", config.policyHash(), "validFrom", "2026-01-01T00:00:00.000Z", "validUntil", "2027-01-01T00:00:00.000Z")));
            jobs.add(new Publication(s, event, seq, end, config, new ReportJobTransactions(j, tx, CLOCK, () -> registry), f));
        }
        return jobs;
    }

    // The MySQL instance is exclusive to this run, so global deltas include only the test load.
    private static long gauge(JdbcTemplate j, String name) {
        return Long.parseLong(j.queryForObject("SHOW GLOBAL STATUS LIKE '" + name+"'", (rs, n) -> rs.getString(2)));
    }

    private static long deadlockCount(JdbcTemplate jdbc) {
        return jdbc.queryForObject("""
                SELECT COUNT FROM information_schema.innodb_metrics
                WHERE NAME = 'lock_deadlocks' AND STATUS = 'enabled'
                """, Long.class);
    }

    // Checking independent, committed data avoids equating an idle worker with an empty backlog.
    private static int overdue(JdbcTemplate j) {
        return j.queryForObject("select count(*) from rhv_report_student where service_date=?", Integer.class, STALE);
    }

    private static List<Map<String, Object>> preserved(JdbcTemplate jdbc) {
        return jdbc.queryForList("""
                SELECT s.facility_id, s.student_id, s.report_id, s.revision, s.record_json,
                       s.payload_hash, s.summary_hash, s.detail_hash, d.detail_json,
                       c.confirmation_id, c.confirmed_at_ms, c.confirmed_by_account_id
                FROM rhv_report_student s
                JOIN rhv_report_student_detail d ON d.report_id=s.report_id AND d.revision=s.revision
                JOIN rhv_report_confirmation c ON c.report_id=s.report_id AND c.report_revision=s.revision
                WHERE s.service_date=? ORDER BY s.report_id,s.revision
                """, TODAY);
    }

    private static void verifyDrained(String mode, StudyRetentionJob job, AtomicInteger retries) throws Exception {
        if (mode.equals("baseline")) {
            var result = job.runOnce();
            if (result.updated().values().stream().anyMatch(n -> n > 0) || !result.failedPhases().isEmpty()) {
                throw new AssertionError("baseline still has work: " + result);
            }
            return;
        }
        var inspect = StudyRetentionJob.class.getMethod("inspect", Instant.class);
        var complete = inspect.getReturnType().getMethod("complete");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        Object result = inspect.invoke(job, NOW);
        while (!(boolean) complete.invoke(result)) {
            if (System.nanoTime() >= deadline) throw new AssertionError("incomplete: " + result);
            var attempt = job.runOnce();
            if (!attempt.failedPhases().isEmpty()) retries.incrementAndGet();
            result = inspect.invoke(job, NOW);
        }
    }

    private static void measure(String mode, Scenario scenario, int scale, int repetition, int sequence,
            HikariDataSource ds) throws Exception {
        int workers = scenario.workers();
        var flyway = Flyway.configure().dataSource(ds).cleanDisabled(false).load();
        flyway.clean();
        flyway.migrate();
        var j = new JdbcTemplate(ds);
        var tx = new DataSourceTransactionManager(ds);
        var publications = seed(j, tx, scale);
        if (scenario.variant().equals("analyze")) {
            j.execute("ANALYZE TABLE rhv_report_student_data, rhv_report_confirmation, rhv_report_publication");
        }
        var expectedRows = preserved(j);
        int preservedCount = EXPIRED.length * PRESERVED_PER_FACILITY;
        int expiredCount = Arrays.stream(EXPIRED).sum() * scale;
        if (expectedRows.size() != preservedCount || overdue(j) != expiredCount) throw new AssertionError("invalid fixture");
        var wallClock = Clock.systemUTC();
        var jobClock = Clock.offset(wallClock, Duration.between(wallClock.instant(), NOW));
        try (var profile = System.getProperty("bench.profileDir") == null ? null :
                new RetentionProfile(ds, scale, scenario.variant(), repetition)) {
            if (profile != null && workers != 1) throw new IllegalArgumentException("Profile requires a single worker");
            var workerJdbc = profile == null ? j : new JdbcTemplate(profile.worker);
            var workerTx = profile == null ? tx : new DataSourceTransactionManager(profile.worker);
            var job = job(mode, scenario.batch(), workerJdbc, workerTx, jobClock);
            var storage = new EndReportStorage(j);
            var intervals = new MysqlStudyIntervalRepository(j, new MysqlStudyIntervalRepository.Limits(1000, 10, 10000000, 10000, 10000000, 50));
            var stopped = new AtomicBoolean(false);
            var start = new CountDownLatch(1);
            var ready = new CountDownLatch(workers + 1);
            var retries = new AtomicInteger();
            var chunks = new java.util.concurrent.ConcurrentLinkedQueue<long[]>();
            var facilityChunks = new java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>();
            List<Future<?>> futures = new ArrayList<>();
            List<PublicationTiming> timings = new ArrayList<>();
            long oldWait = gauge(j, "Innodb_row_lock_time");
            long oldCount = gauge(j, "Innodb_row_lock_waits");
            long oldDeadlocks = deadlockCount(j);
            String passive = System.getProperty("bench.digestDir");
            if (passive != null) j.execute("TRUNCATE TABLE performance_schema.events_statements_summary_by_digest");
            long begin;
            long drainedAt;
            try (var threads = Executors.newFixedThreadPool(workers + 1)) {
                try {
                    for (int i = 0;i<workers;i++) futures.add(threads.submit(() -> {
                        ready.countDown();
                        start.await();
                        while (!stopped.get()) {
                            long tick = System.nanoTime();
                            var result = job.runOnce();
                            long elapsed = System.nanoTime() - tick;
                            if (profile != null) profile.after(result, elapsed);
                            int changed = result.updated().values().stream().mapToInt(Integer::intValue).sum();
                            if (changed > 0) {
                                chunks.add(new long[] {elapsed, changed});
                                if (!mode.equals("baseline")) {
                                    String facility = (String) result.getClass().getMethod("facilityId").invoke(result);
                                    facilityChunks.computeIfAbsent(facility, k -> new AtomicInteger()).incrementAndGet();
                                }
                            }
                            if (!result.failedPhases().isEmpty()) {
                                if (retries.incrementAndGet() == 1) {
                                    System.out.println("RETRY round=" + repetition + " batch=" + scenario.batch()
                                            + " workers=" + workers + " phases=" + result.failedPhases());
                                    if (Boolean.getBoolean("retention.lockDiagnostic")) {
                                        System.out.println(j.<String>queryForObject("SHOW ENGINE INNODB STATUS", (rs, n) -> rs.getString("Status")));
                                    }
                                }
                            }
                        }
                        return null;
                    }));
                    var publisher = threads.submit(() -> {
                        ready.countDown();
                        start.await();
                        for (var p:publications) {
                            long before = System.nanoTime();
                            p.boundary().executeBounded(p.facility(), TODAY, c -> {
                                storage.generate(c, intervals, p.config(), p.student(), p.event(), p.sequence(), p.end(), NOW.toEpochMilli(), 120_000, 10_000);
                                return null;
                            });
                            timings.add(new PublicationTiming(before, (System.nanoTime() - before) / 1e6));
                        }
                        return null;
                    });
                    if (!ready.await(10, TimeUnit.SECONDS)) throw new AssertionError("worker startup");
                    begin = System.nanoTime();
                    start.countDown();
                    while (overdue(j)>0) {
                        for (var f:futures) if (f.isDone()) f.get();
                        if (publisher.isDone()) publisher.get();
                        if (System.nanoTime()-begin>TimeUnit.MINUTES.toNanos(Long.getLong("bench.timeoutMinutes", 2L))) throw new AssertionError("did not drain");
                        Thread.sleep(10);
                    }
                    drainedAt = System.nanoTime();
                    stopped.set(true);
                    for (var f:futures) f.get(30, TimeUnit.SECONDS);
                    publisher.get(30, TimeUnit.SECONDS);
                } finally {
                    stopped.set(true);
                    start.countDown();
                    threads.shutdownNow();
                }
            }
            if (profile != null) profile.write();
            if (passive != null) RetentionProfile.writeDigest(j, java.nio.file.Path.of(passive,
                    scenario.variant() + "-" + scale + "-r" + repetition + "-top10.tsv"));
            long wait = gauge(j, "Innodb_row_lock_time") - oldWait;
            long waits = gauge(j, "Innodb_row_lock_waits") - oldCount;
            int summaries = j.queryForObject("select count(*) from rhv_report_student", Integer.class);
            int details = j.queryForObject("select count(*) from rhv_report_student_detail", Integer.class);
            int confirms = j.queryForObject("select count(*) from rhv_report_confirmation", Integer.class);
            int done = j.queryForObject("select count(*) from rhv_study_event where end_report_due_ms is null", Integer.class);
            if (summaries != preservedCount + PUBLISH_COUNT || details != summaries || confirms != preservedCount || done != PUBLISH_COUNT)
                throw new AssertionError("invalid remainder " + List.of(summaries, details, confirms, done));
            verifyDrained(mode, job, retries);
            long deadlocks = deadlockCount(j) - oldDeadlocks;
            if (!expectedRows.equals(preserved(j))) throw new AssertionError("valid report contents changed");
            int linked = j.queryForObject("""
                    SELECT COUNT(*) FROM rhv_study_event e JOIN rhv_report_student_data s
                    ON s.end_event_id=e.event_id AND s.student_id=e.student_id AND s.facility_id=e.facility_id
                    WHERE s.record_kind='student' AND e.end_report_due_ms IS NULL
                    """, Integer.class);
            if (linked != PUBLISH_COUNT) throw new AssertionError("published event linkage: " + linked);
            var latencies = timings.stream().map(PublicationTiming::durationMs).sorted().toList();
            if (latencies.size() != PUBLISH_COUNT) throw new AssertionError("publication timings missing");
            long concurrentPublications = timings.stream().filter(timing -> timing.startedAt() < drainedAt).count();
            if (chunks.isEmpty()) throw new AssertionError("no productive chunks");
            long changed = chunks.stream().mapToLong(row -> row[1]).sum();
            if (!mode.equals("baseline") && changed != 3L * expiredCount) throw new AssertionError("unexpected changed rows: " + changed);
            System.out.printf(Locale.ROOT,
                    "BENCH mode=%s round=%d order=%d scale=%d batch=%d workers=%d drainMs=%.2f lockWaitMs=%d lockWaits=%d publishP95Ms=%.2f expired=%d largestFacility=%d preserved=%d published=%d concurrentPublications=%d retries=%d deadlocks=%d variant=%s chunks=%d chunkMs=%.4f rows=%d minRows=%d maxRows=%d f0Chunks=%d%n",
                    mode, repetition, sequence, scale, scenario.batch(), workers, (drainedAt - begin) / 1e6, wait, waits,
                    latencies.get((int) Math.ceil(PUBLISH_COUNT * .95) - 1), expiredCount,
                    Arrays.stream(EXPIRED).max().orElseThrow() * scale, preservedCount, PUBLISH_COUNT,
                    concurrentPublications, retries.get(), deadlocks, scenario.variant(), chunks.size(),
                    chunks.stream().mapToLong(row -> row[0]).average().orElseThrow() / 1e6, changed,
                    chunks.stream().mapToLong(row -> row[1]).min().orElseThrow(),
                    chunks.stream().mapToLong(row -> row[1]).max().orElseThrow(), facilityChunks.getOrDefault("f0", new AtomicInteger()).get());
            if (deadlocks > 0 || retries.get() > 0) throw new AssertionError("deadlock or retry");
        }
    }

    public static void measureRevision(String mode, int scale, int batch, int workers, String variant, int round,
            int order, HikariDataSource ds) throws Exception {
        measure(mode, new Scenario(scale, batch, workers, variant), scale, round, order, ds);
    }

    private static List<Integer> integers(String values) {
        return Arrays.stream(values.split(",")).map(String::trim).map(Integer::valueOf).toList();
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 3 || !List.of("baseline", "facility").contains(args[0])) {
            throw new IllegalArgumentException("baseline|facility rounds [comma-separated worker counts]");
        }
        if (System.getProperty("bench.originalClasses") == null
                && System.getProperty("bench.variants", "current").contains("original")
                && System.getProperty("bench.variants", "current").contains("candidate")) {
            throw new IllegalArgumentException("A/B comparison requires the original cleanup classes");
        }
        int rounds = Integer.parseInt(args[1]);
        var scales = integers(System.getProperty("bench.scale", "1"));
        long shuffleSeed = Long.parseLong(System.getProperty("bench.seed", "20261210"));
        var batches = Arrays.stream(System.getProperty("bench.batches", "64").split(",", -1))
                .map(String::trim).mapToInt(Integer::parseInt).boxed().toList();
        if (rounds < 0 || scales.stream().anyMatch(scale -> scale < 1 || scale > 20) || batches.stream().anyMatch(size -> size < 1 || size > 500)
                || batches.stream().distinct().count() != batches.size()) {
            throw new IllegalArgumentException("rounds >= 0, scale 1..20, and unique batch sizes 1..500 required");
        }
        var workerCounts = args.length == 3 ? integers(args[2]) : WORKER_COUNTS;
        if (!WORKER_COUNTS.containsAll(workerCounts)) {
            throw new IllegalArgumentException("worker count must be 1, 2 or 4");
        }
        var scenarios = new ArrayList<Scenario>();
        for (int scale : scales) for (int batch : batches) for (int workers : workerCounts)
            for (String variant : System.getProperty("bench.variants", "current").split(",")) {
                if (!List.of("current", "original", "analyze", "candidate").contains(variant)) throw new IllegalArgumentException("unknown variant " + variant);
                scenarios.add(new Scenario(scale, batch, workers, variant));
            }
        var random = new Random(shuffleSeed);
        String[] mysqlArgs = System.getProperty("bench.profileDir") == null
                ? new String[] {"--skip-log-bin"}
                : new String[] {"--skip-log-bin", "--performance-schema-max-sql-text-length=8192",
                        "--performance-schema-events-statements-history-long-size=20000"};
        try (var mysql = new MySQLContainer(IMAGE).withCommand(mysqlArgs).withDatabaseName("scratch_retention")) {
            mysql.start();
            String previous = System.getProperty("bench.originalClasses");
            try (var original = previous == null ? null : new RetentionRevision(java.nio.file.Path.of(previous));
                    var ds = new HikariDataSource()) {
                ds.setJdbcUrl(mysql.getJdbcUrl());
                ds.setUsername("root");
                ds.setPassword(mysql.getPassword());
                ds.setMaximumPoolSize(12);
                ds.setMinimumIdle(8);
                var j = new JdbcTemplate(ds);
                j.execute("SET GLOBAL innodb_monitor_enable = 'lock_deadlocks'");
                System.out.println("ENV mysql=" + j.queryForObject("select version()", String.class)
                        + " java=" + System.getProperty("java.version") + " pool=12 scales=" + scales + " seed=" + shuffleSeed);
                for (int round = 0; round <= rounds; round++) {
                    var order = new ArrayList<>(scenarios);
                    Collections.shuffle(order, random);
                    for (int i = 0; i < order.size(); i++) {
                        var scenario = order.get(i);
                        System.out.printf("START round=%d order=%d scale=%d workers=%d batch=%d variant=%s%n",
                                round, i + 1, scenario.scale(), scenario.workers(), scenario.batch(), scenario.variant());
                        try {
                            if (original != null && List.of("original", "analyze").contains(scenario.variant())) {
                                original.measure(args[0], scenario.scale(), scenario.batch(), scenario.workers(),
                                        scenario.variant(), round, i + 1, ds);
                            } else {
                                measure(args[0], scenario, scenario.scale(), round, i + 1, ds);
                            }
                        } catch (Exception | AssertionError failure) {
                            System.out.printf("FAILED round=%d order=%d scale=%d workers=%d batch=%d variant=%s message=%s%n",
                                    round, i + 1, scenario.scale(), scenario.workers(), scenario.batch(), scenario.variant(), failure);
                            throw failure;
                        }
                    }
                }
            }
        }
    }
}
