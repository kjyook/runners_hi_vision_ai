package com.runnershigh.service.aggregation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Actual old TypeScript oracle plus explicit observation-history regressions; no DB/model/HTTP. */
class AggregationEpisodesTest {
    static Map<String,Object> changed(Map<String,Object> value,Object...fields){var result=new LinkedHashMap<>(value);for(int i=0;i<fields.length;i+=2)result.put((String)fields[i],fields[i+1]);return copy(result);}
    static String at(long minutes){return Instant.parse("2026-11-03T00:00:00.000Z").plusSeconds(minutes*60).toString().replace("Z",".000Z");}
    static Map<String,Object> row(long minute,String person,boolean origin){return map("key","capture-"+minute,"kind","observation","at",at(minute),
        "capture",map("submission",map("sessionId","session","captureId","capture-"+minute,"imageRef",map("evidenceId","photo-"+minute,"contentHash","a".repeat(64)))),
        "hasReceivedObservation",true,"targetEligible",true,"status","eligible","factors",map("person_visible",person,"phone_interaction","no","desk_resting","no"),
        "inWindow",true,"withinDay",true,"operatingDayKey","2026-11-03","continuityKey","continuity","contiguousToPrevious",!origin,"historyOriginKnown",origin,"authorizedPhoneStudy",false,"exclusionReasons",List.of());}
    static Map<String,Object> input(List<Map<String,Object>> rows){return map("studentId","student","period",map("facilityId","facility","serviceDate","2026-11-03","start",at(0)),"window",map("start",at(0),"end",at(180)),"dataCutoff",at(181),"rows",rows,
        "policy",map("periodMinutes",30,"qualityEvidenceRef","test-only","modelQuality","research_validated","mode","research","focus",map("minReturnObservations",2,"minReturnSpanMs",60000,"graceMs",900000),"attention",null));}
    static List<Map<String,Object>> rows(Map<String,Object> value,String field){return ((List<?>)value.get(field)).stream().map(com.runnershigh.service.observations.ObservationValues::object).toList();}
    @Test void allOriginalTypescriptEpisodeCasesAgreeExactly()throws Exception {
        var resource=AggregationEpisodesTest.class.getResourceAsStream("/aggregation-golden.json");
        var corpus=object(json(resource==null?Files.readString(Path.of("src/test/resources/aggregation-golden.json")):new String(resource.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8)));
        int checked=0;for(var raw:(List<?>)corpus.get("cases")){var c=object(raw);if(!Objects.equals(c.get("kind"),"episodes"))continue;
            var args=(List<?>)c.get("args");var source=copy(args.getFirst());String before=encode(source);
            if(c.containsKey("throws"))assertThrows(RuntimeException.class,()->AggregationEpisodes.analyze(source),(String)c.get("name"));
            else assertEquals(freeze(c.get("expected")),AggregationEpisodes.analyze(source),(String)c.get("name"));
            assertEquals(before,encode(source));checked++;
        }assertEquals(42,checked);
    }
    @Test void exactlyFifteenMinutesIsGraceAndOnlyLaterObservationsAreCharged(){
        var result=AggregationEpisodes.analyze(input(List.of(row(0,"no",true),row(15,"no",false),row(16,"no",false))));
        assertEquals(List.of("grace","grace","charged"),rows(result,"absence").stream().map(r->r.get("disposition")).toList());
        assertEquals(at(0),rows(result,"absence").getLast().get("originObservedAt"));
    }
    @Test void isolatedPresenceDoesNotEstablishReturnOrResetGrace(){
        var result=AggregationEpisodes.analyze(input(List.of(row(0,"no",true),row(16,"no",false),row(17,"yes",false),row(18,"no",false))));
        assertEquals("charged",rows(result,"absence").getLast().get("disposition"));assertEquals(at(0),rows(result,"absence").getLast().get("originObservedAt"));
    }
    @Test void actualMissingRowBreaksAbsenceContinuity(){
        var missing=changed(row(16,"unknown",false),"kind","missing","capture",null,"hasReceivedObservation",false,"status","missing","factors",null);
        var result=AggregationEpisodes.analyze(input(List.of(row(0,"no",true),missing,row(17,"no",false))));
        assertEquals("unknown",rows(result,"absence").getLast().get("disposition"));assertNull(rows(result,"absence").getLast().get("originObservedAt"));
    }
    @Test void dayAndWindowBoundariesCannotIssueNewGrace(){
        var first=changed(row(0,"no",true),"inWindow",false,"withinDay",false,"operatingDayKey","2026-11-02");
        var current=row(16,"no",false);var source=changed(input(List.of(first,current)),"window",map("start",at(10),"end",at(180)));
        var result=AggregationEpisodes.analyze(source);assertEquals(1,rows(result,"absence").size());assertEquals("charged",rows(result,"absence").getFirst().get("disposition"));assertEquals(at(0),rows(result,"absence").getFirst().get("originObservedAt"));
    }
    @Test void oneLongEpisodeAcrossManyPeriodsIsNotRepeatedEpisodes(){
        var source=input(List.of(row(0,"yes",true),row(31,"yes",false),row(61,"yes",false)).stream().map(r->changed(r,"factors",changed(object(r.get("factors")),"phone_interaction","yes"))).toList());
        var rule=map("minObservations",2,"minSpanMs",60000,"prolongedSpanMs",900000,"minEpisodesForRepeat",2,"minPeriodsForRepeat",2);
        var attention=map("version","test-attention","rules",map("absence_observed",rule,"phone_interaction_observed",rule,"desk_resting_observed",rule));
        source=changed(source,"policy",changed(object(source.get("policy")),"attention",attention));var result=AggregationEpisodes.analyze(source);
        assertEquals(1,rows(result,"episodes").size());assertEquals(1,rows(result,"findings").size());assertEquals("single_prolonged",rows(result,"findings").getFirst().get("kind"));
        assertEquals(3,((List<?>)rows(result,"findings").getFirst().get("periodKeys")).size());
    }
    @Test void authorizedPhoneAndUnverifiedQualityNeverCreateManagementFindings(){
        var phone=changed(row(0,"yes",true),"factors",map("person_visible","yes","phone_interaction","yes","desk_resting","no"),"authorizedPhoneStudy",true);
        var result=AggregationEpisodes.analyze(input(List.of(phone,changed(phone,"at",at(30),"historyOriginKnown",false,"contiguousToPrevious",true))));assertTrue(rows(result,"episodes").isEmpty());assertTrue(rows(result,"findings").isEmpty());
        var allowed=changed(phone,"authorizedPhoneStudy",false);var later=changed(allowed,"at",at(30),"historyOriginKnown",false,"contiguousToPrevious",true);
        var source=input(List.of(allowed,later));var rule=map("minObservations",2,"minSpanMs",60000,"prolongedSpanMs",900000,"minEpisodesForRepeat",2,"minPeriodsForRepeat",2);
        source=changed(source,"policy",changed(object(source.get("policy")),"modelQuality","unverified","attention",map("version","test","rules",map("absence_observed",rule,"phone_interaction_observed",rule,"desk_resting_observed",rule))));
        var unverified=AggregationEpisodes.analyze(source);assertEquals("limited",rows(unverified,"episodes").getFirst().get("status"));assertTrue(rows(unverified,"findings").isEmpty());
        assertThrows(UnsupportedOperationException.class,()->((List<Object>)result.get("limitations")).add("changed"));
    }
}
