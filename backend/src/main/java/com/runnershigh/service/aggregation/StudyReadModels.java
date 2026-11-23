package com.runnershigh.service.aggregation;

import com.runnershigh.service.observations.ObservationFailure;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Java boundary for the existing supplied period, roster snapshot and focus summary contracts. */
public final class StudyReadModels {
    private StudyReadModels(){}
    private static Map<String,Object> bad(String code,String path){return map("ok",false,"issues",List.of(map("code",code,"path",path)));}
    private static Map<String,Object> good(Object value){return map("ok",true,"value",value);}
    public static Map<String,Object> period(Object raw){
        if(!keys(raw,"facilityId","serviceDate","start","end","timezone","dayPolicyVersion"))throw new ObservationFailure("invalid_shape","period");var p=object(raw);
        if(!id(p.get("facilityId"))||!id(p.get("dayPolicyVersion"))||!(p.get("serviceDate") instanceof String date)||!date.matches("\\d{4}-\\d{2}-\\d{2}")
                ||!instant(date+"T00:00:00.000Z")||!instant(p.get("start"))||!instant(p.get("end"))||compare(p.get("start"),p.get("end"))>=0||!Objects.equals(p.get("timezone"),"Asia/Seoul"))throw new ObservationFailure("invalid_shape","period");
        return copy(p);
    }
    public static Map<String,Object> ratio(long numerator,long denominator){if(numerator<0||denominator<0||numerator>denominator||numerator>MAX||denominator>MAX)throw new IllegalArgumentException("invalid_observation_counts");return map("numerator",numerator,"denominator",denominator,"value",denominator==0?null:(double)numerator/denominator);}
    private static boolean name(Object value){return value instanceof String s&&!s.matches("[\\s\\p{Z}\uFEFF]*")&&s.length()<=200&&s.chars().noneMatch(c->c<32||c==127);}
    private static boolean entry(Object raw){if(!keys(raw,"studentId","facilityId","displayName","status","teacherAccountIds"))return false;var r=object(raw);return id(r.get("studentId"))&&id(r.get("facilityId"))&&name(r.get("displayName"))&&member(r.get("status"),"active","inactive")&&r.get("teacherAccountIds") instanceof List<?> ids&&ids.stream().allMatch(com.runnershigh.service.observations.ObservationValues::id)&&new HashSet<>(ids).size()==ids.size();}
    private static final String[] IDENTITY={"facilityId","snapshotId","rosterVersion","scopeKey","effectiveAt","generatedAt"};
    private static Map<String,Object> page(Object raw){
        if(!record(raw))return bad("invalid_shape","roster");var p=object(raw);
        if(Objects.equals(p.get("status"),"unavailable"))return keys(p,"status","facilityId","reason")&&id(p.get("facilityId"))&&member(p.get("reason"),"not_loaded","provider_error","permission_denied","snapshot_expired")?good(p):bad("invalid_shape","roster");
        if(!keys(p,"status","facilityId","snapshotId","rosterVersion","scopeKey","effectiveAt","generatedAt","totalCount","offset","limit","nextOffset","items")||!Objects.equals(p.get("status"),"ready")
                ||!Arrays.stream(new String[]{"facilityId","snapshotId","rosterVersion","scopeKey"}).allMatch(k->id(p.get(k)))||!instant(p.get("effectiveAt"))||!instant(p.get("generatedAt"))||compare(p.get("effectiveAt"),p.get("generatedAt"))>0||!(p.get("items") instanceof List<?> items)||!items.stream().allMatch(StudyReadModels::entry))return bad("invalid_shape","roster");
        if(!count(p.get("totalCount"),0)||!count(p.get("offset"),0)||!count(p.get("limit"),1)||countValue(p.get("offset"))>countValue(p.get("totalCount"))||items.size()!=Math.min(countValue(p.get("limit")),countValue(p.get("totalCount"))-countValue(p.get("offset")))||!(p.get("nextOffset")==null||count(p.get("nextOffset"),0)))return bad("invalid_pagination","roster");
        long next=countValue(p.get("offset"))+items.size();Object expected=next<countValue(p.get("totalCount"))?next:null;
        if(!Objects.equals(expected,p.get("nextOffset")))return bad("invalid_pagination","roster.nextOffset");
        var issues=new ArrayList<Map<String,Object>>();var seen=new HashSet<Object>();int i=0;
        for(var row:records(items)){if(!Objects.equals(row.get("facilityId"),p.get("facilityId")))issues.add(map("code","scope_mismatch","path","roster.items["+i+"]"));if(!seen.add(row.get("studentId")))issues.add(map("code","duplicate_student","path","roster.items["+i+"]"));i++;}
        return issues.isEmpty()?good(p):map("ok",false,"issues",issues);
    }
    public static Map<String,Object> roster(Object rawPages,Object rawPeriod){
        final Map<String,Object> period;try{period=period(rawPeriod);}catch(ObservationFailure bad){return map("ok",false,"issues",bad.issues());}
        if(!(rawPages instanceof List<?> inputs))return bad("invalid_shape","pages");if(inputs.isEmpty())return good(map("status","unavailable","period",period,"reason","incomplete"));
        var pages=new ArrayList<Map<String,Object>>();
        for(int i=0;i<inputs.size();i++){
            final Map<String,Object> checked;try{checked=page(snapshot(inputs.get(i)));}catch(RuntimeException invalid){return bad("invalid_shape","pages["+i+"].roster");}
            if(!Objects.equals(checked.get("ok"),true)){var issues=new ArrayList<Object>();for(var issue:records(checked.get("issues")))issues.add(map("code",issue.get("code"),"path","pages["+i+"]."+issue.get("path")));return map("ok",false,"issues",issues);}
            var value=object(checked.get("value"));if(Objects.equals(value.get("status"),"unavailable")){
                if(inputs.size()!=1)return bad("snapshot_mismatch","pages["+i+"]");
                if(!Objects.equals(value.get("facilityId"),period.get("facilityId")))return bad("scope_mismatch","roster.facilityId");
                return good(map("status","unavailable","reason",value.get("reason"),"period",period));
            }pages.add(value);
        }
        var first=pages.getFirst();long offset=0;var seen=new HashSet<Object>();var students=new ArrayList<Object>();
        for(int i=0;i<pages.size();i++){
            var page=pages.get(i);if(Arrays.stream(IDENTITY).anyMatch(k->!Objects.equals(page.get(k),first.get(k)))||!Objects.equals(page.get("totalCount"),first.get("totalCount"))||!Objects.equals(page.get("limit"),first.get("limit")))return bad("snapshot_mismatch","pages["+i+"]");
            if(countValue(page.get("offset"))!=offset||i>0&&offset==countValue(first.get("totalCount")))return bad("invalid_pagination","pages["+i+"].offset");
            for(var student:records(page.get("items"))){if(!seen.add(student.get("studentId")))return bad("duplicate_student","pages["+i+"].items");students.add(student);}offset+=((List<?>)page.get("items")).size();
        }
        if(offset!=countValue(first.get("totalCount")))return good(map("status","unavailable","period",period,"reason","incomplete"));
        if(!Objects.equals(first.get("facilityId"),period.get("facilityId")))return bad("scope_mismatch","roster.facilityId");
        return good(map("status","ready","period",period,"snapshotId",first.get("snapshotId"),"rosterVersion",first.get("rosterVersion"),"scopeKey",first.get("scopeKey"),"effectiveAt",first.get("effectiveAt"),"students",students));
    }
    private static boolean bounded(Object value,double max){return value==null||number(value,0,max);}
    public static Map<String,Object> focus(Object raw){
        try{
            if(!keys(raw,"unit","mode","value","seatedMean","scoreDefinitionVersion","absencePolicyVersion","calibrationVersion","aggregationVersion","samplingPolicyVersions","seatedEligibleObservations","graceAbsenceObservations","countedAbsenceObservations","unknownObservations","excludedObservations","receivedObservations","expectedObservations","withheldReasons"))return bad("invalid_shape","focusSummary");var v=object(raw);
            if(!Objects.equals(v.get("unit"),"observation_reference_index")||!member(v.get("mode"),"research","validated")||!bounded(v.get("value"),100)||!bounded(v.get("seatedMean"),1)
                    ||!nullableVersion(v.get("scoreDefinitionVersion"))||!nullableVersion(v.get("absencePolicyVersion"))||!nullableVersion(v.get("calibrationVersion"))||!version(v.get("aggregationVersion"))
                    ||!(v.get("samplingPolicyVersions") instanceof List<?> sampling)||!sampling.stream().allMatch(com.runnershigh.service.observations.ObservationValues::version)||new HashSet<>(sampling).size()!=sampling.size()
                    ||!(v.get("withheldReasons") instanceof List<?> reasons)||!reasons.stream().allMatch(x->member(x,"no_observations","no_eligible_observations","uncalibrated_model","policy_unconfigured","insufficient_coverage","mixed_sampling_policy","incompatible_models","session_unresolved","quality_unverified"))||new HashSet<>(reasons).size()!=reasons.size())return bad("invalid_shape","focusSummary");
            long sum=0;for(String key:new String[]{"seatedEligibleObservations","graceAbsenceObservations","countedAbsenceObservations","unknownObservations","excludedObservations"}){if(!count(v.get(key),0))return bad("invalid_shape","focusSummary");sum+=countValue(v.get(key));}
            if(!count(v.get("receivedObservations"),0)||!(v.get("expectedObservations")==null||count(v.get("expectedObservations"),0))||sum!=countValue(v.get("receivedObservations")))return bad("invalid_shape","focusSummary");
            if((v.get("value")==null)!=(!reasons.isEmpty())||sampling.size()>1&&(v.get("value")!=null||!reasons.contains("mixed_sampling_policy"))||countValue(v.get("seatedEligibleObservations"))==0&&v.get("seatedMean")!=null)return bad("invalid_shape","focusSummary");
            if(v.get("value")!=null&&(v.get("scoreDefinitionVersion")==null||v.get("absencePolicyVersion")==null||v.get("calibrationVersion")==null||sampling.size()!=1||countValue(v.get("seatedEligibleObservations"))+countValue(v.get("countedAbsenceObservations"))==0||countValue(v.get("seatedEligibleObservations"))>0&&v.get("seatedMean")==null))return bad("invalid_shape","focusSummary");
            return good(v);
        }catch(RuntimeException invalid){return bad("invalid_shape","focusSummary");}
    }
}
