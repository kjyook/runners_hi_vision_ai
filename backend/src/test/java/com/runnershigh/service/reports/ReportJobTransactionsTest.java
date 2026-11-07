package com.runnershigh.service.reports;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Actual internal job transaction/registry over scripted JDBC proxies; no SQL engine or driver. */
class ReportJobTransactionsTest {
    @Test void jdbcCapabilityCannotBeBorrowedByAnotherDatasource(){
        var h=new Harness();var other=new Harness();var saved=new AtomicReference<ReportJobTransactions.Context>();
        h.run(ctx->{saved.set(ctx);ctx.requireJdbc(h.jdbc);ctx.requireJdbc(new JdbcTemplate(h.source));
            assertThrows(IllegalStateException.class,()->ctx.requireJdbc(other.jdbc));
            assertThrows(IllegalStateException.class,()->ctx.requireJdbc(null));return true;});
        assertThrows(IllegalStateException.class,()->saved.get().requireJdbc(h.jdbc));assertTrue(other.states.isEmpty());
    }
    static final Instant NOW=Instant.parse("2026-11-03T13:00:00.000Z");
    static class MutableClock extends Clock {Instant current=NOW;public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}public Instant instant(){return current;}}
    static class ConnectionState {boolean auto=true,closed,readOnly;int isolation=Connection.TRANSACTION_READ_COMMITTED,commits,rollbacks;}
    static Object zero(Class<?> type){if(!type.isPrimitive())return null;if(type==boolean.class)return false;if(type==int.class)return 0;if(type==long.class)return 0L;return null;}
    static class Harness {
        final MutableClock clock=new MutableClock();final List<ConnectionState> states=new ArrayList<>();boolean active=true;final AtomicReference<ReportJobRegistry> registry=new AtomicReference<>();
        final DataSource source=(DataSource)Proxy.newProxyInstance(DataSource.class.getClassLoader(),new Class<?>[]{DataSource.class},(obj,method,args)->{
            if(method.getName().equals("getConnection")){var state=new ConnectionState();states.add(state);return Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(connection,m,a)->switch(m.getName()){
                case "getAutoCommit"->state.auto;case "setAutoCommit"->{state.auto=(boolean)a[0];yield null;}case "getTransactionIsolation"->state.isolation;case "setTransactionIsolation"->{state.isolation=(int)a[0];yield null;}
                case "isReadOnly"->state.readOnly;case "setReadOnly"->{state.readOnly=(boolean)a[0];yield null;}case "commit"->{state.commits++;yield null;}case "rollback"->{state.rollbacks++;yield null;}case "close"->{state.closed=true;yield null;}case "isClosed"->state.closed;case "equals"->connection==a[0];case "hashCode"->System.identityHashCode(connection);case "toString"->"scripted_connection";default->zero(m.getReturnType());});}
            if(method.getName().equals("equals"))return obj==args[0];if(method.getName().equals("hashCode"))return System.identityHashCode(obj);return zero(method.getReturnType());
        });
        final JdbcTemplate jdbc=new JdbcTemplate(source){
            @Override public List<Map<String,Object>> queryForList(String sql){return rows(sql);}
            @Override public List<Map<String,Object>> queryForList(String sql,Object...args){return rows(sql);}
            List<Map<String,Object>> rows(String sql){assertTrue(TransactionSynchronizationManager.isActualTransactionActive());assertFalse(TransactionSynchronizationManager.isCurrentTransactionReadOnly());if(sql.contains("rhv_directory_version"))return List.of(map("singleton",1,"revision",1));if(sql.contains("rhv_facility"))return List.of(map("facility_id","facility-a","status",active?"active":"disabled"));throw new AssertionError("unexpected_scripted_statement");}
        };
        final ReportJobTransactions jobs;
        Harness(){registry.set(new ReportJobRegistry("jobs-v1",List.of(descriptor())));jobs=new ReportJobTransactions(jdbc,new DataSourceTransactionManager(source),clock,registry::get);}
        Map<String,Object> descriptor(){return map("jobId","job-a","facilityId","facility-a","serviceDate","2026-11-03","policyHash","a".repeat(64),"validFrom",NOW.minusSeconds(3600).toString().replace("Z",".000Z"),"validUntil","2026-11-03T14:00:00.000Z");}
        <T>T run(java.util.function.Function<ReportJobTransactions.Context,T> operation){return jobs.execute("facility-a","2026-11-03",operation);}
    }
    @Test void configuredJobUsesActualWritableBoundaryAndCapabilityExpiresAfterCallback(){var h=new Harness();var saved=new AtomicReference<ReportJobTransactions.Context>();var checked=new AtomicInteger();assertEquals("done",h.run(ctx->{saved.set(ctx);assertEquals("facility-a",ctx.facilityId());assertEquals("2026-11-03",ctx.serviceDate());assertEquals("job-a",ctx.jobId());assertEquals("jobs-v1",ctx.registryVersion());assertEquals("a".repeat(64),ctx.policyHash());assertEquals("2026-11-03T13:00:00.000Z",ctx.now());ctx.beforeCommit(checked::incrementAndGet);return "done";}));assertEquals(1,checked.get());assertEquals(1,h.states.getFirst().commits);assertThrows(IllegalStateException.class,()->saved.get().now());assertFalse(TransactionSynchronizationManager.isActualTransactionActive());}
    @Test void registryRevocationOrChangedVersionBeforeCommitRollsBack(){for(boolean revoked:new boolean[]{true,false}){var h=new Harness();assertThrows(IllegalStateException.class,()->h.run(ctx->{h.registry.set(new ReportJobRegistry(revoked?"jobs-v2":"jobs-v2",revoked?List.of():List.of(h.descriptor())));return true;}));assertEquals(0,h.states.getFirst().commits);assertEquals(1,h.states.getFirst().rollbacks);}}
    @Test void facilityDisabledInsideCallbackCannotCommit(){var h=new Harness();assertThrows(IllegalStateException.class,()->h.run(ctx->{h.active=false;return true;}));assertEquals(1,h.states.getFirst().rollbacks);}
    @Test void jobDeadlineIsExclusiveAndBackwardsClockNeverCommits(){for(boolean expire:new boolean[]{true,false}){var h=new Harness();assertThrows(IllegalStateException.class,()->h.run(ctx->{h.clock.current=expire?NOW.plusSeconds(3600):NOW.minusMillis(1);ctx.now();return true;}));assertEquals(1,h.states.getFirst().rollbacks);}}
    @Test void validatorsCannotRegisterNewValidatorsDuringFinalChecks(){var h=new Harness();assertThrows(IllegalStateException.class,()->h.run(ctx->{ctx.beforeCommit(()->ctx.beforeCommit(()->{}));return true;}));assertEquals(1,h.states.getFirst().rollbacks);}
    @Test void nestedTransactionAndCrossThreadCapabilityAreRefused(){var h=new Harness();h.run(ctx->{assertThrows(IllegalStateException.class,()->h.run(other->true));var failure=new AtomicReference<Throwable>();var thread=new Thread(()->{try{ctx.now();}catch(Throwable error){failure.set(error);}});thread.start();try{thread.join();}catch(InterruptedException error){throw new AssertionError(error);}assertInstanceOf(IllegalStateException.class,failure.get());assertEquals("job-a",ctx.jobId());return true;});assertEquals(1,h.states.size());}
    @Test void holderReplacementAndReadonlyFlagsInvalidateCurrentCapability(){var h=new Harness();h.run(ctx->{Object original=TransactionSynchronizationManager.unbindResource(h.source);var replacement=new ConnectionHolder(((ConnectionHolder)original).getConnection());replacement.setSynchronizedWithTransaction(true);TransactionSynchronizationManager.bindResource(h.source,replacement);try{assertThrows(IllegalStateException.class,ctx::now);}finally{TransactionSynchronizationManager.unbindResource(h.source);TransactionSynchronizationManager.bindResource(h.source,original);}TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);try{assertThrows(IllegalStateException.class,ctx::now);}finally{TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);}return true;});}
    @Test void noDefaultJobOrPublicClaimCanMintRegistryAuthority(){var h=new Harness();h.registry.set(new ReportJobRegistry("empty",List.of()));assertThrows(IllegalStateException.class,()->h.run(ctx->true));var forged=new LinkedHashMap<>(h.descriptor());forged.put("role","facility_admin");assertThrows(IllegalArgumentException.class,()->new ReportJobRegistry("jobs",List.of(forged)));assertThrows(IllegalArgumentException.class,()->new ReportJobRegistry("jobs",List.of(h.descriptor(),h.descriptor())));}
    @Test void registryConfigurationIsDetachedAndUnrelatedScopeIsUnavailable(){var h=new Harness();var raw=new LinkedHashMap<>(h.descriptor());var registry=new ReportJobRegistry("jobs",List.of(raw));raw.put("policyHash","b".repeat(64));assertEquals("a".repeat(64),registry.select("facility-a","2026-11-03","2026-11-03T13:00:00.000Z").get("policyHash"));assertNull(registry.select("facility-b","2026-11-03","2026-11-03T13:00:00.000Z"));assertNull(registry.select("facility-a","2026-11-03","2026-11-03T14:00:00.000Z"));}
}
