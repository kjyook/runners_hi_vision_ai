package com.runnershigh.service.reports;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.auth.AccountPrincipal;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.access.AccessDeniedException;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.reports.ReportPublicationEngineTest.*;

/** Actual renderer/aggregation/publication/read composition over explicit memory and authority fixtures. */
class ReportApplicationTest {
    static final AccountPrincipal ACTOR=new AccountPrincipal("teacher","teacher",1,Instant.parse("2026-11-03T12:00:00Z"));
    static final HttpSession SESSION=new MockHttpSession();
    static final Map<String,Object> QUERY=map("facilityId","facility-a","serviceDate","2026-11-03","studentId",null,"revision",null);
    static class ReadBoundary implements SessionReportReadService.Boundary {
        AccessDecision.Allowed grant=(AccessDecision.Allowed)AccessDecision.students("teacher","directory-v1","facility-a",List.of("student-a"));
        Map<String,Object> bundle;boolean authorized=true;int reads;Runnable afterRead=()->{};
        public <T>T execute(AccountPrincipal actor,HttpSession session,String facility,String student,Function<SessionReportReadService.Access,T> operation){
            assertSame(ACTOR,actor);assertSame(SESSION,session);assertEquals("facility-a",facility);if(!authorized)throw new AccessDeniedException("forbidden");var initial=grant.scope();
            T result=operation.apply(new SessionReportReadService.Access(){public AccessDecision.Allowed authorization(){return grant;}public Map<String,Object> latest(String date){reads++;afterRead.run();return bundle;}public Map<String,Object> revision(String date,long revision){reads++;afterRead.run();return revision==countValue(object(bundle.get("facility")).get("revision"))?bundle:null;}public Map<String,Object> studentRevision(String date,String reportId,long revision){reads++;afterRead.run();return records(bundle.get("reports")).stream().anyMatch(r->Objects.equals(r.get("reportId"),reportId)&&countValue(r.get("revision"))==revision&&Objects.equals(object(r.get("facts")).get("studentId"),student))?bundle:null;}});
            if(!authorized||!Objects.equals(initial,grant.scope()))throw new AccessDeniedException("forbidden");return result;
        }
    }
    static Map<String,Object> published(Fixture fixture,Object policy){var result=fixture.run("first_22",policy);assertEquals("published",result.get("status"));return object(result.get("bundle"));}
    @Test void everySuccessfulActualTypescriptPublicationBundlePassesStoredBoundary()throws Exception {
        int checked=0;for(var c:records(golden().get("cases"))){var expected=object(c.get("expected"));if(expected.containsKey("bundle")){var bundle=ReportRecords.bundle(expected.get("bundle"));assertEquals(freeze(expected.get("bundle")),bundle);checked++;}}
        assertTrue(checked>20);
    }
    @Test void actualRendererFactPathsAndSelectionIntentsRemainBoundToPublishedDocument()throws Exception {try(var f=new Fixture()){
        var bundle=published(f,f.evidencePolicy);assertEquals(bundle,ReportRecords.bundle(bundle));
        for(var doc:records(bundle.get("reports"))){assertEquals(doc,ReportRecords.document(doc));for(var sentence:records(object(doc.get("content")).get("sentences")))for(String path:strings(sentence.get("factPaths")))assertTrue(ReportRecords.factPathExists(doc,path),path);}
        assertFalse(f.repo.intents.isEmpty());for(var entry:f.repo.intents.values()){var intent=ReportRecords.intent(entry.get("intent"));assertTrue(ReportRecords.matchesIntent(bundle,intent));var wrong=new LinkedHashMap<>(intent);wrong.put("captureId","unselected_capture");assertFalse(ReportRecords.matchesIntent(bundle,wrong));}
        for(var work:f.repo.work.values())assertEquals(work,ReportRecords.selection(work));
    }}
    @Test void missingSupportingFactsBrokenSentenceAndWrongReportScopeAreRejected()throws Exception {try(var f=new Fixture()){
        var bundle=published(f,null);var raw=object(json(encode(bundle)));var doc=object(((List<?>)raw.get("reports")).getFirst());object(doc.get("content")).remove("supportingFacts");assertThrows(IllegalStateException.class,()->ReportRecords.bundle(raw));
        var changed=object(json(encode(bundle)));var report=object(((List<?>)changed.get("reports")).getFirst());var sentence=object(((List<?>)object(report.get("content")).get("sentences")).getFirst());sentence.put("factPaths",List.of("facts.private_path"));assertThrows(IllegalStateException.class,()->ReportRecords.bundle(changed));assertFalse(ReportRecords.factPathExists(report,"../../private"));
        var wrong=object(json(encode(bundle)));object(object(((List<?>)wrong.get("reports")).getFirst()).get("facts")).put("studentId","other_student");assertThrows(IllegalStateException.class,()->ReportRecords.bundle(wrong));
    }}
    @Test void metadataRecoveryAddsSelectionProofWithoutChangingOriginalReportOrItsInitialSnapshot()throws Exception {try(var f=new Fixture()){
        f.metadataMode="missing";var bundle=published(f,f.evidencePolicy);assertTrue(f.repo.intents.isEmpty());var body=encode(bundle);f.metadataMode="valid";f.engine.dispatchPending("facility-a","2026-11-03",1000,true);
        assertFalse(f.repo.intents.isEmpty());assertEquals(body,encode(f.repo.getLatest("facility-a","2026-11-03")));assertTrue(records(bundle.get("evidenceSelections")).stream().allMatch(s->((List<?>)s.get("intentIds")).isEmpty()));
        for(var entry:f.repo.intents.values()){var intent=object(entry.get("intent"));assertTrue(ReportRecords.matchesIntent(bundle,intent));var work=f.repo.work.values().stream().filter(w->Objects.equals(object(w.get("work")).get("facilityRevision"),intent.get("facilityRevision"))).findFirst().orElseThrow();ReportLedger.intentSelection(intent,work);}
    }}
    @Test void teacherProjectionRecomputesOnlyAssignedCountsAndNeverReturnsHiddenRosterOrPolicies()throws Exception {try(var f=new Fixture()){
        var b=new ReadBoundary();b.bundle=published(f,f.evidencePolicy);var service=new SessionReportReadService(b);var result=service.read(ACTOR,SESSION,QUERY);assertEquals("available",result.get("status"));var view=object(result.get("report"));assertEquals("assigned_students",view.get("scope"));assertEquals(1L,object(view.get("counts")).get("rosterStudents"));assertEquals(List.of("student-a"),records(view.get("students")).stream().map(s->s.get("studentId")).toList());assertFalse(encode(result).contains("student-b"));assertFalse(encode(result).contains("teacherAccountIds"));assertFalse(view.containsKey("metadata"));assertFalse(view.containsKey("roster"));
        b.grant=(AccessDecision.Allowed)AccessDecision.facility("admin","directory-v1","facility-a");var admin=service.read(ACTOR,SESSION,QUERY);assertEquals(2L,object(object(admin.get("report")).get("counts")).get("rosterStudents"));
    }}
    @Test void visibleFailedStudentKeepsTheNameFromThePublishedRoster() throws Exception {
        var boundary=new ReadBoundary();
        boundary.bundle=records(golden().get("cases")).stream()
                .map(test -> object(test.get("expected")).get("bundle"))
                .filter(Objects::nonNull)
                .map(com.runnershigh.service.observations.ObservationValues::object)
                .filter(bundle -> records(object(bundle.get("facility")).get("students")).stream().anyMatch(student ->
                        "student-a".equals(student.get("studentId")) && "failed".equals(student.get("status"))))
                .findFirst().orElseThrow();
        var response=new SessionReportReadService(boundary).read(ACTOR,SESSION,QUERY);
        assertEquals("available",response.get("status"));
        var report=object(response.get("report"));
        assertEquals(List.of(map("status","failed","studentId","student-a","reason","processing_failed")),report.get("students"));
        assertEquals(map("student-a","가상 학생 A"),report.get("studentLabels"));
        assertEquals(List.of(),report.get("reports"));
    }

