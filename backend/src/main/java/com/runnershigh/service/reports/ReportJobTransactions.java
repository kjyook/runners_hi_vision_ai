package com.runnershigh.service.reports;

import java.time.Clock;
import java.time.Instant;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.runnershigh.service.shared.ServiceTime;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Privileged internal job boundary. Server configuration grants an exact facility/day/policy/time,
 * never a public jobId. All writes and before-commit checks share one outer writable transaction. */
public final class ReportJobTransactions {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Supplier<ReportJobRegistry> currentRegistry;
    private final TransactionTemplate transaction;
    public ReportJobTransactions(JdbcTemplate jdbc,PlatformTransactionManager manager,Clock clock,Supplier<ReportJobRegistry> currentRegistry){
        this.jdbc=Objects.requireNonNull(jdbc);this.clock=Objects.requireNonNull(clock);this.currentRegistry=Objects.requireNonNull(currentRegistry);transaction=new TransactionTemplate(Objects.requireNonNull(manager));transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }
    private static void require(boolean value){if(!value)throw new IllegalStateException("report_job_unavailable");}
    private String now(){String at=ServiceTime.format(clock.instant());require(instant(at));return at;}
    private record Grant(String version,Map<String,Object> entry){}
    private Grant grant(String facility,String date){var registry=Objects.requireNonNull(currentRegistry.get());String at=now();var selected=registry.select(facility,date,at);require(selected!=null);return new Grant(registry.version(),selected);}
    private void activeFacility(String facility,boolean shared){var rows=jdbc.queryForList("SELECT facility_id,status FROM rhv_facility WHERE facility_id=? "+(shared?"FOR SHARE":"FOR UPDATE"),facility);require(rows.size()==1&&Objects.equals(rows.getFirst().get("facility_id"),facility)&&Objects.equals(rows.getFirst().get("status"),"active"));}
    public <T>T execute(String facilityId,String serviceDate,Function<Context,T> operation){
        return execute(facilityId,serviceDate,false,false,operation);
    }
    /** Short student/job phases share identity locks; directory/facility mutations retain their exclusive barrier. */
    public <T>T executeBounded(String facilityId,String serviceDate,Function<Context,T> operation){
        return execute(facilityId,serviceDate,true,true,operation);
    }
    /** Serialize the facility snapshot while other facilities may publish under the same directory revision. */
    public <T>T executeFacility(String facilityId,String serviceDate,Function<Context,T> operation){
        return execute(facilityId,serviceDate,true,false,operation);
    }
    private <T>T execute(String facilityId,String serviceDate,boolean sharedDirectory,boolean sharedFacility,Function<Context,T> operation){
        require(id(facilityId)&&serviceDate!=null&&serviceDate.matches("\\d{4}-\\d{2}-\\d{2}")&&instant(serviceDate+"T00:00:00.000Z"));Objects.requireNonNull(operation);
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("report_job_requires_outermost_transaction");
        return transaction.execute(status->{
            var rows=jdbc.queryForList("SELECT 1 AS singleton,current_revision AS revision FROM rhv_report_roster_history WHERE directory_revision=0 "+(sharedDirectory?"FOR SHARE":"FOR UPDATE"));require(rows.size()==1&&count(rows.getFirst().get("singleton"),1)&&countValue(rows.getFirst().get("singleton"))==1&&count(rows.getFirst().get("revision"),1));
            activeFacility(facilityId,sharedFacility);Grant initial=grant(facilityId,serviceDate);var context=new Context(initial,now());
            try{T result=operation.apply(context);context.accepting=false;for(Runnable validator:List.copyOf(context.validators))validator.run();context.alive();activeFacility(facilityId,sharedFacility);Grant last=grant(facilityId,serviceDate);require(initial.equals(last)&&compare(now(),context.startedAt)>=0);return result;}
            finally{context.active=false;}
        });
    }
    /** A non-DTO capability. It cannot be constructed by request JSON or retained after callback. */
    public final class Context {
        private final Grant grant;
        private final String startedAt;
        private final Thread thread=Thread.currentThread();
        private final DataSource source;
        private final ConnectionHolder holder;
        private final Connection connection;
        private final List<Runnable> validators=new ArrayList<>();
        private boolean active=true,accepting=true;
        private Context(Grant grant,String startedAt){
            this.grant=grant;this.startedAt=startedAt;source=jdbc.getDataSource();require(source!=null);Object resource=TransactionSynchronizationManager.getResource(source);require(resource instanceof ConnectionHolder);holder=(ConnectionHolder)resource;
            try{connection=holder.getConnection();require(connection!=null&&!connection.getAutoCommit());}catch(SQLException invalid){throw new IllegalStateException("report_job_unavailable");}alive();
        }
        private void alive(){
            require(active&&thread==Thread.currentThread()&&jdbc.getDataSource()==source&&TransactionSynchronizationManager.isActualTransactionActive()&&!TransactionSynchronizationManager.isCurrentTransactionReadOnly()&&TransactionSynchronizationManager.getResource(source)==holder&&holder.isSynchronizedWithTransaction());
            try{require(holder.getConnection()==connection&&!connection.getAutoCommit());}catch(SQLException invalid){throw new IllegalStateException("report_job_unavailable");}
        }
        public String facilityId(){alive();return (String)grant.entry.get("facilityId");}
        public String serviceDate(){alive();return (String)grant.entry.get("serviceDate");}
        public String jobId(){alive();return (String)grant.entry.get("jobId");}
        public String policyHash(){alive();return (String)grant.entry.get("policyHash");}
        public String registryVersion(){alive();return grant.version;}
        /** Proves this capability belongs to the adapter's exact datasource, not another live transaction. */
        public void requireJdbc(JdbcTemplate candidate){alive();require(candidate!=null&&candidate.getDataSource()==source);alive();}
        public String now(){alive();String at=ReportJobTransactions.this.now();require(compare(at,startedAt)>=0&&compare(grant.entry.get("validFrom"),at)<=0&&compare(at,grant.entry.get("validUntil"))<0);return at;}
        public void beforeCommit(Runnable validator){alive();require(accepting);validators.add(Objects.requireNonNull(validator));}
        @Override public String toString(){return "ReportJobContext[private]";}
    }
}
