package com.runnershigh.service.roster;

import com.runnershigh.service.shared.ServiceTime;
import java.time.Instant;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Roster-only immutable history. Contains no login IDs, passwords, auth versions or current grants. */
final class RosterHistoryRecords {
    private RosterHistoryRecords(){}
    static void require(boolean yes){if(!yes)throw new IllegalStateException("roster_history_unavailable");}
    static long number(Object value){require(count(value,0));return countValue(value);}
    static String text(Map<String,Object> value,String field){require(value.get(field) instanceof String);return (String)value.get(field);}
    static boolean name(Object value){return value instanceof String s&&!s.matches("[\\s\\p{Z}\uFEFF]*")&&s.length()<=200&&s.chars().noneMatch(c->c<32||c==127);}
    static void fields(Map<String,Object>row,String...fields){for(String field:fields)require(id(row.get(field)));}
    static void period(Map<String,Object>row){require(instant(row.get("validFrom"))&&(row.get("validUntil")==null||instant(row.get("validUntil"))&&compare(row.get("validFrom"),row.get("validUntil"))<0));}
    static boolean effective(Map<String,Object>row,String cutoff){return compare(row.get("validFrom"),cutoff)<=0&&(row.get("validUntil")==null||compare(row.get("validUntil"),cutoff)>0);}
    static Map<String,Object> state(Object raw){
        require(keys(raw,"accounts","facilities","students","memberships","assignments"));var s=object(raw);var result=new LinkedHashMap<String,Object>();
        var accountIds=new HashSet<Object>();var facilityIds=new HashSet<Object>();var students=new HashMap<Object,Object>();
        for(String key:List.of("accounts","facilities","students","memberships","assignments"))require(s.get(key) instanceof List<?>);
        var accounts=new ArrayList<Map<String,Object>>();for(var row:records(s.get("accounts"))){require(keys(row,"accountId","status"));fields(row,"accountId");require(member(row.get("status"),"active","disabled")&&accountIds.add(row.get("accountId")));accounts.add(row);}accounts.sort(Comparator.comparing(x->text(x,"accountId")));result.put("accounts",accounts);
        var facilities=new ArrayList<Map<String,Object>>();for(var row:records(s.get("facilities"))){require(keys(row,"facilityId","displayName","status"));fields(row,"facilityId");require(name(row.get("displayName"))&&member(row.get("status"),"active","disabled")&&facilityIds.add(row.get("facilityId")));facilities.add(row);}facilities.sort(Comparator.comparing(x->text(x,"facilityId")));result.put("facilities",facilities);
        var studentRows=new ArrayList<Map<String,Object>>();for(var row:records(s.get("students"))){require(keys(row,"studentId","facilityId","displayName","status"));fields(row,"studentId","facilityId");require(name(row.get("displayName"))&&member(row.get("status"),"active","inactive")&&facilityIds.contains(row.get("facilityId"))&&!students.containsKey(row.get("studentId")));students.put(row.get("studentId"),row.get("facilityId"));studentRows.add(row);}studentRows.sort(Comparator.comparing(x->text(x,"studentId")));result.put("students",studentRows);
        var membershipIds=new HashSet<Object>();var memberships=new ArrayList<Map<String,Object>>();for(var row:records(s.get("memberships"))){require(keys(row,"membershipId","accountId","facilityId","role","studentId","validFrom","validUntil"));fields(row,"membershipId","accountId","facilityId");period(row);require(membershipIds.add(row.get("membershipId"))&&accountIds.contains(row.get("accountId"))&&facilityIds.contains(row.get("facilityId"))&&member(row.get("role"),"student","teacher","facility_admin"));if(Objects.equals(row.get("role"),"student"))require(id(row.get("studentId"))&&Objects.equals(students.get(row.get("studentId")),row.get("facilityId")));else require(row.get("studentId")==null);memberships.add(row);}memberships.sort(Comparator.comparing(x->text(x,"membershipId")));result.put("memberships",memberships);
        var assignmentIds=new HashSet<Object>();var assignments=new ArrayList<Map<String,Object>>();for(var row:records(s.get("assignments"))){require(keys(row,"assignmentId","teacherAccountId","facilityId","studentId","validFrom","validUntil"));fields(row,"assignmentId","teacherAccountId","facilityId","studentId");period(row);require(assignmentIds.add(row.get("assignmentId"))&&accountIds.contains(row.get("teacherAccountId"))&&Objects.equals(students.get(row.get("studentId")),row.get("facilityId")));assignments.add(row);}assignments.sort(Comparator.comparing(x->text(x,"assignmentId")));result.put("assignments",assignments);
        return copy(result);
    }
    static Map<String,Object> entry(long revision,String capturedAt,Map<String,Object>previous,Map<String,Object>state){
        require(count(revision,1)&&instant(capturedAt));var checked=state(state);if(previous!=null)require(revision==number(previous.get("revision"))+1&&compare(previous.get("capturedAt"),capturedAt)<=0);
        return copy(map("schemaVersion",1L,"revision",revision,"capturedAt",capturedAt,"previousRevision",previous==null?null:previous.get("revision"),"previousHash",previous==null?null:manifestHash(previous),"contentHash",manifestHash(checked),"state",checked));
    }
    static Map<String,Object> stored(Object raw){
        require(keys(raw,"schemaVersion","revision","capturedAt","previousRevision","previousHash","contentHash","state"));var r=object(raw);require(number(r.get("schemaVersion"))==1&&count(r.get("revision"),1)&&instant(r.get("capturedAt"))&&hash(r.get("contentHash")));
        var checked=state(r.get("state"));require(checked.equals(r.get("state"))&&manifestHash(checked).equals(r.get("contentHash")));
        if(r.get("previousRevision")==null)require(r.get("previousHash")==null);else require(count(r.get("previousRevision"),1)&&hash(r.get("previousHash"))&&number(r.get("previousRevision"))+1==number(r.get("revision")));
        return copy(r);
    }
    static List<Map<String,Object>> pages(Map<String,Object>entry,String facility,String cutoff,String generatedAt){
        require(id(facility)&&instant(cutoff)&&instant(generatedAt)&&compare(cutoff,generatedAt)<=0);
        if(entry==null)return List.of(map("status","unavailable","facilityId",facility,"reason","not_loaded"));
        var checked=stored(entry);require(compare(checked.get("capturedAt"),cutoff)<=0);var s=object(checked.get("state"));
        if(records(s.get("facilities")).stream().noneMatch(x->Objects.equals(x.get("facilityId"),facility)))return List.of(map("status","unavailable","facilityId",facility,"reason","not_loaded"));
        var active=new HashSet<Object>();for(var a:records(s.get("accounts")))if(Objects.equals(a.get("status"),"active"))active.add(a.get("accountId"));
        var teachers=new HashSet<Object>();for(var m:records(s.get("memberships")))if(Objects.equals(m.get("facilityId"),facility)&&Objects.equals(m.get("role"),"teacher")&&active.contains(m.get("accountId"))&&effective(m,cutoff))teachers.add(m.get("accountId"));
        var rows=new ArrayList<Map<String,Object>>();for(var student:records(s.get("students")))if(Objects.equals(student.get("facilityId"),facility)){
            var assigned=new TreeSet<String>();for(var a:records(s.get("assignments")))if(Objects.equals(a.get("facilityId"),facility)&&Objects.equals(a.get("studentId"),student.get("studentId"))&&teachers.contains(a.get("teacherAccountId"))&&effective(a,cutoff))assigned.add(text(a,"teacherAccountId"));
            var row=new LinkedHashMap<>(student);row.put("teacherAccountIds",List.copyOf(assigned));rows.add(copy(row));
        }
        String content=manifestHash(map("facilityId",facility,"students",rows));String version="report-roster-"+content,snapshot="roster-snapshot-"+manifestHash(List.of(facility,entry.get("revision"),entry.get("capturedAt"),content));
        var pages=new ArrayList<Map<String,Object>>();int limit=100;for(int offset=0;;offset+=limit){int end=Math.min(offset+limit,rows.size());pages.add(copy(map("status","ready","facilityId",facility,"snapshotId",snapshot,"rosterVersion",version,"scopeKey","report-roster-scope-"+manifestHash(facility),"effectiveAt",cutoff,"generatedAt",generatedAt,"totalCount",(long)rows.size(),"offset",(long)offset,"limit",(long)limit,"nextOffset",end<rows.size()?(long)end:null,"items",rows.subList(offset,end))));if(end==rows.size())break;}
        return List.copyOf(pages);
    }
}
