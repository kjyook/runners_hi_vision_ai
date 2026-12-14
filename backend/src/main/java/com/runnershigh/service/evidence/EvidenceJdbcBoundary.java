package com.runnershigh.service.evidence;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** A live writable transaction capability, tied to one exact datasource/connection/thread. */
final class EvidenceJdbcBoundary implements AutoCloseable {
    private static final class Presence extends DataSourceTransactionManager {
        Presence(DataSource source){super(source);}
        boolean active(){return isExistingTransaction(doGetTransaction());}
    }
    private final JdbcTemplate jdbc;
    private final DataSource source;
    private final ConnectionHolder holder;
    private final Connection connection;
    private final Thread thread=Thread.currentThread();
    private boolean active=true;
    private static void require(boolean value){if(!value)throw new IllegalStateException("dependency_failure");}
    EvidenceJdbcBoundary(JdbcTemplate jdbc){
        this.jdbc=jdbc;source=jdbc.getDataSource();require(source!=null);
        require(TransactionSynchronizationManager.isActualTransactionActive()&&!TransactionSynchronizationManager.isCurrentTransactionReadOnly());
        Object resource=TransactionSynchronizationManager.getResource(source);require(resource instanceof ConnectionHolder);
        holder=(ConnectionHolder)resource;require(holder.isSynchronizedWithTransaction()&&new Presence(source).active());
        try{connection=holder.getConnection();require(connection!=null&&!connection.getAutoCommit());}
        catch(SQLException|IllegalStateException bad){throw new IllegalStateException("dependency_failure");}
    }
    void check(){
        require(active&&thread==Thread.currentThread()&&jdbc.getDataSource()==source);
        require(TransactionSynchronizationManager.isActualTransactionActive()&&!TransactionSynchronizationManager.isCurrentTransactionReadOnly());
        require(TransactionSynchronizationManager.getResource(source)==holder&&holder.isSynchronizedWithTransaction()&&new Presence(source).active());
        try{require(holder.getConnection()==connection&&!connection.getAutoCommit());}
        catch(SQLException|IllegalStateException bad){throw new IllegalStateException("dependency_failure");}
    }
    public void close(){active=false;}
}
