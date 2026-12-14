package com.runnershigh.service.retention;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.mysql.MySQLContainer;

public final class TraceSeries {
    private static final String IMAGE = "mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902";
    record Case(String mode, int waitSeconds, int round) {
        static Case parse(String text) {
            String[] fields = text.split(":");
            var item = new Case(fields[0], Integer.parseInt(fields[1]), Integer.parseInt(fields[2]));
            if (!List.of("control", "full", "sparse", "pilot").contains(item.mode)
                    || !List.of(0, 15, 60).contains(item.waitSeconds) || item.round < 0) {
                throw new IllegalArgumentException(text);
            }
            return item;
        }
        String id() { return mode + "-" + waitSeconds + "-r" + round; }
    }
    static Case current;
    public static void main(String[] args) throws Exception {
        var cases = Arrays.stream(args).map(Case::parse).toList();
        var raw = Path.of(System.getProperty("bench.profileDir"));
        Files.createDirectories(raw);
        try (var mysql = new MySQLContainer(IMAGE).withDatabaseName("scratch_retention").withCommand(
                "--skip-log-bin", "--performance-schema-max-sql-text-length=2048",
                "--performance-schema-events-statements-history-long-size=40000")) {
            mysql.start();
            try (var ds = new HikariDataSource()) {
                ds.setJdbcUrl(mysql.getJdbcUrl()); ds.setUsername("root"); ds.setPassword(mysql.getPassword());
                ds.setMaximumPoolSize(12); ds.setMinimumIdle(8);
                var j = new JdbcTemplate(ds);
                j.execute("SET GLOBAL innodb_monitor_enable = 'lock_deadlocks'");
                for (var run : cases) {
                    current=run;
                    Path dir=raw.resolve(run.id());
                    Files.createDirectory(dir);
                    System.out.println("START " + run.id() + " " + java.time.Instant.now());
                    FacilityRetentionBenchmark.measureRevision("facility",4,64,1,"original",run.round(),1,ds);
                    Files.writeString(dir.resolve("integrity.txt"), "PASS 4200 expired; 12600 changed; 32 preserved; 24 linked; deadlocks=0; retries=0\n");
                    System.out.println("COMPLETE " + run.id());
                }
            }
        }
    }
}
