package com.runnershigh.service.reports;

import com.runnershigh.service.aggregation.*;
import com.runnershigh.service.observations.MysqlObservationRepository;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.reports.ReportPublicationEngineTest.change;

/** Pure source orchestration seam. Genuine job/SQL/roster correctness is tested separately. */
class MysqlReportInputTest {
    static class Fixture implements AutoCloseable,MysqlReportInput.Boundary {
        final ReportPublicationEngineTest.Fixture f=new ReportPublicationEngineTest.Fixture();
        final ReportInputConfiguration config=new ReportInputConfiguration(f.schedule,f.input.get("policy"),f.evidencePolicy);
        final MysqlObservationRepository.BatchLimits budget=new MysqlObservationRepository.BatchLimits(100,100,10000);
        final MysqlReportInput reader=new MysqlReportInput(this,config,budget);String hash=config.policyHash();boolean inside,wrongCutoff,rosterMissing,producersMissing,auxFailure;int calls;
        Fixture()throws Exception{}
        Map<String,Object> query(){return map("period",config.period(),"dataCutoff",f.schedule.get("firstDataCutoff"));}
        public <T>T execute(String facility,String date,Function<MysqlReportInput.Access,T>op){assertFalse(inside);assertEquals("facility-a",facility);assertEquals("2026-11-03",date);inside=true;try{return op.apply(new MysqlReportInput.Access(){
            public String now(){assertTrue(inside);return "2026-11-03T13:00:00.000Z";}public String policyHash(){assertTrue(inside);return hash;}
            public List<Map<String,Object>> roster(String cutoff){assertTrue(inside);calls++;return rosterMissing?List.of(map("status","unavailable","facilityId",facility,"reason","not_loaded")):records(f.input.get("rosterPages"));}
            public MysqlObservationRepository.BatchSnapshot observations(String cutoff,MysqlObservationRepository.BatchLimits limits){assertTrue(inside);assertSame(budget,limits);calls++;return new MysqlObservationRepository.BatchSnapshot(1,wrongCutoff?"2026-11-03T12:59:00.000Z":cutoff,records(f.input.get("captures")),records(f.input.get("observations")),records(object(f.input.get("sessions")).get("events")));}
            public MysqlReportInput.AuxiliarySnapshot auxiliary(Map<String,Object>p,String cutoff){assertTrue(inside);calls++;if(auxFailure)throw new IllegalStateException("aux_provider_unavailable");return producersMissing?new MysqlReportInput.AuxiliarySnapshot(null,List.of(),null,List.of()):new MysqlReportInput.AuxiliarySnapshot(records(f.input.get("plans")),records(object(f.input.get("sessions")).get("activeConfirmations")),(String)object(f.input.get("sessions")).get("completeFrom"),records(f.input.get("context")));}
        });}finally{inside=false;}}
        Map<String,Object> read(){return object(reader.read(query()));}
        public void close(){f.close();}
    }
    @Test void sourceMaterializesAllCollectionsInOneScopedBoundaryAndKeepsAggregationMeaning()throws Exception{try(var h=new Fixture()){
        var input=h.read();assertEquals(3,h.calls);assertEquals(true,AggregationInput.validate(input).get("ok"));
        var expected=change(h.f.input,"dataCutoff",h.query().get("dataCutoff"),"sessions",change(object(h.f.input.get("sessions")),"receivedAt",h.query().get("dataCutoff")));
        assertEquals(canonical(StudyAggregator.aggregate(expected)),canonical(StudyAggregator.aggregate(input)));assertThrows(UnsupportedOperationException.class,()->input.put("captures",List.of()));
    }}
    @Test void matchingPolicyIdentityUsesExactlyThePublisherFormula()throws Exception{try(var h=new Fixture()){
        assertEquals(manifestHash(map("period",h.f.schedule.get("period"),"firstDataCutoff",h.f.schedule.get("firstDataCutoff"),"supplementDataCutoff",h.f.schedule.get("supplementDataCutoff"),"aggregationPolicy",h.f.input.get("policy"),"evidencePolicy",h.f.evidencePolicy,"templateVersion",ReportRenderer.TEMPLATE_VERSION)),h.config.policyHash());
        h.hash="b".repeat(64);assertThrows(IllegalStateException.class,h::read);assertEquals(0,h.calls);
    }}
    @Test void callerCannotReplacePeriodCutoffOrInjectPrincipal()throws Exception{try(var h=new Fixture()){
        for(var bad:List.of(change(h.query(),"dataCutoff","2026-11-03T12:59:00.000Z"),change(h.query(),"period",change(h.config.period(),"facilityId","another")),change(h.query(),"principal",map("role","facility_admin"))))assertThrows(IllegalArgumentException.class,()->h.reader.read(bad));assertEquals(0,h.calls);
    }}
    @Test void missingProducersRemainUnknownRatherThanInferredFromPhotos()throws Exception{try(var h=new Fixture()){
        h.producersMissing=true;var input=h.read();assertNull(input.get("plans"));var sessions=object(input.get("sessions"));assertNull(sessions.get("completeFrom"));assertEquals(List.of(),sessions.get("activeConfirmations"));assertEquals(h.f.input.get("captures"),input.get("captures"));assertEquals(true,AggregationInput.validate(input).get("ok"));
    }}
    @Test void failedContextProviderCannotBecomeEmptySuccessfulContext()throws Exception{try(var h=new Fixture()){h.auxFailure=true;assertThrows(IllegalStateException.class,h::read);assertEquals(3,h.calls);}}
    @Test void absentHistoricalRosterStopsPublicationInsteadOfReportingNoStudents()throws Exception{try(var h=new Fixture()){h.rosterMissing=true;var aggregate=StudyAggregator.aggregate(h.read());assertEquals("roster_unavailable",aggregate.get("status"));}}
    @Test void differentReceiptSnapshotIsRejected()throws Exception{try(var h=new Fixture()){h.wrongCutoff=true;assertThrows(IllegalStateException.class,h::read);assertEquals(2,h.calls);}}
    @Test void configurationAndAuxiliaryRecordsDetachInputsAndNoAutomaticActivation()throws Exception{try(var h=new Fixture()){
        var raw=new LinkedHashMap<>(h.f.schedule);var c=new ReportInputConfiguration(raw,h.f.input.get("policy"),null);raw.put("firstDataCutoff","2026-11-03T00:00:00.000Z");assertEquals(h.f.schedule,c.schedule());assertThrows(UnsupportedOperationException.class,()->c.period().put("start","changed"));
        assertFalse(MysqlReportInput.class.isAnnotationPresent(org.springframework.stereotype.Service.class));assertThrows(IllegalArgumentException.class,()->new ReportInputConfiguration(h.f.schedule,change(object(h.f.input.get("policy")),"scope","window"),null));assertThrows(NullPointerException.class,()->new MysqlReportInput(null,null,null,h.config,h.budget,null));
    }}
}
