package com.runnershigh.service.retention;

import static com.runnershigh.service.retention.DailyFixture.*;
import com.runnershigh.service.observations.StudentNavIntervalReader;
import com.runnershigh.service.studentnav.*;
import com.zaxxer.hikari.HikariDataSource;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.GZIPOutputStream;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.datasource.*;
import org.testcontainers.mysql.MySQLContainer;

public final class DailyStudy {
    static final String IMAGE="mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902";
    record Sample(String facility,String sql,String trace,String plan) {}
    static final class WorkJdbc extends JdbcTemplate {
        final List<Sample> samples=new ArrayList<>();
        final boolean traceEnabled;
        WorkJdbc(SingleConnectionDataSource db,boolean traceEnabled){ super(db);this.traceEnabled=traceEnabled; }
        @Override public <T> List<T> query(String sql,RowMapper<T> mapper,Object...args) {
            if(!sql.contains("c.confirmation_id FROM rhv_report_student s")) return super.query(sql,mapper,args);
            if(!traceEnabled){
                var actual=super.query(sql,mapper,args);
                samples.add(new Sample(args[0].toString(),sql,null,"unmeasured"));
                return actual;
            }
            // Collect the optimizer's own trace of this execution. The first table in refine_plan
            // is the outer side of the selected join. Keep the original trace for independent audit.
            execute("SET optimizer_trace='enabled=on'");
            try {
                List<T> actual=super.query(sql,mapper,args);
                var evidence=queryForMap("SELECT TRACE AS tr, MISSING_BYTES_BEYOND_MAX_MEM_SIZE AS lost FROM information_schema.OPTIMIZER_TRACE");
                require(((Number)evidence.get("lost")).longValue()==0,"truncated optimizer trace");
                String trace=(String)evidence.get("tr");
                samples.add(new Sample(args[0].toString(),sql,trace,order(trace)));
                return actual;
            } finally { execute("SET optimizer_trace='enabled=off'"); }
        }
        static String order(String trace){
            var m=java.util.regex.Pattern.compile("\"refine_plan\"\\s*:\\s*\\[\\s*\\{\\s*\"table\"\\s*:\\s*\"([^\"]+)").matcher(trace);
            if(!m.find())return "unclassified";
            String table=m.group(1).toLowerCase(Locale.ROOT);
            if(table.contains("rhv_report_student_data")||table.equals("`s`"))return "report-first";
            if(table.contains("rhv_report_confirmation")||table.equals("`c`"))return "confirmation-first";
            return "unclassified";
        }
    }
    final String key;
    final String variant;
    final Path out;
    final int rep,pct;
    final boolean traced;
    final Map<String,BufferedWriter> writers=new LinkedHashMap<>();
    final JdbcTemplate db;
    final WorkJdbc worker;
    final DailyFixture fixture;
    final DataSourceTransactionManager workerTx;
    final long workerId;
    long last;
    int tick;
    DailyStudy(Path out,String variant,int rep,int pct,boolean traced,HikariDataSource pool,SingleConnectionDataSource sticky) {
        this.out=out;this.variant=variant;this.rep=rep;this.pct=pct;this.traced=traced;key=(traced?"":"control-")+variant+"-"+pct+"-r"+rep;
        db=new JdbcTemplate(pool);worker=new WorkJdbc(sticky,traced);workerTx=new DataSourceTransactionManager(sticky);
        fixture=new DailyFixture(db,new DataSourceTransactionManager(pool),pct);
        workerId=worker.queryForObject("select ps_current_thread_id()",Long.class);
    }
    BufferedWriter file(String stem,boolean zip) throws IOException {
        String name="plan-switch-daily-"+key+"-"+stem+(zip?".jsonl.gz":".tsv");
        var p=out.resolve(name);
        OutputStream raw=Files.newOutputStream(p,StandardOpenOption.CREATE_NEW);
        var w=new BufferedWriter(new OutputStreamWriter(zip?new GZIPOutputStream(raw):raw,StandardCharsets.UTF_8));
        writers.put(stem,w);return w;
    }
    void write(String name,Object...cells) throws IOException {
        var w=writers.get(name);
        w.write(String.join("\t",Arrays.stream(cells).map(Objects::toString).toList()));w.newLine();w.flush();
    }
    record Stat(String table,long timestamp,long estimated,long pfxTimestamp,long pfxCardinality) {}
    Map<String,Stat> stats(String phase,int index) throws IOException {
        Map<String,Stat> snapshot=new LinkedHashMap<>();
        for(var r:db.queryForList("""
                select t.table_name,t.last_update,t.n_rows,t.clustered_index_size,t.sum_of_other_index_sizes,
                    unix_timestamp(t.last_update) ts,i.stat_value pfx,unix_timestamp(i.last_update) its
                from mysql.innodb_table_stats t join mysql.innodb_index_stats i
                  on i.database_name=t.database_name and i.table_name=t.table_name
                 and i.index_name='PRIMARY' and i.stat_name='n_diff_pfx01'
                where t.database_name=database() and t.table_name in ('rhv_report_student_data','rhv_report_confirmation')
                order by t.table_name
                """)){
            String name=(String)r.get("table_name");
            var stat=new Stat(name,((Number)r.get("ts")).longValue(),((Number)r.get("n_rows")).longValue(),
                    ((Number)r.get("its")).longValue(),((Number)r.get("pfx")).longValue());
            snapshot.put(name,stat);
            write("stats",phase,index,Instant.now(),name,r.get("last_update"),stat.estimated,r.get("clustered_index_size"),
                    r.get("sum_of_other_index_sizes"),stat.pfxTimestamp,stat.pfxCardinality);
        }
        require(snapshot.size()==2,"missing table or primary index statistics");
        return snapshot;
    }
    void waitForAutomaticStats(Map<String,Stat> empty)throws Exception{
        // Each table's row estimate must represent the loaded order of magnitude. The
        // confirmation's first PK part is report ID (one confirmation per confirmed report).
        long physicalReports=126000,confirmed=pct==100?94500:9450;
        for(int waited=0;waited<=180;waited+=5){
            var snap=stats("settling-seconds",waited);
            var report=snap.get("rhv_report_student_data");var confirmation=snap.get("rhv_report_confirmation");
            boolean refreshed=report.timestamp>empty.get(report.table).timestamp
                    &&confirmation.timestamp>empty.get(confirmation.table).timestamp
                    &&confirmation.pfxTimestamp>empty.get(confirmation.table).pfxTimestamp;
            boolean sizeable=inRange(report.estimated,physicalReports)&&inRange(confirmation.estimated,confirmed)
                    &&inRange(confirmation.pfxCardinality,confirmed);
            if(waited>=60&&refreshed&&sizeable){write("meta","seedSettleSeconds",waited);return;}
            if(waited<180)Thread.sleep(5000);
        }
        throw new IllegalStateException("automatic statistics did not mature; see settling-seconds, no measured days started");
    }
    static boolean inRange(long estimate,long target){return estimate>=target/2&&estimate<=target*2;}
    void run(int days) throws Exception {
        try {
            file("rows",false); file("queries",false);file("publish",false);file("wakes",false);file("stats",false);if(traced)file("trace",true);file("meta",false);
            write("rows","day","expiredDate","simulatedNow","confirmedPercent","expiredReports","newReports","batch","wakes","drainMs","queryN",
                "queryMs","queryRows","reportFirst","confirmationFirst","unknownPlan","unmeasuredPlan","switchesWithinDay","switchesWithinFacilityDay",
                "allPublished","publishedStartingBeforeDrain","pubP95Ms","pubMaxMs","pubOverlappedWake","pubActiveP95Ms","pubActiveMaxMs","verifiedEndBindings","deadlocks","identityAudit");
            write("queries","day","wake","ordinal","event","facility","plan","queryMs","rowsExamined","rowsSent");
            write("publish","day","roster","startMs","durationMs","scheduledWake","startedBeforeDrain","overlappedWake");
            write("wakes","day","wake","startMs","finishMs","remainingSummary","remainingDetail","publicationsScheduled","queryN");
            write("stats","phase","dayIndex","observedAtUtc","table","lastUpdate","approxNRows","clusteredPages","otherIndexPages","primaryPrefixLastUpdateEpoch","primaryPrefixCardinality");
            write("meta","key","value");
            write("meta","imageDigest",IMAGE);
            write("meta","mysql",db.queryForObject("select version()",String.class));
            write("meta","java",System.getProperty("java.version"));
            write("meta","variant",variant);write("meta","repeat",rep);write("meta","confirmationPercent",pct);
            write("meta","traced",traced);write("meta","runStartUtc",Instant.now());write("meta","batch",128);
            for (String name:List.of("innodb_stats_auto_recalc","innodb_stats_persistent","innodb_stats_persistent_sample_pages","transaction_isolation")) {
                write("meta",name,db.queryForObject("select @@global."+name,String.class));
            }
            db.execute("SET GLOBAL innodb_monitor_enable='lock_deadlocks'");
            db.update("update performance_schema.setup_consumers set enabled='YES' where name in ('events_statements_current','events_statements_history_long')");
            worker.execute("SET optimizer_trace_max_mem_size=1048576");
            fixture.init();
            var empty=stats("empty",-1);
            for(int i=0;i<90;i++) {
                fixture.insertDay(i,false,i>=60);
                stats("initial",i);
                Thread.sleep(150);
            }
            fixture.verify(0,89,60);
            waitForAutomaticStats(empty);
            System.out.println("SEEDED "+key+" days=90 reports=94500");
            for(int day=0;day<days;day++)measure(day);
        } finally {for(var writer:writers.values())writer.close();}
    }
    long deadlocks(){return db.queryForObject("select count from information_schema.innodb_metrics where name='lock_deadlocks' and status='enabled'",Long.class);}
    void measure(int day) throws Exception {
        String stale=FIRST.plusDays(day).toString(),detailStale=FIRST.plusDays(day+60).toString();
        int add=day+90;Instant target=FIRST.plusDays(day+91).atTime(3,0).toInstant(ZoneOffset.UTC);
        Clock wall=Clock.systemUTC(),clock=Clock.offset(wall,Duration.between(wall.instant(),target));
        var policy=new StudyRetentionPolicy(true);
        require(stale.equals(policy.reportCutoff(target))&&detailStale.equals(policy.detailCutoff(target)),"cutoff mismatch");
        var service=new DayStatsService(new NavRepository(worker),new NavFrameSource(new StudentNavIntervalReader(worker)),clock);
        var job=new StudyRetentionJob(new StudyRetentionQueue(worker,workerTx),new StudyRetentionCleanup(worker,128,service),policy,clock);
        require(fixture.count("select count(*) from rhv_report_student where service_date<=?",stale)==1050,"eligibility");
        var pubs=fixture.preparePublications(add);
        var intervals=new ArrayList<double[]>();
        long oldDead=deadlocks();
        var window=new DayWindow(day);
        List<double[]> timings;
        long start=System.nanoTime();double drained;
        try(var publisher=Executors.newSingleThreadExecutor()){
            var flights=new ArrayList<Future<List<double[]>>>();
            int issued=0, remaining=2100, previousRemaining=2100;
            long next=start;
            while(true){
                long wait=next-System.nanoTime();if(wait>0)TimeUnit.NANOSECONDS.sleep(wait);
                int wake=intervals.size()+1;
                if(wake>80)throw new IllegalStateException("80 wakes without draining "+stale);
                // One per facility on the first wake, then spread remaining publications in
                // proportion to the observed drain rate. Do not wait for the publisher here.
                int estimatedWakes=(int)Math.ceil(remaining/(double)Math.max(1,previousRemaining-remaining));
                int quota=wake==1?8:Math.min(24-issued,Math.max(1,(int)Math.ceil((24-issued)/(double)Math.max(1,estimatedWakes))));
                if(quota>0){
                    var group=List.copyOf(pubs.subList(issued,issued+quota));
                    flights.add(publisher.submit(()->fixture.publish(group,start,wake)));issued+=quota;
                }
                long begin=System.nanoTime();job.runScheduled();long finish=System.nanoTime();
                next=finish+TimeUnit.SECONDS.toNanos(15); // Spring @Scheduled(fixedDelay), not fixedRate.
                double b=(begin-start)/1e6,e=(finish-start)/1e6;intervals.add(new double[]{b,e});
                for(var flight:flights)if(flight.isDone())flight.get();
                require(deadlocks()==oldDead,"InnoDB deadlock");
                require(fixture.count("select count(*) from rhv_study_retention_work where failures>0")==0,"cleanup phase failed");
                int left=fixture.count("select count(*) from rhv_report_student where service_date<=?",stale);
                int oldDetails=fixture.count("""
                    select count(*) from daily_expected e join rhv_report_student_data d on d.detail_report_id=e.rid and d.detail_revision=1
                    where e.dt=?
                    """,detailStale);
                int samples=read(window,wake);
                write("wakes",day+1,wake,b,e,left,oldDetails,quota,samples);
                previousRemaining=remaining;remaining=left+oldDetails;
                if(left==0 && oldDetails==0){drained=e;break;}
            }
            // The real day can drain earlier than projected. Keep its remaining arrivals
            // among the 1,050 new reports and mark them outside the cleanup window.
            if(issued<24){
                var rest=List.copyOf(pubs.subList(issued,24));
                flights.add(publisher.submit(()->fixture.publish(rest,start,0)));
            }
            timings=new ArrayList<>();
            for(var flight:flights)timings.addAll(flight.get());
        }
        require(timings.size()==24,"publisher samples");
        fixture.insertDay(add,true,true);
        fixture.verify(day+1,add,day+61);
        int bindings=fixture.verifyPublished(add);
        require(fixture.count("select count(*) from rhv_study_event where end_report_due_ms is not null")==0,"end event remained due");
        require(deadlocks()==oldDead,"InnoDB deadlock at audit");
        var durations=new ArrayList<Double>();var active=new ArrayList<Double>();
        for(var p:timings){
            boolean before=p[1]<drained;
            boolean overlap=intervals.stream().anyMatch(w->p[1]<w[1]&&p[1]+p[2]>w[0]);
            write("publish",day+1,(int)p[0],p[1],p[2],(int)p[3],before,overlap);
            if(overlap)active.add(p[2]);
            if(before)durations.add(p[2]);
        }
        require(!durations.isEmpty(),"no publisher overlapped cleanup window");
        durations.sort(null);active.sort(null);
        write("rows",day+1,stale,target,pct,1050,1050,128,intervals.size(),drained,window.ordinal,window.ms,window.examined,
                window.report,window.confirm,window.unknown,window.unmeasured,window.switches,window.localSwitch,24,durations.size(),
                durations.get((int)Math.ceil(.95*durations.size())-1),durations.getLast(),active.size(),
                active.isEmpty()?"NA":active.get((int)Math.ceil(.95*active.size())-1),active.isEmpty()?"NA":active.getLast(),bindings,deadlocks()-oldDead,"pass");
        stats("after-append",day+1);
        System.out.printf(Locale.ROOT,"DAY %s %d wakes=%d ms=%.1f samples=%d unclassified=%d%n",key,day+1,intervals.size(),drained,window.ordinal,window.unknown);
    }
    static final class DayWindow{
        final int day;int ordinal,report,confirm,unknown,unmeasured,switches,localSwitch;long examined;double ms;String previous;
        final Map<String,String> previousByFacility=new HashMap<>();
        DayWindow(int day){this.day=day;}
    }
    int read(DayWindow d,int wake)throws Exception{
        var events=db.queryForList("""
            select event_id AS id,timer_wait/1000000000 AS ms,rows_examined AS examined,rows_sent AS sent
            from performance_schema.events_statements_history_long
            where thread_id=? and event_id>? and sql_text like 'SELECT %c.confirmation_id FROM rhv_report_student s%'
            order by event_id
            """,workerId,last);
        require(events.size()==worker.samples.size(),"performance schema lost or duplicated SELECT "+events.size()+" vs "+worker.samples.size());
        var trace=writers.get("trace");
        for(int i=0;i<events.size();i++){
            var event=events.get(i);var s=worker.samples.get(i);String plan=s.plan;
            last=((Number)event.get("id")).longValue();
            d.ms+=((Number)event.get("ms")).doubleValue();d.examined+=((Number)event.get("examined")).longValue();
            if(!traced)d.unmeasured++;else if(plan.equals("report-first"))d.report++;else if(plan.equals("confirmation-first"))d.confirm++;else d.unknown++;
            if(d.previous!=null&&!d.previous.equals(plan))d.switches++;
            String prev=d.previousByFacility.put(s.facility,plan);if(prev!=null&&!prev.equals(plan))d.localSwitch++;
            d.previous=plan;
            write("queries",d.day+1,wake,++d.ordinal,last,s.facility,plan,event.get("ms"),event.get("examined"),event.get("sent"));
            if(traced){trace.write("{\"day\":"+(d.day+1)+",\"wake\":"+wake+",\"ordinal\":"+d.ordinal+",\"trace\":"+s.trace.replace("\n","")+"}");trace.newLine();}
        }
        if(traced)trace.flush();worker.samples.clear();return events.size();
    }
    public static void main(String[] args)throws Exception{
        var out=Path.of(args[0]);Files.createDirectories(out);
        String variant=args[1];int pct=Integer.parseInt(args[2]),rep=Integer.parseInt(args[3]),days=Integer.parseInt(args[4]);
        var cls=StudyRetentionCleanup.class.getProtectionDomain().getCodeSource().getLocation();
        System.out.println("CONFIG variant="+variant+" confirmation="+pct+" rep="+rep+" source="+cls);
        try(var mysql=new MySQLContainer(IMAGE).withCommand("--skip-log-bin","--performance-schema-max-sql-text-length=8192",
                "--performance-schema-events-statements-history-long-size=20000").withDatabaseName("scratch_daily")){
            mysql.start();
            try(var pool=new HikariDataSource()){
                pool.setJdbcUrl(mysql.getJdbcUrl());pool.setUsername("root");pool.setPassword(mysql.getPassword());pool.setMaximumPoolSize(5);
                Flyway.configure().dataSource(pool).load().migrate();
                try(var conn=pool.getConnection()){
                    var runner=new DailyStudy(out,variant,rep,pct,args[5].equals("trace"),pool,new SingleConnectionDataSource(conn,true));
                    runner.run(days);
                }
            }
        }
    }
}
