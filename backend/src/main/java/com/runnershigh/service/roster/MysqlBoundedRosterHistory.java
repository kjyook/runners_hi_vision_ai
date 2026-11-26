package com.runnershigh.service.roster;

import com.runnershigh.service.reports.ReportJobTransactions;
import com.runnershigh.service.reports.bounded.BoundedReportPorts.RosterPage;
import com.runnershigh.service.shared.ServiceTime;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Legacy journal compatibility, bounded by explicit rows/bytes. Only one historical body at a time
 * is validated; no historical-entry list or facility report bundle is retained. */
public final class MysqlBoundedRosterHistory {
    public record Limits(int historyRows,int entryBytes,long totalBytes,int directoryRows){
        public Limits {if(historyRows<1||historyRows==Integer.MAX_VALUE||entryBytes<1||totalBytes<entryBytes||totalBytes>MAX||directoryRows<1||directoryRows==Integer.MAX_VALUE)throw new IllegalArgumentException("invalid_bounded_roster_limits");}
    }
    private final JdbcTemplate jdbc;private final Limits limits;
    public MysqlBoundedRosterHistory(JdbcTemplate jdbc,Limits limits){this.jdbc=Objects.requireNonNull(jdbc);this.limits=Objects.requireNonNull(limits);}
    private static void require(boolean v){if(!v)throw new IllegalStateException("roster_history_unavailable");}
    private static long n(Map<String,Object> v,String key){require(count(v.get(key),0));return countValue(v.get(key));}
    private long directoryRevision(){var r=jdbc.queryForList("SELECT 1 AS singleton,current_revision AS revision FROM rhv_report_roster_history WHERE directory_revision=0");require(r.size()==1&&n(r.getFirst(),"singleton")==1&&n(r.getFirst(),"revision")>0);return n(r.getFirst(),"revision");}
    private List<Map<String,Object>> metadata(long revision,String now){
        var rows=jdbc.queryForList("SELECT directory_revision,captured_at_ms,previous_revision,previous_hash,content_hash,chain_hash,OCTET_LENGTH(record_json) record_bytes FROM rhv_report_roster_history WHERE directory_revision>0 ORDER BY directory_revision LIMIT ?",limits.historyRows()+1);
        require(rows.size()<=limits.historyRows());if(rows.isEmpty())return List.of();Map<String,Object> previous=null;long bytes=0;
        for(var row:rows){long rev=n(row,"directory_revision"),at=n(row,"captured_at_ms"),size=n(row,"record_bytes");require(rev>0&&size>0&&size<=limits.entryBytes()&&at<=ms(now)&&hash(row.get("content_hash"))&&hash(row.get("chain_hash")));bytes=Math.addExact(bytes,size);require(bytes<=limits.totalBytes());
            if(previous==null)require(row.get("previous_revision")==null&&row.get("previous_hash")==null);
            else require(rev==n(previous,"directory_revision")+1&&n(row,"previous_revision")==n(previous,"directory_revision")&&Objects.equals(row.get("previous_hash"),previous.get("chain_hash"))&&at>=n(previous,"captured_at_ms"));previous=row;
        }
        require(n(rows.getLast(),"directory_revision")==revision);return rows;
    }
    /** Caller holds the initial exclusive directory barrier. Metadata only; no state JSON parsing. */
    public Map<String,Object> freeze(ReportJobTransactions.Context c,String cutoff){
        c.requireJdbc(jdbc);require(instant(cutoff)&&compare(cutoff,c.now())<=0);long rev=directoryRevision();var rows=metadata(rev,c.now());Map<String,Object> selected=null;
        for(var row:rows)if(n(row,"captured_at_ms")<=ms(cutoff))selected=row;
        if(selected==null)return copy(map("schemaVersion",1,"status","unavailable","facilityId",c.facilityId(),"serviceDate",c.serviceDate(),"dataCutoff",cutoff,"reason","not_loaded"));
        return copy(map("schemaVersion",1,"facilityId",c.facilityId(),"serviceDate",c.serviceDate(),"dataCutoff",cutoff,"directoryRevision",rev,"tailRevision",rows.getLast().get("directory_revision"),"tailHash",rows.getLast().get("chain_hash"),"selectedRevision",selected.get("directory_revision"),"selectedHash",selected.get("chain_hash")));
    }
    public RosterPage page(ReportJobTransactions.Context c,Map<String,Object> source,String after,int limit){
        c.requireJdbc(jdbc);
        if(keys(source,"schemaVersion","status","facilityId","serviceDate","dataCutoff","reason")&&n(source,"schemaVersion")==1&&"unavailable".equals(source.get("status"))&&Objects.equals(source.get("facilityId"),c.facilityId())&&Objects.equals(source.get("serviceDate"),c.serviceDate())&&"not_loaded".equals(source.get("reason")))throw new com.runnershigh.service.reports.bounded.BoundedReportPorts.RosterUnavailable("not_loaded");
        require(keys(source,"schemaVersion","facilityId","serviceDate","dataCutoff","directoryRevision","tailRevision","tailHash","selectedRevision","selectedHash")&&n(source,"schemaVersion")==1&&Objects.equals(source.get("facilityId"),c.facilityId())&&Objects.equals(source.get("serviceDate"),c.serviceDate())&&instant(source.get("dataCutoff"))&&compare(source.get("dataCutoff"),c.now())<=0&&(after==null||id(after))&&limit>=1&&limit<=100);
        long revision=directoryRevision();require(revision>=n(source,"directoryRevision")&&n(source,"directoryRevision")==n(source,"tailRevision")&&n(source,"selectedRevision")<=n(source,"tailRevision"));var metadata=metadata(revision,c.now());require(!metadata.isEmpty());Map<String,Object> selected=null,tail=null,previous=null;boolean frozenTail=false;Map<String,Object> expectedSelected=null;
        for(var row:metadata){
            if(n(row,"directory_revision")<=n(source,"tailRevision")&&n(row,"captured_at_ms")<=ms(source.get("dataCutoff")))expectedSelected=row;
            var bodies=jdbc.queryForList("SELECT record_json FROM rhv_report_roster_history WHERE directory_revision=?",row.get("directory_revision"));require(bodies.size()==1&&bodies.getFirst().get("record_json") instanceof String);String encoded=(String)bodies.getFirst().get("record_json");require(encoded.getBytes(java.nio.charset.StandardCharsets.UTF_8).length==n(row,"record_bytes"));
            var entry=RosterHistoryRecords.stored(json(encoded));require(n(entry,"revision")==n(row,"directory_revision")&&ms(entry.get("capturedAt"))==n(row,"captured_at_ms")&&Objects.equals(entry.get("contentHash"),row.get("content_hash"))&&manifestHash(entry).equals(row.get("chain_hash"))&&Objects.equals(entry.get("previousHash"),row.get("previous_hash"))&&(entry.get("previousRevision")==null?row.get("previous_revision")==null:n(entry,"previousRevision")==n(row,"previous_revision")));
            if(previous==null)require(entry.get("previousRevision")==null);else require(n(entry,"previousRevision")==n(previous,"revision")&&Objects.equals(entry.get("previousHash"),manifestHash(previous)));previous=entry;tail=entry;
            if(n(row,"directory_revision")==n(source,"tailRevision")){require(Objects.equals(row.get("chain_hash"),source.get("tailHash")));frozenTail=true;}
            if(n(row,"directory_revision")==n(source,"selectedRevision")){require(Objects.equals(row.get("chain_hash"),source.get("selectedHash"))&&compare(entry.get("capturedAt"),source.get("dataCutoff"))<=0);selected=entry;}
        }
        require(frozenTail&&selected!=null&&tail!=null&&expectedSelected!=null&&n(expectedSelected,"directory_revision")==n(source,"selectedRevision")&&Objects.equals(expectedSelected.get("chain_hash"),source.get("selectedHash"))&&object(tail.get("state")).equals(current()));
        var state=object(selected.get("state"));require(records(state.get("facilities")).stream().anyMatch(x->Objects.equals(x.get("facilityId"),c.facilityId())));
        var active=new HashSet<Object>();for(var a:records(state.get("accounts")))if("active".equals(a.get("status")))active.add(a.get("accountId"));
        var teachers=new HashSet<Object>();for(var m:records(state.get("memberships")))if(Objects.equals(m.get("facilityId"),c.facilityId())&&"teacher".equals(m.get("role"))&&active.contains(m.get("accountId"))&&RosterHistoryRecords.effective(m,(String)source.get("dataCutoff")))teachers.add(m.get("accountId"));
        var assigned=new HashMap<Object,TreeSet<String>>();for(var a:records(state.get("assignments")))if(Objects.equals(a.get("facilityId"),c.facilityId())&&teachers.contains(a.get("teacherAccountId"))&&RosterHistoryRecords.effective(a,(String)source.get("dataCutoff")))assigned.computeIfAbsent(a.get("studentId"),x->new TreeSet<>()).add((String)a.get("teacherAccountId"));
        var result=new ArrayList<Map<String,Object>>();boolean more=false;
        for(var row:records(state.get("students")))if(Objects.equals(row.get("facilityId"),c.facilityId())&&(after==null||((String)row.get("studentId")).compareTo(after)>0)){
            if(result.size()==limit){more=true;break;}var member=new LinkedHashMap<>(row);member.put("teacherAccountIds",List.copyOf(assigned.getOrDefault(row.get("studentId"),new TreeSet<>())));result.add(copy(member));
        }
        c.requireJdbc(jdbc);c.now();return new RosterPage(result,more?(String)result.getLast().get("studentId"):null);
    }
    private Map<String,Object> current(){
        var out=new LinkedHashMap<String,Object>();int remaining=limits.directoryRows();
        String[][] definitions={{"accounts","rhv_account","account_id","accountId","status","status"},{"facilities","rhv_facility","facility_id","facilityId","display_name","displayName","status","status"},{"students","rhv_student","student_id","studentId","facility_id","facilityId","display_name","displayName","status","status"},{"memberships","rhv_access_grant WHERE grant_kind='membership'","membership_id","membershipId","account_id","accountId","facility_id","facilityId","role","role","student_id","studentId","valid_from","validFrom","valid_until","validUntil"},{"assignments","rhv_access_grant WHERE grant_kind='student_assignment'","assignment_id","assignmentId","account_id","teacherAccountId","facility_id","facilityId","student_id","studentId","valid_from","validFrom","valid_until","validUntil"}};
        for(var d:definitions){var cols=new ArrayList<String>();for(int i=2;i<d.length;i+=2)cols.add(d[i]);var rows=jdbc.queryForList("SELECT "+String.join(",",cols)+" FROM "+d[1]+" ORDER BY "+d[2]+" LIMIT ?",remaining+1);require(rows.size()<=remaining);remaining-=rows.size();var converted=new ArrayList<Map<String,Object>>();for(var row:rows){var item=new LinkedHashMap<String,Object>();for(int i=2;i<d.length;i+=2){Object value=row.get(d[i]);if(d[i].equals("valid_from")||d[i].equals("valid_until")){if(value instanceof Timestamp t)value=ServiceTime.format(t.toInstant());else if(value instanceof LocalDateTime t)value=ServiceTime.format(t.toInstant(ZoneOffset.UTC));else require(value==null);}item.put(d[i+1],value);}converted.add(item);}out.put(d[0],converted);}
        return RosterHistoryRecords.state(out);
    }
}