    @Test void currentAssignmentOrSessionRevokedAfterReadNeverReturnsReport()throws Exception {for(boolean scope:new boolean[]{true,false})try(var f=new Fixture()){
        var b=new ReadBoundary();b.bundle=published(f,null);b.afterRead=()->{if(scope)b.grant=(AccessDecision.Allowed)AccessDecision.students("teacher","directory-v2","facility-a",List.of("student-b"));else b.authorized=false;};var result=new SessionReportReadService(b).read(ACTOR,SESSION,QUERY);assertEquals("forbidden",result.get("status"));assertFalse(result.containsKey("report"));assertEquals(1,b.reads);
    }}
    @Test void invalidUnassignedAndUnauthenticatedRequestsDoNotReadRepository()throws Exception {try(var f=new Fixture()){
        var b=new ReadBoundary();b.bundle=published(f,null);var service=new SessionReportReadService(b);assertEquals("invalid_request",service.read(ACTOR,SESSION,change(QUERY,"role","facility_admin")).get("status"));assertEquals("forbidden",service.read(ACTOR,SESSION,change(QUERY,"studentId","student-b")).get("status"));assertEquals("forbidden",service.read(null,SESSION,QUERY).get("status"));assertEquals(0,b.reads);
    }}
    @Test void requestedMissingRevisionNeverFallsBackToLatestAndCorruptStorageIsExplicit()throws Exception {try(var f=new Fixture()){
        var b=new ReadBoundary();b.bundle=published(f,null);var service=new SessionReportReadService(b);assertEquals("not_found",service.read(ACTOR,SESSION,change(QUERY,"revision",99)).get("status"));assertEquals(1,b.reads);
        b.bundle=change(b.bundle,"reports",List.of());var result=service.read(ACTOR,SESSION,QUERY);assertEquals("retryable_error",result.get("status"));assertEquals("invalid_stored_report",result.get("reason"));assertFalse(result.containsKey("report"));
    }}
    @Test void noAutomaticBeanOrControllerCanActivateInternalReportAuthority(){assertFalse(ReportJobTransactions.class.isAnnotationPresent(org.springframework.stereotype.Service.class));assertFalse(SessionReportReadService.class.isAnnotationPresent(org.springframework.stereotype.Service.class));assertFalse(MysqlReportPublicationRepository.class.isAnnotationPresent(org.springframework.stereotype.Repository.class));assertThrows(NullPointerException.class,()->new SessionReportReadService((SessionReportReadService.Boundary)null));}
    @Test void facilityTotalsMustExactlyMatchUniqueStudentsAndReasonsEvenWhenWrongCountIsInRange()throws Exception {
        var sample=ReportLedgerTest.samples().getFirst();var raw=object(json(encode(sample.bundle())));var counts=object(raw.get("counts"));counts.put("managementStudents",999L);counts.put("limitedStudents",999L);object(counts.get("byReason")).put("absence_observed",999L);assertThrows(IllegalStateException.class,()->ReportRecords.bundle(raw));
        for(String field:List.of("managementStudents","limitedStudents")){var changed=object(json(encode(sample.bundle())));var c=object(changed.get("counts"));long original=countValue(c.get(field));long roster=countValue(c.get("rosterStudents"));c.put(field,original==0?Math.min(1,roster):original-1);assertThrows(IllegalStateException.class,()->ReportRecords.bundle(changed));}
        var changed=object(json(encode(sample.bundle())));var reason=object(object(changed.get("counts")).get("byReason"));long original=countValue(reason.get("phone_interaction_observed"));reason.put("phone_interaction_observed",original==0?1L:original-1);assertThrows(IllegalStateException.class,()->ReportRecords.bundle(changed));
    }
    @Test void findingReasonAndKindMustAgreeWithEveryLinkedEpisode()throws Exception {
        var sample=ReportLedgerTest.samples().stream().filter(v->records(v.bundle().get("reports")).stream().anyMatch(d->records(object(object(d.get("content")).get("supportingFacts")).get("findings")).stream().anyMatch(f->Objects.equals(f.get("reason"),"phone_interaction_observed")))).findFirst().orElseThrow();
        var raw=object(json(encode(sample.bundle())));var doc=records(raw.get("reports")).stream().filter(d->records(object(object(d.get("content")).get("supportingFacts")).get("findings")).stream().anyMatch(f->Objects.equals(f.get("reason"),"phone_interaction_observed"))).findFirst().orElseThrow();
        var finding=records(object(object(doc.get("content")).get("supportingFacts")).get("findings")).stream().filter(f->Objects.equals(f.get("reason"),"phone_interaction_observed")).findFirst().orElseThrow();finding.put("reason","absence_observed");assertThrows(IllegalStateException.class,()->ReportRecords.document(doc));
        finding.put("reason","phone_interaction_observed");finding.put("kind","stable_study_observation");assertThrows(IllegalStateException.class,()->ReportRecords.document(doc));
    }
    @Test void storedSentenceAndPercentagesAreReconstructedFromStructuredFactsBeforeAcceptance()throws Exception {
        var sample=ReportLedgerTest.samples().getFirst();var raw=object(json(encode(sample.bundle())));var doc=object(((List<?>)raw.get("reports")).getFirst());var sentence=object(((List<?>)object(doc.get("content")).get("sentences")).getFirst());sentence.put("text","Unsupported claim unrelated to stored facts");assertThrows(IllegalStateException.class,()->ReportRecords.document(doc));
    }

}
