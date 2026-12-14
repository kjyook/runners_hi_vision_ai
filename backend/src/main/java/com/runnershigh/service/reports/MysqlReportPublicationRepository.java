package com.runnershigh.service.reports;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.evidence.EvidenceSelectionAuthority;
import com.runnershigh.service.evidence.EvidenceWire;
import com.runnershigh.service.retention.StudyRetentionPolicy;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.reports.ReportLedger.*;

/** Actual JDBC metadata adapter. Deliberately no automatic bean or scheduler registration. */
public final class MysqlReportPublicationRepository implements ReportPublicationRepository,EvidenceSelectionAuthority {
    private final JdbcTemplate jdbc;
    private static final StudyRetentionPolicy APPLIED_RETENTION = new StudyRetentionPolicy(true);
    private final ReportJobTransactions jobs;
    private final StudyRetentionPolicy retention;
    private final LegacyReportDetailStorage details;

    public MysqlReportPublicationRepository(JdbcTemplate jdbc,ReportJobTransactions jobs){
        this(jdbc,jobs,StudyRetentionPolicy.disabled());
    }

    public MysqlReportPublicationRepository(JdbcTemplate jdbc, ReportJobTransactions jobs, StudyRetentionPolicy retention) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.jobs = Objects.requireNonNull(jobs);
        this.retention = Objects.requireNonNull(retention);
        this.details = new LegacyReportDetailStorage(jdbc);
    }
    private static void identifier(String facility,String date){require(id(facility)&&ReportLedger.date(date));}
    private static Map<String,Object> one(List<Map<String,Object>> rows){require(rows.size()<=1);return rows.isEmpty()?null:rows.getFirst();}
    private List<Map<String,Object>> rows(ReportJdbcBoundary bound,String sql,Object...args){bound.check();var result=jdbc.queryForList(sql+" FOR UPDATE",args);bound.check();return result;}
    private int update(ReportJdbcBoundary bound,String sql,Object...args){bound.check();int changed=jdbc.update(sql,args);bound.check();return changed;}
    private LegacyReportDetailStorage.Loaded storedBundle(ReportJdbcBoundary bound, String facility,
            String date, long revision, Instant now) {
        var row = one(rows(bound,"SELECT * FROM rhv_report_bundle WHERE facility_id=? AND service_date=? AND revision=?",
                facility,date,revision));
        if (row == null) return null;
        require(member(row.get("publication_state"),"staging","committed","abandoned")
                && member(row.get("storage_kind"),"raw-full-v1","bounded-manifest-v1"));
        if (!"committed".equals(row.get("publication_state"))) return null;
        if (!"raw-full-v1".equals(row.get("storage_kind"))) throw new IllegalStateException("unsupported_report_representation");
        var documents = rows(bound,"SELECT * FROM rhv_report_student WHERE facility_id=? AND service_date=? AND facility_revision=? ORDER BY student_id",
                facility,date,revision);
        boolean detailExpired = (row.get("summary_hash") == null ? retention : APPLIED_RETENTION).detailExpired(date,now);
        var loaded = details.read(bound,row,documents,detailExpired);
        scope(loaded.bundle(),facility,date);
        require(integer(object(loaded.bundle().get("facility")),"revision") == revision);
        return loaded;
    }

    private LegacyReportDetailStorage.Loaded storedLatest(ReportJdbcBoundary bound, String facility,
            String date, Instant now) {
        var row = one(rows(bound,"SELECT facility_id,service_date,latest_revision FROM rhv_report_day WHERE facility_id=? AND service_date=?",
                facility,date));
        if (row == null) return null;
        require(Objects.equals(row.get("facility_id"),facility) && Objects.equals(row.get("service_date"),date));
        long revision = integer(row,"latest_revision");
        if (revision == 0) return null;
        var loaded = storedBundle(bound,facility,date,revision,now);
        require(loaded != null);
        return loaded;
    }

    private static Map<String,Object> original(LegacyReportDetailStorage.Loaded loaded) {
        return loaded == null ? null : loaded.bundle();
    }

    private static Map<String,Object> projected(LegacyReportDetailStorage.Loaded loaded) {
        return loaded == null ? null : loaded.forTeacher();
    }

    Map<String,Object> completedSlot(String facility,String date,String slot) {
        identifier(facility,date);
        require(member(slot,"first_22","supplement_02"));
        return jobs.executeFacility(facility,date,context->{
            try (var bound = new ReportJdbcBoundary(jdbc)) {
                bound.check();
                Instant now = Instant.parse(context.now());
                if (retention.detailExpired(date,now)) return null;
                var row = one(jdbc.queryForList("SELECT * FROM rhv_report_slot WHERE facility_id=? AND service_date=? AND slot=?",
                        facility,date,slot));
                bound.check();
                var completed = validatedSlot(row,facility,date,slot,revision->original(storedBundle(bound,facility,date,revision,now)));
                context.now();
                return completed;
            }
        });
    }
    private static Map<String,Object> validatedSlot(Map<String,Object> row,String facility,String date,String name,
            java.util.function.LongFunction<Map<String,Object>> readBundle) {
        if (row == null) return null;
        require(Objects.equals(row.get("facility_id"),facility)&&Objects.equals(row.get("service_date"),date));
        var slot = slotRow(row);
        require(Objects.equals(slot.get("slot"),name));
        var bundle = readBundle.apply(integer(slot,"facilityRevision"));
        require(bundle != null);
        var metadata = object(bundle.get("metadata"));
        require(Objects.equals(slot.get("policyHash"),metadata.get("policyHash"))
                && Objects.equals(slot.get("inputSemanticHash"),metadata.get("inputSemanticHash")));
        return slot;
    }
    @Override public Map<String,Object> getLatest(String facility,String date){return transaction(facility,date,Transaction::getLatest);}
    @Override public Map<String,Object> getRevision(String facility,String date,long revision){return transaction(facility,date,tx->tx.getRevision(revision));}
    @Override public <T>T transaction(String facility,String date,Function<Transaction,T> operation){identifier(facility,date);Objects.requireNonNull(operation);return jobs.executeFacility(facility,date,context->{try(var bound=new ReportJdbcBoundary(jdbc)){var tx=new Tx(context,bound);try{tx.lock();T result=operation.apply(tx);tx.validateWrites();tx.alive();return result;}finally{tx.active=false;}}});}
    @Override public void recordRosterUnavailable(String facility,String date,String policyHash) {
        transaction(facility,date,tx->{
            ((Tx)tx).recordRosterUnavailable(policyHash);
            return null;
        });
    }
    @Override public List<Map<String,Object>> listPendingEvidence(String facility,String date){return transaction(facility,date,tx->((Tx)tx).pendingIntents());}
    @Override public List<Map<String,Object>> listPendingEvidenceSelections(String facility,String date){return transaction(facility,date,tx->((Tx)tx).pendingSelections());}
    @Override public void recordEvidenceDispatch(String facility,String date,List<Map<String,Object>> records){transaction(facility,date,tx->{for(var record:Objects.requireNonNull(records))((Tx)tx).dispatch(ReportRecords.dispatch(record));return null;});}
    private final class Tx implements Transaction {
        final ReportJobTransactions.Context context;final ReportJdbcBoundary bound;final String facility,date,policyHash;boolean active=true;long latest;
        final Set<String> newIntents=new LinkedHashSet<>(),changedSelections=new LinkedHashSet<>();final Set<Long>newBundles=new LinkedHashSet<>();
        Tx(ReportJobTransactions.Context context,ReportJdbcBoundary bound){this.context=context;this.bound=bound;facility=context.facilityId();date=context.serviceDate();policyHash=context.policyHash();}
        void alive(){require(active);bound.check();context.requireJdbc(jdbc);require(Objects.equals(context.facilityId(),facility)&&Objects.equals(context.serviceDate(),date)&&Objects.equals(context.policyHash(),policyHash));context.now();}
        List<Map<String,Object>> query(String sql,Object...args){alive();var result=rows(bound,sql,args);alive();return result;}
        int write(String sql,Object...args){alive();int changed=update(bound,sql,args);alive();return changed;}
        void lock(){require(!retention.detailExpired(date,Instant.parse(context.now())));var intake=query("SELECT singleton,revision FROM rhv_intake_revision WHERE singleton=1");require(intake.size()==1&&integer(intake.getFirst(),"singleton")==1);integer(intake.getFirst(),"revision");int changed=write("INSERT INTO rhv_report_day (facility_id,service_date,latest_revision) VALUES (?,?,0) ON DUPLICATE KEY UPDATE latest_revision=latest_revision",facility,date);require(changed>=0&&changed<=2);var row=one(query("SELECT facility_id,service_date,latest_revision,writer_kind,active_job_id FROM rhv_report_day WHERE facility_id=? AND service_date=?",facility,date));require(row!=null&&Objects.equals(row.get("facility_id"),facility)&&Objects.equals(row.get("service_date"),date));if(!"raw-full-v1".equals(row.get("writer_kind"))||row.get("active_job_id")!=null)throw new IllegalStateException("report_source_path_conflict");latest=integer(row,"latest_revision");}
        void recordRosterUnavailable(String attemptPolicyHash) {
            alive();
            require(Objects.equals(policyHash,attemptPolicyHash));
            if (latest != 0) return;
            int changed=write("""
                    UPDATE rhv_report_day SET roster_unavailable=TRUE
                    WHERE facility_id=? AND service_date=? AND latest_revision=0 AND roster_unavailable=FALSE
                    """,facility,date);
            require(changed == 0 || changed == 1);
        }
        @Override public Map<String,Object> getLatest(){alive();if(latest==0)return null;var bundle=getRevision(latest);require(bundle!=null);return bundle;}
        @Override public Map<String,Object> getRevision(long revision){alive();require(revision>0&&revision<=MAX);var result=storedBundle(bound,facility,date,revision,Instant.parse(context.now()));alive();return original(result);}
        @Override public Map<String,Object> getSlot(String name){
            alive();require(member(name,"first_22","supplement_02"));
            var row=one(query("SELECT * FROM rhv_report_slot WHERE facility_id=? AND service_date=? AND slot=?",facility,date,name));
            return validatedSlot(row,facility,date,name,this::getRevision);
        }
        @Override public void putBundle(Map<String,Object> raw,List<Map<String,Object>> intents){
            alive();require(!retention.detailExpired(date,Instant.parse(context.now())));var bundle=ReportRecords.bundle(raw);scope(bundle,facility,date);var f=object(bundle.get("facility"));var metadata=object(bundle.get("metadata"));long revision=integer(f,"revision");require(revision==latest+1&&Objects.equals(metadata.get("policyHash"),policyHash));
            var expectedIntents=new HashSet<Object>();for(var selection:records(bundle.get("evidenceSelections")))for(Object id:(List<?>)selection.get("intentIds"))require(expectedIntents.add(id));var suppliedIntents=new HashSet<Object>();for(var rawIntent:Objects.requireNonNull(intents)){var intent=ReportRecords.intent(rawIntent);require(suppliedIntents.add(intent.get("intentId")));var selections=records(bundle.get("evidenceSelections")).stream().filter(v->Objects.equals(v.get("studentId"),intent.get("studentId"))&&Objects.equals(v.get("reportId"),intent.get("reportId"))&&Objects.equals(v.get("revision"),intent.get("reportRevision"))).toList();require(selections.size()==1&&((List<?>)selections.getFirst().get("intentIds")).contains(intent.get("intentId")));}require(expectedIntents.equals(suppliedIntents));
            require(one(query("SELECT * FROM rhv_report_bundle WHERE facility_id=? AND service_date=? AND revision=?",facility,date,revision))==null);var previous=getLatest();
            if(previous==null)require(metadata.get("supersedes")==null&&revision==1);else{var prior=object(previous.get("facility"));require(Objects.equals(prior.get("facilityReportId"),f.get("facilityReportId"))&&Objects.equals(metadata.get("supersedes"),map("facilityReportId",prior.get("facilityReportId"),"revision",prior.get("revision")))&&compare(f.get("publishedAt"),prior.get("publishedAt"))>=0);}
            if (retention.enabled()) {
                putSplitBundle(bundle, f, metadata, revision);
            } else {
                require(write("INSERT INTO rhv_report_bundle (facility_id,service_date,revision,facility_report_id,policy_hash,semantic_hash,data_cutoff_ms,published_at_ms,record_json) VALUES (?,?,?,?,?,?,?,?,?)",facility,date,revision,f.get("facilityReportId"),metadata.get("policyHash"),metadata.get("inputSemanticHash"),epoch(f.get("dataCutoff")),epoch(f.get("publishedAt")),encode(bundle))==1);
                for(var doc:records(bundle.get("reports"))){require(one(query("SELECT report_id,revision FROM rhv_report_student WHERE report_id=? AND revision=?",doc.get("reportId"),doc.get("revision")))==null);require(write("INSERT INTO rhv_report_student (report_id,revision,facility_id,service_date,facility_revision,student_id,record_json) VALUES (?,?,?,?,?,?,?)",doc.get("reportId"),doc.get("revision"),facility,date,revision,object(doc.get("facts")).get("studentId"),encode(doc))==1);}
            }
            require(write("UPDATE rhv_report_day SET latest_revision=?, roster_unavailable=FALSE WHERE facility_id=? AND service_date=? AND latest_revision=?",revision,facility,date,latest)==1);latest=revision;newBundles.add(revision);
            for(var intent:Objects.requireNonNull(intents))putEvidenceIntent(intent);
        }
        private void putSplitBundle(Map<String,Object> bundle, Map<String,Object> head,
                Map<String,Object> metadata, long revision) {
            var partition = LegacyReportDetailStorage.partition(bundle);
            require(write("""
                    INSERT INTO rhv_report_bundle(facility_id,service_date,revision,facility_report_id,policy_hash,
                        semantic_hash,data_cutoff_ms,published_at_ms,record_json,summary_hash) VALUES(?,?,?,?,?,?,?,?,?,?)
                    """,facility,date,revision,head.get("facilityReportId"),metadata.get("policyHash"),metadata.get("inputSemanticHash"),
                    epoch(head.get("dataCutoff")),epoch(head.get("publishedAt")),encode(partition.summary()),partition.summaryHash()) == 1);
            for (var student : partition.students()) {
                var summary = student.summary();
                var reportId = summary.get("reportId");
                var studentRevision = summary.get("revision");
                require(one(query("SELECT report_id,revision FROM rhv_report_student WHERE report_id=? AND revision=?",
                        reportId,studentRevision)) == null);
                require(write("""
                        INSERT INTO rhv_report_student(report_id,revision,facility_id,service_date,facility_revision,
                            student_id,record_json,summary_hash,detail_hash) VALUES(?,?,?,?,?,?,?,?,?)
                        """,reportId,studentRevision,facility,date,revision,object(summary.get("facts")).get("studentId"),
                        encode(summary),student.summaryHash(),student.detailHash()) == 1);
                if (student.detail() != null) require(write("""
                        INSERT INTO rhv_report_student_detail(report_id,revision,detail_json) VALUES(?,?,?)
                        """,reportId,studentRevision,encode(student.detail())) == 1);
            }
        }

        @Override public void putSlot(Map<String,Object> raw){alive();var value=ReportRecords.slot(raw);require(Objects.equals(value.get("policyHash"),policyHash));var bundle=getRevision(integer(value,"facilityRevision"));require(bundle!=null&&Objects.equals(value.get("policyHash"),object(bundle.get("metadata")).get("policyHash"))&&Objects.equals(value.get("inputSemanticHash"),object(bundle.get("metadata")).get("inputSemanticHash")));require(getSlot(text(value,"slot"))==null);require(write("INSERT INTO rhv_report_slot (facility_id,service_date,slot,facility_revision,record_json) VALUES (?,?,?,?,?)",facility,date,value.get("slot"),value.get("facilityRevision"),encode(value))==1);}
        @Override public Map<String,Object> getEvidenceSelection(String workId){alive();require(id(workId));var row=one(query("SELECT * FROM rhv_report_evidence_selection WHERE work_id=?",workId));if(row==null)return null;var value=selectionRow(row);var work=object(value.get("work"));require(Objects.equals(work.get("facilityId"),facility)&&Objects.equals(work.get("serviceDate"),date));selectionHistory(null,value);var bundle=getRevision(integer(work,"facilityRevision"));require(bundle!=null);selectionSupports(bundle,value);return value;}
        Map<String,Object> selectionFor(long revision){var row=one(query("SELECT * FROM rhv_report_evidence_selection WHERE facility_id=? AND service_date=? AND facility_revision=?",facility,date,revision));if(row==null)return null;var state=selectionRow(row);require(Objects.equals(object(state.get("work")).get("facilityId"),facility)&&Objects.equals(object(state.get("work")).get("serviceDate"),date));selectionHistory(null,state);return state;}
        @Override public void putEvidenceSelection(Map<String,Object> raw){
            alive();var value=ReportRecords.selection(raw);var work=object(value.get("work"));require(Objects.equals(work.get("facilityId"),facility)&&Objects.equals(work.get("serviceDate"),date));var old=getEvidenceSelection(text(work,"workId"));selectionHistory(old,value);
            var bundle=getRevision(integer(work,"facilityRevision"));require(bundle!=null);selectionSupports(bundle,value);
            if(old==null)require(write("INSERT INTO rhv_report_evidence_selection (work_id,facility_id,service_date,facility_revision,record_json) VALUES (?,?,?,?,?)",work.get("workId"),facility,date,work.get("facilityRevision"),encode(value))==1);
            else if(!old.equals(value))require(write("UPDATE rhv_report_evidence_selection SET record_json=? WHERE work_id=?",encode(value),work.get("workId"))==1);changedSelections.add(text(work,"workId"));
        }
        @Override public void putEvidenceIntent(Map<String,Object> raw){alive();var intent=ReportRecords.intent(raw);require(Objects.equals(intent.get("facilityId"),facility)&&Objects.equals(intent.get("serviceDate"),date));var bundle=getRevision(integer(intent,"facilityRevision"));require(bundle!=null);supports(bundle,intent);require(object(bundle.get("metadata")).get("evidencePolicy")!=null&&Objects.equals(object(object(bundle.get("metadata")).get("evidencePolicy")).get("version"),intent.get("policyVersion")));
            require(one(query("SELECT * FROM rhv_report_evidence_intent WHERE intent_id=?",intent.get("intentId")))==null);
            require(write("INSERT INTO rhv_report_evidence_intent (intent_id,facility_id,service_date,facility_revision,report_id,report_revision,student_id,device_id,capture_id,evidence_id,content_hash,state,request_id,attempts,attempted_at_ms,record_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,'pending',NULL,0,NULL,?)",intent.get("intentId"),facility,date,intent.get("facilityRevision"),intent.get("reportId"),intent.get("reportRevision"),intent.get("studentId"),intent.get("deviceId"),intent.get("captureId"),intent.get("evidenceId"),intent.get("contentHash"),encode(intent))==1);newIntents.add(text(intent,"intentId"));
        }
        List<Map<String,Object>> pendingIntents(){var result=new ArrayList<Map<String,Object>>();for(var row:query("SELECT * FROM rhv_report_evidence_intent WHERE facility_id=? AND service_date=? AND state='pending' ORDER BY intent_id",facility,date)){var intent=intentRow(row);require(Objects.equals(intent.get("facilityId"),facility)&&Objects.equals(intent.get("serviceDate"),date));validateIntent(intent);result.add(intent);}return List.copyOf(result);}
        List<Map<String,Object>> pendingSelections(){var result=new ArrayList<Map<String,Object>>();for(var row:query("SELECT * FROM rhv_report_evidence_selection WHERE facility_id=? AND service_date=? ORDER BY work_id",facility,date)){var state=selectionRow(row);var work=object(state.get("work"));require(Objects.equals(work.get("facilityId"),facility)&&Objects.equals(work.get("serviceDate"),date));selectionHistory(null,state);var bundle=getRevision(integer(work,"facilityRevision"));require(bundle!=null);selectionSupports(bundle,state);if(records(state.get("resolutions")).stream().anyMatch(v->Objects.equals(v.get("status"),"pending_metadata")))result.add(state);}return List.copyOf(result);}
        void validateIntent(Map<String,Object> intent){var bundle=getRevision(integer(intent,"facilityRevision"));require(bundle!=null);supports(bundle,intent);var state=selectionFor(integer(intent,"facilityRevision"));require(state!=null);intentSelection(intent,state);}
        void validateWrites(){alive();for(long revision:newBundles){var bundle=getRevision(revision);require(bundle!=null);var facility=object(bundle.get("facility"));var metadata=object(bundle.get("metadata"));var slot=getSlot(text(facility,"publicationSlot"));require(slot!=null&&Objects.equals(slot.get("outcome"),"published")&&integer(slot,"facilityRevision")==revision&&Objects.equals(slot.get("inputSemanticHash"),metadata.get("inputSemanticHash"))&&Objects.equals(slot.get("policyHash"),metadata.get("policyHash"))&&Objects.equals(slot.get("evaluatedAt"),facility.get("publishedAt"))&&Objects.equals(slot.get("dataCutoff"),facility.get("dataCutoff")));if(metadata.get("evidencePolicy")!=null){var state=selectionFor(revision);require(state!=null);selectionSupports(bundle,state);}}for(String id:newIntents){var row=one(query("SELECT * FROM rhv_report_evidence_intent WHERE intent_id=?",id));require(row!=null);validateIntent(intentRow(row));}for(String id:changedSelections){var state=getEvidenceSelection(id);require(state!=null);for(var resolution:records(state.get("resolutions")))if(Objects.equals(resolution.get("status"),"selected")){var row=one(query("SELECT * FROM rhv_report_evidence_intent WHERE intent_id=?",resolution.get("intentId")));require(row!=null);var intent=intentRow(row);require(Objects.equals(intent.get("facilityId"),facility)&&Objects.equals(intent.get("serviceDate"),date));intentSelection(intent,state);}}}
        void dispatch(Map<String,Object> record){alive();var row=one(query("SELECT * FROM rhv_report_evidence_intent WHERE intent_id=?",record.get("intentId")));require(row!=null);var intent=intentRow(row);require(Objects.equals(intent.get("facilityId"),facility)&&Objects.equals(intent.get("serviceDate"),date));validateIntent(intent);if(!Objects.equals(row.get("state"),"pending"))return;long attempts=integer(row,"attempts");require(attempts<MAX);long at=epoch(record.get("attemptedAt"));require(row.get("attempted_at_ms")==null||at>=((Number)row.get("attempted_at_ms")).longValue());require(write("UPDATE rhv_report_evidence_intent SET state=?,request_id=?,attempts=?,attempted_at_ms=? WHERE intent_id=? AND state='pending' AND attempts=?",record.get("status"),record.get("requestId"),attempts+1,at,record.get("intentId"),attempts)==1);}
    }
    private void interactive(SessionBoundTransactions.Context context,String facility){Objects.requireNonNull(context);require(Objects.equals(context.action(),"report.read"));currentScope(context,facility,null);context.requireJdbc(jdbc);}
    private static void currentScope(SessionBoundTransactions.Context context,String facility,String student){context.now();var grant=context.authorization().scope();require(grant instanceof AccessDecision.FacilityScope f&&Objects.equals(f.facilityId(),facility)||grant instanceof AccessDecision.StudentsScope s&&Objects.equals(s.facilityId(),facility)&&(student==null||s.studentIds().contains(student)));}
    public Map<String,Object> readLatest(SessionBoundTransactions.Context context,String facility,String date) {
        identifier(facility,date);
        interactive(context,facility);
        Instant now = context.now();
        if (retention.reportExpired(date,now)) return null;
        try (var bound = new ReportJdbcBoundary(jdbc)) {
            var value = storedLatest(bound,facility,date,now);
            context.now();
            return projected(value);
        }
    }
    boolean readRosterUnavailable(SessionBoundTransactions.Context context,String facility,String date) {
        identifier(facility,date);
        interactive(context,facility);
        if (retention.reportExpired(date,context.now())) return false;
        try (var bound=new ReportJdbcBoundary(jdbc)) {
            var marker=one(rows(bound,"""
                    SELECT facility_id,service_date FROM rhv_report_day
                    WHERE facility_id=? AND service_date=? AND latest_revision=0 AND roster_unavailable=TRUE
                    """,facility,date));
            context.now();
            if (marker == null) return false;
            require(Objects.equals(marker.get("facility_id"),facility)&&Objects.equals(marker.get("service_date"),date));
            return true;
        }
    }
    public Map<String,Object> readRevision(SessionBoundTransactions.Context context,String facility,String date,long revision) {
        identifier(facility,date);
        require(revision>0&&revision<=MAX);
        interactive(context,facility);
        Instant now = context.now();
        if (retention.reportExpired(date,now)) return null;
        try (var bound = new ReportJdbcBoundary(jdbc)) {
            var value = storedBundle(bound,facility,date,revision,now);
            context.now();
            return projected(value);
        }
    }
    public Map<String,Object> readStudentRevision(SessionBoundTransactions.Context context,String facility,String date,
            String student,String reportId,long revision){
        identifier(facility,date);require(id(student)&&id(reportId)&&count(revision,1));
        interactive(context,facility);currentScope(context,facility,student);
        Instant now = context.now();
        if (retention.reportExpired(date,now)) return null;
        try(var bound=new ReportJdbcBoundary(jdbc)){
            bound.check();
            // Keep the bundle -> student row lock order used by storedBundle.
            var row=one(jdbc.queryForList("""
                    SELECT * FROM rhv_report_student
                    WHERE report_id=? AND revision=? AND facility_id=? AND service_date=? AND student_id=?
                    """,reportId,revision,facility,date,student));
            bound.check();context.now();
            if(row==null)return null;
            require(Objects.equals(row.get("report_id"),reportId)&&integer(row,"revision")==revision
                    &&Objects.equals(row.get("facility_id"),facility)&&Objects.equals(row.get("service_date"),date)
                    &&Objects.equals(row.get("student_id"),student));
            var loaded = storedBundle(bound,facility,date,integer(row,"facility_revision"),now);
            require(loaded != null);
            var report = document(loaded.bundle(),reportId,revision);
            require(Objects.equals(object(report.get("facts")).get("studentId"),student));
            context.now();
            return loaded.forTeacher();
        }
    }
    List<Map<String,Object>> readEvidenceAvailability(SessionBoundTransactions.Context context,
            String facility,String date,Map<String,Object> bundle,List<Map<String,Object>> visibleReports) {
        identifier(facility,date);
        interactive(context,facility);
        long revision = integer(object(bundle.get("facility")),"revision");
        var visibleIds = new HashSet<Object>();
        for (var report : visibleReports) {
            currentScope(context,facility,text(object(report.get("facts")),"studentId"));
            visibleIds.add(report.get("reportId"));
        }
        if (visibleIds.isEmpty()) return List.of();

        try (var bound = new ReportJdbcBoundary(jdbc)) {
            // Use a snapshot read after the bundle lookup. The evidence writer also locks report rows.
            bound.check();
            var row = one(jdbc.queryForList("""
                    SELECT * FROM rhv_report_evidence_selection
                    WHERE facility_id=? AND service_date=? AND facility_revision=?
                    """,facility,date,revision));
            if (row == null) return List.of();
            var state = selectionRow(row);
            selectionHistory(null,state);
            selectionSupports(bundle,state);
            var resolutions = records(state.get("resolutions"));
            var candidates = records(object(state.get("work")).get("candidates"));
            var result = new ArrayList<Map<String,Object>>();
            for (int index = 0; index < candidates.size(); index++) {
                var candidate = candidates.get(index);
                if (!visibleIds.contains(candidate.get("reportId"))) continue;
                var resolution = resolutions.get(index);
                String status = switch (text(resolution,"status")) {
                    case "pending_metadata" -> readSourceAvailability(context,candidate);
                    case "selection_limit" -> "unavailable";
                    case "selected" -> readSelectedAvailability(context,text(resolution,"intentId"),candidate);
                    default -> throw new IllegalStateException("invalid_evidence_resolution");
                };
                var entry = new LinkedHashMap<>(pick(candidate,"reportId","reportRevision","evidenceId","contentHash"));
                entry.put("status",status);
                result.add(copy(entry));
            }
            bound.check();
            context.now();
            return List.copyOf(result);
        }
    }

    private String readSelectedAvailability(SessionBoundTransactions.Context context,String intentId,
            Map<String,Object> candidate) {
        var row = one(jdbc.queryForList("""
                SELECT i.state AS dispatch_state, r.state AS request_state, r.expires_at_ms AS request_expires,
                       a.state AS asset_state, a.expires_at_ms AS asset_expires
                FROM rhv_report_evidence_intent i
                LEFT JOIN rhv_evidence_request r ON r.request_id=i.request_id
                    AND r.facility_id=i.facility_id AND r.student_id=i.student_id AND r.device_id=i.device_id
                    AND r.capture_id=i.capture_id AND r.evidence_id=i.evidence_id AND r.content_hash=i.content_hash
                    AND JSON_UNQUOTE(JSON_EXTRACT(r.record_json,'$.purpose'))='report_evidence'
                    AND JSON_UNQUOTE(JSON_EXTRACT(r.record_json,'$.targetRef.kind'))='report'
                    AND JSON_UNQUOTE(JSON_EXTRACT(r.record_json,'$.targetRef.reportId'))=i.report_id
                    AND CAST(JSON_UNQUOTE(JSON_EXTRACT(r.record_json,'$.targetRef.revision')) AS UNSIGNED)=i.report_revision
                LEFT JOIN rhv_evidence_asset a ON a.asset_id=r.asset_id AND a.binding_key=r.binding_key
                WHERE i.intent_id=? AND i.report_id=? AND i.report_revision=?
                    AND i.evidence_id=? AND i.content_hash=?
                """,intentId,candidate.get("reportId"),candidate.get("reportRevision"),
                candidate.get("evidenceId"),candidate.get("contentHash")));
        if (row == null) throw new IllegalStateException("missing_report_evidence_intent");
        if ("unavailable".equals(row.get("dispatch_state"))) return "unavailable";
        if ("pending".equals(row.get("dispatch_state"))) return readSourceAvailability(context,candidate);
        long now = context.now().toEpochMilli();
        if ("ready".equals(row.get("request_state"))) {
            return "available".equals(row.get("asset_state")) && integer(row,"asset_expires") > now
                    ? "available" : "unavailable";
        }
        if (!member(row.get("request_state"),"requested","waiting_device","transferring","storing","failed")
                || integer(row,"request_expires") <= now) {
            return "unavailable";
        }
        return readSourceAvailability(context,candidate);
    }

    private String readSourceAvailability(SessionBoundTransactions.Context context,Map<String,Object> candidate) {
        long now = context.now().toEpochMilli();
        var row = one(jdbc.queryForList("""
                SELECT l.state,l.expires_at_ms,CAST(EXISTS (
                    SELECT 1 FROM rhv_evidence_asset a
                    WHERE a.binding_key=l.binding_key AND a.state='available' AND a.expires_at_ms>?
                ) AS UNSIGNED) AS reusable
                FROM rhv_evidence_local l
                WHERE l.facility_id=? AND l.student_id=? AND l.device_id=? AND l.capture_id=?
                    AND l.evidence_id=? AND l.content_hash=?
                """,now,candidate.get("facilityId"),candidate.get("studentId"),candidate.get("deviceId"),
                candidate.get("captureId"),candidate.get("evidenceId"),candidate.get("contentHash")));
        if (row == null || integer(row,"reusable") != 0) return "pending";
        return integer(row,"expires_at_ms") <= now || member(row.get("state"),"missing","expired","deleting","deleted")
                ? "unavailable" : "pending";
    }
    @Override public boolean selected(SessionBoundTransactions.Context context,Map<String,Object> rawBinding,Map<String,Object> rawUsage){
        Objects.requireNonNull(context);context.requireJdbc(jdbc);require(member(context.action(),"observation.write","evidence.read"));var binding=EvidenceWire.binding(rawBinding);var usage=EvidenceWire.usage(rawUsage);currentScope(context,text(binding,"facilityId"),text(binding,"studentId"));var target=object(usage.get("targetRef"));if(!Objects.equals(target.get("kind"),"report"))return false;
        try(var bound=new ReportJdbcBoundary(jdbc)){
            var matches=rows(bound,"SELECT * FROM rhv_report_evidence_intent WHERE report_id=? AND report_revision=? AND facility_id=? AND student_id=? AND device_id=? AND capture_id=? AND evidence_id=? AND content_hash=?",target.get("reportId"),target.get("revision"),binding.get("facilityId"),binding.get("studentId"),binding.get("deviceId"),binding.get("captureId"),binding.get("evidenceId"),binding.get("contentHash"));if(matches.isEmpty())return false;require(matches.size()==1);var intent=intentRow(matches.getFirst());require(ReportLedger.binding(intent).equals(binding)&&Objects.equals(intent.get("reportId"),target.get("reportId"))&&Objects.equals(intent.get("reportRevision"),target.get("revision")));
            String date = text(intent,"serviceDate");
            Instant now = context.now();
            if (retention.detailExpired(date,now)) return false;
            var bundle = original(storedBundle(bound,text(intent,"facilityId"),date,integer(intent,"facilityRevision"),now));
            if(bundle==null)return false;supports(bundle,intent);var stateRow=one(rows(bound,"SELECT * FROM rhv_report_evidence_selection WHERE facility_id=? AND service_date=? AND facility_revision=?",intent.get("facilityId"),intent.get("serviceDate"),intent.get("facilityRevision")));if(stateRow==null)return false;var state=selectionRow(stateRow);selectionHistory(null,state);selectionSupports(bundle,state);intentSelection(intent,state);context.now();bound.check();return true;
        }
    }
    /** Reloads a selected durable intent under an exact server-configured job capability. */
    public Map<String,Object> readIntentForJob(ReportJobTransactions.Context context,String intentId){
        Objects.requireNonNull(context);require(id(intentId));context.requireJdbc(jdbc);context.now();
        try(var bound=new ReportJdbcBoundary(jdbc)){
            // Match the publication/evidence lock order before inspecting any report rows.
            var intake=rows(bound,"SELECT singleton,revision FROM rhv_intake_revision WHERE singleton=1");require(intake.size()==1&&integer(intake.getFirst(),"singleton")==1);integer(intake.getFirst(),"revision");
            var row=one(rows(bound,"SELECT * FROM rhv_report_evidence_intent WHERE intent_id=?",intentId));if(row==null)return null;var intent=intentRow(row);require(Objects.equals(intent.get("intentId"),intentId));
            if(!Objects.equals(intent.get("facilityId"),context.facilityId())||!Objects.equals(intent.get("serviceDate"),context.serviceDate()))return null;
            String date = text(intent,"serviceDate");
            Instant now = Instant.parse(context.now());
            if (retention.detailExpired(date,now)) return null;
            var bundle = original(storedBundle(bound,text(intent,"facilityId"),date,integer(intent,"facilityRevision"),now));
            if(bundle==null)return null;
            if(!Objects.equals(object(bundle.get("metadata")).get("policyHash"),context.policyHash()))return null;
            supports(bundle,intent);var stateRow=one(rows(bound,"SELECT * FROM rhv_report_evidence_selection WHERE facility_id=? AND service_date=? AND facility_revision=?",intent.get("facilityId"),intent.get("serviceDate"),intent.get("facilityRevision")));if(stateRow==null)return null;
            var state=selectionRow(stateRow);selectionHistory(null,state);selectionSupports(bundle,state);intentSelection(intent,state);context.requireJdbc(jdbc);context.now();bound.check();return intent;
        }
    }
    /** Only the saved report intent can authorize a job request; caller-provided binding is not proof. */
    public boolean selectedForJob(ReportJobTransactions.Context context,Map<String,Object> rawBinding,Map<String,Object> rawUsage,String intentId){
        Objects.requireNonNull(context);context.requireJdbc(jdbc);context.now();var binding=EvidenceWire.binding(rawBinding);var usage=EvidenceWire.usage(rawUsage);var target=object(usage.get("targetRef"));
        if(!Objects.equals(binding.get("facilityId"),context.facilityId())||!Objects.equals(usage.get("purpose"),"report_evidence")||!Objects.equals(target.get("kind"),"report"))return false;
        var intent=readIntentForJob(context,intentId);boolean selected=intent!=null&&ReportLedger.binding(intent).equals(binding)&&Objects.equals(intent.get("reportId"),target.get("reportId"))&&Objects.equals(intent.get("reportRevision"),target.get("revision"));context.requireJdbc(jdbc);context.now();return selected;
    }
}
