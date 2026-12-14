package com.runnershigh.service.evidence;

import com.runnershigh.service.access.*;
import com.zaxxer.hikari.*;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.evidence.EvidenceAcquisitionKernelTest.*;
import static com.runnershigh.service.evidence.EvidenceRepository.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Prepared actual MySQL tests; reflected Context is a fixture, not real login/device authorization. */
@Testcontainers
class EvidenceMysqlTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
        .withDatabaseName("evidence_store").withUsername("test").withPassword("test");
    static HikariDataSource data;static JdbcTemplate jdbc;static TransactionTemplate transaction;MysqlEvidenceRepository repository;
    @BeforeAll static void setup(){var c=new HikariConfig();c.setJdbcUrl(MYSQL.getJdbcUrl());c.setUsername(MYSQL.getUsername());c.setPassword(MYSQL.getPassword());c.setMaximumPoolSize(2);data=new HikariDataSource(c);jdbc=new JdbcTemplate(data);transaction=new TransactionTemplate(new DataSourceTransactionManager(data));Flyway.configure().dataSource(data).target("44").load().migrate();}
    @AfterAll static void close(){if(data!=null)data.close();}
    @BeforeEach void clear(){jdbc.update("DELETE FROM rhv_evidence_request");jdbc.update("DELETE FROM rhv_evidence_asset");jdbc.update("DELETE FROM rhv_evidence_local");repository=new MysqlEvidenceRepository(jdbc);}
    static SessionBoundTransactions.Context context(String action,String student){
        try{var allowed=(AccessDecision.Allowed)AccessDecision.students("account","directory-v1","facility",List.of(student));var now=Instant.parse("2026-11-04T03:00:00.000Z");var authority=new SessionBoundTransactions(null,null,null,null,jdbc,Clock.fixed(now,ZoneOffset.UTC));
            Class<?> validation=Class.forName("com.runnershigh.service.access.SessionBoundTransactions$Validation");var vc=validation.getDeclaredConstructors()[0];vc.setAccessible(true);var checked=vc.newInstance(now.plusSeconds(1200),allowed);var cc=SessionBoundTransactions.Context.class.getDeclaredConstructors()[0];cc.setAccessible(true);return (SessionBoundTransactions.Context)cc.newInstance(authority,new DirectoryTransactions.Context(1,now,allowed),"a".repeat(64),action,checked);
        }catch(ReflectiveOperationException bad){throw new IllegalStateException(bad);}
    }
    <T>T tx(String action,String student,Function<Transaction,T> operation){return transaction.execute(status->{jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 FOR UPDATE",Long.class);return repository.access(context(action,student),operation);});}
    <T>T tx(Function<Transaction,T> operation){return tx("observation.write","student",operation);}
    @Test void reloadPreservesOriginalRecordsAndDedup(){var f=new Fixture();f.register();f.create();var request=f.repo.requests.values().iterator().next();tx(a->{a.putLocal(f.local());a.putRequest(request);return null;});repository=new MysqlEvidenceRepository(jdbc);assertEquals(f.local(),tx(a->a.getLocal(f.binding)));assertEquals(request,tx(a->a.findRequest(request.deduplicationKey())));assertEquals(List.of(request),tx(a->a.listRequests(f.scope)));}
    @Test void rollbackKeepsNoPartialLocalOrRequest(){var f=new Fixture();f.register();f.create();var request=f.repo.requests.values().iterator().next();assertThrows(IllegalStateException.class,()->tx(a->{a.putLocal(f.local());a.putRequest(request);throw new IllegalStateException("injected");}));assertNull(tx(a->a.getLocal(f.binding)));assertNull(tx(a->a.getRequest((String)request.request().get("requestId"))));}
    @Test void readyAssetForeignKeyAndScopeStayConsistent(){var f=new Fixture();f.ready();var request=f.repo.requests.values().iterator().next();var asset=f.repo.assets.values().iterator().next();tx(a->{a.putAsset(asset);a.putRequest(request);return null;});assertEquals(asset,tx(a->a.getAsset((String)asset.asset().get("assetId"))));assertEquals(request,tx(a->a.getRequest((String)request.request().get("requestId"))));assertThrows(IllegalStateException.class,()->tx("evidence.read","other",a->a.getAsset((String)asset.asset().get("assetId"))));assertThrows(IllegalStateException.class,()->tx("evidence.read","student",a->{a.putLocal(f.local());return null;}));}
    @Test void relationalTamperingFailsClosedAndEscapedCapabilityStops(){var f=new Fixture();tx(a->{a.putLocal(f.local());return null;});jdbc.update("UPDATE rhv_evidence_local SET capture_id='other'");assertThrows(IllegalStateException.class,()->tx(a->a.getLocal(f.binding)));Transaction[] escaped=new Transaction[1];tx(a->{escaped[0]=a;return null;});assertThrows(IllegalStateException.class,()->escaped[0].getLocal(f.binding));}
    @Test void immutableClockConflictRollsBackAndNoNestedOrUnauthenticatedAccess(){var f=new Fixture();tx(a->{a.putLocal(f.local());return null;});assertThrows(IllegalStateException.class,()->tx(a->{a.putLocal(edit(f.local(),"localExpiresAt",at(BASE.plusMillis(DAYS+1))));return null;}));assertEquals(f.local(),tx(a->a.getLocal(f.binding)));assertThrows(IllegalStateException.class,()->repository.access(context("observation.write","student"),a->null));assertThrows(IllegalStateException.class,()->tx("study.write","student",a->null));}
}
