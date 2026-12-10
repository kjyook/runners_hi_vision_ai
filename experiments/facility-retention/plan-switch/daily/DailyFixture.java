package com.runnershigh.service.retention;

import static com.runnershigh.service.observations.ObservationValues.map;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import com.runnershigh.service.reports.ReportInputConfiguration;
import com.runnershigh.service.reports.ReportJobRegistry;
import com.runnershigh.service.reports.ReportJobTransactions;
import com.runnershigh.service.reports.bounded.BoundedReportPreparation;
import com.runnershigh.service.reports.bounded.EndReportStorage;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class DailyFixture {
    static final LocalDate FIRST = LocalDate.of(2026, 8, 1);
    static final int[] COUNTS = {480,250,120,80,64,32,16,8};
    static final String HASH = "0".repeat(64);
    final JdbcTemplate jdbc;
    final DataSourceTransactionManager manager;
    final int pct;
    final TransactionTemplate tx;
    DailyFixture(JdbcTemplate jdbc, DataSourceTransactionManager manager, int pct) {
        this.jdbc=jdbc; this.manager=manager; this.pct=pct; tx=new TransactionTemplate(manager);
    }
    void init() {
        jdbc.update("insert into rhv_account values ('bench','bench','unused','active',1,'2026-01-01 00:00:00.000')");
        jdbc.update("insert into rhv_device_enrollment values ('bench',?,'2026-01-01','2027-01-01',null)", HASH);
        jdbc.execute("create table daily_roster(n int primary key, facility varchar(8), student varchar(16), pub boolean)");
        jdbc.execute("""
            create table daily_expected (
              rid varchar(128) character set ascii collate ascii_bin primary key, n int not null,
              dt char(10) character set ascii collate ascii_bin not null, confirmed boolean not null,
              facility varchar(8) character set ascii collate ascii_bin not null,
              student varchar(16) character set ascii collate ascii_bin not null, key(dt))
            """);
        int seq=0;
        for (int i=0;i<COUNTS.length;i++) {
            String f="f"+i;
            jdbc.update("insert into rhv_facility values (?,?,'active')", f,f);
            var rows=new ArrayList<Object[]>();
            for (int k=0;k<COUNTS[i];k++,seq++) rows.add(new Object[]{seq,f,"s"+seq,k<3});
            jdbc.batchUpdate("insert into daily_roster values(?,?,?,?)", rows);
        }
        jdbc.update("insert into rhv_student select student,facility,student,'active' from daily_roster");
        jdbc.update("""
            insert into rhv_device_registration select concat('dev',n),'bench','bench',facility,student,
              concat('reg',n),1,'2026-01-01','2027-01-01',null from daily_roster where pub
            """);
    }

    // 90 days are loaded in chronological transactions. At the initial boundary only the
    // newest 30 detail cohorts survive; older report summaries and confirmations remain.
    void insertDay(int day, boolean excludePublished, boolean details) {
        String date=FIRST.plusDays(day).toString(), prefix="r"+day+"-";
        String subset=excludePublished?" where not pub":"";
        tx.executeWithoutResult(status -> {
            int n=jdbc.update("""
                insert into rhv_report_student_data(report_id,revision,facility_id,service_date,student_id,
                record_json,payload_schema,source_kind,payload_hash,summary_hash,detail_hash,semantic_hash,
                end_event_id,end_input_hash,end_published_at_ms)
                select concat(?,n),1,facility,?,student,'{}','bounded-student-payload-v1','interval-v1',
                    ?,?,?,?,concat('end-',?,n),?,1 from daily_roster
                """ +subset,prefix,date,HASH,HASH,HASH,HASH,prefix,HASH);
            require(n==(excludePublished?1026:1050),"inserted summaries "+n);
            jdbc.update("insert into daily_expected select concat(?,n),n,?,(?=100 or mod(n,10)=0),facility,student from daily_roster"+subset,prefix,date,pct);
            if (details) jdbc.update("insert into rhv_report_student_detail select concat(?,n),1,'{}' from daily_roster"+subset,prefix);
            var confirmations=jdbc.query("select rid,n from daily_expected where dt=? and confirmed order by n",
                    (r,i)->new Object[]{r.getString(1),"c"+day+"-"+r.getInt(2)},date);
            jdbc.batchUpdate("insert into rhv_report_confirmation values(?,1,'bench',?,1)",confirmations);
        });
        // An ordinary application read keeps both physical lookup indexes in active use
        // between dates. All persistent-stat updates are left to InnoDB.
        jdbc.queryForList("select student_id from rhv_report_student where report_id=? and revision=1",prefix+"8");
        jdbc.queryForList("select confirmation_id from rhv_report_confirmation where report_id=? and report_revision=1",prefix+"10");
    }
    static void require(boolean ok,String description) {
        if (!ok) throw new AssertionError(description);
    }

    record Publication(int n, String f,String student,String event,long seq,long end,long now,String date,
                       ReportInputConfiguration config,ReportJobTransactions boundary) {}
    List<Publication> preparePublications(int day) {
        LocalDate date=FIRST.plusDays(day);
        Instant begin=date.minusDays(1).atTime(15,0).toInstant(ZoneOffset.UTC);
        Instant end=date.atTime(13,0).toInstant(ZoneOffset.UTC);
        Instant supplement=date.atTime(17,0).toInstant(ZoneOffset.UTC);
        Instant now=date.atTime(3,0).toInstant(ZoneOffset.UTC);
        long ended=now.minusSeconds(240).toEpochMilli();
        var pubs=new ArrayList<Publication>();
        for(var row:jdbc.queryForList("select n,facility,student from daily_roster where pub order by mod(n,3),facility,n")){
            int n=(int)row.get("n");String f=(String)row.get("facility"),s=(String)row.get("student");
            String id="d"+day+"-"+n, session="sess"+id, dev="dev"+n, event="pub"+id;
            jdbc.update("insert into rhv_study_session(session_id,facility_id,student_id) values(?,?,?)",session,f,s);
            jdbc.update("""
                insert into rhv_study_event(event_id,event_revision,session_id,sequence,facility_id,student_id,device_id,
                    provenance,occurred_at_ms,received_at_ms,record_json,command_id,account_id,command_device_id,
                    applied_revision,command_json,end_report_date,end_report_due_ms)
                values (?,1,?,1,?,?,?,'study_command',?,?,'{"kind":"end"}',?,'bench',?,?,'{}',?,?)
                """,event,session,f,s,dev,ended,ended,"cmd"+id,dev,day-89,date.toString(),ended);
            long seq=jdbc.queryForObject("select report_source_seq from rhv_study_event where event_id=?",Long.class,event);
            var period=map("facilityId",f,"serviceDate",date.toString(),"start",millis(begin),"end",millis(end),
                    "timezone","Asia/Seoul","dayPolicyVersion","bench-day-v1");
            var quality=map("minPresenceObservations",1,"minReceivedCoverage",0.5,"minPresenceCoverage",0.5,"minDistinctPeriods",1);
            var conf=new ReportInputConfiguration(map("period",period,"firstDataCutoff",millis(end),"supplementDataCutoff",millis(supplement)),
                    map("version","bench-v1","scope","day","mode","research","modelQuality","unverified","qualityEvidenceRef",null,
                            "periodMinutes",30,"maxExpectedSlots",10000,"quality",quality,"focus",null,"attention",null),null);
            var registry=new ReportJobRegistry("bench-v1",List.of(map("facilityId",f,"serviceDate",date.toString(),"jobId","job"+id,
                    "policyHash",conf.policyHash(),"validFrom","2026-01-01T00:00:00.000Z","validUntil","2027-01-01T00:00:00.000Z")));
            pubs.add(new Publication(n,f,s,event,seq,ended,now.toEpochMilli(),date.toString(),conf,
                    new ReportJobTransactions(jdbc,manager,Clock.fixed(now, ZoneOffset.UTC),()->registry)));
            jdbc.update("insert into daily_expected values(?,?,?,?,?,?)",
                    BoundedReportPreparation.reportId(f,date.toString(),s),n,date.toString(),pct==100||n%10==0,f,s);
        }
        require(pubs.size()==24,"publication count");
        return pubs;
    }
    static String millis(Instant t){return new java.time.format.DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(t);}
    List<double[]> publish(List<Publication> pubs,long start,int scheduledWake) {
        var storage=new EndReportStorage(jdbc);
        var intervals=new MysqlStudyIntervalRepository(jdbc,new MysqlStudyIntervalRepository.Limits(1000,10,10000000,10000,10000000,50));
        var result=new ArrayList<double[]>();
        for(var p:pubs){
            long a=System.nanoTime();
            p.boundary.executeBounded(p.f,p.date,context->{
                storage.generate(context,intervals,p.config,p.student,p.event,p.seq,p.end,p.now,120000,10000);
                return null;
            });
            result.add(new double[]{p.n,(a-start)/1e6,(System.nanoTime()-a)/1e6,scheduledWake});
        }
        return result;
    }
    int verifyPublished(int day) {
        // The student-day report ID was calculated before publication. Match the actual
        // report to the one END event expected for each facility/student/closed day.
        int count=count("""
            select count(distinct v.event_id) from daily_expected e
            join daily_roster r on r.n=e.n and r.pub
            join rhv_report_student_data s on s.public_report_id=e.rid and s.public_revision=1
                 and s.facility_id=e.facility and s.student_id=e.student and s.service_date=e.dt
            join rhv_study_event v on v.event_id=concat('pubd',?,'-',e.n) and v.event_revision=1
                 and v.event_id=s.end_event_id and v.facility_id=e.facility and v.student_id=e.student
                 and v.end_report_date=e.dt and v.end_report_due_ms is null
            where e.dt=?
            """,day,FIRST.plusDays(day).toString());
        require(count==24,"missing/misdirected END publication: "+count);
        return count;
    }
    void verify(int oldest,int newest,int detailOldest) {
        String first=FIRST.plusDays(oldest).toString(),last=FIRST.plusDays(newest).toString(),
            detail=FIRST.plusDays(detailOldest).toString();
        int days=newest-oldest+1,expected=days*1050;
        require(count("select count(*) from daily_expected where dt between ? and ?",first,last)==expected,"expected reports");
        require(count("select count(*) from rhv_report_student")==expected,"report count");
        require(count("select count(*) from rhv_report_student_detail")==(newest-detailOldest+1)*1050,"detail count");
        require(count("select count(*) from rhv_report_confirmation")==days*(pct==100?1050:105),"confirmation count");
        // Each expected key must own the same facility/date/student. Equal total counts rule out extra keys.
        require(count("""
            select count(*) from daily_expected e
            left join rhv_report_student_data s on s.public_report_id=e.rid and s.public_revision=1
            left join rhv_report_student_data d on d.detail_report_id=e.rid and d.detail_revision=1
            left join rhv_report_confirmation c on c.report_id=e.rid and c.report_revision=1 and c.confirmed_by_account_id='bench'
            where e.dt between ? and ? and (s.row_id is null or s.facility_id<>e.facility or s.service_date<>e.dt
                or s.student_id<>e.student or (d.row_id is not null)<>(e.dt>=?) or (c.report_id is not null)<>e.confirmed)
            """,first,last,detail)==0,"wrong report/detail/confirmation identity, date or owner");
    }
    int count(String sql,Object...args){return jdbc.queryForObject(sql,Integer.class,args);}
}
