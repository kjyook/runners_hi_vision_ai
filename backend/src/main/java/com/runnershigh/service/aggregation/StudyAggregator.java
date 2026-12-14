package com.runnershigh.service.aggregation;

import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Pure read calculation. Current authority, historical DB reads and immutable publication are separate. */
public final class StudyAggregator {
    private StudyAggregator(){}
    public static Map<String,Object> aggregate(Object raw){
        var checked=AggregationInput.validate(raw);if(!Objects.equals(checked.get("ok"),true))return map("status","invalid_input","issues",checked.get("issues"));var input=object(checked.get("value"));
        var roster=StudyReadModels.roster(input.get("rosterPages"),input.get("period"));if(!Objects.equals(roster.get("ok"),true))return map("status","invalid_input","issues",records(roster.get("issues")).stream().map(i->i.get("path")+":"+i.get("code")).toList());var snapshot=object(roster.get("value"));
        if(Objects.equals(snapshot.get("status"),"unavailable"))return map("status","roster_unavailable","roster",snapshot);
        if(compare(snapshot.get("effectiveAt"),input.get("dataCutoff"))>0)return map("status","invalid_input","issues",List.of("roster_after_cutoff"));
        var students=new ArrayList<Map<String,Object>>();long management=0,limited=0,failed=0;var byReason=new LinkedHashMap<String,Object>();for(String reason:new String[]{"absence_observed","phone_interaction_observed","desk_resting_observed"})byReason.put(reason,0L);
        for(var student:records(snapshot.get("students"))){String id=(String)student.get("studentId");try{
            var prepared=AggregationPreparation.prepare(input,id);var aggregate=AggregationMetrics.aggregate(prepared,AggregationEpisodes.analyze(prepared));
            if(!Objects.equals(StudyReadModels.focus(aggregate.get("focus")).get("ok"),true))throw new IllegalStateException("invalid_focus_output");
            students.add(map("status","available","studentId",id,"aggregate",aggregate));var seen=new HashSet<Object>();for(var finding:records(aggregate.get("findings")))seen.add(finding.get("reason"));
            boolean managed=false;for(String reason:byReason.keySet())if(seen.contains(reason)){managed=true;byReason.put(reason,countValue(byReason.get(reason))+1);}if(managed)management++;if(!Objects.equals(object(aggregate.get("facts")).get("quality"),"sufficient"))limited++;
        }catch(RuntimeException processing){students.add(map("status","failed","studentId",id,"reason","processing_failed"));failed++;}}
        return map("status","available","roster",snapshot,"students",students,"counts",map("rosterStudents",students.size(),"managementStudents",management,"limitedStudents",limited,"processingFailedStudents",failed,"byReason",byReason));
    }
}
