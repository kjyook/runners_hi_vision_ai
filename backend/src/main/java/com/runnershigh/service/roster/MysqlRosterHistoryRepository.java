package com.runnershigh.service.roster;

import com.runnershigh.service.reports.ReportJobTransactions;
import com.runnershigh.service.shared.ServiceTime;
import java.sql.*;
import java.time.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.roster.RosterHistoryRecords.*;

/** Same-transaction directory journal and job read adapter. No Bean, default job or cache TTL.
 * A missing revision after the first genuine anchor fails closed; history is never repaired by backdating. */
public final class MysqlRosterHistoryRepository {
    private final JdbcTemplate jdbc;
    public MysqlRosterHistoryRepository(JdbcTemplate jdbc){this.jdbc=Objects.requireNonNull(jdbc);}
    private static final class Presence extends DataSourceTransactionManager {Presence(DataSource s){super(s);}boolean active(){return isExistingTransaction(doGetTransaction());}}
    private final class Bound implements AutoCloseable {
        final DataSource source;final ConnectionHolder holder;final Connection connection;final Thread thread=Thread.currentThread();boolean active=true;
        Bound(){source=jdbc.getDataSource();require(source!=null&&TransactionSynchronizationManager.isActualTransactionActive()&&!TransactionSynchronizationManager.isCurrentTransactionReadOnly());Object resource=TransactionSynchronizationManager.getResource(source);require(resource instanceof ConnectionHolder);holder=(ConnectionHolder)resource;require(holder.isSynchronizedWithTransaction()&&new Presence(source).active());try{connection=holder.getConnection();require(connection!=null&&!connection.getAutoCommit());}catch(SQLException bad){throw new IllegalStateException("roster_history_unavailable");}}
        void check(){require(active&&thread==Thread.currentThread()&&jdbc.getDataSource()==source&&TransactionSynchronizationManager.isActualTransactionActive()&&!TransactionSynchronizationManager.isCurrentTransactionReadOnly()&&TransactionSynchronizationManager.getResource(source)==holder&&holder.isSynchronizedWithTransaction()&&new Presence(source).active());try{require(holder.getConnection()==connection&&!connection.getAutoCommit());}catch(SQLException bad){throw new IllegalStateException("roster_history_unavailable");}}
        public void close(){active=false;}
    }
    private List<Map<String,Object>> rows(Bound b,String sql,Object...args){b.check();var rows=jdbc.queryForList(sql+" FOR UPDATE",args);b.check();return rows;}
    private long revision(Bound b){var rows=rows(b,"SELECT 1 AS singleton,current_revision AS revision FROM rhv_report_roster_history WHERE directory_revision=0");require(rows.size()==1&&number(rows.getFirst().get("singleton"))==1);long revision=number(rows.getFirst().get("revision"));require(revision>=1);return revision;}
    private static String stamp(Object raw){Instant at;if(raw instanceof Timestamp t)at=t.toInstant();else if(raw instanceof LocalDateTime d)at=d.toInstant(ZoneOffset.UTC);else throw new IllegalStateException("roster_history_unavailable");String result=ServiceTime.format(at);require(instant(result));return result;}
    private static String at(Instant value){String result=ServiceTime.format(Instant.ofEpochMilli(value.toEpochMilli()));require(instant(result));return result;}
    private static long epochValue(Object raw){require(raw instanceof Number);double n=((Number)raw).doubleValue();require(Double.isFinite(n)&&Math.floor(n)==n&&Math.abs(n)<=MAX);return ((Number)raw).longValue();}
    private static Map<String,Object> convert(Map<String,Object>row,String...columns){var out=new LinkedHashMap<String,Object>();for(int i=0;i<columns.length;i+=2){require(row.containsKey(columns[i]));Object v=row.get(columns[i]);if(columns[i].equals("valid_from")||columns[i].equals("valid_until"))v=v==null?null:stamp(v);out.put(columns[i+1],v);}return out;}
    private Map<String,Object> current(Bound b){
        var accounts=rows(b,"SELECT account_id,status FROM rhv_account ORDER BY account_id").stream().map(r->convert(r,"account_id","accountId","status","status")).toList();
        var facilities=rows(b,"SELECT facility_id,display_name,status FROM rhv_facility ORDER BY facility_id").stream().map(r->convert(r,"facility_id","facilityId","display_name","displayName","status","status")).toList();
        var students=rows(b,"SELECT student_id,facility_id,display_name,status FROM rhv_student ORDER BY student_id").stream().map(r->convert(r,"student_id","studentId","facility_id","facilityId","display_name","displayName","status","status")).toList();
        var memberships=rows(b,"SELECT membership_id,account_id,facility_id,role,student_id,valid_from,valid_until FROM rhv_access_grant WHERE grant_kind='membership' ORDER BY membership_id").stream().map(r->convert(r,"membership_id","membershipId","account_id","accountId","facility_id","facilityId","role","role","student_id","studentId","valid_from","validFrom","valid_until","validUntil")).toList();
        var assignments=rows(b,"SELECT assignment_id,account_id,facility_id,student_id,valid_from,valid_until FROM rhv_access_grant WHERE grant_kind='student_assignment' ORDER BY assignment_id").stream().map(r->convert(r,"assignment_id","assignmentId","account_id","teacherAccountId","facility_id","facilityId","student_id","studentId","valid_from","validFrom","valid_until","validUntil")).toList();
        return state(map("accounts",accounts,"facilities",facilities,"students",students,"memberships",memberships,"assignments",assignments));
    }
    private List<Map<String,Object>> history(Bound b,long expectedTail,String now){
        var entries=new ArrayList<Map<String,Object>>();Map<String,Object>previous=null;
        for(var row:rows(b,"SELECT * FROM rhv_report_roster_history WHERE directory_revision>0 ORDER BY directory_revision")){
            require(row.get("record_json") instanceof String);var entry=stored(json((String)row.get("record_json")));
            require(number(row.get("directory_revision"))==number(entry.get("revision"))&&epochValue(row.get("captured_at_ms"))==Instant.parse(text(entry,"capturedAt")).toEpochMilli()
                &&Objects.equals(row.get("content_hash"),entry.get("contentHash"))&&Objects.equals(row.get("chain_hash"),manifestHash(entry))
                &&Objects.equals(row.get("previous_hash"),entry.get("previousHash"))&&(entry.get("previousRevision")==null?row.get("previous_revision")==null:row.get("previous_revision")!=null&&number(row.get("previous_revision"))==number(entry.get("previousRevision"))));
            require(compare(entry.get("capturedAt"),now)<=0);
            if(previous==null)require(entry.get("previousRevision")==null&&entry.get("previousHash")==null);
            else require(number(entry.get("revision"))==number(previous.get("revision"))+1&&Objects.equals(entry.get("previousRevision"),previous.get("revision"))&&Objects.equals(entry.get("previousHash"),manifestHash(previous))&&compare(previous.get("capturedAt"),entry.get("capturedAt"))<=0);
            entries.add(entry);previous=entry;
        }
        if(previous!=null)require(number(previous.get("revision"))==expectedTail);return List.copyOf(entries);
    }
    private void append(Bound b,Map<String,Object>entry){
        b.check();int changed=jdbc.update("INSERT INTO rhv_report_roster_history (directory_revision,captured_at_ms,previous_revision,previous_hash,content_hash,chain_hash,record_json) VALUES (?,?,?,?,?,?,?)",entry.get("revision"),Instant.parse(text(entry,"capturedAt")).toEpochMilli(),entry.get("previousRevision"),entry.get("previousHash"),entry.get("contentHash"),manifestHash(entry),encode(entry));b.check();require(changed==1);
    }
    /** Authorized mutation boundary calls before changing any roster data. Empty-install/upgrade anchor is NOW. */
    public void beforeMutation(long expectedRevision,Instant now){try(var b=new Bound()){
        require(count(expectedRevision,1)&&revision(b)==expectedRevision);String captured=at(now);var entries=history(b,expectedRevision,captured);var state=current(b);
        if(entries.isEmpty())append(b,entry(expectedRevision,captured,null,state));else require(entries.getLast().get("state").equals(state));
    }}
    /** Called after the same transaction increments the directory revision, before returning/commit. */
    public void afterMutation(long expectedRevision,Instant now){try(var b=new Bound()){
        require(count(expectedRevision,2)&&revision(b)==expectedRevision);String captured=at(now);var entries=history(b,expectedRevision-1,captured);require(!entries.isEmpty());append(b,entry(expectedRevision,captured,entries.getLast(),current(b)));
    }}
    /** Explicit preparation hook only; does not backdate the first anchor or activate any scheduler. */
    public void anchorForJob(ReportJobTransactions.Context context){context.requireJdbc(jdbc);try(var b=new Bound()){beforeMutation(revision(b),Instant.parse(context.now()));}context.requireJdbc(jdbc);context.now();}
    /** Reads one immutable cutoff projection, while current job authority remains a separate live check. */
    public List<Map<String,Object>> readPagesForJob(ReportJobTransactions.Context context,String cutoff){
        Objects.requireNonNull(context);context.requireJdbc(jdbc);require(instant(cutoff)&&compare(cutoff,context.now())<=0);
        final List<Map<String,Object>> initial;Map<String,Object>selected=null;
        try(var b=new Bound()){
            initial=history(b,revision(b),context.now());if(!initial.isEmpty())require(initial.getLast().get("state").equals(current(b)));
            for(var entry:initial)if(compare(entry.get("capturedAt"),cutoff)<=0)selected=entry;
        }
        var result=pages(selected,context.facilityId(),cutoff,context.now());
        context.beforeCommit(()->{context.requireJdbc(jdbc);try(var b=new Bound()){var fresh=history(b,revision(b),context.now());require(initial.equals(fresh));if(!fresh.isEmpty())require(fresh.getLast().get("state").equals(current(b)));}});
        context.requireJdbc(jdbc);context.now();return result;
    }
}
