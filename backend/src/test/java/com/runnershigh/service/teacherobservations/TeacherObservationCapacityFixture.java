package com.runnershigh.service.teacherobservations;

import com.runnershigh.service.intervals.StudyIntervalWire;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Valid compact historical inputs only; does not assert capture/model/intake authority. */
public final class TeacherObservationCapacityFixture {
    private TeacherObservationCapacityFixture() {}
    private static Map<String,Object> ratio(long a,long b){return map("numerator",a,"denominator",b,"value",b==0?null:(double)a/b);}
    public static List<Map<String,Object>> alternating(Map<String,Object> template,Map<String,Object> period,int observations,long step) {
        var out=new ArrayList<Map<String,Object>>();int ordinal=0,index=0;
        while(ordinal<observations){int count=Math.min((int)(900_000/step),observations-ordinal);long left=ms(period.get("start"))+ordinal*step,right=left+count*step;
            var b=new LinkedHashMap<>(template);b.putAll(map("batchId","capacity-batch-"+index,"intervalId","capacity-interval-"+index,"revision",1,"previousRevisionHash",null,"period",period,"window",map("start",iso(left),"end",iso(right)),"sessionState","observed","candidates",List.of(),"limitations",List.of()));
            var policy=new LinkedHashMap<>(object(b.get("policy")));policy.put("cadenceMs",step);policy.put("qualityPeriodMinutes",30);b.put("policy",policy);
            var runs=new ArrayList<Map<String,Object>>();long seated=0;
            for(int j=0;j<count;j++){int slot=ordinal+j;boolean present=slot%2!=0;if(present)seated++;
                runs.add(map("firstAt",iso(ms(period.get("start"))+slot*step),"stepMs",0,"firstSlotOrdinal",slot,"count",1,"status","eligible","code",present?117:121,"captured",true,"received",true,"targetEligible",true,"compatible",true,"authorizedPhoneStudy",false,"contiguousToPrevious",slot>0,"historyOriginKnown",slot==0,"exclusionReasons",List.of()));}
            var metrics=map("person_visible",ratio(seated,count),"phone_interaction",ratio(seated,seated),"head_down",ratio(0,seated),"reading_or_writing",ratio(0,seated),"desk_resting",ratio(0,seated));
            b.put("coverage",map("expectedObservations",count,"expectedFirstSlotOrdinal",ordinal,"expectedCapturedObservations",count,"coveredPresenceObservations",count));b.put("runs",runs);
            b.put("summary",map("counts",map("capturesReceived",count,"observationsReceived",count,"targetCaptures",count,"presenceKnown",count,"seated",seated,"absent",count-seated,"unknownPresence",0,"failed",0,"skipped",0,"pending",0,"missingExpected",0,"excluded",0,"inconsistent",0),"metrics",metrics,"captureCoverage",ratio(count,count),"presenceCoverage",ratio(count,count),"absenceRatio",ratio(count-seated,count),"jointStudyObservation",ratio(0,seated),"headWithReading",ratio(0,seated),"headWithResting",ratio(0,seated),"factorUnknownCounts",map("person_visible",0,"phone_interaction",0,"head_down",0,"reading_or_writing",0,"desk_resting",0),"exclusionCounts",map(),"periodMetrics",List.of(map("periodKey",period.get("serviceDate")+":period:"+((left-ms(period.get("start")))/1_800_000),"metrics",metrics,"presenceKnown",count,"positiveStudyObservations",0))));
            out.add(StudyIntervalWire.batch(b));ordinal+=count;index++;
        }
        return List.copyOf(out);
    }
}
