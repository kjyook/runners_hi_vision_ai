package com.runnershigh.service.observations;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationJdbcBoundaryTest.*;

/** No physical JDBC or authentication: these tests exercise only the repository boundary. */
class CaptureClockRepositoryBoundaryTest {
    @BeforeEach void before(){clean();}
    @AfterEach void after(){clean();}
    @Test void missingOrOtherDatasourceTransactionCannotOpenPhysicalConnection(){
        var source=new Source();var other=new Source();var jdbc=new JdbcTemplate(source);
        var repository=new MysqlCaptureClockRepository(jdbc,new MysqlCaptureStreamRepository(jdbc));
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->null));
        TransactionSynchronizationManager.setActualTransactionActive(true);bind(other,true,true,false);
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->null));
        assertEquals(0,source.attempts+other.attempts);
    }
    @Test void wrongActionAndEscapedMethodsCannotQuery(){
        var source=new Source();var jdbc=new JdbcTemplate(source);TransactionSynchronizationManager.setActualTransactionActive(true);bind(source,true,true,false);
        var repository=new MysqlCaptureClockRepository(jdbc,new MysqlCaptureStreamRepository(jdbc));
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"study.write"),a->null));
        var escaped=repository.access(context(jdbc,"observation.write"),a->{assertEquals("account",a.accountId());assertEquals("b".repeat(64),a.authSessionKeyHash());assertEquals("2026-11-04T03:00:00.000Z",a.now());return a;});
        assertThrows(IllegalStateException.class,escaped::now);
        assertThrows(IllegalStateException.class,()->escaped.byProbeRequest("request"));
        assertThrows(IllegalStateException.class,()->escaped.byChallenge("challenge"));
        assertThrows(IllegalStateException.class,()->escaped.byCommitRequest("request"));
        assertThrows(IllegalStateException.class,()->escaped.receiptForChallenge("challenge"));
        assertThrows(IllegalStateException.class,()->escaped.bySyncId("profile"));
        assertEquals(0,source.attempts);
    }
    @Test void replacedConnectionAndCrossThreadInvalidateLiveAccess() throws Exception {
        var source=new Source();var jdbc=new JdbcTemplate(source);TransactionSynchronizationManager.setActualTransactionActive(true);var holder=bind(source,true,true,false);
        var repository=new MysqlCaptureClockRepository(jdbc,new MysqlCaptureStreamRepository(jdbc));
        repository.access(context(jdbc,"observation.write"),a->{var failure=new AtomicReference<Throwable>();var thread=new Thread(()->{try{a.now();}catch(Throwable bad){failure.set(bad);}});thread.start();try{thread.join(1000);}catch(InterruptedException interrupted){throw new AssertionError(interrupted);}assertFalse(thread.isAlive());assertInstanceOf(IllegalStateException.class,failure.get());return null;});
        assertThrows(IllegalStateException.class,()->repository.access(context(jdbc,"observation.write"),a->{holder.replace(connection(false));return a.now();}));
        assertEquals(0,source.attempts);
    }
}
