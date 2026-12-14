package com.runnershigh.service.reports;

import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.reports.ReportPublicationEngineTest.*;

/** Actual aggregation -> rendering -> engine -> job transaction -> SQL adapter -> selected-image ledger.
 * SQL is scripted and interactive session contexts are fixtures. No driver/DB/real auth/HTTP is claimed. */
class ReportMysqlCompositionTest {
    static class Setup implements AutoCloseable {
        final Fixture f=new Fixture();final ReportRepositoryTest.Store store=new ReportRepositoryTest.Store();final javax.sql.DataSource ds=store.source();
        final ReportRepositoryTest.Script jdbc=new ReportRepositoryTest.Script(ds,store);final AtomicReference<ReportJobRegistry> registry=new AtomicReference<>();
        final ReportJobTransactions jobs;final MysqlReportPublicationRepository repository;final ReportPublicationEngine engine;String metadataMode="valid";boolean revokeAtMetadata;int dispatches;
        Setup()throws Exception{
            var hash=manifestHash(map("period",f.schedule.get("period"),"firstDataCutoff",f.schedule.get("firstDataCutoff"),"supplementDataCutoff",f.schedule.get("supplementDataCutoff"),"aggregationPolicy",f.input.get("policy"),"evidencePolicy",f.evidencePolicy,"templateVersion",ReportRenderer.TEMPLATE_VERSION));
            registry.set(new ReportJobRegistry("jobs-v1",List.of(map("jobId","test-job","facilityId","facility-a","serviceDate","2026-11-03","policyHash",hash,"validFrom","2026-11-03T12:00:00.000Z","validUntil","2026-11-04T13:00:00.000Z"))));
            jobs=new ReportJobTransactions(jdbc,new DataSourceTransactionManager(ds),f.clock,registry::get);repository=new MysqlReportPublicationRepository(jdbc,jobs);
            engine=new ReportPublicationEngine(new ReportPublicationEngine.Ports(f.clock,query->change(f.input,"dataCutoff",query.get("dataCutoff")),repository,new ReportPublicationEngine.Evidence(){
                public Object resolveMetadata(List<Map<String,Object>> values,ReportEvidenceCalls.Cancellation token){assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());if(revokeAtMetadata)registry.set(new ReportJobRegistry("revoked",List.of()));if(metadataMode.equals("missing"))return List.of();return values.stream().map(c->map("facilityId",c.get("facilityId"),"studentId",c.get("studentId"),"captureId",c.get("captureId"),"deviceId",c.get("deviceId"),"evidenceId",c.get("evidenceId"),"contentHash",c.get("contentHash"),"byteSize",100,"mimeType","image/jpeg")).toList();}
                public Object dispatch(List<Map<String,Object>> values,ReportEvidenceCalls.Cancellation token){assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());dispatches+=values.size();return values.stream().map(c->map("intentId",c.get("intentId"),"status","request_registered","requestId","request-"+c.get("intentId"))).toList();}
            }),f.calls);
        }
        Map<String,Object> run(String slot){return engine.run(f.request(slot,f.evidencePolicy));}
        public void close(){f.close();}
    }
    @Test void actualEngineCommitsThroughJobAndSqlAdaptersThenReloadsImmutableRevision()throws Exception{try(var s=new Setup()){
        var first=s.run("first_22");assertEquals("published",first.get("status"));var bundle=object(first.get("bundle"));assertEquals(bundle,s.repository.getLatest("facility-a","2026-11-03"));assertEquals(1,s.store.table("bundle").size());assertEquals(records(bundle.get("reports")).size(),s.store.table("student").size());assertEquals(2,s.store.table("intent").size());assertEquals(2,s.dispatches);
        var reloaded=new MysqlReportPublicationRepository(s.jdbc,s.jobs);assertEquals(bundle,reloaded.getRevision("facility-a","2026-11-03",1));assertEquals("duplicate",s.run("first_22").get("status"));s.f.clock.at=Instant.parse("2026-11-03T17:00:00.000Z");assertEquals("unchanged",s.run("supplement_02").get("status"));assertEquals(1,s.store.table("bundle").size());assertEquals(2,s.store.table("slot").size());assertEquals(bundle,reloaded.getLatest("facility-a","2026-11-03"));
    }}
    @Test void engineWriteFailureLeavesNoBundleDocumentSelectionOrIntentAndRetryIsAtomic()throws Exception{try(var s=new Setup()){
        s.store.failMutation="INSERT INTO rhv_report_slot";var failed=s.run("first_22");assertEquals("retryable_error",failed.get("status"));assertTrue(s.store.tables.values().stream().allMatch(Map::isEmpty));assertEquals(0,s.dispatches);assertTrue(s.store.rollbacks>0);
        s.store.failMutation=null;assertEquals("published",s.run("first_22").get("status"));assertEquals(1,s.store.table("bundle").size());assertEquals(1,s.store.table("slot").size());
    }}
    @Test void lateSelectionAndExactBindingAreReadFromPersistedLedgerWithoutRewritingReport()throws Exception{try(var s=new Setup()){
        s.metadataMode="missing";var first=s.run("first_22");assertEquals("published",first.get("status"));var bundle=object(first.get("bundle"));assertTrue(s.store.table("intent").isEmpty());assertEquals(1,s.repository.listPendingEvidenceSelections("facility-a","2026-11-03").size());
        s.metadataMode="valid";s.engine.dispatchPending("facility-a","2026-11-03",1000,true);assertEquals(2,s.store.table("intent").size());assertEquals(bundle,s.repository.getLatest("facility-a","2026-11-03"));assertTrue(records(bundle.get("evidenceSelections")).stream().allMatch(r->((List<?>)r.get("intentIds")).isEmpty()));
        var row=s.store.table("intent").values().iterator().next();var intent=ReportLedger.intentRow(row);var binding=ReportLedger.binding(intent);var usage=map("purpose","teacher_evidence","targetRef",map("kind","report","reportId",intent.get("reportId"),"revision",intent.get("reportRevision")));
        new TransactionTemplate(new DataSourceTransactionManager(s.ds)).execute(status->{var ctx=ReportRepositoryTest.context(s.jdbc,"2026-11-03T13:00:00.000Z","evidence.read","facility-a",(String)intent.get("studentId"));assertTrue(s.repository.selected(ctx,binding,usage));assertFalse(s.repository.selected(ctx,change(binding,"deviceId","different_device"),usage));assertFalse(s.repository.selected(ctx,change(binding,"captureId","different_capture"),usage));return null;});
    }}
    @Test void registryRevokedByExternalMetadataPhaseCannotCommitAnyReportOrSelectedImage()throws Exception{try(var s=new Setup()){
        var original=s.registry.get();s.revokeAtMetadata=true;var denied=s.run("first_22");assertEquals("retryable_error",denied.get("status"));assertTrue(s.store.tables.values().stream().allMatch(Map::isEmpty));assertEquals(0,s.dispatches);
        s.revokeAtMetadata=false;s.registry.set(original);assertEquals("published",s.run("first_22").get("status"));assertEquals(1,s.store.table("bundle").size());
    }}
}
