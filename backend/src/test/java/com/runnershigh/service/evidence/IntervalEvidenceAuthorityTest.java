package com.runnershigh.service.evidence;

import java.util.*;
import com.runnershigh.service.intervals.*;
import com.runnershigh.service.observations.*;
import com.runnershigh.service.reports.ReportInputConfiguration;
import org.junit.jupiter.api.Test;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class IntervalEvidenceAuthorityTest {
    Map<String,Object> fixture(String name)throws Exception {try(var in=getClass().getResourceAsStream("/study-interval-golden.json")){return records(object(json(Objects.requireNonNull(in).readAllBytes())).get("cases")).stream().filter(c->Objects.equals(c.get("name"),name)).findFirst().orElseThrow();}}
    record Prepared(List<MysqlStudyIntervalRepository.Stored> sources,Map<String,Object> scope,Map<String,Object> ref,StudyIntervalPolicyRegistry.Entry policy){}
    Prepared prepared(String name,String episodeOverride,String atOverride,String reasonOverride)throws Exception {
        var c=fixture(name);var batches=new ArrayList<>(records(c.get("input")));var merged=StudyIntervalAggregation.merge(batches,c.get("policy"));var episode=records(merged.get("episodes")).getFirst();String at=atOverride==null?(String)episode.get("firstObservedAt"):atOverride;
        int index=0;for(int n=0;n<batches.size();n++){var w=object(batches.get(n).get("window"));if(compare(at,w.get("start"))>=0&&compare(at,w.get("end"))<0){index=n;break;}}
        Map<String,Object> b=new LinkedHashMap<>(batches.get(index));b.put("candidates",List.of(map("evidenceId","selected","captureId","capture","contentHash","c".repeat(64),"mimeType","image/jpeg","byteSize",5,"capturedAt",at,"reason",reasonOverride==null?episode.get("reason"):reasonOverride,"episodeKey",episodeOverride==null?episode.get("episodeKey"):episodeOverride)));b=StudyIntervalWire.batch(b);batches.set(index,b);
        var period=object(b.get("period"));var schedule=map("period",period,"firstDataCutoff",period.get("end"),"supplementDataCutoff",period.get("end"));var analysis=object(c.get("policy"));var aggregate=map("version","fixture-aggregate","scope","day","mode","research","modelQuality","unverified","qualityEvidenceRef",null,"periodMinutes",10,"maxExpectedSlots",10000,"quality",analysis.get("quality"),"focus",null,"attention",null);
        var policy=new StudyIntervalPolicyRegistry.Entry(new ReportInputConfiguration(schedule,aggregate,null),analysis);
        var sources=new ArrayList<MysqlStudyIntervalRepository.Stored>();for(int n=0;n<batches.size();n++){var body=batches.get(n);String hash=StudyIntervalWire.contentHash(body);var receipt=map("schemaVersion",1,"intervalId",body.get("intervalId"),"revision",body.get("revision"),"batchId",body.get("batchId"),"contentHash",hash,"receivedAt",period.get("end"));sources.add(new MysqlStudyIntervalRepository.Stored(n+1,body,hash,receipt,new MysqlStudyIntervalRepository.Acceptance(policy.report().policyHash(),"fixture-registry-v1")));}
        var ref=pick(sources.get(index).receipt(),"intervalId","revision","batchId","contentHash");return new Prepared(sources,pick(object(b.get("scope")),"facilityId","studentId","deviceId"),ref,policy);
    }
    @Test void repeatedPhoneUsesActualAcknowledgedRunAndServerEpisode()throws Exception {var p=prepared("legacy:repeated-phone-in-distinct-periods",null,null,null);var chosen=IntervalEvidenceAuthority.candidates(p.sources,p.ref,p.scope,p.policy);assertEquals(1,chosen.size());assertEquals("phone_interaction_observed",chosen.getFirst().value().get("reason"));}
    @Test void wrongHashDeviceEpisodeReasonOrNonCaptureTimestampFailsClosed()throws Exception {
        var p=prepared("legacy:repeated-phone-in-distinct-periods",null,null,null);var wrong=new LinkedHashMap<>(p.ref);wrong.put("contentHash","b".repeat(64));assertTrue(IntervalEvidenceAuthority.candidates(p.sources,wrong,p.scope,p.policy).isEmpty());var scope=new LinkedHashMap<>(p.scope);scope.put("deviceId","other");assertTrue(IntervalEvidenceAuthority.candidates(p.sources,p.ref,scope,p.policy).isEmpty());
        for(var invalid:List.of(prepared("legacy:repeated-phone-in-distinct-periods","forged",null,null),prepared("legacy:repeated-phone-in-distinct-periods",null,null,"absence_observed"))){assertTrue(IntervalEvidenceAuthority.candidates(invalid.sources,invalid.ref,invalid.scope,invalid.policy).isEmpty());}
        var first=object(records(p.sources.getFirst().body().get("candidates")).isEmpty()?p.sources.stream().flatMap(s->records(s.body().get("candidates")).stream()).findFirst().orElseThrow():records(p.sources.getFirst().body().get("candidates")).getFirst());String at=iso(ms(first.get("capturedAt"))+1);var between=prepared("legacy:repeated-phone-in-distinct-periods",null,at,null);assertTrue(IntervalEvidenceAuthority.candidates(between.sources,between.ref,between.scope,between.policy).isEmpty());
    }
    @Test void lonePhoneAndHeadDownNeverBecomeAutomaticCandidates()throws Exception {var p=prepared("legacy:joint-behavior-and-inconsistent",null,null,null);assertTrue(IntervalEvidenceAuthority.candidates(p.sources,p.ref,p.scope,p.policy).isEmpty());}
}
