package com.runnershigh.service.intervals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Same compact scenarios as the Node regression; no expanded capture corpus is checked in. */
class StudyIntervalCapacityTest {
    private static long n(Map<String,Object> map,String key){return countValue(map.get(key));}
    private static Map<String,Object> scenarios() throws Exception {return object(json(Files.readString(Path.of("src/test/resources/study-interval-capacity-cases.json"))));}
    private static Map<String,Object> normal() throws Exception {
        var corpus=object(json(Files.readString(Path.of("src/test/resources/study-interval-golden.json"))));
        return object(records(corpus.get("cases")).stream().filter(c->Objects.equals(c.get("name"),"normal")).findFirst().orElseThrow().get("input"));
    }
    private static List<Map<String,Object>> batchesFor(Map<String,Object> scenario,Map<String,Object> settings,Map<String,Object> template){
        var result=new ArrayList<Map<String,Object>>();var baseRun=records(template.get("runs")).getFirst();long origin=ms(object(template.get("period")).get("start"));
        // Technical stress claims exercise wire capacity, not physical camera cadence or authorization.
        for(long remaining=n(scenario,"samples"),index=0;remaining>0;index++){
            long count=Math.min(remaining,n(settings,"batchSamples")),target=Math.min(count,n(scenario,"targetPerBatch")),general=count-target;
            var h=new LinkedHashMap<>(template);h.put("batchId","capacity-batch-"+index);h.put("intervalId","capacity-interval-"+index);
            long start=origin+index*n(settings,"windowMs");h.put("window",map("start",iso(start),"end",iso(start+n(settings,"windowMs"))));
            h.put("coverage",map("expectedObservations",target,"expectedCapturedObservations",target,"coveredPresenceObservations",target));var runs=new ArrayList<Map<String,Object>>();
            if(target>0){var r=new LinkedHashMap<>(baseRun);r.put("firstAt",iso(start));r.put("firstSlotOrdinal",index*n(scenario,"targetPerBatch"));r.put("count",target);r.put("stepMs",target>1?n(settings,"stepMs"):0);r.put("contiguousToPrevious",index>0);r.put("historyOriginKnown",index==0);runs.add(r);}
            if(general>0){var r=new LinkedHashMap<>(baseRun);r.put("firstAt",iso(start+target*n(settings,"stepMs")));r.put("firstSlotOrdinal",null);r.put("count",general);r.put("stepMs",general>1?n(settings,"stepMs"):0);r.put("status","excluded");r.put("targetEligible",false);r.put("contiguousToPrevious",false);r.put("historyOriginKnown",false);r.put("exclusionReasons",List.of("not_analysis_target"));runs.add(r);}
            h.put("runs",runs);h.put("summary",StudyIntervalWire.summarize(h,runs));result.add(StudyIntervalWire.batch(h));remaining-=count;
        }
        return result;
    }
    @Test void allRunsCountTowardTheSameMergeCapacityIncludingGeneralPhotos() throws Exception {
        var settings=scenarios();assertEquals(1,n(settings,"schemaVersion"));assertEquals(6,records(settings.get("cases")).size());var template=normal();
        for(var c:records(settings.get("cases"))){var batches=batchesFor(c,settings,template);
            if(!Boolean.TRUE.equals(c.get("accepted"))){var failure=assertThrows(IllegalArgumentException.class,()->StudyIntervalAggregation.merge(batches,null),()->(String)c.get("name"));assertEquals("interval_merge_capacity_exceeded",failure.getMessage());continue;}
            var merged=StudyIntervalAggregation.merge(batches,null);var summary=object(merged.get("summary"));var counts=object(summary.get("counts"));
            assertEquals(n(c,"samples"),n(counts,"capturesReceived"));assertEquals(n(c,"samples"),n(counts,"observationsReceived"));assertEquals(n(c,"targetSamples"),n(counts,"targetCaptures"));assertEquals(n(c,"samples")-n(c,"targetSamples"),n(counts,"excluded"));
            var metrics=object(summary.get("metrics"));assertEquals(n(c,"targetSamples"),n(object(metrics.get("person_visible")),"denominator"));assertEquals(n(c,"targetSamples"),n(object(metrics.get("reading_or_writing")),"denominator"));
        }
    }
}
