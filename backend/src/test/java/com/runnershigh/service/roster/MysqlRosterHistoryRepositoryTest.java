package com.runnershigh.service.roster;

import com.runnershigh.service.access.*;
import com.runnershigh.service.auth.*;
import com.runnershigh.service.reports.*;
import java.lang.reflect.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.roster.RosterHistoryRecordsTest.*;

/** Real job/directory transaction managers and repositories over scripted JDBC; no SQL engine/auth server. */
class MysqlRosterHistoryRepositoryTest {
    @Test void callbackClockAdvanceCannotBackdatePostMutationRoster(){
        var h=new Harness();h.directory().write(h.actor(),"roster.manage","facility",null,"directory-v1",ctx->{h.clock.now=BASE.plusSeconds(1800);h.changeName("later-change");return null;});
        assertEquals("학생",firstName(h.read(com.runnershigh.service.shared.ServiceTime.format(BASE.plusSeconds(900)))));
        assertEquals("later-change",firstName(h.read(com.runnershigh.service.shared.ServiceTime.format(BASE.plusSeconds(1800)))));
    }
    @Test void callbackBackwardsClockRollsBackBothRosterAndInitialAnchor(){
        var h=new Harness();assertThrows(IllegalStateException.class,()->h.directory().write(h.actor(),"roster.manage","facility",null,"directory-v1",ctx->{h.changeName("must rollback");h.clock.now=BASE.minusMillis(1);return null;}));
        assertEquals(1,h.store.revision);assertTrue(h.store.journal.isEmpty());assertEquals("학생",h.store.students.getFirst().get("display_name"));
    }
    @Test void bootstrapSamplesClockAfterWaitingAndAfterInsertInsteadOfReusingCommandTime(){
        var h=new Harness(true);var clock=new Clock(){int calls;public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId ignored){return this;}public Instant instant(){return BASE.plusSeconds(++calls==1?600:1800);}};
        h.tx(r->{try{var method=AuthAccountRepository.class.getDeclaredMethod("insertInitial",String.class,String.class,String.class,String.class,String.class,String.class,Instant.class,Clock.class);method.setAccessible(true);method.invoke(new AuthAccountRepository(h.jdbc),"admin","private-login","private-password-hash","facility","학습관","admin-member",BASE,clock);}catch(ReflectiveOperationException error){throw new AssertionError(error);}return null;});
        h.clock.now=BASE.plusSeconds(1800);assertEquals("unavailable",h.read(com.runnershigh.service.shared.ServiceTime.format(BASE.plusSeconds(900))).getFirst().get("status"));
        assertEquals("ready",h.read(com.runnershigh.service.shared.ServiceTime.format(BASE.plusSeconds(1800))).getFirst().get("status"));
    }
    /** JDBC rows may contain Timestamp and are deliberately not JSON-wire maps. */
    static Map<String,Object> map(Object...pairs){var result=new LinkedHashMap<String,Object>();for(int i=0;i<pairs.length;i+=2)result.put((String)pairs[i],pairs[i+1]);return result;}
    static final Instant BASE=Instant.parse(T);
    static class MutableClock extends Clock {Instant now=BASE;public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId z){return this;}public Instant instant(){return now;}}
    static Object zero(Class<?>t){if(!t.isPrimitive())return null;if(t==boolean.class)return false;if(t==int.class)return 0;if(t==long.class)return 0L;return null;}
    static class Store {
        long revision=1;List<Map<String,Object>>journal=new ArrayList<>();List<Map<String,Object>>accounts=new ArrayList<>(),facilities=new ArrayList<>(),students=new ArrayList<>(),memberships=new ArrayList<>(),assignments=new ArrayList<>();
        Store(boolean empty){if(!empty){accounts.add(map("account_id","teacher","status","active"));facilities.add(map("facility_id","facility","display_name","학습관","status","active"));students.add(map("student_id","student","facility_id","facility","display_name","학생","status","active"));memberships.add(map("membership_id","member","account_id","teacher","facility_id","facility","role","teacher","student_id",null,"valid_from",Timestamp.from(BASE),"valid_until",Timestamp.from(BASE.plusSeconds(3600))));assignments.add(map("assignment_id","assignment","account_id","teacher","facility_id","facility","student_id","student","valid_from",Timestamp.from(BASE),"valid_until",null));}}
        Store snapshot(){var out=new Store(true);out.revision=revision;out.journal=new ArrayList<>(journal);out.accounts=new ArrayList<>(accounts);out.facilities=new ArrayList<>(facilities);out.students=new ArrayList<>(students);out.memberships=new ArrayList<>(memberships);out.assignments=new ArrayList<>(assignments);return out;}
        void restore(Store out){revision=out.revision;journal=new ArrayList<>(out.journal);accounts=new ArrayList<>(out.accounts);facilities=new ArrayList<>(out.facilities);students=new ArrayList<>(out.students);memberships=new ArrayList<>(out.memberships);assignments=new ArrayList<>(out.assignments);}
    }
    static class Harness {
        Store store;final MutableClock clock=new MutableClock();int connections,commits,rollbacks;boolean failAppend;Runnable onHistory=()->{};Store saved;
        final DataSource source=(DataSource)Proxy.newProxyInstance(DataSource.class.getClassLoader(),new Class<?>[]{DataSource.class},(o,m,args)->{
            if(m.getName().equals("getConnection")){connections++;saved=store.snapshot();final boolean[]auto={true};final int[]isolation={Connection.TRANSACTION_READ_COMMITTED};return Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(c,method,a)->switch(method.getName()){
                case "getAutoCommit"->auto[0];case "setAutoCommit"->{auto[0]=(boolean)a[0];yield null;}case "getTransactionIsolation"->isolation[0];case "setTransactionIsolation"->{isolation[0]=(int)a[0];yield null;}case "isReadOnly","isClosed"->false;case "setReadOnly","close"->null;
                case "commit"->{commits++;yield null;}case "rollback"->{rollbacks++;store.restore(saved);yield null;}case "equals"->c==a[0];case "hashCode"->System.identityHashCode(c);default->zero(method.getReturnType());});}
            if(m.getName().equals("equals"))return o==args[0];if(m.getName().equals("hashCode"))return System.identityHashCode(o);return zero(m.getReturnType());
        });
        final JdbcTemplate jdbc=new JdbcTemplate(source){
            @Override public List<Map<String,Object>>queryForList(String sql){return queryForList(sql,new Object[0]);}
            @Override public List<Map<String,Object>>queryForList(String sql,Object...args){assertTrue(TransactionSynchronizationManager.isActualTransactionActive());assertFalse(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
                if(sql.startsWith("SELECT 1 AS singleton,current_revision AS revision FROM rhv_report_roster_history WHERE directory_revision=0"))return List.of(map("singleton",1L,"revision",store.revision));
                if(sql.startsWith("SELECT * FROM rhv_report_roster_history")){var out=List.copyOf(store.journal);onHistory.run();return out;}
                if(sql.startsWith("SELECT facility_id,status FROM rhv_facility WHERE"))return store.facilities.stream().filter(x->Objects.equals(x.get("facility_id"),args[0])).map(x->pick(x,"facility_id","status")).toList();
                if(sql.startsWith("SELECT account_id,status FROM rhv_account"))return List.copyOf(store.accounts);
                if(sql.startsWith("SELECT facility_id,display_name,status FROM rhv_facility"))return List.copyOf(store.facilities);
                if(sql.startsWith("SELECT student_id,facility_id,display_name,status FROM rhv_student"))return List.copyOf(store.students);
                if(sql.startsWith("SELECT membership_id,account_id,facility_id,role,student_id,valid_from,valid_until FROM rhv_access_grant WHERE grant_kind='membership'"))return List.copyOf(store.memberships);
                if(sql.startsWith("SELECT assignment_id,account_id,facility_id,student_id,valid_from,valid_until FROM rhv_access_grant WHERE grant_kind='student_assignment'"))return List.copyOf(store.assignments);
                throw new AssertionError("Unexpected scripted SQL "+sql);
            }
            @Override public <R>R queryForObject(String sql,Class<R>type){return queryForObject(sql,type,new Object[0]);}
            @SuppressWarnings("unchecked") @Override public <R>R queryForObject(String sql,Class<R>type,Object...args){if(sql.startsWith("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0"))return (R)Long.valueOf(store.revision);if(sql.equals("SELECT COUNT(*) FROM rhv_account"))return (R)Long.valueOf(store.accounts.size());if(sql.equals("SELECT COUNT(*) FROM rhv_facility"))return (R)Long.valueOf(store.facilities.size());throw new AssertionError(sql);}
            @Override public int update(String sql){return update(sql,new Object[0]);}
            @Override public int update(String sql,Object...args){
                if(sql.startsWith("INSERT INTO rhv_report_roster_history")){if(failAppend)throw new IllegalStateException("injected_journal_failure");store.journal.add(map("directory_revision",args[0],"captured_at_ms",args[1],"previous_revision",args[2],"previous_hash",args[3],"content_hash",args[4],"chain_hash",args[5],"record_json",args[6]));return 1;}
                if(sql.equals("UPDATE rhv_report_roster_history SET current_revision=current_revision+1 WHERE directory_revision=0")){store.revision++;return 1;}
                if(sql.startsWith("INSERT INTO rhv_account(")){store.accounts.add(map("account_id",args[0],"status","active"));return 1;}
                if(sql.startsWith("INSERT INTO rhv_facility(")){store.facilities.add(map("facility_id",args[0],"display_name",args[1],"status","active"));return 1;}
                if(sql.startsWith("INSERT INTO rhv_access_grant (grant_kind,membership_id,")){store.memberships.add(map("membership_id",args[0],"account_id",args[1],"facility_id",args[2],"role","facility_admin","student_id",null,"valid_from",args[3],"valid_until",null));return 1;}
                throw new AssertionError(sql);
            }
        };
        final DataSourceTransactionManager manager=new DataSourceTransactionManager(source);final MysqlRosterHistoryRepository repository=new MysqlRosterHistoryRepository(jdbc);final AtomicReference<ReportJobRegistry>registry=new AtomicReference<>();final ReportJobTransactions jobs;
        Harness(){this(false);}Harness(boolean empty){store=new Store(empty);registry.set(new ReportJobRegistry("jobs-v1",List.of(map("jobId","job","facilityId","facility","serviceDate","2026-11-04","policyHash","a".repeat(64),"validFrom","2026-11-04T00:00:00.000Z","validUntil","2026-11-05T00:00:00.000Z"))));jobs=new ReportJobTransactions(jdbc,manager,clock,registry::get);}
        <R>R tx(Function<MysqlRosterHistoryRepository,R>op){return new TransactionTemplate(manager).execute(status->op.apply(repository));}
        void anchor(){tx(r->{r.beforeMutation(store.revision,clock.instant());return null;});}
        <R>R job(Function<ReportJobTransactions.Context,R>op){return jobs.execute("facility","2026-11-04",op);}
        List<Map<String,Object>>read(String cutoff){return job(c->repository.readPagesForJob(c,cutoff));}
        void changeName(String value){store.students.set(0,edit(store.students.getFirst(),"display_name",value));}
        void mutate(String name){tx(r->{r.beforeMutation(store.revision,clock.instant());changeName(name);store.revision++;r.afterMutation(store.revision,clock.instant());return null;});}
        DirectoryTransactions directory(){return RosterHistoryDirectoryFixture.create(jdbc,manager,clock,()->store.revision);}
        AccountPrincipal actor(){return new AccountPrincipal("teacher","fixture",1,BASE.minusSeconds(1));}
    }
    static String firstName(List<Map<String,Object>>pages){return (String)object(((List<?>)pages.getFirst().get("items")).getFirst()).get("displayName");}
    @Test void readDoesNotInventOrBackdateInitialAnchor(){var h=new Harness();assertEquals("unavailable",h.read(T).getFirst().get("status"));assertTrue(h.store.journal.isEmpty());h.anchor();assertEquals("unavailable",h.read("2026-11-04T00:59:59.999Z").getFirst().get("status"));assertEquals("학생",firstName(h.read(T)));assertEquals(1,h.store.journal.size());}
    @Test void historicalNameAndTeacherIntervalsRemainImmutableAfterNewRevision(){var h=new Harness();h.anchor();h.clock.now=BASE.plusSeconds(1800);h.mutate("새 이름");assertEquals("학생",firstName(h.read(T)));assertEquals("새 이름",firstName(h.read("2026-11-04T01:30:00.000Z")));h.clock.now=BASE.plusSeconds(3600);assertEquals(List.of(),object(((List<?>)h.read(END).getFirst().get("items")).getFirst()).get("teacherAccountIds"));}
    @Test void actualDirectoryMutationHookKeepsJournalAndRollsBackCallbackFailure(){var h=new Harness();h.directory().write(h.actor(),"roster.manage","facility",null,"directory-v1",ctx->{h.changeName("연결됨");return null;});assertEquals(2,h.store.journal.size());assertEquals("연결됨",firstName(h.read(T)));assertThrows(IllegalStateException.class,()->h.directory().write(h.actor(),"roster.manage","facility",null,"directory-v2",ctx->{h.changeName("rollback");throw new IllegalStateException("injected");}));assertEquals(2,h.store.revision);assertEquals(2,h.store.journal.size());assertEquals("연결됨",firstName(h.read(T)));}
    @Test void actualDirectoryJournalFailureCannotCommitMutation(){var h=new Harness();h.anchor();h.failAppend=true;assertThrows(IllegalStateException.class,()->h.directory().write(h.actor(),"roster.manage","facility",null,"directory-v1",ctx->{h.changeName("must rollback");return null;}));assertEquals(1,h.store.revision);assertEquals("학생",h.store.students.getFirst().get("display_name"));assertEquals(1,h.store.journal.size());assertEquals(1,h.rollbacks);}
    @Test void bootstrapAlsoAnchorsAndRecordsWithoutCredentials(){var h=new Harness(true);h.tx(r->{try{var method=AuthAccountRepository.class.getDeclaredMethod("insertInitial",String.class,String.class,String.class,String.class,String.class,String.class,Instant.class,Clock.class);method.setAccessible(true);method.invoke(new AuthAccountRepository(h.jdbc),"admin","private-login","private-password-hash","facility","학습관","admin-member",BASE,h.clock);}catch(ReflectiveOperationException error){throw new AssertionError(error);}return null;});assertEquals(2,h.store.revision);assertEquals(2,h.store.journal.size());String stored=h.store.journal.toString();assertFalse(stored.contains("private-login"));assertFalse(stored.contains("private-password"));assertEquals("ready",h.read(T).getFirst().get("status"));}
    @Test void sameMillisecondChoosesLastRevisionAndCredentialOnlyChangeKeepsContentVersion(){var h=new Harness();h.anchor();var first=h.read(T);h.directory().selfCredentialChange(h.actor(),ctx->null);var credential=h.read(T);assertEquals(first.getFirst().get("rosterVersion"),credential.getFirst().get("rosterVersion"));assertNotEquals(first.getFirst().get("snapshotId"),credential.getFirst().get("snapshotId"));h.mutate("동일밀리초최종");assertEquals("동일밀리초최종",firstName(h.read(T)));}
    @Test void gapsAndUntrackedCurrentChangesCannotSelectOldStaleSnapshot(){for(boolean gap:new boolean[]{true,false}){var h=new Harness();h.anchor();if(gap)h.store.revision++;else h.changeName("unjournaled");assertThrows(IllegalStateException.class,()->h.read(T));assertThrows(IllegalStateException.class,()->h.tx(r->{r.beforeMutation(h.store.revision,h.clock.instant());return null;}));}}
    @Test void removedMiddleRowAndHashOrJsonDivergenceFailClosed(){for(int mode=0;mode<3;mode++){var h=new Harness();h.anchor();h.clock.now=BASE.plusMillis(1);h.mutate("second");h.clock.now=BASE.plusMillis(2);h.mutate("third");if(mode==0)h.store.journal.remove(1);if(mode==1)h.store.journal.set(0,edit(h.store.journal.getFirst(),"chain_hash","b".repeat(64)));if(mode==2)h.store.journal.set(2,edit(h.store.journal.getLast(),"directory_revision",99L));assertThrows(IllegalStateException.class,()->h.read(T));}}
    @Test void otherDatasourceAndExpiredContextNeverAcquireNewConnection(){var h=new Harness();var other=new Harness();h.anchor();var saved=new AtomicReference<ReportJobTransactions.Context>();h.job(ctx->{saved.set(ctx);assertThrows(IllegalStateException.class,()->other.repository.readPagesForJob(ctx,T));return null;});assertEquals(0,other.connections);assertThrows(IllegalStateException.class,()->h.repository.readPagesForJob(saved.get(),T));assertThrows(IllegalStateException.class,()->h.repository.beforeMutation(1,BASE));}
    @Test void finalValidatorRejectsSameTransactionTamperingAndRegistryRevocation(){for(boolean roster:new boolean[]{true,false}){var h=new Harness();h.anchor();assertThrows(IllegalStateException.class,()->h.job(ctx->{var result=h.repository.readPagesForJob(ctx,T);if(roster)h.changeName("tampered");else h.registry.set(new ReportJobRegistry("revoked",List.of()));return result;}));assertEquals("학생",h.store.students.getFirst().get("display_name"));}}
    @Test void futureCutoffAndBackwardsClockDoNotProduceOrAppendHistory(){var h=new Harness();h.anchor();assertThrows(IllegalStateException.class,()->h.read(END));h.clock.now=BASE.minusMillis(1);assertThrows(IllegalStateException.class,()->h.tx(r->{r.beforeMutation(h.store.revision,h.clock.instant());return null;}));assertEquals(1,h.store.journal.size());}
}
