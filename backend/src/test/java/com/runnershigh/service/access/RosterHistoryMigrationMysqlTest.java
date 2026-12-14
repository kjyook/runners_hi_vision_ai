package com.runnershigh.service.access;

import com.runnershigh.service.reports.*;
import com.runnershigh.service.roster.MysqlRosterHistoryRepository;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Prepared real V12 -> V13 preservation/anchor/rollback regression. Compile is not execution. */
@Testcontainers
class RosterHistoryMigrationMysqlTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
        .withDatabaseName("report_roster_upgrade").withUsername("test").withPassword("test-only")
        .withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    static final Instant NOW=Instant.parse("2026-11-03T13:00:00Z");
    static Map<String,List<Map<String,Object>>> snapshot(JdbcTemplate jdbc,List<String>tables){
        var result=new LinkedHashMap<String,List<Map<String,Object>>>();for(String table:tables){assertTrue(table.matches("[A-Za-z0-9_]+"));var rows=jdbc.queryForList("SELECT * FROM `"+table+"` ORDER BY 1");for(var row:rows)row.replaceAll((k,v)->v instanceof byte[]b?HexFormat.of().formatHex(b):v);result.put(table,rows);}return result;
    }
    @Test void migrationPreservesExistingDataDoesNotBackfillAndHistoryRollsBackWithSource(){
        var data=new DriverManagerDataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword());var jdbc=new JdbcTemplate(data);
        Flyway.configure().dataSource(data).target("12").load().migrate();
        jdbc.update("INSERT INTO rhv_account VALUES ('account','fixture.student','fixture-only-hash','active',1,?)",Timestamp.from(NOW.minusSeconds(3600)));
        jdbc.update("INSERT INTO rhv_facility VALUES ('facility','Fixture','active')");jdbc.update("INSERT INTO rhv_student VALUES ('student','facility','Before','active')");
        jdbc.update("INSERT INTO rhv_membership VALUES ('membership','account','facility','student','student',?,NULL)",Timestamp.from(NOW.minusSeconds(3600)));
        var tables=jdbc.queryForList("SELECT TABLE_NAME FROM information_schema.tables WHERE table_schema=DATABASE() AND TABLE_NAME<>'flyway_schema_history' ORDER BY TABLE_NAME").stream().map(r->r.values().iterator().next().toString()).toList();var before=snapshot(jdbc,tables);
        var flyway=Flyway.configure().dataSource(data).target("13").load();assertEquals(1,flyway.migrate().migrationsExecuted);assertEquals(before,snapshot(jdbc,tables));assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_roster_history",Long.class));assertEquals(0,flyway.migrate().migrationsExecuted);
        Flyway.configure().dataSource(data).target("35").load().migrate();
        var runtimeTables=List.of("rhv_account","rhv_facility","rhv_student","rhv_access_grant");
        var beforeRuntime=snapshot(jdbc,runtimeTables);
        var manager=new DataSourceTransactionManager(data);var clock=Clock.fixed(NOW,ZoneOffset.UTC);var registry=new ReportJobRegistry("test-v1",List.of(map("jobId","job","facilityId","facility","serviceDate","2026-11-03","policyHash","a".repeat(64),"validFrom","2026-11-03T12:00:00.000Z","validUntil","2026-11-03T14:00:00.000Z")));
        var jobs=new ReportJobTransactions(jdbc,manager,clock,()->registry);var history=new MysqlRosterHistoryRepository(jdbc);
        jobs.execute("facility","2026-11-03",ctx->{history.anchorForJob(ctx);return null;});
        assertEquals("unavailable",jobs.execute("facility","2026-11-03",ctx->history.readPagesForJob(ctx,"2026-11-03T12:59:59.999Z")).getFirst().get("status"));
        var pages=jobs.execute("facility","2026-11-03",ctx->history.readPagesForJob(ctx,"2026-11-03T13:00:00.000Z"));assertEquals("ready",pages.getFirst().get("status"));assertEquals("Before",object(((List<?>)pages.getFirst().get("items")).getFirst()).get("displayName"));
        var transaction=new TransactionTemplate(manager);assertThrows(IllegalStateException.class,()->transaction.execute(status->{
            long rev=Objects.requireNonNull(jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 FOR UPDATE",Long.class));history.beforeMutation(rev,NOW.plusMillis(1));
            jdbc.update("UPDATE rhv_student SET display_name='After' WHERE student_id='student'");jdbc.update("UPDATE rhv_report_roster_history SET current_revision=current_revision+1 WHERE directory_revision=0");history.afterMutation(rev+1,NOW.plusMillis(1));throw new IllegalStateException("intentional_rollback");
        }));
        assertEquals(beforeRuntime,snapshot(jdbc,runtimeTables));assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM rhv_report_roster_history WHERE directory_revision>0",Long.class));assertEquals(pages,jobs.execute("facility","2026-11-03",ctx->history.readPagesForJob(ctx,"2026-11-03T13:00:00.000Z")));
    }
}
