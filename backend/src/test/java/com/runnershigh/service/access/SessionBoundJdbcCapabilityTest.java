package com.runnershigh.service.access;

import com.runnershigh.service.auth.*;
import com.runnershigh.service.observations.MysqlCaptureStreamRepository;
import jakarta.servlet.http.HttpSession;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.*;
import static org.junit.jupiter.api.Assertions.*;

/** Genuine callback/transaction capability; authentication and SQL rows are explicit fixtures only. */
class SessionBoundJdbcCapabilityTest {
    static final Instant NOW=Instant.parse("2026-11-04T10:00:00Z");
    static Object zero(Class<?>t){if(!t.isPrimitive())return null;if(t==boolean.class)return false;if(t==long.class)return 0L;if(t==int.class)return 0;return null;}
    static class Harness {
        int opens;final List<boolean[]>connections=new ArrayList<>();
        final DataSource source=(DataSource)Proxy.newProxyInstance(DataSource.class.getClassLoader(),new Class<?>[]{DataSource.class},(o,m,a)->{
            if(m.getName().equals("getConnection")){opens++;var auto=new boolean[]{true};connections.add(auto);return Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(c,n,b)->switch(n.getName()){
                case "getAutoCommit"->auto[0];case "setAutoCommit"->{auto[0]=(boolean)b[0];yield null;}case "getTransactionIsolation"->Connection.TRANSACTION_READ_COMMITTED;case "isReadOnly","isClosed"->false;case "equals"->c==b[0];case "hashCode"->System.identityHashCode(c);default->zero(n.getReturnType());});}
            if(m.getName().equals("equals"))return o==a[0];if(m.getName().equals("hashCode"))return System.identityHashCode(o);return zero(m.getReturnType());
        });
        final JdbcTemplate jdbc=new JdbcTemplate(source){
            @Override public <T>T queryForObject(String sql,Class<T>type){assertTrue(sql.contains("current_revision"));return type.cast(1L);}
            @Override public <T> List<T> queryForList(String sql, Class<T> type, Object... args) {
                assertEquals("SELECT facility_id FROM rhv_facility WHERE facility_id=? FOR SHARE", sql);
                assertArrayEquals(new Object[]{"facility"}, args);
                return List.of(type.cast("facility"));
            }
            @Override public <T>List<T>query(String sql,RowMapper<T>mapper,Object...args){assertTrue(sql.contains("SPRING_SESSION"));var result=(ResultSet)Proxy.newProxyInstance(ResultSet.class.getClassLoader(),new Class<?>[]{ResultSet.class},(r,m,a)->switch(m.getName()){case "getString"->"account";case "getLong"->NOW.plusSeconds(3600).toEpochMilli();default->throw new AssertionError(m.getName());});try{return List.of(mapper.mapRow(result,0));}catch(SQLException e){throw new AssertionError(e);}}
        };
        final DataSourceTransactionManager manager=new DataSourceTransactionManager(source);
        final AuthPolicy policy=new AuthPolicy(Duration.ofHours(2),10,Duration.ofMinutes(1),100,1);
        final Clock clock=Clock.fixed(NOW,ZoneOffset.UTC);
        final AccessService access=new AccessService(jdbc,manager){@Override AccessDecision authorizeLocked(String account,String action,String facility,String student,Instant at){return AccessDecision.students(account,"directory-v1",facility,List.of(student));}};
        final AuthAccountRepository accounts=new AuthAccountRepository(jdbc){@Override public boolean isCurrent(AccountPrincipal p){return true;}};
        final DirectoryTransactions directory=new DirectoryTransactions(jdbc,access,accounts,policy,clock,manager);
        final SessionBoundTransactions transactions=new SessionBoundTransactions(directory,access,accounts,policy,jdbc,clock);
        final AccountPrincipal principal=new AccountPrincipal("account","login",1,NOW.minusSeconds(60));
        final HttpSession session=(HttpSession)Proxy.newProxyInstance(HttpSession.class.getClassLoader(),new Class<?>[]{HttpSession.class},(o,m,a)->m.getName().equals("getId")?"session-id":zero(m.getReturnType()));
        <T>T run(java.util.function.Function<SessionBoundTransactions.Context,T>f){return transactions.execute(principal,session,"observation.write","facility","student",f);}
    }
    @Test void genuineCapabilityMatchesDatasourceAndExpiresWithCallback(){var h=new Harness();var saved=new AtomicReference<SessionBoundTransactions.Context>();h.run(ctx->{saved.set(ctx);ctx.requireJdbc(h.jdbc);ctx.requireJdbc(new JdbcTemplate(h.source));ctx.beforeCommit(()->ctx.requireJdbc(h.jdbc));return true;});assertEquals(1,h.opens);assertThrows(IllegalStateException.class,()->saved.get().requireJdbc(h.jdbc));}
    @Test void secondSimultaneouslyLiveDatasourceDoesNotBorrowGrantOrReadStream(){var h=new Harness();var other=new Harness();h.run(ctx->{new TransactionTemplate(other.manager).execute(status->{assertNotNull(TransactionSynchronizationManager.getResource(other.source));assertThrows(IllegalStateException.class,()->ctx.requireJdbc(other.jdbc));assertThrows(IllegalStateException.class,()->new MysqlCaptureStreamRepository(other.jdbc).access(ctx,a->null));ctx.requireJdbc(h.jdbc);return null;});ctx.requireJdbc(h.jdbc);return null;});assertEquals(1,other.opens);}
    @Test void holderReplacementReadonlyAndAutocommitInvalidateExactCapability(){var h=new Harness();h.run(ctx->{var original=(ConnectionHolder)TransactionSynchronizationManager.unbindResource(h.source);var replacement=new ConnectionHolder(original.getConnection());replacement.setSynchronizedWithTransaction(true);TransactionSynchronizationManager.bindResource(h.source,replacement);try{assertThrows(IllegalStateException.class,()->ctx.requireJdbc(h.jdbc));}finally{TransactionSynchronizationManager.unbindResource(h.source);TransactionSynchronizationManager.bindResource(h.source,original);}TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);try{assertThrows(IllegalStateException.class,()->ctx.requireJdbc(h.jdbc));}finally{TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);}h.connections.getFirst()[0]=true;try{assertThrows(IllegalStateException.class,()->ctx.requireJdbc(h.jdbc));}finally{h.connections.getFirst()[0]=false;}ctx.requireJdbc(h.jdbc);return null;});}
    @Test void anotherThreadCannotUseEvenActiveContextOrRegisterValidators(){var h=new Harness();h.run(ctx->{var failures=new ArrayList<Throwable>();var thread=new Thread(()->{try{ctx.requireJdbc(h.jdbc);}catch(Throwable t){failures.add(t);}try{ctx.beforeCommit(()->{});}catch(Throwable t){failures.add(t);}});thread.start();try{thread.join(1000);}catch(InterruptedException e){throw new AssertionError(e);}assertFalse(thread.isAlive());assertEquals(2,failures.size());failures.forEach(t->assertInstanceOf(IllegalStateException.class,t));ctx.requireJdbc(h.jdbc);return null;});}
}
