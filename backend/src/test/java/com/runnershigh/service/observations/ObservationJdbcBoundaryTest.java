package com.runnershigh.service.observations;

import com.runnershigh.service.access.*;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;

/** Pure guard fixture only. No physical JDBC connection, SQL, authentication or transaction is created. */
class ObservationJdbcBoundaryTest {
    static final class Source extends AbstractDataSource {
        int attempts;
        @Override public Connection getConnection() throws SQLException{attempts++;throw new SQLException("physical_connection_forbidden");}
        @Override public Connection getConnection(String user,String password) throws SQLException{return getConnection();}
    }
    static final class Holder extends ConnectionHolder {
        Holder(Connection connection,boolean active){super(connection,active);}
        void replace(Connection connection){setConnection(connection);}
    }
    static Connection connection(boolean autoCommit){return (Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)->switch(method.getName()){
        case "getAutoCommit"->autoCommit;case "toString"->"fixture_connection";case "hashCode"->System.identityHashCode(proxy);case "equals"->proxy==args[0];default->throw new AssertionError("Unexpected JDBC method "+method.getName());});}
    static Holder bind(DataSource source,boolean ownActive,boolean synchronizedHolder,boolean autoCommit){
        var holder=new Holder(connection(autoCommit),ownActive);holder.setSynchronizedWithTransaction(synchronizedHolder);TransactionSynchronizationManager.bindResource(source,holder);return holder;
    }
    @BeforeEach void before(){clean();}
    @AfterEach void after(){clean();}
    static void clean(){for(Object key:new ArrayList<>(TransactionSynchronizationManager.getResourceMap().keySet()))TransactionSynchronizationManager.unbindResource(key);TransactionSynchronizationManager.clear();}
    @Test void missingOwnDatasourceAndUnrelatedTransactionNeverOpenAConnection(){
        var own=new Source();var other=new Source();var jdbc=new JdbcTemplate(own);
        assertThrows(IllegalStateException.class,()->ObservationJdbcBoundary.capture(jdbc));
        TransactionSynchronizationManager.setActualTransactionActive(true);bind(other,true,true,false);
        assertThrows(IllegalStateException.class,()->ObservationJdbcBoundary.capture(jdbc));
        TransactionSynchronizationManager.bindResource(own,new Object());assertThrows(IllegalStateException.class,()->ObservationJdbcBoundary.capture(jdbc));
        assertEquals(0,own.attempts+other.attempts);
    }
    @Test void synchronizedButInactiveHolderIsNotAnOwnTransaction(){
        var source=new Source();TransactionSynchronizationManager.setActualTransactionActive(true);bind(source,false,true,false);
        assertThrows(IllegalStateException.class,()->ObservationJdbcBoundary.capture(new JdbcTemplate(source)));assertEquals(0,source.attempts);
    }
    @Test void readOnlyUnsynchronizedOrAutocommitConnectionsAreRejected(){
        for(boolean[] fixture:new boolean[][]{{false,false},{true,true}}){clean();var source=new Source();TransactionSynchronizationManager.setActualTransactionActive(true);bind(source,true,fixture[0],fixture[1]);assertThrows(IllegalStateException.class,()->ObservationJdbcBoundary.capture(new JdbcTemplate(source)));assertEquals(0,source.attempts);}
        clean();var source=new Source();TransactionSynchronizationManager.setActualTransactionActive(true);TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);bind(source,true,true,false);assertThrows(IllegalStateException.class,()->ObservationJdbcBoundary.capture(new JdbcTemplate(source)));
    }
    @Test void holderConnectionAndCallbackLifetimeRemainPinned(){
        var source=new Source();TransactionSynchronizationManager.setActualTransactionActive(true);var holder=bind(source,true,true,false);var jdbc=new JdbcTemplate(source);
        var bound=ObservationJdbcBoundary.capture(jdbc);bound.check();holder.replace(connection(false));assertThrows(IllegalStateException.class,bound::check);bound.close();
        var current=ObservationJdbcBoundary.capture(jdbc);TransactionSynchronizationManager.unbindResource(source);bind(source,true,true,false);assertThrows(IllegalStateException.class,current::check);current.close();
        var finished=ObservationJdbcBoundary.capture(jdbc);finished.close();assertThrows(IllegalStateException.class,finished::check);assertEquals(0,source.attempts);
    }
    @Test void differentThreadCannotUseCapturedBoundary() throws Exception {
        var source=new Source();TransactionSynchronizationManager.setActualTransactionActive(true);bind(source,true,true,false);var bound=ObservationJdbcBoundary.capture(new JdbcTemplate(source));var failure=new AtomicReference<Throwable>();
        var thread=new Thread(()->{try{bound.check();}catch(Throwable bad){failure.set(bad);}});thread.start();thread.join(1000);assertFalse(thread.isAlive());assertInstanceOf(IllegalStateException.class,failure.get());bound.close();assertEquals(0,source.attempts);
    }
    static SessionBoundTransactions.Context context(JdbcTemplate jdbc,String action){
        try{
            String now="2026-11-04T03:00:00.000Z";var allowed=(AccessDecision.Allowed)AccessDecision.students("account","directory-v1","facility",List.of("student"));
            var authority=new SessionBoundTransactions(null,null,null,null,jdbc,Clock.fixed(Instant.parse(now),ZoneOffset.UTC));var type=Class.forName("com.runnershigh.service.access.SessionBoundTransactions$Validation");var validator=type.getDeclaredConstructors()[0];validator.setAccessible(true);Object checked=validator.newInstance(Instant.parse(now).plusSeconds(600),allowed);
            var creator=SessionBoundTransactions.Context.class.getDeclaredConstructors()[0];creator.setAccessible(true);return (SessionBoundTransactions.Context)creator.newInstance(authority,new DirectoryTransactions.Context(1,Instant.parse(now),allowed),"b".repeat(64),action,checked);
        }catch(ReflectiveOperationException bad){throw new IllegalStateException(bad);}
    }
    @Test void repositoryActionAndEscapedAccessFailWithoutAnyQuery(){
        var source=new Source();var jdbc=new JdbcTemplate(source);TransactionSynchronizationManager.setActualTransactionActive(true);bind(source,true,true,false);var repository=new MysqlCaptureStreamRepository(jdbc);
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"study.write"),a->null));
        var escaped=repository.access(context(jdbc,"observation.write"),a->{assertEquals("account",a.accountId());assertEquals("2026-11-04T03:00:00.000Z",a.now());return a;});
        assertThrows(IllegalStateException.class,escaped::accountId);assertThrows(IllegalStateException.class,()->escaped.byId("stream"));assertEquals(0,source.attempts);
    }
}
