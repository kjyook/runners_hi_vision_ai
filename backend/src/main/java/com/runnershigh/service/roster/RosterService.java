package com.runnershigh.service.roster;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.DirectoryTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.shared.ServiceTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class RosterService {
    private static final int MAX_MANAGED_ACCOUNTS = 1000;
    private static final String MANAGED_MEMBERSHIPS = "grant_kind='membership' AND facility_id=? AND role IN ('student','teacher')";
    private final JdbcTemplate jdbc; private final DirectoryTransactions tx; private final PasswordEncoder encoder; private final RosterPolicy policy;
    private final ObjectMapper json = new ObjectMapper();
    public RosterService(JdbcTemplate jdbc, DirectoryTransactions tx, PasswordEncoder encoder, RosterPolicy policy) { this.jdbc=jdbc;this.tx=tx;this.encoder=encoder;this.policy=policy; }
    public static Map<String,Object> map(Object... values) { Map<String,Object> result=new LinkedHashMap<>(); for(int i=0;i<values.length;i+=2) result.put((String)values[i],values[i+1]); return result; }
    static Timestamp stamp(Instant time) { return Timestamp.from(time); }
    static boolean effective(Map<String,Object> row, Instant now) { return !time(row,"valid_from").isAfter(now) && (row.get("valid_until")==null || time(row,"valid_until").isAfter(now)); }
    static Instant time(Map<String,Object> row,String key) { Object v=row.get(key); if(v instanceof Timestamp t) return t.toInstant(); if(v instanceof java.time.LocalDateTime d) return d.toInstant(java.time.ZoneOffset.UTC); throw new IllegalStateException("invalid_directory_time"); }
    static RosterFailure denied() { return new RosterFailure(403,"forbidden"); }
    private List<Map<String,Object>> students(String facility) { return jdbc.query("SELECT student_id,facility_id,display_name,status FROM rhv_student WHERE facility_id=? ORDER BY student_id",(rs,n)->map("studentId",rs.getString(1),"facilityId",rs.getString(2),"displayName",rs.getString(3),"status",rs.getString(4)),facility); }
    private Map<String,Object> student(String facility,String studentId) { return students(facility).stream().filter(s->s.get("studentId").equals(studentId)).findFirst().orElseThrow(RosterService::denied); }
    private List<String> teachers(String facility,String student,Instant now) { return jdbc.query("SELECT DISTINCT a.account_id FROM rhv_access_grant a JOIN rhv_account c ON c.account_id=a.account_id WHERE a.grant_kind='student_assignment' AND a.facility_id=? AND a.student_id=? AND a.valid_from<=? AND (a.valid_until IS NULL OR a.valid_until>?) AND c.status='active' AND EXISTS(SELECT 1 FROM rhv_access_grant m WHERE m.grant_kind='membership' AND m.account_id=c.account_id AND m.facility_id=a.facility_id AND m.role='teacher' AND m.valid_from<=? AND (m.valid_until IS NULL OR m.valid_until>?)) ORDER BY a.account_id",(rs,n)->rs.getString(1),facility,student,stamp(now),stamp(now),stamp(now),stamp(now)); }
    private boolean visible(DirectoryTransactions.Context c,String student) { return c.authorization().scope() instanceof AccessDecision.FacilityScope || ((AccessDecision.StudentsScope)c.authorization().scope()).studentIds().contains(student); }
    private String scope(AccountPrincipal actor,String facility,DirectoryTransactions.Context c) {
        try {
            var roles=jdbc.query("SELECT DISTINCT role FROM rhv_access_grant WHERE grant_kind='membership' AND account_id=? AND facility_id=? AND valid_from<=? AND (valid_until IS NULL OR valid_until>?) ORDER BY role",(rs,n)->rs.getString(1),actor.accountId(),facility,stamp(c.now()),stamp(c.now()));
            return "scope-"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsString(map("actor",actor.accountId(),"facility",facility,"roles",roles,"scope",c.authorization().scope())).getBytes(StandardCharsets.UTF_8)));
        } catch(Exception failure) { throw new IllegalStateException("scope_unavailable",failure); }
    }
    public Map<String,Object> createSnapshot(AccountPrincipal actor,String facility,int limit) {
        return tx.read(actor,"roster.read",facility,null,c->{
            jdbc.update("DELETE FROM rhv_roster_snapshot WHERE expires_at<=?",stamp(c.now()));
            if(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_roster_snapshot",Long.class)>=policy.maxSnapshots()) throw new RosterFailure(409,"capacity_exceeded");
            var rows=students(facility).stream().filter(s->visible(c,(String)s.get("studentId"))).toList();
            if(rows.size()>policy.maxRows()) throw new RosterFailure(409,"capacity_exceeded");
            String id=UUID.randomUUID().toString();
            Map<String,Object> snapshotRows = new LinkedHashMap<>();
            for (int i = 0; i < rows.size(); i++) {
                var payload = new LinkedHashMap<>(rows.get(i));
                String studentId = (String) payload.get("studentId");
                payload.put("teacherAccountIds", teachers(facility,studentId,c.now()));
                snapshotRows.put(Integer.toString(i), map("studentId",studentId,"payload",payload));
            }
            jdbc.update("""
                    INSERT INTO rhv_roster_snapshot
                        (snapshot_id, owner_account_id, facility_id, roster_version, scope_key, effective_at,
                         generated_at, expires_at, page_limit, total_count, snapshot_rows)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """, id, actor.accountId(), facility, c.directoryVersion(), scope(actor,facility,c), stamp(c.now()),
                    stamp(c.now()), stamp(c.now().plus(policy.snapshotTtl())), limit, rows.size(), json.writeValueAsString(snapshotRows));
            return pageLocked(actor,facility,id,0,c);
        });
    }
    public Map<String,Object> page(AccountPrincipal actor,String facility,String snapshot,int offset) { return tx.read(actor,"roster.read",facility,null,c->pageLocked(actor,facility,snapshot,offset,c)); }
    @SuppressWarnings("unchecked") private Map<String,Object> pageLocked(AccountPrincipal actor,String facility,String snapshot,int offset,DirectoryTransactions.Context c) {
        var metadata=jdbc.queryForList("""
                SELECT owner_account_id, facility_id, roster_version, scope_key, effective_at,
                       generated_at, expires_at, page_limit, total_count
                FROM rhv_roster_snapshot WHERE snapshot_id=?
                """, snapshot);
        if(metadata.isEmpty()) throw new RosterFailure(409,"snapshot_expired"); var m=metadata.getFirst();
        if(!actor.accountId().equals(m.get("owner_account_id")) || !facility.equals(m.get("facility_id"))) throw denied();
        if(!time(m,"expires_at").isAfter(c.now()) || !scope(actor,facility,c).equals(m.get("scope_key"))) throw new RosterFailure(409,"snapshot_expired");
        int total=((Number)m.get("total_count")).intValue(), limit=((Number)m.get("page_limit")).intValue();
        if(total<0 || total>policy.maxRows() || limit<1 || limit>100) throw new IllegalStateException("snapshot_metadata_unavailable");
        if(offset>total || offset%limit!=0) throw RosterInput.invalid();
        // Validate the complete bounded snapshot before slicing. A missing row must never be
        // filled by a later student, and corruption outside this page cannot create partial success.
        String snapshotRows = jdbc.queryForObject(
                "SELECT snapshot_rows FROM rhv_roster_snapshot WHERE snapshot_id=?", String.class, snapshot);
        Object rows = json.readValue(snapshotRows, Object.class);
        if (!(rows instanceof Map<?,?> stored) || stored.size() != total)
            throw new IllegalStateException("snapshot_rows_unavailable");
        List<Map<String,Object>> complete=new ArrayList<>(); Set<String> seen=new HashSet<>();
        Set<String> facilityStudents=new HashSet<>(jdbc.query("SELECT student_id FROM rhv_student WHERE facility_id=?",(rs,n)->rs.getString(1),facility));
        for (int i = 0; i < total; i++) {
            if (!(stored.get(Integer.toString(i)) instanceof Map<?,?> row) || !row.keySet().equals(Set.of("studentId","payload"))
                    || !(row.get("payload") instanceof Map<?,?> payload))
                throw new IllegalStateException("snapshot_rows_unavailable");
            Object student=payload.get("studentId"),name=payload.get("displayName"),status=payload.get("status"),teachers=payload.get("teacherAccountIds");
            if(!payload.keySet().equals(Set.of("studentId","facilityId","displayName","status","teacherAccountIds"))
                    || !(student instanceof String id) || !id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}") || !student.equals(row.get("studentId")) || !seen.add(id) || !facilityStudents.contains(id) || !visible(c,id)
                    || !facility.equals(payload.get("facilityId")) || !(name instanceof String label) || label.length()>200 || label.matches("[\\s\\p{Z}\\uFEFF]*") || label.chars().anyMatch(ch->ch<32 || ch==127)
                    || !("active".equals(status) || "inactive".equals(status)) || !(teachers instanceof List<?> teacherIds)
                    || teacherIds.stream().anyMatch(t->!(t instanceof String teacherId) || !teacherId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) || new HashSet<>(teacherIds).size()!=teacherIds.size())
                throw new IllegalStateException("snapshot_rows_unavailable");
            complete.add((Map<String,Object>) payload);
        }
        var items=complete.subList(offset,Math.min(offset+limit,total));
        return map("status","ready","facilityId",facility,"snapshotId",snapshot,"rosterVersion",m.get("roster_version"),"scopeKey",m.get("scope_key"),"effectiveAt",ServiceTime.format(time(m,"effective_at")),"generatedAt",ServiceTime.format(time(m,"generated_at")),"totalCount",total,"offset",offset,"limit",limit,"nextOffset",offset+items.size()<total?offset+items.size():null,"items",items);
    }
    public Map<String,Object> create(AccountPrincipal actor,String facility,String version,String login,String password,String displayName) {
        tx.read(actor,"roster.manage",facility,null,c->null);
        String hash=encoder.encode(password);
        return tx.write(actor,"roster.manage",facility,null,version,c->{
            if(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account WHERE login_id=?",Long.class,login)>0) throw new RosterFailure(409,"duplicate_login_id");
            if(displayName!=null && jdbc.queryForObject("SELECT COUNT(*) FROM rhv_student WHERE facility_id=?",Long.class,facility)>=policy.maxRows())
                throw new RosterFailure(409,"capacity_exceeded");
            if(jdbc.queryForObject("SELECT COUNT(DISTINCT account_id,role) FROM rhv_access_grant WHERE "+MANAGED_MEMBERSHIPS,Long.class,facility)>=MAX_MANAGED_ACCOUNTS)
                throw new RosterFailure(409,"capacity_exceeded");
            String account=UUID.randomUUID().toString(),membership=UUID.randomUUID().toString(),student=displayName==null?null:UUID.randomUUID().toString();
            jdbc.update("INSERT INTO rhv_account VALUES (?,?,?,'active',1,?)",account,login,hash,stamp(c.now()));
            if(student!=null) jdbc.update("INSERT INTO rhv_student VALUES (?,?,?,'active')",student,facility,displayName);
            jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,?,?,?,?,NULL)",membership,account,facility,student==null?"teacher":"student",student,stamp(c.now()));
            var result=map("directoryVersion",c.nextDirectoryVersion(),"accountId",account,"loginId",login,"membershipId",membership);
            if(student!=null) result.put("student",map("studentId",student,"facilityId",facility,"displayName",displayName,"status","active")); return result;
        });
    }
    public Map<String,Object> updateStudent(AccountPrincipal actor,String facility,String id,String version,String name,String status) {
        return tx.write(actor,"roster.manage",facility,null,version,c->{ student(facility,id); jdbc.update("UPDATE rhv_student SET display_name=?,status=? WHERE student_id=? AND facility_id=?",name,status,id,facility); return map("directoryVersion",c.nextDirectoryVersion(),"student",student(facility,id)); });
    }
    public Map<String,Object> assign(AccountPrincipal actor,String facility,String id,String version,List<String> requested) {
        return tx.write(actor,"roster.manage",facility,null,version,c->{
            student(facility,id);
            for(String teacher:requested) if(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_access_grant m JOIN rhv_account a ON a.account_id=m.account_id WHERE m.grant_kind='membership' AND m.account_id=? AND m.facility_id=? AND m.role='teacher' AND a.status='active' AND m.valid_from<=? AND (m.valid_until IS NULL OR m.valid_until>?)",Long.class,teacher,facility,stamp(c.now()),stamp(c.now()))<1) throw new RosterFailure(409,"invalid_assignment");
            var assignments=jdbc.queryForList("SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' AND facility_id=? AND student_id=? AND (valid_until IS NULL OR valid_until>?)",facility,id,stamp(c.now()));
            Set<String> kept=new HashSet<>(), future=new HashSet<>();
            for(var row:assignments) {
                String teacher=(String)row.get("account_id");
                if(time(row,"valid_from").isAfter(c.now())) {
                    future.add(teacher);
                } else if(requested.contains(teacher)) {
                    kept.add(teacher);
                } else {
                    closeable(row,c.now());
                    jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='student_assignment' AND assignment_id=?",stamp(c.now()),row.get("assignment_id"));
                }
            }
            for(String teacher:requested) if(!kept.contains(teacher)) {
                if(future.contains(teacher)) throw new RosterFailure(409,"period_conflict");
                jdbc.update("INSERT INTO rhv_access_grant (grant_kind,assignment_id,account_id,facility_id,student_id,valid_from,valid_until) VALUES ('student_assignment',?,?,?,?,?,NULL)",UUID.randomUUID().toString(),teacher,facility,id,stamp(c.now()));
            }
            return map("directoryVersion",c.nextDirectoryVersion(),"studentId",id,"teacherAccountIds",new TreeSet<>(requested));
        });
    }
    private static void closeable(Map<String,Object> row,Instant now) { if(!time(row,"valid_from").isBefore(now)) throw new RosterFailure(409,"period_conflict"); }
    public Map<String,Object> endTeacher(AccountPrincipal actor,String facility,String membership,String version) {
        return tx.write(actor,"roster.manage",facility,null,version,c->{
            var rows=jdbc.queryForList("SELECT * FROM rhv_access_grant WHERE grant_kind='membership' AND membership_id=? AND facility_id=? AND role='teacher'",membership,facility);
            if(rows.isEmpty()) throw denied(); var member=rows.getFirst(); if(!effective(member,c.now())) throw new RosterFailure(409,"invalid_assignment"); closeable(member,c.now());
            long unsupportedFutureAssignments = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM rhv_access_grant a
                    WHERE a.grant_kind='student_assignment' AND a.account_id=? AND a.facility_id=? AND a.valid_from>?
                      AND NOT EXISTS (
                        SELECT 1 FROM rhv_access_grant m
                        WHERE m.grant_kind='membership' AND m.account_id=a.account_id AND m.facility_id=a.facility_id
                          AND m.role='teacher' AND m.membership_id<>?
                          AND (m.valid_until IS NULL OR a.valid_from<m.valid_until)
                          AND (a.valid_until IS NULL OR m.valid_from<a.valid_until)
                      )
                    """, Long.class, member.get("account_id"), facility, stamp(c.now()), membership);
            if (unsupportedFutureAssignments > 0) throw new RosterFailure(409,"period_conflict");
            var assignments=jdbc.queryForList("SELECT * FROM rhv_access_grant WHERE grant_kind='student_assignment' AND account_id=? AND facility_id=? AND valid_from<=? AND (valid_until IS NULL OR valid_until>?)",member.get("account_id"),facility,stamp(c.now()),stamp(c.now()));
            for(var row:assignments) { closeable(row,c.now()); jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='student_assignment' AND assignment_id=?",stamp(c.now()),row.get("assignment_id")); }
            jdbc.update("UPDATE rhv_access_grant SET valid_until=? WHERE grant_kind='membership' AND membership_id=?",stamp(c.now()),membership); return map("directoryVersion",c.nextDirectoryVersion());
        });
    }
    public Map<String,Object> activateTeacher(AccountPrincipal actor,String facility,String account,String version) {
        return tx.write(actor,"roster.manage",facility,null,version,c->{
            var history=jdbc.queryForList("SELECT * FROM rhv_access_grant WHERE grant_kind='membership' AND account_id=? AND facility_id=? AND role='teacher'",account,facility);
            var users=jdbc.queryForList("SELECT login_id,status FROM rhv_account WHERE account_id=?",account);
            if(history.isEmpty() || users.isEmpty() || !"active".equals(users.getFirst().get("status"))) throw denied();
            if(history.stream().anyMatch(m->m.get("valid_until")==null || time(m,"valid_until").isAfter(c.now()))) throw new RosterFailure(409,"invalid_assignment");
            String membership=UUID.randomUUID().toString(); jdbc.update("INSERT INTO rhv_access_grant (grant_kind,membership_id,account_id,facility_id,role,student_id,valid_from,valid_until) VALUES ('membership',?,?,?,'teacher',NULL,?,NULL)",membership,account,facility,stamp(c.now()));
            return map("directoryVersion",c.nextDirectoryVersion(),"accountId",account,"loginId",users.getFirst().get("login_id"),"membershipId",membership);
        });
    }
    public boolean resetAllowed(AccountPrincipal actor,String facility,String account) {
        if(actor.accountId().equals(account)) return false;
        if(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_account WHERE account_id=? AND status='active'",Long.class,account)!=1) return false;
        if(jdbc.queryForObject("SELECT COUNT(*) FROM rhv_access_grant WHERE grant_kind='membership' AND account_id=? AND (facility_id<>? OR role='facility_admin')",Long.class,account,facility)>0) return false;
        return jdbc.queryForObject("SELECT COUNT(*) FROM rhv_access_grant WHERE grant_kind='membership' AND account_id=? AND facility_id=? AND role IN ('student','teacher')",Long.class,account,facility)>0;
    }
    public Map<String,Object> managed(AccountPrincipal actor,String facility) {
        return tx.read(actor,"roster.manage",facility,null,c->{
            // The membership timestamps have millisecond precision. Keep JDBC rounding from crossing the boundary.
            var asOf=stamp(c.now().truncatedTo(ChronoUnit.MILLIS));
            var rows=jdbc.queryForList("""
                    SELECT m.*,a.login_id,a.status AS account_status
                    FROM (
                        SELECT m.*,ROW_NUMBER() OVER (
                            PARTITION BY account_id,role
                            ORDER BY CASE WHEN valid_from<=? AND (valid_until IS NULL OR valid_until>?)
                                          THEN 0 ELSE 1 END,
                                     valid_from DESC,membership_id DESC
                        ) AS rn
                        FROM rhv_access_grant m WHERE %s
                    ) m JOIN rhv_account a ON a.account_id=m.account_id
                    WHERE m.rn=1 ORDER BY m.account_id,m.role LIMIT ?
                    """.formatted(MANAGED_MEMBERSHIPS),asOf,asOf,facility,MAX_MANAGED_ACCOUNTS+1);
            if(rows.size()>MAX_MANAGED_ACCOUNTS) throw new RosterFailure(409,"capacity_exceeded"); List<Map<String,Object>> result=new ArrayList<>();
            for(var row:rows) result.add(map("accountId",row.get("account_id"),"loginId",row.get("login_id"),"role",row.get("role"),"studentId",row.get("student_id"),"membershipId",row.get("membership_id"),"membershipActive",effective(row,c.now()),"accountStatus",row.get("account_status"),"passwordResetAllowed",resetAllowed(actor,facility,(String)row.get("account_id"))));
            return map("directoryVersion",c.directoryVersion(),"facilityId",facility,"effectiveAt",ServiceTime.format(c.now()),"accounts",result);
        });
    }
    public void reset(AccountPrincipal actor,String facility,String account,String version,String password) {
        tx.read(actor,"roster.manage",facility,null,c->null);
        String hash=encoder.encode(password); tx.write(actor,"roster.manage",facility,null,version,c->{ if(!resetAllowed(actor,facility,account)) throw new RosterFailure(403,"reset_not_allowed"); jdbc.update("UPDATE rhv_account SET password_hash=?,auth_version=auth_version+1 WHERE account_id=?",hash,account); return null; });
    }
    public void changePassword(AccountPrincipal actor,String current,String password) {
        String hash=encoder.encode(password); tx.selfCredentialChange(actor,c->{
            String old=jdbc.queryForObject("SELECT password_hash FROM rhv_account WHERE account_id=?",String.class,actor.accountId());
            if(current.getBytes(StandardCharsets.UTF_8).length>72 || !encoder.matches(current,old)) throw new RosterFailure(401,"invalid_credentials");
            jdbc.update("UPDATE rhv_account SET password_hash=?,auth_version=auth_version+1 WHERE account_id=?",hash,actor.accountId()); return null;
        });
    }
}
