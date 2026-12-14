package com.runnershigh.service.observations;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Checks an already active JDBC transaction; never starts, registers or commits one. */
final class ObservationJdbcBoundary {
    private ObservationJdbcBoundary() {}
    private static final class Presence extends DataSourceTransactionManager {
        Presence(DataSource source){super(source);}
        boolean active(){return isExistingTransaction(doGetTransaction());}
    }
    private static IllegalStateException failure(){return new IllegalStateException("dependency_failure");}
    private static void require(boolean condition){if(!condition)throw failure();}
    static Bound capture(JdbcTemplate jdbc){return new Bound(jdbc);}
    static final class Bound implements AutoCloseable {
        private final JdbcTemplate jdbc;
        private final DataSource source;
        private final ConnectionHolder holder;
        private final Connection connection;
        private final Thread thread=Thread.currentThread();
        private boolean active=true;
        private Bound(JdbcTemplate jdbc) {
            this.jdbc=jdbc;source=jdbc.getDataSource();require(source!=null);
            require(TransactionSynchronizationManager.isActualTransactionActive()&&!TransactionSynchronizationManager.isCurrentTransactionReadOnly());
            Object resource=TransactionSynchronizationManager.getResource(source);require(resource instanceof ConnectionHolder);
            holder=(ConnectionHolder)resource;require(holder.isSynchronizedWithTransaction()&&new Presence(source).active());
            try {connection=holder.getConnection();require(connection!=null&&!connection.getAutoCommit());}
            catch(SQLException|IllegalStateException bad){throw failure();}
        }
        void check() {
            require(active&&thread==Thread.currentThread()&&jdbc.getDataSource()==source);
            require(TransactionSynchronizationManager.isActualTransactionActive()&&!TransactionSynchronizationManager.isCurrentTransactionReadOnly());
            require(TransactionSynchronizationManager.getResource(source)==holder&&holder.isSynchronizedWithTransaction()&&new Presence(source).active());
            try {require(holder.getConnection()==connection&&!connection.getAutoCommit());}
            catch(SQLException|IllegalStateException bad){throw failure();}
        }
        @Override public void close(){active=false;}
    }
}
