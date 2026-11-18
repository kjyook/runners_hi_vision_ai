package com.runnershigh.service.intervals;

import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Test-only deterministic labels; reuses the real sufficient-statistics implementation, never inference accuracy. */
public final class StudyIntervalLoadReplay {
    private StudyIntervalLoadReplay(){}
    public static Map<String,Object> semanticVector(){try{var scenario=object(json(java.nio.file.Files.readString(java.nio.file.Path.of("test/support/device-first-load/replay-scenario.json"))));var seconds=(List<?>)scenario.get("vectorSeconds");var codes=seconds.stream().map(v->code(countValue(v)*1000)).toList();if(!canonical(codes).equals(canonical(scenario.get("vectorCodes"))))throw new IllegalStateException("load_scenario_vector_mismatch");var vector=map("seconds",seconds,"codes",codes);return map("seconds",seconds,"codes",codes,"sha256",manifestHash(vector));}catch(java.io.IOException missing){throw new IllegalStateException(missing);}}
    public static int code(long relativeMs){return new int[]{84,117,121,242}[(int)((relativeMs/120000)%4)];}
    public static List<long[]> windows(long anchor,long end,long periodStart){var out=new ArrayList<long[]>();for(long left=anchor;left<end;){long right=Math.min(end,periodStart+((left-periodStart)/900000+1)*900000);out.add(new long[]{left,right});left=right;}return out;}
    public static Map<String,Object> batch(Map<String,Object> scope,Map<String,Object> period,Map<String,Object> policy,Map<String,Object> clock,String id,long anchor,long left,long right,Integer firstCode){
        long cadence=countValue(policy.get("cadenceMs")),first=ceil(left-anchor,cadence),after=ceil(right-anchor,cadence);var runs=new ArrayList<Map<String,Object>>();
        for(long ordinal=first;ordinal<after;ordinal++){long at=anchor+ordinal*cadence;int code=ordinal==0&&firstCode!=null?firstCode:code(ordinal*cadence);
            if(!runs.isEmpty()&&countValue(runs.getLast().get("code"))==code){var last=runs.getLast();last.put("count",countValue(last.get("count"))+1);last.put("stepMs",cadence);}
            else runs.add(new LinkedHashMap<>(map("firstAt",iso(at),"stepMs",0,"firstSlotOrdinal",ordinal,"count",1,"status","eligible","code",code,"captured",true,"received",true,"targetEligible",true,"compatible",true,"authorizedPhoneStudy",false,"contiguousToPrevious",ordinal>0,"historyOriginKnown",ordinal==0,"exclusionReasons",List.of())));
        }
        long knownPresence=runs.stream().filter(r->!"unknown".equals(StudyIntervalWire.factors(countValue(r.get("code"))).get("person_visible"))).mapToLong(r->countValue(r.get("count"))).sum();
        var header=new LinkedHashMap<>(map("schemaVersion",1,"mode","interval-v1","batchId","batch-"+id,"intervalId","interval-"+id,"revision",1,"previousRevisionHash",null,"scope",scope,"period",period,"window",map("start",iso(left),"end",iso(right)),"policy",policy,"clock",clock,"coverage",map("expectedFirstSlotOrdinal",first,"expectedObservations",after-first,"expectedCapturedObservations",after-first,"coveredPresenceObservations",knownPresence),"sessionState","observed","candidates",List.of(),"limitations",List.of()));
        header.put("runs",runs);header.put("summary",StudyIntervalWire.summarize(header,runs));return StudyIntervalWire.batch(header);
    }
    private static long ceil(long a,long b){return a/b+(a%b==0?0:1);}
}
