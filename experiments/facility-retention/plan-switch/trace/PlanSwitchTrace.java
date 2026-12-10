package com.runnershigh.service.retention;

import com.zaxxer.hikari.HikariDataSource;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.json.JsonMapper;

/** Trace only the actual teacher-confirmation SELECT on one pinned retention worker. */
final class PlanSwitchTrace implements AutoCloseable {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TARGET = "SELECT c.confirmation_id FROM rhv_report_student s";
    private static final String TABLES = "('rhv_report_student_data','rhv_report_confirmation')";
    private static final String UTC = "DATE_FORMAT(UTC_TIMESTAMP(6),'%Y-%m-%dT%H:%i:%s.%fZ')";
    private static long seedEnd;
    static void seedEnded() { seedEnd = System.nanoTime(); }
    static void configure(HikariDataSource pool) {
        new JdbcTemplate(pool).update("""
                UPDATE performance_schema.setup_consumers SET ENABLED='YES'
                WHERE NAME IN ('events_statements_current','events_statements_history_long')
                """);
    }
    private final Connection connection, observerConnection;
    final SingleConnectionDataSource worker;
    final JdbcTemplate jdbc;
    private final JdbcTemplate observer;
    private final long thread, firstEvent;
    private final Path folder;
    private final String mode;
    private final BufferedWriter stats, plans, traces;
    private final List<Call> calls = new ArrayList<>();
    private final List<Chunk> chunks = new ArrayList<>();
    private record Call(int poll,String facility, long start,long javaNanos,int sent,boolean sampled) {}
    private record Chunk(int poll,String facility,int changed,long elapsedNanos,String phases) {}
    private int poll=1;
    private static BufferedWriter gzip(Path path) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(path)),StandardCharsets.UTF_8));
    }
    private static void jsonLine(BufferedWriter out, Object... fields) {
        var record=new LinkedHashMap<String,Object>();
        for (int i=0;i<fields.length;i+=2) record.put((String)fields[i],fields[i+1]);
        try { out.write(JSON.writeValueAsString(record)); out.newLine(); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
    PlanSwitchTrace(HikariDataSource pool) throws Exception {
        var current=TraceSeries.current;
        mode=current.mode();
        folder=Path.of(System.getProperty("bench.profileDir"),current.id());
        stats=gzip(folder.resolve("stats.jsonl.gz")); plans=gzip(folder.resolve("plans.jsonl.gz")); traces=gzip(folder.resolve("traces.jsonl.gz"));
        connection=pool.getConnection(); observerConnection=pool.getConnection();
        worker=new SingleConnectionDataSource(connection,true);
        observer=new JdbcTemplate(new SingleConnectionDataSource(observerConnection,true));
        observer.execute("SET SESSION time_zone='+00:00'");
        observer.update("UPDATE performance_schema.threads SET INSTRUMENTED='NO' WHERE THREAD_ID=PS_CURRENT_THREAD_ID()");
        try(var s=connection.createStatement()) {
            s.executeUpdate("UPDATE performance_schema.threads SET INSTRUMENTED='YES' WHERE THREAD_ID=PS_CURRENT_THREAD_ID()");
            s.execute("SET SESSION optimizer_trace_max_mem_size=4194304");
            s.execute("SET SESSION optimizer_trace='enabled=off'");
            try(var rs=s.executeQuery("SELECT PS_CURRENT_THREAD_ID()")) { rs.next(); thread=rs.getLong(1); }
        }
        firstEvent=observer.queryForObject("SELECT COALESCE(MAX(EVENT_ID),0) FROM performance_schema.events_statements_history_long WHERE THREAD_ID=?",Long.class,thread);
        jdbc=new TargetJdbc(worker);
        var cfg=observer.queryForMap("""
                SELECT VERSION() AS mysqlVersion,@@innodb_stats_persistent AS persistentStats,
                @@innodb_stats_auto_recalc AS autoRecalc,@@innodb_stats_persistent_sample_pages AS samplePages,
                @@optimizer_switch AS optimizerSwitch,@@performance_schema_events_statements_history_long_size AS historyCapacity
                """);
        Files.writeString(folder.resolve("settings.json"),JSON.writeValueAsString(cfg));
        if(current.waitSeconds()>0) {
            snapshot("seed",0,"",false);
            long remaining=TimeUnit.SECONDS.toNanos(current.waitSeconds())-(System.nanoTime()-seedEnd);
            if(remaining>0) TimeUnit.NANOSECONDS.sleep(remaining);
        }
        snapshot("prestart",0,"",false);
    }
    private boolean sampled(int number) {
        // Narrow window around the previously observed 44th productive chunk, with occasional later snapshots.
        return mode.equals("full") || mode.equals("pilot") || mode.equals("sparse") &&
                (number==1 || (number>=39 && number<=52) || number%16==0);
    }
    private void snapshot(String phase,int number,String facility,boolean distribution) {
        String stamp=observer.queryForObject("SELECT "+UTC,String.class);
        var tables=observer.queryForList("SELECT table_name,CAST(last_update AS CHAR) AS last_update,n_rows,clustered_index_size,sum_of_other_index_sizes "
                +"FROM mysql.innodb_table_stats WHERE database_name=DATABASE() AND table_name IN "+TABLES+" ORDER BY table_name");
        var indexes=observer.queryForList("SELECT table_name,index_name,CAST(last_update AS CHAR) AS last_update,stat_name,stat_value,sample_size,stat_description "
                +"FROM mysql.innodb_index_stats WHERE database_name=DATABASE() AND table_name IN "+TABLES+" ORDER BY table_name,index_name,stat_name");
        var dist=distribution ? observer.queryForList("""
                SELECT facility_id,COUNT(*) AS reports,SUM(service_date='2026-08-01') AS expired
                FROM rhv_report_student GROUP BY facility_id ORDER BY facility_id
                """) : List.of();
        Long confirms=distribution ? observer.queryForObject("SELECT COUNT(*) FROM rhv_report_confirmation",Long.class) : null;
        jsonLine(stats,"phase",phase,"poll",number,"facility",facility,"utc",stamp,"msAfterSeed",(System.nanoTime()-seedEnd)/1e6,
                "tableStats",tables,"indexStats",indexes,"remainingConfirmations",confirms,"reportsByFacility",dist);
    }
    private final class TargetJdbc extends JdbcTemplate {
        TargetJdbc(SingleConnectionDataSource ds) { super(ds); }
        @Override public <T> List<T> query(String sql, RowMapper<T> mapper,Object... args) {
            if(!sql.stripLeading().startsWith(TARGET)) return super.query(sql,mapper,args);
            String facility=args[0].toString();
            boolean observe=sampled(poll);
            if(observe) {
                snapshot("beforeSelect",poll,facility,true);
                String plan=observer.queryForObject("EXPLAIN FORMAT=JSON "+sql,String.class,args);
                jsonLine(plans,"poll",poll,"facility",facility,"serviceDate",args[1].toString(),"batch",args[2],"explain",JSON.readTree(plan));
                setTrace(true);
            }
            long start=System.nanoTime();
            var rows=super.query(sql,mapper,args);
            long stop=System.nanoTime();
            calls.add(new Call(poll,facility,start,stop-start,rows.size(),observe));
            if(observe) {
                try(var stmt=connection.createStatement();var rs=stmt.executeQuery(
                        "SELECT QUERY,TRACE,MISSING_BYTES_BEYOND_MAX_MEM_SIZE,INSUFFICIENT_PRIVILEGES FROM information_schema.OPTIMIZER_TRACE")) {
                    if(!rs.next() || !rs.getString(1).stripLeading().startsWith(TARGET) || rs.getLong(3)!=0 || rs.getInt(4)!=0)
                        throw new IllegalStateException("could not capture complete trace for "+facility+" poll "+poll);
                    jsonLine(traces,"poll",poll,"facility",facility,"sql",rs.getString(1),"trace",JSON.readTree(rs.getString(2)));
                } catch(SQLException e) { throw new IllegalStateException(e); }
                finally { setTrace(false); }
            }
            return rows;
        }
    }
    private void setTrace(boolean enable) {
        try(var stmt=connection.createStatement()) { stmt.execute("SET SESSION optimizer_trace='enabled="+(enable?"on":"off")+"'"); }
        catch(SQLException e) { throw new IllegalStateException(e); }
    }
    void after(StudyRetentionJob.Result result,long elapsed) {
        int changed=result.updated().values().stream().mapToInt(Integer::intValue).sum();
        chunks.add(new Chunk(poll++,String.valueOf(result.facilityId()),changed,elapsed,result.updated().toString()));
    }
    void write() throws IOException {
        // Read statement history after the worker stops. This introduces no per-poll observer calls in control runs.
        var history=observer.queryForList("""
                SELECT SQL_TEXT,EVENT_ID,ROWS_EXAMINED,ROWS_SENT,TIMER_WAIT/1000000000 AS serverMs
                FROM performance_schema.events_statements_history_long
                WHERE THREAD_ID=? AND EVENT_ID>? AND SQL_TEXT LIKE 'SELECT c.confirmation_id FROM rhv_report_student s%'
                ORDER BY EVENT_ID
                """,thread,firstEvent);
        if(history.size()!=calls.size() || calls.isEmpty()) throw new IllegalStateException("statement history mismatch: "+history.size()+"/"+calls.size());
        try(var out=Files.newBufferedWriter(folder.resolve("queries.tsv"))) {
            out.write("poll\tfacility\tmsAfterSeed\tjavaMs\tserverMs\texamined\tsent\tevent\tsampled\n");
            for(int i=0;i<calls.size();i++) {
                var c=calls.get(i);var h=history.get(i);
                String sql=h.get("SQL_TEXT").toString();
                if(((Number)h.get("ROWS_SENT")).intValue()!=c.sent || !sql.contains("'"+c.facility+"'"))
                    throw new IllegalStateException("actual SQL cannot be matched to poll "+c.poll);
                out.write(String.join("\t",String.valueOf(c.poll),c.facility,String.valueOf((c.start-seedEnd)/1e6),
                        String.valueOf(c.javaNanos/1e6),h.get("serverMs").toString(),h.get("ROWS_EXAMINED").toString(),
                        String.valueOf(c.sent),h.get("EVENT_ID").toString(),String.valueOf(c.sampled))+"\n");
            }
        }
        try(var out=Files.newBufferedWriter(folder.resolve("chunks.tsv"))) {
            out.write("poll\tfacility\tchanged\tworkerMs\tphases\n");
            for(var c:chunks) out.write(c.poll+"\t"+c.facility+"\t"+c.changed+"\t"+c.elapsedNanos/1e6+"\t"+c.phases+"\n");
        }
        snapshot("postdrain",poll,"",false);
    }
    public void close() throws Exception {
        try {stats.close();plans.close();traces.close();}
        finally {
            try {observer.update("UPDATE performance_schema.threads SET INSTRUMENTED='YES' WHERE THREAD_ID=PS_CURRENT_THREAD_ID()");}
            finally {try {connection.close();} finally {observerConnection.close();}}
        }
    }
}
