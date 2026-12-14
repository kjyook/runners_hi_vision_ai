package com.runnershigh.service.intervals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

class StudyIntervalSyncWireTest {
    private static Map<String,Object> corpus()throws Exception{return object(json(Files.readString(Path.of("src/test/resources/study-sync-golden.json"))));}
    private static Object invoke(Map<String,Object> c){return switch((String)c.get("kind")){
        case "recent"->StudyIntervalSyncWire.recent(c.get("input"));case "submission"->StudyIntervalSyncWire.submission(c.get("input"));case "result"->StudyIntervalSyncWire.result(c.get("input"));case "recentResult"->StudyIntervalSyncWire.recentResult(c.get("input"));
        case "prepareRequest"->StudyIntervalSyncWire.prepareRequest(c.get("input"));case "preparePolicy"->StudyIntervalSyncWire.preparePolicy(c.get("input"));case "prepareResult"->StudyIntervalSyncWire.prepareResult(c.get("input"));
        case "claim"->StudyIntervalSyncWire.claimMatches(c.get("input"),c.get("sources"),c.get("policy"),(String)c.get("policyHash"));case "build"->StudyIntervalSyncWire.buildRecent(c.get("input"),c.get("sources"),c.get("policy"));case "retry"->StudyIntervalSyncWire.retryMatches(c.get("input"),c.get("retry"));
        case "resultMatch"->StudyIntervalSyncWire.resultMatches(c.get("input"),c.get("result"),c.get("hashes"));case "prepareMatch"->{var x=object(c.get("computed"));yield StudyIntervalSyncWire.prepareMatches(c.get("input"),c.get("result"),(String)x.get("policyHash"),x.get("sourceContentHashes"));}
        default->throw new IllegalArgumentException("unsupported_sync_golden");};}
    @Test void actualCommonTypescriptWireHelperAndHashGoldenAgree()throws Exception {
        var cases=records(corpus().get("cases"));assertEquals(92,cases.size());var errors=new ArrayList<String>();
        for(var c:cases){try{var actual=invoke(c);if(Boolean.TRUE.equals(c.get("invalid"))){errors.add(c.get("name")+" should reject");continue;}if(!canonical(c.get("expected")).equals(canonical(actual)))errors.add(c.get("name")+" mismatch expected="+canonical(c.get("expected"))+" actual="+canonical(actual));if(c.containsKey("contentHash")){String actualHash=c.get("kind").equals("recent")?StudyIntervalSyncWire.snapshotHash(c.get("input")):StudyIntervalSyncWire.policyHash(c.get("input"));if(!Objects.equals(actualHash,c.get("contentHash")))errors.add(c.get("name")+" hash mismatch");}}
            catch(RuntimeException failure){if(!Boolean.TRUE.equals(c.get("invalid")))errors.add(c.get("name")+" unexpected "+failure.getClass().getSimpleName()+":"+failure.getMessage());}}
        assertTrue(errors.isEmpty(),()->String.join("\n",errors.stream().map(v->v.substring(0,Math.min(4000,v.length()))).limit(8).toList()));
    }
    @Test void acceptedSnapshotsAreDetachedAndCyclesOrPrivateFieldsFailClosed()throws Exception {
        var raw=object(json(encode(records(corpus().get("cases")).stream().filter(c->Objects.equals(c.get("kind"),"recent")&&!Boolean.TRUE.equals(c.get("invalid"))).findFirst().orElseThrow().get("input"))));
        var checked=StudyIntervalSyncWire.recent(raw);object(raw.get("scope")).put("deviceId","later_mutation");assertNotEquals("later_mutation",object(checked.get("scope")).get("deviceId"));assertThrows(UnsupportedOperationException.class,()->object(checked.get("result")).put("focusValue",100));
        var cycle=new LinkedHashMap<String,Object>();cycle.put("private_path",cycle);assertThrows(RuntimeException.class,()->StudyIntervalSyncWire.submission(cycle));raw.put("private_path",new Object());assertThrows(RuntimeException.class,()->StudyIntervalSyncWire.recent(raw));
    }
    @Test void standaloneServerPolicyIsStrictWithoutInventingScopeOrModel()throws Exception {
        var policyCase=records(corpus().get("cases")).stream().filter(c->Objects.equals(c.get("kind"),"preparePolicy")&&!Boolean.TRUE.equals(c.get("invalid"))).findFirst().orElseThrow();
        var policy=object(object(policyCase.get("input")).get("recentAnalysisPolicy"));var checked=StudyIntervalSyncWire.recentAnalysisPolicy(policy);assertEquals(canonical(policy),canonical(checked));assertThrows(UnsupportedOperationException.class,()->checked.put("qualityApproved",true));
        var forged=new LinkedHashMap<>(policy);forged.put("accountId","private");assertThrows(RuntimeException.class,()->StudyIntervalSyncWire.recentAnalysisPolicy(forged));
    }
    @Test void wholePrepareResponseHasOneMiBBudgetEvenIfEveryCompactSourcePasses()throws Exception {
        var valid=records(corpus().get("cases")).stream().filter(c->Objects.equals(c.get("kind"),"prepareResult")&&!Boolean.TRUE.equals(c.get("invalid"))&&!records(object(c.get("input")).get("sources")).isEmpty()).findFirst().orElseThrow();
        var response=object(valid.get("input"));var policy=new LinkedHashMap<>(object(response.get("policy")));var original=object(records(response.get("sources")).getFirst().get("batch"));long begin=ms(object(original.get("period")).get("start"));var period=new LinkedHashMap<>(object(original.get("period")));period.put("end",iso(begin+172800000));policy.put("period",period);var sources=new ArrayList<Map<String,Object>>();
        for(int i=0;i<128;i++){var batch=new LinkedHashMap<>(original);batch.put("intervalId",String.format("large-%03d",i));batch.put("batchId",String.format("batch-%03d",i));batch.put("period",period);long start=begin+i*900000L;batch.put("window",map("start",iso(start),"end",iso(start+900000)));var runs=new ArrayList<Map<String,Object>>();var normal=records(original.get("runs")).getFirst();
            for(int j=0;j<45;j++){var run=new LinkedHashMap<>(normal);run.put("firstAt",iso(start+j*20000L));run.put("firstSlotOrdinal",i*45+j);run.put("count",1);run.put("stepMs",0);run.put("code",j%2==0?81:84);run.put("contiguousToPrevious",i>0||j>0);run.put("historyOriginKnown",i==0&&j==0);runs.add(run);}batch.put("runs",runs);batch.put("summary",StudyIntervalWire.summarize(batch,runs));var checked=StudyIntervalWire.batch(batch);sources.add(map("batch",checked,"receipt",map("schemaVersion",1,"batchId",checked.get("batchId"),"intervalId",checked.get("intervalId"),"revision",checked.get("revision"),"contentHash",StudyIntervalWire.contentHash(checked),"receivedAt",period.get("end"))));
        }
        var payload=map("status","ready","policy",policy,"policyHash",StudyIntervalSyncWire.policyHash(policy),"sources",sources);assertTrue(encode(payload).length()>StudyIntervalSyncWire.MAX_BYTES);assertThrows(RuntimeException.class,()->StudyIntervalSyncWire.prepareResult(payload));
    }

}
