package com.runnershigh.service.teacherobservations;

import com.runnershigh.service.intervals.StudyIntervalSyncWire;
import com.runnershigh.service.intervals.StudyIntervalWire;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import java.util.*;
import org.junit.jupiter.api.Test;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class StudyIntervalReadProjectionTest {
    static Map<String,Object> normal(){try(var input=StudyIntervalReadProjectionTest.class.getResourceAsStream("/study-interval-golden.json")){return copy(records(object(json(Objects.requireNonNull(input).readAllBytes())).get("cases")).stream().filter(c->"normal".equals(c.get("name"))).findFirst().orElseThrow().get("input"));}catch(java.io.IOException invalid){throw new IllegalStateException(invalid);}}
    static Map<String,Object> policy(){return map("quality",map("minPresenceObservations",1,"minReceivedCoverage",0,"minPresenceCoverage",0,"minDistinctPeriods",1),"qualityApproved",false,"attention",null,"absence",null);}
    static Object one(Object raw){if(raw instanceof Number n)return n.longValue()==45?1L:raw;if(raw instanceof Map<?,?>){var out=new LinkedHashMap<String,Object>();object(raw).forEach((k,v)->out.put(k,one(v)));return out;}if(raw instanceof List<?> list)return list.stream().map(StudyIntervalReadProjectionTest::one).toList();return raw;}
    static Map<String,Object> part(int i){var b=object(json(encode(normal())));b.put("batchId","batch"+i);b.put("intervalId","interval"+i);long start=ms(object(b.get("period")).get("start"))+i*20_000L; b.put("window",map("start",iso(start),"end",iso(start+20_000)));
        var run=new LinkedHashMap<>(records(b.get("runs")).getFirst());run.putAll(map("firstAt",iso(start),"stepMs",0,"firstSlotOrdinal",i,"count",1,"contiguousToPrevious",i>0,"historyOriginKnown",i==0));b.put("runs",List.of(run));b.put("coverage",one(b.get("coverage")));b.put("summary",one(b.get("summary")));return StudyIntervalWire.batch(b);}
    static MysqlStudyIntervalRepository.Stored stored(Map<String,Object> b){String hash=StudyIntervalWire.contentHash(b);return new MysqlStudyIntervalRepository.Stored(countValue(b.get("revision")),b,hash,StudyIntervalWire.receipt(map("schemaVersion",1,"batchId",b.get("batchId"),"intervalId",b.get("intervalId"),"revision",b.get("revision"),"contentHash",hash,"receivedAt","2026-11-18T00:20:00.000Z")),new MysqlStudyIntervalRepository.Acceptance("a".repeat(64),"registry-v1"));}
    static MysqlStudyIntervalRepository.Recent recent(List<Map<String,Object>> batches,boolean stale){var snapshot=StudyIntervalSyncWire.buildRecent(map("snapshotId","snapshot","scope",pick(object(batches.getFirst().get("scope")),"facilityId","studentId","deviceId"),"policyHash","a".repeat(64)),batches.stream().map(b->map("batch",b,"contentHash",StudyIntervalWire.contentHash(b))).toList(),policy());return new MysqlStudyIntervalRepository.Recent(snapshot,map("schemaVersion",1,"snapshotId","snapshot","contentHash",manifestHash(snapshot),"receivedAt","2026-11-18T00:20:00.000Z"),stale);}
    @Test void allFortyPartialBlocksSurviveOneBaseBucketAndMissingCacheDoesNotHideBase(){var parts=new ArrayList<Map<String,Object>>();for(int i=0;i<40;i++)parts.add(part(i));var p=object(parts.getFirst().get("period"));var result=SessionStudyIntervalReadService.project(p,"student","2026-11-18T01:00:00.000Z",parts.stream().map(StudyIntervalReadProjectionTest::stored).toList(),null,policy());
        assertEquals(40,records(records(result.get("buckets")).getFirst().get("parts")).size());assertEquals(32,records(result.get("buckets")).size());assertEquals("not_received",object(result.get("recent")).get("status"));assertEquals("received",result.get("baseStatus"));assertEquals(40L,object(object(object(result.get("analysis")).get("summary")).get("counts")).get("observationsReceived"));assertNull(result.get("focusValue"));assertEquals("2026-11-18T00:13:00.000Z",result.get("latestObservedAt"));}
    @Test void cacheSourceStaleAndElapsedWallClockAreIndependent(){var b=normal();var p=object(b.get("period"));var rows=List.of(stored(b));var current=SessionStudyIntervalReadService.project(p,"student","2026-11-18T08:00:00.000Z",rows,recent(List.of(b),false),policy());var fresh=object(current.get("recent"));assertEquals(false,fresh.get("sourceStale"));assertEquals(27_900_000L,fresh.get("ageMs"));
        var changed=object(json(encode(b)));changed.put("revision",2);changed.put("batchId","corrected");changed.put("previousRevisionHash",StudyIntervalWire.contentHash(b));changed.put("limitations",List.of("late_revision"));changed=StudyIntervalWire.batch(changed);
        var stale=SessionStudyIntervalReadService.project(p,"student","2026-11-18T08:00:00.000Z",List.of(stored(changed)),recent(List.of(b),false),policy());assertEquals(true,object(stale.get("recent")).get("sourceStale"));assertEquals(45L,object(object(object(stale.get("analysis")).get("summary")).get("counts")).get("observationsReceived"));}
    @Test void namedNoDataContainsWholeConfiguredAxisAndNoInventedAnalysis(){var p=object(normal().get("period"));var result=SessionStudyIntervalReadService.project(p,"student","2026-11-18T00:20:00.000Z",List.of(),null,policy());assertEquals("not_received",result.get("baseStatus"));assertNull(result.get("analysis"));assertNull(result.get("latestObservedAt"));assertNull(result.get("latestReceivedAt"));assertEquals("not_received",records(result.get("buckets")).get(1).get("status"));assertEquals("not_yet_due",records(result.get("buckets")).get(2).get("status"));}
    @Test void exactRequestRequiresRealDateAndVersionedKeyset(){assertTrue(SessionStudyIntervalReadService.valid("f","2026-11-18",null,null,50,null));for(String date:List.of("2026-02-30","yesterday","2026-1-1"))assertFalse(SessionStudyIntervalReadService.valid("f",date,null,null,25,null));assertFalse(SessionStudyIntervalReadService.valid("f","2026-11-18",null,"s",25,null));assertFalse(SessionStudyIntervalReadService.valid("f","2026-11-18",null,null,51,null));assertFalse(SessionStudyIntervalReadService.valid("f","2026-11-18","s",null,1,"directory-v1"));}
    static void capacity(Runnable action){assertEquals("Capacity",assertThrows(RuntimeException.class,action::run).getClass().getSimpleName());}
    @Test void responseSnapshotUsesOnlyDailyAnalysisArrayExceptions(){
        var many=Collections.nCopies(2049,null);capacity(()->SessionStudyIntervalReadService.requireResponseCapacity(map("other",many)));
        SessionStudyIntervalReadService.requireResponseCapacity(map("observation",map("analysis",map("episodes",many,"findings",List.of(map("episodeKeys",many))))));
        capacity(()->SessionStudyIntervalReadService.requireResponseCapacity(map("observation",map("recent",map("episodes",many)))));
        capacity(()->SessionStudyIntervalReadService.requireResponseCapacity(map("observation",map("analysis",map("episodes",Collections.nCopies(SessionStudyIntervalReadService.MAX_DAILY_EPISODES+1,null))))));
    }
    @Test void responseByteNodeDepthAndStringLimitsRetainExactBoundaries(){
        var nodes=new ArrayList<Object>();for(int i=0;i<244;i++)nodes.add(Collections.nCopies(2048,null));var last=new ArrayList<>(Collections.nCopies(42,null));nodes.add(last);
        SessionStudyIntervalReadService.requireResponseCapacity(nodes);last.add(null);capacity(()->SessionStudyIntervalReadService.requireResponseCapacity(nodes));
        Object deep=null;for(int i=0;i<24;i++)deep=List.of(deep==null?map():deep);SessionStudyIntervalReadService.requireResponseCapacity(deep);var tooDeep=List.of(deep);capacity(()->SessionStudyIntervalReadService.requireResponseCapacity(tooDeep));
        var exact=new ArrayList<>(Collections.nCopies(2048,"a".repeat(2045)));exact.set(0,"a".repeat(2044));assertEquals(4_194_304,encode(exact).getBytes(java.nio.charset.StandardCharsets.UTF_8).length);SessionStudyIntervalReadService.requireResponseCapacity(exact);exact.set(0,"a".repeat(2045));capacity(()->SessionStudyIntervalReadService.requireResponseCapacity(exact));
        capacity(()->SessionStudyIntervalReadService.requireResponseCapacity("a".repeat(2049)));
        SessionStudyIntervalReadService.requireResponseCapacity(Collections.nCopies(682,"한".repeat(2048)));capacity(()->SessionStudyIntervalReadService.requireResponseCapacity(Collections.nCopies(683,"한".repeat(2048))));
    }
    @Test void mergeSampleRowAndOperatingPeriodExcessIsCapacityBeforeMerge(){
        var b=normal();var p=object(b.get("period"));var run=new LinkedHashMap<>(records(b.get("runs")).getFirst());run.put("count",200001);var malformed=new LinkedHashMap<>(b);malformed.put("runs",List.of(run));
        capacity(()->SessionStudyIntervalReadService.project(p,"student","2026-11-18T08:00:00.000Z",List.of(new MysqlStudyIntervalRepository.Stored(1,malformed,stored(b).contentHash(),stored(b).receipt(),stored(b).acceptance())),null,policy()));
        capacity(()->SessionStudyIntervalReadService.project(p,"student","2026-11-18T08:00:00.000Z",Collections.nCopies(1025,stored(b)),null,policy()));
        var longPeriod=new LinkedHashMap<>(p);longPeriod.put("end",iso(ms(p.get("start"))+172800001));capacity(()->SessionStudyIntervalReadService.project(longPeriod,"student","2026-11-18T08:00:00.000Z",List.of(),null,policy()));
    }
    @Test void onlyDailySummaryAndEpisodeFindingPeriodPathsAllowUpTo2880(){
        var periods=Collections.nCopies(2880,"period");
        SessionStudyIntervalReadService.requireResponseCapacity(map("observation",map("analysis",map("summary",map("periodMetrics",periods),"episodes",List.of(map("periodKeys",periods)),"findings",List.of(map("periodKeys",periods))))));
        var excess=Collections.nCopies(2881,"period");
        for(var analysis:List.of(map("summary",map("periodMetrics",excess)),map("episodes",List.of(map("periodKeys",excess))),map("findings",List.of(map("periodKeys",excess)))))capacity(()->SessionStudyIntervalReadService.requireResponseCapacity(map("observation",map("analysis",analysis))));
        capacity(()->SessionStudyIntervalReadService.requireResponseCapacity(map("observation",map("analysis",map("other",map("periodMetrics",periods))))));
        capacity(()->SessionStudyIntervalReadService.requireResponseCapacity(map("observation",map("recent",map("summary",map("periodMetrics",periods))))));
    }

}
