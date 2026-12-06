package com.runnershigh.service.reports;

import com.runnershigh.service.access.*;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.reports.ReportLedger.*;
import static com.runnershigh.service.reports.ReportLedgerTest.*;

/** Actual repository/job/JDBC transaction classes over scripted proxies; no SQL driver or engine runs. */
class ReportRepositoryTest {
    static final class Store {
        Map<String,Map<String,Map<String,Object>>> tables=new LinkedHashMap<>();String snapshot;boolean auto=true,facilityActive=true,failSlot;int commits,rollbacks;String failMutation;
        Store(){for(String key:List.of("day","bundle","student","slot","selection","intent"))tables.put(key,new LinkedHashMap<>());}
        static String key(Object...parts){return canonical(Arrays.asList(parts));}
        Map<String,Map<String,Object>> table(String name){return tables.get(name);}
        void insert(String table,String key,Map<String,Object>row){if(table(table).containsKey(key))throw new IllegalStateException("scripted_duplicate");table(table).put(key,new LinkedHashMap<>(row));}
        void restore(){var raw=copy(json(snapshot));var restored=new LinkedHashMap<String,Map<String,Map<String,Object>>>();for(var entry:raw.entrySet()){var rows=new LinkedHashMap<String,Map<String,Object>>();object(entry.getValue()).forEach((k,v)->rows.put(k,new LinkedHashMap<>(object(v))));restored.put(entry.getKey(),rows);}tables=restored;}
        DataSource source(){
            var connection=(Connection)Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(o,m,a)->switch(m.getName()){
                case "getAutoCommit"->auto;case "setAutoCommit"->{boolean next=(Boolean)a[0];if(auto&&!next)snapshot=encode(tables);auto=next;yield null;}case "isClosed","isReadOnly"->false;case "getTransactionIsolation"->Connection.TRANSACTION_READ_COMMITTED;
                case "commit"->{commits++;yield null;}case "rollback"->{rollbacks++;restore();yield null;}case "close","setReadOnly","setTransactionIsolation"->null;case "equals"->o==a[0];case "hashCode"->System.identityHashCode(o);case "toString"->"scripted-report-connection";default->throw new UnsupportedOperationException("scripted_connection");});
            return (DataSource)Proxy.newProxyInstance(DataSource.class.getClassLoader(),new Class<?>[]{DataSource.class},(o,m,a)->switch(m.getName()){case "getConnection"->connection;case "equals"->o==a[0];case "hashCode"->System.identityHashCode(o);case "toString"->"scripted-report-datasource";default->throw new UnsupportedOperationException("scripted_datasource");});
        }
    }
    static final class Script extends JdbcTemplate {
        final Store store;final List<String> queries=new ArrayList<>(),writes=new ArrayList<>();
        Script(DataSource ds,Store store){super(ds);this.store=store;}
        static List<Map<String,Object>> present(Map<String,Object>row){return row==null?List.of():List.of(copy(row));}
        List<Map<String,Object>> filter(String table,java.util.function.Predicate<Map<String,Object>>test){return store.table(table).values().stream().filter(test).map(com.runnershigh.service.observations.ObservationValues::copy).toList();}
        @Override public List<Map<String,Object>> queryForList(String sql){return queryForList(sql,new Object[0]);}
        @Override public List<Map<String,Object>> queryForList(String sql,Object...a){queries.add(sql);
            if(sql.contains("current_revision"))return List.of(map("singleton",1,"revision",1));
            if(sql.contains("FROM rhv_facility"))return List.of(map("facility_id",a[0],"status",store.facilityActive?"active":"disabled"));
            if(sql.contains("FROM rhv_intake_revision"))return List.of(map("singleton",1,"revision",0));
            if(sql.contains("FROM rhv_report_day"))return present(store.table("day").get(Store.key(a[0],a[1])));
            if(sql.contains("FROM rhv_report_bundle"))return present(store.table("bundle").get(Store.key(a[0],a[1],a[2])));
            if(sql.contains("FROM rhv_report_student")){if(sql.contains("WHERE report_id"))return present(store.table("student").get(Store.key(a[0],a[1])));return filter("student",r->Objects.equals(r.get("facility_id"),a[0])&&Objects.equals(r.get("service_date"),a[1])&&Objects.equals(r.get("facility_revision"),a[2]));}
            if(sql.contains("FROM rhv_report_slot"))return present(store.table("slot").get(Store.key(a[0],a[1],a[2])));
            if(sql.contains("FROM rhv_report_evidence_selection")){if(sql.contains("WHERE work_id"))return present(store.table("selection").get((String)a[0]));return filter("selection",r->Objects.equals(r.get("facility_id"),a[0])&&Objects.equals(r.get("service_date"),a[1])&&(a.length==2||Objects.equals(r.get("facility_revision"),a[2])));}
            if(sql.contains("FROM rhv_report_evidence_intent")){
                if(sql.contains("WHERE intent_id"))return present(store.table("intent").get((String)a[0]));
                if(sql.contains("WHERE report_id")){String[] fields={"report_id","report_revision","facility_id","student_id","device_id","capture_id","evidence_id","content_hash"};return filter("intent",r->{for(int i=0;i<fields.length;i++)if(!Objects.equals(r.get(fields[i]),a[i]))return false;return true;});}
                return filter("intent",r->Objects.equals(r.get("facility_id"),a[0])&&Objects.equals(r.get("service_date"),a[1])&&Objects.equals(r.get("state"),"pending"));
            }throw new IllegalStateException("unexpected_scripted_query");
        }
        @Override public int update(String sql,Object...a){writes.add(sql);if(store.failMutation!=null&&sql.startsWith(store.failMutation))throw new IllegalStateException("scripted_write_failure");
            if(sql.startsWith("INSERT INTO rhv_report_day")){String key=Store.key(a[0],a[1]);if(store.table("day").containsKey(key))return 0;store.insert("day",key,map("facility_id",a[0],"service_date",a[1],"latest_revision",0,"writer_kind","raw-full-v1","active_job_id",null));return 1;}
            if(sql.startsWith("UPDATE rhv_report_day")){var row=store.table("day").get(Store.key(a[1],a[2]));if(row==null||countValue(row.get("latest_revision"))!=countValue(a[3]))return 0;row.put("latest_revision",freeze(a[0]));return 1;}
            if(sql.startsWith("INSERT INTO rhv_report_bundle")){store.insert("bundle",Store.key(a[0],a[1],a[2]),map("facility_id",a[0],"service_date",a[1],"revision",a[2],"facility_report_id",a[3],"policy_hash",a[4],"semantic_hash",a[5],"data_cutoff_ms",a[6],"published_at_ms",a[7],"record_json",a[8],"storage_kind","raw-full-v1","publication_state","committed"));return 1;}
            if(sql.startsWith("INSERT INTO rhv_report_student")){store.insert("student",Store.key(a[0],a[1]),map("report_id",a[0],"revision",a[1],"facility_id",a[2],"service_date",a[3],"facility_revision",a[4],"student_id",a[5],"record_json",a[6]));return 1;}
            if(sql.startsWith("INSERT INTO rhv_report_slot")){store.insert("slot",Store.key(a[0],a[1],a[2]),map("facility_id",a[0],"service_date",a[1],"slot",a[2],"facility_revision",a[3],"record_json",a[4]));if(store.failSlot)store.facilityActive=false;return 1;}
            if(sql.startsWith("INSERT INTO rhv_report_evidence_selection")){store.insert("selection",(String)a[0],map("work_id",a[0],"facility_id",a[1],"service_date",a[2],"facility_revision",a[3],"record_json",a[4]));return 1;}
            if(sql.startsWith("UPDATE rhv_report_evidence_selection")){var row=store.table("selection").get((String)a[1]);if(row==null)return 0;row.put("record_json",a[0]);return 1;}
            if(sql.startsWith("INSERT INTO rhv_report_evidence_intent")){var record=object(json((String)a[11]));var row=new LinkedHashMap<>(ReportLedgerTest.intentRow(record));String[] columns={"intent_id","facility_id","service_date","facility_revision","report_id","report_revision","student_id","device_id","capture_id","evidence_id","content_hash"};for(int i=0;i<columns.length;i++)row.put(columns[i],freeze(a[i]));store.insert("intent",(String)a[0],row);return 1;}
            if(sql.startsWith("UPDATE rhv_report_evidence_intent")){var row=store.table("intent").get((String)a[4]);if(row==null||!Objects.equals(row.get("state"),"pending")||countValue(row.get("attempts"))!=countValue(a[5]))return 0;row.put("state",a[0]);row.put("request_id",a[1]);row.put("attempts",freeze(a[2]));row.put("attempted_at_ms",freeze(a[3]));return 1;}
            throw new IllegalStateException("unexpected_scripted_update");
        }
    }
    static class Harness {
        final Sample sample;final Store store=new Store();final DataSource ds=store.source();final Script jdbc=new Script(ds,store);final AtomicReference<ReportJobRegistry> registry=new AtomicReference<>();final ReportJobTransactions jobs;final MysqlReportPublicationRepository repository;final String facility,date,at;
        Harness()throws Exception{this(sample(),null);}
        Harness(Sample chosen,String clockAt)throws Exception{sample=chosen;var period=period(sample.bundle());facility=(String)period.get("facilityId");date=(String)period.get("serviceDate");at=(String)object(sample.bundle().get("facility")).get("publishedAt");registry.set(new ReportJobRegistry("jobs-v1",List.of(map("jobId","report-job","facilityId",facility,"serviceDate",date,"policyHash",object(sample.bundle().get("metadata")).get("policyHash"),"validFrom",iso(ms(at)-3600000),"validUntil",iso(ms(at)+86400000)))));jobs=new ReportJobTransactions(jdbc,new DataSourceTransactionManager(ds),Clock.fixed(Instant.parse(clockAt==null?at:clockAt),ZoneOffset.UTC),registry::get);repository=new MysqlReportPublicationRepository(jdbc,jobs);}
        void publish(){repository.transaction(facility,date,tx->{tx.putBundle(sample.bundle(),sample.intents());if(sample.selection()!=null)tx.putEvidenceSelection(sample.selection());tx.putSlot(sample.slot());return null;});}
        TransactionTemplate transaction(){return new TransactionTemplate(new DataSourceTransactionManager(ds));}
        SessionBoundTransactions.Context context(String action,String student){return ReportRepositoryTest.context(jdbc,at,action,facility,student);}
    }
    static SessionBoundTransactions.Context context(JdbcTemplate jdbc,String at,String action,String facility,String student){try{var now=Instant.parse(at);var allowed=(AccessDecision.Allowed)AccessDecision.students("teacher","directory-v1",facility,List.of(student));var outer=new SessionBoundTransactions(null,null,null,null,jdbc,Clock.fixed(now,ZoneOffset.UTC));Class<?> validation=Class.forName("com.runnershigh.service.access.SessionBoundTransactions$Validation");var vc=validation.getDeclaredConstructors()[0];vc.setAccessible(true);var cc=SessionBoundTransactions.Context.class.getDeclaredConstructors()[0];cc.setAccessible(true);return (SessionBoundTransactions.Context)cc.newInstance(outer,new DirectoryTransactions.Context(1,now,allowed),"a".repeat(64),action,vc.newInstance(now.plusSeconds(600),allowed));}catch(ReflectiveOperationException bad){throw new AssertionError(bad);}}
    @Test void actualRepositoryCommitsOneImmutableUnitAndReloadsExactDocuments()throws Exception{var h=new Harness();h.publish();assertEquals(copy(h.sample.bundle()),h.repository.getLatest(h.facility,h.date));assertEquals(copy(h.sample.bundle()),h.repository.getRevision(h.facility,h.date,1));assertEquals(h.sample.intents().size(),h.repository.listPendingEvidence(h.facility,h.date).size());assertThrows(IllegalStateException.class,h::publish);assertEquals(1,h.store.table("bundle").size());assertEquals(records(h.sample.bundle().get("reports")).size(),h.store.table("student").size());assertTrue(h.jdbc.queries.stream().allMatch(q->
                q.contains("FROM rhv_report_roster_history") ? q.endsWith(" FOR SHARE") : q.endsWith(" FOR UPDATE")));int intake=h.jdbc.queries.indexOf("SELECT singleton,revision FROM rhv_intake_revision WHERE singleton=1 FOR UPDATE");assertTrue(intake>=0);}
    @Test void rawWriterCannotEnterAnActiveOrBoundedDay()throws Exception{
        for(boolean active:new boolean[]{true,false}){var h=new Harness();h.publish();var day=h.store.table("day").get(Store.key(h.facility,h.date));day.put("writer_kind",active?"raw-full-v1":"bounded-v1");day.put("active_job_id",active?"bounded-job":null);int bundles=h.store.table("bundle").size();var error=assertThrows(IllegalStateException.class,()->h.repository.transaction(h.facility,h.date,tx->true));assertEquals("report_source_path_conflict",error.getMessage());assertEquals(bundles,h.store.table("bundle").size());}
    }
    @Test void unpublishedParentIsNeverReadByLegacyBundleOrEvidencePaths()throws Exception{
        var h=new Harness();h.publish();var row=h.store.table("bundle").values().iterator().next();row.put("publication_state","staging");row.put("storage_kind","bounded-manifest-v1");assertNull(h.repository.getRevision(h.facility,h.date,1));row.put("publication_state","abandoned");assertNull(h.repository.getRevision(h.facility,h.date,1));
    }
    @Test void writeFaultAndFinalFacilityRevocationRollBackAllRows()throws Exception{for(boolean after:new boolean[]{false,true}){var h=new Harness();if(after)h.store.failSlot=true;else h.store.failMutation="INSERT INTO rhv_report_student";assertThrows(IllegalStateException.class,h::publish);assertTrue(h.store.tables.values().stream().allMatch(Map::isEmpty));assertTrue(h.store.rollbacks>0);h.store.failSlot=false;h.store.failMutation=null;h.store.facilityActive=true;h.publish();assertEquals(1,h.store.table("bundle").size());}}
    @Test void persistedSelectionRequiresCurrentScopeAndExactSavedCaptureBinding()throws Exception{var h=new Harness();h.publish();var intent=h.sample.intents().getFirst();var binding=ReportLedger.binding(intent);var use=map("purpose","teacher_evidence","targetRef",map("kind","report","reportId",intent.get("reportId"),"revision",intent.get("reportRevision")));
        h.transaction().execute(status->{assertTrue(h.repository.selected(h.context("evidence.read",(String)intent.get("studentId")),binding,use));assertTrue(h.repository.selected(h.context("observation.write",(String)intent.get("studentId")),binding,use));assertFalse(h.repository.selected(h.context("evidence.read",(String)intent.get("studentId")),edit(binding,"captureId","different"),use));assertFalse(h.repository.selected(h.context("evidence.read",(String)intent.get("studentId")),binding,map("purpose","attention_evidence","targetRef",map("kind","episode","episodeId","episode","policyVersion","policy"))));int before=h.jdbc.queries.size();assertThrows(IllegalStateException.class,()->h.repository.selected(h.context("evidence.read","other"),binding,use));assertEquals(before,h.jdbc.queries.size());assertThrows(IllegalStateException.class,()->h.repository.selected(h.context("report.read",(String)intent.get("studentId")),binding,use));return null;});
    }
    @Test void missingSelectionOrTamperedCandidateCannotGrantAnImage()throws Exception{var h=new Harness();h.publish();var intent=h.sample.intents().getFirst();var binding=ReportLedger.binding(intent);var use=map("purpose","teacher_evidence","targetRef",map("kind","report","reportId",intent.get("reportId"),"revision",intent.get("reportRevision")));var saved=new LinkedHashMap<>(h.store.table("selection"));h.store.table("selection").clear();h.transaction().execute(status->{assertFalse(h.repository.selected(h.context("evidence.read",(String)intent.get("studentId")),binding,use));return null;});h.store.table("selection").putAll(saved);var row=h.store.table("selection").values().iterator().next();var state=object(json((String)row.get("record_json")));var work=object(state.get("work"));var candidates=new ArrayList<>(records(work.get("candidates")));candidates.set(0,edit(candidates.get(0),"captureId","wrong"));row.put("record_json",encode(edit(state,"work",edit(work,"candidates",candidates))));h.transaction().execute(status->{assertThrows(IllegalStateException.class,()->h.repository.selected(h.context("evidence.read",(String)intent.get("studentId")),binding,use));return null;});}
    @Test void registeredDispatchIsIdempotentAndScopeIsAuthorizedBeforeLookup()throws Exception{var h=new Harness();h.publish();var intent=h.sample.intents().getFirst();var record=map("intentId",intent.get("intentId"),"attemptedAt",h.at,"status","request_registered","requestId","evidence-request");h.repository.recordEvidenceDispatch(h.facility,h.date,List.of(record));h.repository.recordEvidenceDispatch(h.facility,h.date,List.of(edit(record,"status","unavailable","requestId",null)));var row=h.store.table("intent").get(intent.get("intentId"));assertEquals("request_registered",row.get("state"));assertEquals(1L,row.get("attempts"));assertEquals(h.sample.intents().size()-1,h.repository.listPendingEvidence(h.facility,h.date).size());h.registry.set(new ReportJobRegistry("disabled",List.of()));assertThrows(IllegalStateException.class,()->h.repository.recordEvidenceDispatch(h.facility,h.date,List.of(record)));}
    @Test void expiredOrEscapedJdbcCapabilitiesCannotBeUsed()throws Exception{var h=new Harness();assertThrows(IllegalStateException.class,()->new ReportJdbcBoundary(h.jdbc));ReportPublicationRepository.Transaction[] escaped=new ReportPublicationRepository.Transaction[1];h.repository.transaction(h.facility,h.date,tx->{escaped[0]=tx;return null;});assertThrows(IllegalStateException.class,escaped[0]::getLatest);var readOnly=h.transaction();readOnly.setReadOnly(true);readOnly.execute(status->{assertThrows(IllegalStateException.class,()->new ReportJdbcBoundary(h.jdbc));return null;});h.transaction().execute(status->{try(var boundary=new ReportJdbcBoundary(h.jdbc)){var failure=new AtomicReference<Throwable>();var thread=new Thread(()->{try{boundary.check();}catch(Throwable wrong){failure.set(wrong);}});thread.start();try{thread.join();}catch(InterruptedException interrupted){throw new AssertionError(interrupted);}assertInstanceOf(IllegalStateException.class,failure.get());}return null;});}
    @Test void interactiveReadRequiresReportActionAndCurrentFacilityScope()throws Exception{var h=new Harness();h.publish();h.transaction().execute(status->{var student=(String)object(records(h.sample.bundle().get("reports")).getFirst().get("facts")).get("studentId");assertEquals(copy(h.sample.bundle()),h.repository.readLatest(h.context("report.read",student),h.facility,h.date));assertThrows(IllegalStateException.class,()->h.repository.readLatest(h.context("evidence.read",student),h.facility,h.date));assertThrows(IllegalStateException.class,()->h.repository.readLatest(h.context("report.read",student),"foreign",h.date));return null;});}
    @Test void lateMetadataAddsSelectionWithoutRewritingPublishedIntentSnapshot()throws Exception{
        var h=new Harness();var pendingResolutions=records(h.sample.selection().get("resolutions")).stream().map(r->edit(r,"status","pending_metadata","metadata",null,"intentId",null)).toList();var pending=edit(h.sample.selection(),"resolutions",pendingResolutions);
        var selections=records(h.sample.bundle().get("evidenceSelections")).stream().map(r->edit(r,"status","metadata_unavailable","intentIds",List.of(),"issues",List.of())).toList();var bundle=edit(h.sample.bundle(),"evidenceSelections",selections);
        h.repository.transaction(h.facility,h.date,tx->{tx.putBundle(bundle,List.of());tx.putEvidenceSelection(pending);tx.putSlot(h.sample.slot());return null;});String original=encode(h.repository.getLatest(h.facility,h.date));assertEquals(1,h.repository.listPendingEvidenceSelections(h.facility,h.date).size());assertTrue(h.repository.listPendingEvidence(h.facility,h.date).isEmpty());
        h.repository.transaction(h.facility,h.date,tx->{for(var intent:h.sample.intents())tx.putEvidenceIntent(intent);tx.putEvidenceSelection(h.sample.selection());return null;});assertEquals(original,encode(h.repository.getLatest(h.facility,h.date)));assertEquals(h.sample.intents().size(),h.repository.listPendingEvidence(h.facility,h.date).size());assertTrue(h.repository.listPendingEvidenceSelections(h.facility,h.date).isEmpty());
        var intent=h.sample.intents().getFirst();var use=map("purpose","teacher_evidence","targetRef",map("kind","report","reportId",intent.get("reportId"),"revision",intent.get("reportRevision")));h.transaction().execute(status->{assertTrue(h.repository.selected(h.context("evidence.read",(String)intent.get("studentId")),ReportLedger.binding(intent),use));return null;});
    }
    @Test void missingSelectionAndUncommittedInitialIntentReferencesRollBack()throws Exception{
        var h=new Harness();assertThrows(IllegalStateException.class,()->h.repository.transaction(h.facility,h.date,tx->{tx.putBundle(h.sample.bundle(),h.sample.intents());tx.putSlot(h.sample.slot());return null;}));assertTrue(h.store.tables.values().stream().allMatch(Map::isEmpty));
        assertThrows(IllegalStateException.class,()->h.repository.transaction(h.facility,h.date,tx->{tx.putBundle(h.sample.bundle(),List.of());return null;}));assertTrue(h.store.tables.values().stream().allMatch(Map::isEmpty));
        var emptySelections=records(h.sample.bundle().get("evidenceSelections")).stream().map(r->edit(r,"intentIds",List.of(),"status","metadata_unavailable")).toList();var pendingBundle=edit(h.sample.bundle(),"evidenceSelections",emptySelections);
        assertThrows(IllegalStateException.class,()->h.repository.transaction(h.facility,h.date,tx->{tx.putBundle(pendingBundle,List.of());tx.putSlot(h.sample.slot());return null;}));assertTrue(h.store.tables.values().stream().allMatch(Map::isEmpty));
    }

    @Test void differentDatasourceHolderOrAutocommitCannotBorrowLiveTransaction()throws Exception{
        var h=new Harness();h.transaction().execute(status->{try(var boundary=new ReportJdbcBoundary(h.jdbc)){
            var original=h.jdbc.getDataSource();h.jdbc.setDataSource(new Store().source());assertThrows(IllegalStateException.class,boundary::check);h.jdbc.setDataSource(original);boundary.check();
            var holder=org.springframework.transaction.support.TransactionSynchronizationManager.unbindResource(h.ds);var replacement=new org.springframework.jdbc.datasource.ConnectionHolder(((org.springframework.jdbc.datasource.ConnectionHolder)holder).getConnection());replacement.setSynchronizedWithTransaction(true);org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(h.ds,replacement);
            try{assertThrows(IllegalStateException.class,boundary::check);}finally{org.springframework.transaction.support.TransactionSynchronizationManager.unbindResource(h.ds);org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(h.ds,holder);}boundary.check();
            h.store.auto=true;assertThrows(IllegalStateException.class,boundary::check);h.store.auto=false;boundary.check();
        }return null;});
    }

    @Test void newPublishedBundleMustCommitItsExactPublishedSlot()throws Exception{
        var h=new Harness();assertThrows(IllegalStateException.class,()->h.repository.transaction(h.facility,h.date,tx->{tx.putBundle(h.sample.bundle(),h.sample.intents());tx.putEvidenceSelection(h.sample.selection());return null;}));assertTrue(h.store.tables.values().stream().allMatch(Map::isEmpty));
        h.publish();assertEquals(1,h.store.table("bundle").size());assertEquals(1,h.store.table("slot").size());
    }
    @Test void wrongSlotNameOutcomeClockCutoffAndHashesRollBackNewRevision()throws Exception{
        for(String field:List.of("name","outcome","clock","cutoff","semantic","policy","revision")){
            var h=new Harness();var slot=switch(field){
                case "name"->edit(h.sample.slot(),"slot","supplement_02");
                case "outcome"->edit(h.sample.slot(),"outcome","unchanged");
                case "clock"->edit(h.sample.slot(),"evaluatedAt",iso(ms(h.at)+1));
                case "cutoff"->edit(h.sample.slot(),"dataCutoff",iso(ms(h.sample.slot().get("dataCutoff"))-1));
                case "semantic"->edit(h.sample.slot(),"inputSemanticHash","a".repeat(64));
                case "policy"->edit(h.sample.slot(),"policyHash","b".repeat(64));
                case "revision"->edit(h.sample.slot(),"facilityRevision",2);
                default->throw new AssertionError();};
            assertThrows(IllegalStateException.class,()->h.repository.transaction(h.facility,h.date,tx->{tx.putBundle(h.sample.bundle(),h.sample.intents());tx.putEvidenceSelection(h.sample.selection());tx.putSlot(slot);return null;}),field);
            assertTrue(h.store.tables.values().stream().allMatch(Map::isEmpty),field);
        }
    }
    record Supplement(Sample first,Sample next){}
    static Supplement supplementFixture()throws Exception{
        var corpus=object(json(java.nio.file.Files.readString(java.nio.file.Path.of("src/test/resources/report-publication-golden.json"))));
        for(var c:records(corpus.get("cases")))for(var event:records(c.get("events"))){if(!Objects.equals(event.get("name"),"transaction"))continue;Map<String,Object>prior=null,next=null,slot=null,state=null;List<Map<String,Object>>intents=List.of();
            for(var child:records(event.get("children"))){var args=(List<?>)child.get("args");switch((String)child.get("name")){
                case "getLatest"->{if(record(child.get("result")))prior=object(child.get("result"));}
                case "putBundle"->{next=object(args.get(0));intents=records(args.get(1));}
                case "putSlot"->slot=object(args.get(0));case "putEvidenceSelection"->state=object(args.get(0));default->{}
            }}
            if(prior!=null&&next!=null&&slot!=null&&countValue(object(next.get("facility")).get("revision"))==2){var expected=prior;var first=samples().stream().filter(v->v.bundle().equals(expected)).findFirst();if(first.isPresent())return new Supplement(first.get(),new Sample(next,intents,state,slot));}
        }throw new AssertionError("missing_actual_supplement_fixture");
    }
    @Test void previousFirstSlotCannotStandInForNewSupplementSlot()throws Exception{
        var fixture=supplementFixture();var next=fixture.next();var h=new Harness(fixture.first(),(String)object(next.bundle().get("facility")).get("publishedAt"));h.publish();String original=encode(h.repository.getLatest(h.facility,h.date));var staged=new java.util.concurrent.atomic.AtomicBoolean();
        assertThrows(IllegalStateException.class,()->h.repository.transaction(h.facility,h.date,tx->{tx.putBundle(next.bundle(),next.intents());if(next.selection()!=null)tx.putEvidenceSelection(next.selection());staged.set(true);return null;}));assertTrue(staged.get());assertEquals(original,encode(h.repository.getLatest(h.facility,h.date)));assertEquals(1,h.store.table("slot").size());
        h.repository.transaction(h.facility,h.date,tx->{tx.putBundle(next.bundle(),next.intents());if(next.selection()!=null)tx.putEvidenceSelection(next.selection());tx.putSlot(next.slot());return null;});assertEquals(2,h.store.table("bundle").size());assertEquals(2,h.store.table("slot").size());assertEquals(copy(next.bundle()),h.repository.getLatest(h.facility,h.date));
    }
    @Test void unchangedSupplementMayReferenceExistingRevisionWithoutNewBundle()throws Exception{
        var h=new Harness();h.publish();String original=encode(h.repository.getLatest(h.facility,h.date));var unchanged=edit(h.sample.slot(),"slot","supplement_02","outcome","unchanged");h.repository.transaction(h.facility,h.date,tx->{tx.putSlot(unchanged);return null;});assertEquals(original,encode(h.repository.getLatest(h.facility,h.date)));assertEquals(1,h.store.table("bundle").size());assertEquals(2,h.store.table("slot").size());h.repository.transaction(h.facility,h.date,tx->{assertEquals("unchanged",tx.getSlot("supplement_02").get("outcome"));assertEquals(1L,tx.getSlot("supplement_02").get("facilityRevision"));return null;});
    }

    @Test void genuineJobLoadsOnlyTheExactPersistedSelectedIntent()throws Exception{
        var h=new Harness();h.publish();var intent=h.sample.intents().getFirst();var binding=ReportLedger.binding(intent);var use=map("purpose","report_evidence","targetRef",map("kind","report","reportId",intent.get("reportId"),"revision",intent.get("reportRevision")));String id=(String)intent.get("intentId");
        h.jobs.execute(h.facility,h.date,context->{assertEquals(copy(intent),h.repository.readIntentForJob(context,id));assertNull(h.repository.readIntentForJob(context,"missing-intent"));assertTrue(h.repository.selectedForJob(context,binding,use,id));assertFalse(h.repository.selectedForJob(context,binding,use,"missing-intent"));assertFalse(h.repository.selectedForJob(context,edit(binding,"captureId","other"),use,id));assertFalse(h.repository.selectedForJob(context,binding,edit(use,"purpose","teacher_evidence"),id));assertFalse(h.repository.selectedForJob(context,binding,edit(use,"targetRef",map("kind","report","reportId",intent.get("reportId"),"revision",countValue(intent.get("reportRevision"))+1)),id));return null;});
    }
    @Test void jobSelectionRequiresItsCurrentFacilityDayAndPolicy()throws Exception{
        var h=new Harness();h.publish();String id=(String)h.sample.intents().getFirst().get("intentId");
        for(String changed:List.of("facility","day","policy")){String facility=changed.equals("facility")?"foreign":h.facility,date=changed.equals("day")?"2026-11-05":h.date;h.registry.set(new ReportJobRegistry("jobs-changed",List.of(map("jobId","job-current","facilityId",facility,"serviceDate",date,"policyHash",changed.equals("policy")?"b".repeat(64):object(h.sample.bundle().get("metadata")).get("policyHash"),"validFrom",iso(ms(h.at)-1),"validUntil",iso(ms(h.at)+86400000)))));h.jobs.execute(facility,date,context->{assertNull(h.repository.readIntentForJob(context,id),changed);return null;});}
    }
    @Test void jobIntentCannotBeAuthorizedByMissingOrTamperedSelection()throws Exception{
        var h=new Harness();h.publish();String id=(String)h.sample.intents().getFirst().get("intentId");var saved=new LinkedHashMap<>(h.store.table("selection"));h.store.table("selection").clear();h.jobs.execute(h.facility,h.date,context->{assertNull(h.repository.readIntentForJob(context,id));return null;});h.store.table("selection").putAll(saved);
        var row=h.store.table("selection").values().iterator().next();var state=object(json((String)row.get("record_json")));var work=object(state.get("work"));var candidates=new ArrayList<>(records(work.get("candidates")));candidates.set(0,edit(candidates.getFirst(),"deviceId","other"));row.put("record_json",encode(edit(state,"work",edit(work,"candidates",candidates))));h.jobs.execute(h.facility,h.date,context->{assertThrows(IllegalStateException.class,()->h.repository.readIntentForJob(context,id));return null;});
    }
    @Test void jobIntentSizeAndMimeAreValidatedAgainstPersistedResolution()throws Exception{
        for(String field:List.of("byteSize","mimeType")){var h=new Harness();h.publish();String id=(String)h.sample.intents().getFirst().get("intentId");var row=h.store.table("intent").get(id);var value=object(json((String)row.get("record_json")));row.put("record_json",encode(edit(value,field,field.equals("byteSize")?countValue(value.get(field))+1:Objects.equals(value.get(field),"image/png")?"image/jpeg":"image/png")));h.jobs.execute(h.facility,h.date,context->{assertThrows(IllegalStateException.class,()->h.repository.readIntentForJob(context,id),field);return null;});}
    }
    @Test void jobIntentReadCannotBorrowAnotherDatasourceOrEscapedContext()throws Exception{
        var h=new Harness();h.publish();String id=(String)h.sample.intents().getFirst().get("intentId");var otherJdbc=new Script(new Store().source(),new Store());var other=new MysqlReportPublicationRepository(otherJdbc,h.jobs);ReportJobTransactions.Context[] escaped=new ReportJobTransactions.Context[1];h.jobs.execute(h.facility,h.date,context->{escaped[0]=context;assertThrows(IllegalStateException.class,()->other.readIntentForJob(context,id));assertTrue(otherJdbc.queries.isEmpty());assertNotNull(h.repository.readIntentForJob(context,id));return null;});assertThrows(IllegalStateException.class,()->h.repository.readIntentForJob(escaped[0],id));
    }

}
