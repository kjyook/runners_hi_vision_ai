package com.runnershigh.service.devices;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.shared.ServiceTime;
import jakarta.servlet.http.HttpSession;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
@Service
public final class DeviceService {
    private final JdbcTemplate jdbc;
    private final SessionBoundTransactions transactions;
    private final DevicePolicy policy;
    private final SecureRandom random=new SecureRandom();
    public DeviceService(JdbcTemplate jdbc,SessionBoundTransactions transactions,DevicePolicy policy){
        this.jdbc=jdbc;
        this.transactions=transactions;
        this.policy=policy;
    }
    public record RegistrationResult(int status,Map<String,Object> view,String newCookie,Instant cookieExpires){
        @Override public String toString(){
            return "RegistrationResult[status="+status+"]";
        }
    }
    public record VerifiedBinding(String facilityId,String studentId,String deviceId,String accountId,Instant checkedAt){
    }
    private record Enrollment(String id,String digest,Instant created,Instant expires,Instant revoked){
    }
    private record Registration(String id,String enrollment,String account,String facility,String student,String request,long revision,Instant created,Instant expires,Instant revoked){
    }
    private record Connection(String id,String device,String session,long authVersion,long revision,Instant created,Instant expires,Instant disconnected){
    }
    private record Receipt(String operation,String device,String session,String digest,Instant created,Instant expires){
    }
    public RegistrationResult register(AccountPrincipal actor,HttpSession session,String proof,String facility,String student,String request){
        return transactions.execute(actor,session,"study.write",facility,student,ctx->{
            cleanup(ctx.now());
            String digest=digest("register",facility,student);
            Registration original=registrationRequest(actor.accountId(),request);
            Enrollment enrollment=proof==null?null:proof(proof,ctx.now());
            if(original!=null){
                if(enrollment==null||!original.enrollment.equals(enrollment.id))throw fail(403,"proof_required");
                validateRegistration(original,actor.accountId(),facility,student,enrollment,ctx.now(),false);
                Receipt receipt=receipt(actor.accountId(),request);
                if(receipt==null)throw fail(409,"request_conflict");
                match(receipt,"register",original.id,ctx.sessionKeyHash(),digest);
                ctx.beforeCommit(()->validateRegistration(loadRegistration(original.id),actor.accountId(),facility,student,enrollment,ctx.now(),false));
                return new RegistrationResult(200,registrationView(original,ctx.now()),null,null);
            }
            Receipt existing=receipt(actor.accountId(),request);
            if(existing!=null){
                if(enrollment==null)throw fail(403,"proof_required");
                match(existing,"register",existing.device,ctx.sessionKeyHash(),digest);
                Registration replay=loadRegistration(existing.device);
                validateRegistration(replay,actor.accountId(),facility,student,enrollment,ctx.now(),false);
                recheck(ctx,actor,facility,student,replay.id,enrollment,false);
                return new RegistrationResult(200,registrationView(replay,ctx.now()),null,null);
            }
            String cookie=null;
            Enrollment selected=enrollment;
            if(selected==null){
                capacity("rhv_device_enrollment",policy.maxRecords());
                byte[] bytes=new byte[32];
                random.nextBytes(bytes);
                String secret=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                String id=id();
                cookie=id+"."+secret;
                selected=new Enrollment(id,sha(cookie),millis(ctx.now()),millis(ctx.now().plus(policy.enrollmentTtl())),null);
                jdbc.update("INSERT INTO rhv_device_enrollment VALUES (?,?,?,?,NULL)",id,selected.digest,ts(selected.created),ts(selected.expires));
            }
            final Enrollment bound=selected;
            var active=jdbc.query("SELECT device_id FROM rhv_device_registration WHERE enrollment_id=? AND account_id=? AND facility_id=? AND student_id=? AND revoked_at IS NULL AND expires_at>? ORDER BY device_id",(r,n)->r.getString(1),bound.id,actor.accountId(),facility,student,ts(ctx.now()));
            if(active.size()>1)throw corrupt();
            Registration registration;
            if(!active.isEmpty())registration=loadRegistration(active.getFirst());
            else {
                capacity("rhv_device_registration",policy.maxRecords());
                Integer count=jdbc.queryForObject("SELECT COUNT(*) FROM rhv_device_registration WHERE account_id=? AND revoked_at IS NULL AND expires_at>?",Integer.class,actor.accountId(),ts(ctx.now()));
                if(count>=policy.maxActivePerAccount())throw fail(409,"capacity_exceeded");
                registration=new Registration(id(),bound.id,actor.accountId(),facility,student,request,1,millis(ctx.now()),bound.expires,null);
                jdbc.update("INSERT INTO rhv_device_registration VALUES (?,?,?,?,?,?,?,?,?,NULL)",registration.id,bound.id,actor.accountId(),facility,student,request,1,ts(registration.created),ts(registration.expires));
            }
            Registration result=registration;
            remember(actor.accountId(),request,"register",registration.id,ctx.sessionKeyHash(),digest,ctx.now());
            ctx.beforeCommit(()->validateRegistration(loadRegistration(result.id),actor.accountId(),facility,student,bound,ctx.now(),true));
            return new RegistrationResult(active.isEmpty()?201:200,registrationView(registration,ctx.now()),cookie,bound.expires);
        }
        );
    }
    public Map<String,Object> connect(AccountPrincipal actor,HttpSession session,String proof,String facility,String student,String device,String request,long expected,Long renewalOfConnectionRevision){
        return transactions.execute(actor,session,"study.write",facility,student,ctx->{
            cleanup(ctx.now());
            Enrollment e=proof(proof,ctx.now());
            Registration r=owned(actor,facility,student,device,e,ctx.now(),true);
            cleanupConnections(ctx.now());
            String payload=renewalOfConnectionRevision==null
                    ?digest("connect",facility,student,device,Long.toString(expected))
                    :digest("connect",facility,student,device,Long.toString(expected),Long.toString(renewalOfConnectionRevision));
            Receipt replay=receipt(actor.accountId(),request);
            if(replay!=null){
                match(replay,"connect",device,ctx.sessionKeyHash(),payload);
                Connection c=loadConnection(device,ctx.sessionKeyHash());
                if(c==null)throw fail(409,"not_connected");
                validateConnection(c,r,actor,ctx,false);
                recheck(ctx,actor,facility,student,device,e,true);
                return connectionView(r,c,ctx.now());
            }
            if(r.revision!=expected)throw fail(409,"version_conflict");
            Connection old=loadConnection(device,ctx.sessionKeyHash());
            if(renewalOfConnectionRevision!=null&&(old==null||old.revision!=renewalOfConnectionRevision))
                throw fail(409,old==null?"not_connected":"version_conflict");
            if(old==null)capacity("rhv_device_connection_version WHERE is_current",policy.maxConnections());
            else validateConnection(old,r,actor,ctx,renewalOfConnectionRevision!=null);
            Instant now=millis(ctx.now());
            if(renewalOfConnectionRevision!=null&&!now.isBefore(old.expires))throw fail(403,"device_denied");
            Instant until=millis(min(r.expires,e.expires,ctx.sessionExpiresAt(),now.plus(policy.connectionLease())));
            if(!now.isBefore(until))throw fail(403,"device_denied");
            long rev=old==null?1:next(old.revision);
            Connection c=new Connection(old==null?id():old.id,device,ctx.sessionKeyHash(),actor.authVersion(),rev,now,until,null);
            if(old!=null)closeConnection(old,now,renewalOfConnectionRevision!=null);
            insertConnection(c);
            remember(actor.accountId(),request,"connect",device,c.session,payload,now);
            recheck(ctx,actor,facility,student,device,e,true);
            ctx.beforeCommit(()->validateConnection(loadConnection(device,ctx.sessionKeyHash()),loadRegistration(device),actor,ctx,true));
            return connectionView(r,c,now);
        }
        );
    }
    public Map<String,Object> connection(AccountPrincipal actor,HttpSession session,String proof,String facility,String student,String device){
        return transactions.execute(actor,session,"study.write",facility,student,ctx->{
            Enrollment e=proof(proof,ctx.now());
            Registration r=owned(actor,facility,student,device,e,ctx.now(),true);
            Connection c=loadConnection(device,ctx.sessionKeyHash());
            if(c==null)throw fail(409,"not_connected");
            validateConnection(c,r,actor,ctx,false);
            recheck(ctx,actor,facility,student,device,e,true);
            return connectionView(r,c,ctx.now());
        }
        );
    }
    public Map<String,Object> disconnect(AccountPrincipal actor,HttpSession session,String proof,String facility,String student,String device,String request,long expected,long expectedConnection){
        return transactions.execute(actor,session,"study.write",facility,student,ctx->{
            cleanup(ctx.now());
            Enrollment e=proof(proof,ctx.now());
            Registration r=owned(actor,facility,student,device,e,ctx.now(),true);
            Connection c=loadConnection(device,ctx.sessionKeyHash());
            if(c==null)throw fail(409,"not_connected");
            validateConnection(c,r,actor,ctx,false);
            String payload=digest("disconnect",facility,student,device,Long.toString(expected),Long.toString(expectedConnection));
            Receipt replay=receipt(actor.accountId(),request);
            if(replay!=null){
                match(replay,"disconnect",device,ctx.sessionKeyHash(),payload);
                recheck(ctx,actor,facility,student,device,e,true);
                return connectionView(r,c,ctx.now());
            }
            if(r.revision!=expected||c.revision!=expectedConnection)throw fail(409,"version_conflict");
            Instant now=millis(ctx.now());
            if(now.isBefore(c.created))throw corrupt();
            Connection updated=new Connection(c.id,c.device,c.session,c.authVersion,next(c.revision),c.created,c.expires,now);
            closeConnection(c,now,false);
            insertConnection(updated);
            remember(actor.accountId(),request,"disconnect",device,c.session,payload,now);
            recheck(ctx,actor,facility,student,device,e,true);
            return connectionView(r,updated,now);
        }
        );
    }
    public Map<String,Object> revoke(AccountPrincipal actor,HttpSession session,String proof,String facility,String student,String device,String request,long expected){
        return transactions.execute(actor,session,"study.write",facility,student,ctx->{
            cleanup(ctx.now());
            Enrollment e=proof(proof,ctx.now());
            Registration r=owned(actor,facility,student,device,e,ctx.now(),false);
            String payload=digest("revoke",facility,student,device,Long.toString(expected));
            Receipt replay=receipt(actor.accountId(),request);
            if(replay!=null){
                match(replay,"revoke",device,ctx.sessionKeyHash(),payload);
                recheck(ctx,actor,facility,student,device,e,false);
                return registrationView(r,ctx.now());
            }
            if(r.revision!=expected)throw fail(409,"version_conflict");
            Instant now=millis(ctx.now());
            Registration updated=new Registration(r.id,r.enrollment,r.account,r.facility,r.student,r.request,next(r.revision),r.created,r.expires,r.revoked==null?now:r.revoked);
            jdbc.update("UPDATE rhv_device_registration SET revision=?,revoked_at=? WHERE device_id=?",updated.revision,ts(updated.revoked),device);
            for(Connection c:jdbc.query("SELECT * FROM rhv_device_connection_version WHERE current_device_id=? FOR UPDATE",this::readConnection,device)){
                valid(c);
                if(!c.device.equals(r.id)||c.created.isBefore(r.created)||c.expires.isAfter(r.expires)||c.created.isAfter(now)||c.disconnected!=null&&c.disconnected.isAfter(now))throw corrupt();
                Instant disconnected=c.disconnected==null?now:c.disconnected;
                closeConnection(c,disconnected,false);
                insertConnection(new Connection(c.id,c.device,c.session,c.authVersion,next(c.revision),c.created,c.expires,disconnected));
            }
            remember(actor.accountId(),request,"revoke",device,ctx.sessionKeyHash(),payload,now);
            recheck(ctx,actor,facility,student,device,e,false);
            return registrationView(updated,now);
        }
        );
    }
    /** Same-transaction capability for study/evidence consumers; not constructed from public JSON. */
    public VerifiedBinding authorizeCurrent(SessionBoundTransactions.Context ctx,String facility,String student,String device,String enrollmentProof){
        return authorizeForAction(ctx,"study.write",facility,student,device,enrollmentProof);
    }
    /** Observation ingestion requires its own current action, not a study or roster capability. */
    public VerifiedBinding authorizeObservation(SessionBoundTransactions.Context ctx,String facility,String student,String device,String enrollmentProof){
        ctx.requireJdbc(jdbc);
        return authorizeForAction(ctx,"observation.write",facility,student,device,enrollmentProof);
    }

    /** Admission already checked the proof. Processing an END still requires the original active device connection. */
    public void recheckQueuedStudyEnd(SessionBoundTransactions.Context ctx, String facility, String student,
            String device, long authVersion) {
        ctx.requireJdbc(jdbc);
        if (!"study.write".equals(ctx.action())
                || !(ctx.authorization().scope() instanceof com.runnershigh.service.access.AccessDecision.StudentsScope scope)
                || !scope.facilityId().equals(facility) || !scope.studentIds().contains(student)) {
            throw fail(403, "device_denied");
        }
        String enrollmentId = jdbc.query("SELECT enrollment_id FROM rhv_device_registration WHERE device_id=?",
                (row, index) -> row.getString(1), device).stream().findFirst().orElse(null);
        if (enrollmentId == null) throw fail(403, "device_denied");

        String account = ctx.authorization().accountId();
        var actor = new AccountPrincipal(account, "internal", authVersion, ctx.startedAt());
        Runnable verify = () -> {
            var enrollment = loadEnrollment(enrollmentId);
            var registration = loadRegistration(device);
            validateRegistration(registration, account, facility, student, enrollment, ctx.now(), true);
            validateConnection(loadConnection(device, ctx.sessionKeyHash()), registration, actor, ctx, true);
        };
        verify.run();
        ctx.beforeCommit(verify);
    }

    /** An admitted packet already proved its connection and cookie. Recheck revocation and device ownership. */
    public void recheckAcceptedObservation(SessionBoundTransactions.Context ctx, String facility, String student,
            String device, long authVersion) {
        ctx.requireJdbc(jdbc);
        if (!"observation.write".equals(ctx.action())
                || !(ctx.authorization().scope() instanceof com.runnershigh.service.access.AccessDecision.StudentsScope scope)
                || !scope.facilityId().equals(facility) || !scope.studentIds().contains(student)) {
            throw fail(403, "device_denied");
        }
        String enrollmentId = jdbc.query("SELECT enrollment_id FROM rhv_device_registration WHERE device_id=?",
                (row, index) -> row.getString(1), device).stream().findFirst().orElse(null);
        if (enrollmentId == null) throw fail(403, "device_denied");
        Runnable verify = () -> {
            var enrollment = loadEnrollment(enrollmentId);
            var registration = loadRegistration(device);
            validateRegistration(registration, ctx.authorization().accountId(), facility, student, enrollment, ctx.now(), true);
            var connection = loadConnection(device, ctx.sessionKeyHash());
            if (connection == null || connection.authVersion != authVersion) throw fail(403, "device_denied");
        };
        verify.run();
        ctx.beforeCommit(verify);
    }

    /** Current read-only verification for an already running before-commit validator. Registers no validator. */
    public VerifiedBinding verifyObservation(SessionBoundTransactions.Context ctx,String facility,String student,String device,String enrollmentProof){
        ctx.requireJdbc(jdbc);
        return authorizeForAction(ctx,"observation.write",facility,student,device,enrollmentProof,false);
    }
    private VerifiedBinding authorizeForAction(SessionBoundTransactions.Context ctx,String requiredAction,String facility,String student,String device,String enrollmentProof){
        return authorizeForAction(ctx,requiredAction,facility,student,device,enrollmentProof,true);
    }
    private VerifiedBinding authorizeForAction(SessionBoundTransactions.Context ctx,String requiredAction,String facility,String student,String device,String enrollmentProof,boolean registerValidator){
        if(!requiredAction.equals(ctx.action()))throw fail(403,"device_denied");
        String account=ctx.authorization().accountId();
        if(!ctx.authorization().scope().equals(new com.runnershigh.service.access.AccessDecision.StudentsScope("students",facility,List.of(student)))){
            var scope=ctx.authorization().scope();
            if(!(scope instanceof com.runnershigh.service.access.AccessDecision.StudentsScope s)||!s.facilityId().equals(facility)||!s.studentIds().contains(student))throw fail(403,"device_denied");
        }
        Enrollment e=proof(enrollmentProof,ctx.now());
        Registration r=loadRegistration(device);
        validateRegistration(r,account,facility,student,e,ctx.now(),true);
        Connection c=loadConnection(device,ctx.sessionKeyHash());
        if(c==null)throw fail(403,"device_denied");
        Long version=jdbc.queryForObject("SELECT auth_version FROM rhv_account WHERE account_id=?",Long.class,account);
        validateConnection(c,r,new AccountPrincipal(account,"internal",version,ctx.startedAt()),ctx,true);
        if(registerValidator)ctx.beforeCommit(()->{
            Enrollment current=proof(enrollmentProof,ctx.now());
            Registration rr=loadRegistration(device);
            validateRegistration(rr,account,facility,student,current,ctx.now(),true);
            Connection cc=loadConnection(device,ctx.sessionKeyHash());
            validateConnection(cc,rr,new AccountPrincipal(account,"internal",version,ctx.startedAt()),ctx,true);
        }
        );
        return new VerifiedBinding(facility,student,device,account,ctx.now());
    }
    private void recheck(SessionBoundTransactions.Context ctx,AccountPrincipal actor,String facility,String student,String device,Enrollment e,boolean active){
        ctx.beforeCommit(()->validateRegistration(loadRegistration(device),actor.accountId(),facility,student,loadEnrollment(e.id),ctx.now(),active));
    }
    private Registration owned(AccountPrincipal actor,String f,String s,String device,Enrollment e,Instant now,boolean active){
        Registration r=loadRegistration(device);
        validateRegistration(r,actor.accountId(),f,s,e,now,active);
        return r;
    }
    private void validateRegistration(Registration r,String account,String f,String s,Enrollment e,Instant now,boolean active){
        if(r==null||e==null||!r.account.equals(account)||!r.facility.equals(f)||!r.student.equals(s)||!r.enrollment.equals(e.id))throw fail(403,"device_denied");
        valid(e);
        valid(r);
        if(e.revoked!=null&&e.revoked.isAfter(now))throw corrupt();
        if(e.revoked!=null||!now.isBefore(e.expires))throw fail(403,"proof_required");
        if(e.revoked!=null&&e.revoked.isAfter(now)||r.revoked!=null&&r.revoked.isAfter(now)||r.created.isBefore(e.created)||r.expires.isAfter(e.expires)||now.isBefore(r.created))throw corrupt();
        if(active&&(r.revoked!=null||!now.isBefore(r.expires)))throw fail(403,"device_denied");
    }
    private void validateConnection(Connection c,Registration r,AccountPrincipal actor,SessionBoundTransactions.Context ctx,boolean active){
        if(c==null)throw fail(403,"device_denied");
        valid(c);
        if(!c.device.equals(r.id)||!c.session.equals(ctx.sessionKeyHash()))throw corrupt();
        if(c.authVersion!=actor.authVersion())throw corrupt();
        if(c.disconnected!=null&&c.disconnected.isAfter(ctx.now())||c.created.isBefore(r.created)||c.expires.isAfter(r.expires)||ctx.now().isBefore(c.created))throw corrupt();
        if(active&&(c.disconnected!=null||!ctx.now().isBefore(c.expires)))throw fail(403,"device_denied");
    }
    private Enrollment proof(String proof,Instant now){
        if(proof==null)throw fail(403,"proof_required");
        if(!proof.matches("[0-9a-f-]{36}\\.[A-Za-z0-9_-]{43}"))throw fail(403,"proof_required");
        String id=proof.substring(0,36);
        try{
            if(!UUID.fromString(id).toString().equals(id)||Base64.getUrlDecoder().decode(proof.substring(37)).length!=32||!Base64.getUrlEncoder().withoutPadding().encodeToString(Base64.getUrlDecoder().decode(proof.substring(37))).equals(proof.substring(37)))throw fail(403,"proof_required");
        }
        catch(IllegalArgumentException bad){
            throw fail(403,"proof_required");
        }
        Enrollment e=loadEnrollment(id);
        if(e==null)throw fail(403,"proof_required");
        valid(e);
        if(!MessageDigest.isEqual(e.digest.getBytes(StandardCharsets.US_ASCII),sha(proof).getBytes(StandardCharsets.US_ASCII)))throw fail(403,"proof_required");
        if(e.revoked!=null&&e.revoked.isAfter(now))throw corrupt();
        if(e.revoked!=null||!now.isBefore(e.expires))throw fail(403,"proof_required");
        if(now.isBefore(e.created))throw corrupt();
        return e;
    }
    private Enrollment loadEnrollment(String id){
        return jdbc.query("SELECT * FROM rhv_device_enrollment WHERE enrollment_id=? FOR UPDATE",(r,n)->new Enrollment(r.getString("enrollment_id"),r.getString("secret_digest"),time(r,"created_at"),time(r,"expires_at"),time(r,"revoked_at")),id).stream().findFirst().orElse(null);
    }
    private Registration loadRegistration(String id){
        return jdbc.query("SELECT * FROM rhv_device_registration WHERE device_id=? FOR UPDATE",(r,n)->new Registration(r.getString("device_id"),r.getString("enrollment_id"),r.getString("account_id"),r.getString("facility_id"),r.getString("student_id"),r.getString("registration_request_id"),r.getLong("revision"),time(r,"registered_at"),time(r,"expires_at"),time(r,"revoked_at")),id).stream().findFirst().orElse(null);
    }
    private Registration registrationRequest(String actor,String request){
        return jdbc.query("SELECT device_id FROM rhv_device_registration WHERE account_id=? AND registration_request_id=?",(r,n)->r.getString(1),actor,request).stream().findFirst().map(this::loadRegistration).orElse(null);
    }
    private Connection loadConnection(String device,String session){
        return jdbc.query("""
                SELECT * FROM rhv_device_connection_version
                WHERE current_device_id=? AND current_session_key=? FOR UPDATE
                """,this::readConnection,device,session).stream().findFirst().orElse(null);
    }
    private Connection readConnection(ResultSet row,int index) throws SQLException{
        return new Connection(row.getString("connection_id"),row.getString("device_id"),row.getString("auth_session_key"),
                row.getLong("auth_version"),row.getLong("revision"),time(row,"connected_at"),time(row,"expires_at"),time(row,"disconnected_at"));
    }
    private void closeConnection(Connection prior,Instant at,boolean automaticRenewal){
        long closedAt=(prior.disconnected==null?min(prior.expires,at):min(prior.expires,prior.disconnected,at)).toEpochMilli();
        if(jdbc.update("""
                UPDATE rhv_device_connection_version SET is_current=FALSE,closed_at_ms=?,renewed_at_ms=?
                WHERE connection_id=? AND revision=? AND is_current
                """,closedAt,automaticRenewal?at.toEpochMilli():null,prior.id,prior.revision)!=1)throw corrupt();
    }
    private void insertConnection(Connection connection){
        jdbc.update("""
                INSERT INTO rhv_device_connection_version
                (connection_id,revision,device_id,auth_session_key,auth_version,connected_at,expires_at,disconnected_at)
                VALUES (?,?,?,?,?,?,?,?)
                """,connection.id,connection.revision,connection.device,connection.session,connection.authVersion,
                ts(connection.created),ts(connection.expires),connection.disconnected==null?null:ts(connection.disconnected));
    }
    private Receipt receipt(String actor,String request){
        return jdbc.query("SELECT * FROM rhv_device_receipt WHERE account_id=? AND request_id=? FOR UPDATE",(r,n)->new Receipt(r.getString("operation"),r.getString("device_id"),r.getString("auth_session_key"),r.getString("payload_digest"),time(r,"created_at"),time(r,"expires_at")),actor,request).stream().findFirst().orElse(null);
    }
    private void match(Receipt r,String operation,String device,String session,String digest){
        if(r.created==null||r.expires==null||!r.created.isBefore(r.expires)||!r.digest.matches("[0-9a-f]{64}")||!r.session.matches("[0-9a-f]{64}"))throw corrupt();
        if(!r.operation.equals(operation)||!r.device.equals(device)||!r.session.equals(session)||!r.digest.equals(digest))throw fail(409,"request_conflict");
    }
    private void remember(String actor,String request,String op,String device,String session,String payload,Instant now){
        capacity("rhv_device_receipt",policy.maxReceipts());
        jdbc.update("INSERT INTO rhv_device_receipt VALUES (?,?,?,?,?,?,?,?)",actor,request,op,device,session,payload,ts(now),ts(now.plus(policy.receiptTtl())));
    }
    private void cleanup(Instant now){
        jdbc.update("DELETE FROM rhv_device_receipt WHERE expires_at<=?",ts(now));
        jdbc.update("DELETE FROM rhv_device_enrollment WHERE expires_at<=? AND NOT EXISTS(SELECT 1 FROM rhv_device_registration r WHERE r.enrollment_id=rhv_device_enrollment.enrollment_id)",ts(now));
    }
    // Never recycle a live session grant: its monotonic revision rejects delayed disconnects.
    private void cleanupConnections(Instant now){
        jdbc.update("""
                UPDATE rhv_device_connection_version c
                SET is_current=FALSE,closed_at_ms=CAST(UNIX_TIMESTAMP(LEAST(expires_at,COALESCE(disconnected_at,expires_at)))*1000 AS SIGNED)
                WHERE is_current AND (expires_at<=? OR disconnected_at IS NOT NULL)
                    AND NOT EXISTS(SELECT 1 FROM rhv_device_receipt r WHERE r.device_id=c.device_id AND r.auth_session_key=c.auth_session_key)
                    AND NOT EXISTS(SELECT 1 FROM SPRING_SESSION s WHERE SHA2(s.SESSION_ID,256)=c.auth_session_key AND s.EXPIRY_TIME>?)
                """,ts(now),now.toEpochMilli());
    }
    private void capacity(String table,int max){
        Integer count=jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class);
        if(count==null||count>=max)throw fail(409,"capacity_exceeded");
    }
    private static boolean safe(String value){
        return value!=null&&value.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}");
    }
    private static void valid(Enrollment e){
        if(e.created==null||e.expires==null||!e.created.isBefore(e.expires)||!e.digest.matches("[0-9a-f]{64}")||e.revoked!=null&&e.revoked.isBefore(e.created))throw corrupt();
    }
    private static void valid(Registration r){
        if(!safe(r.id)||!safe(r.enrollment)||!safe(r.account)||!safe(r.facility)||!safe(r.student)||!safe(r.request)||r.revision<1||r.revision>9007199254740991L||r.created==null||r.expires==null||!r.created.isBefore(r.expires)||r.revoked!=null&&r.revoked.isBefore(r.created))throw corrupt();
    }
    private static void valid(Connection c){
        if(!safe(c.id)||!safe(c.device)||c.authVersion<1||c.revision<1||c.revision>9007199254740991L||c.created==null||c.expires==null||!c.created.isBefore(c.expires)||!c.session.matches("[0-9a-f]{64}")||c.disconnected!=null&&c.disconnected.isBefore(c.created))throw corrupt();
    }
    private static Map<String,Object> registrationView(Registration r,Instant now){
        valid(r);
        return map("schemaVersion",1,"deviceId",r.id,"facilityId",r.facility,"studentId",r.student,"registrationRevision",r.revision,"registeredAt",fmt(r.created),"expiresAt",fmt(r.expires),"revokedAt",fmt(r.revoked),"checkedAt",fmt(now),"status",r.revoked!=null?"revoked":!now.isBefore(r.expires)?"expired":"active");
    }
    private static Map<String,Object> connectionView(Registration r,Connection c,Instant now){
        valid(c);
        return map("schemaVersion",1,"deviceId",r.id,"facilityId",r.facility,"studentId",r.student,"registrationRevision",r.revision,"connectionRevision",c.revision,"connectedAt",fmt(c.created),"expiresAt",fmt(c.expires),"disconnectedAt",fmt(c.disconnected),"checkedAt",fmt(now),"status",c.disconnected!=null?"disconnected":!now.isBefore(c.expires)?"expired":"connected");
    }
    static Map<String,Object> map(Object...values){
        Map<String,Object> result=new LinkedHashMap<>();
        for(int i=0;
        i<values.length;
        i+=2)result.put((String)values[i],values[i+1]);
        return result;
    }
    private static long next(long n){
        if(n>=9007199254740991L)throw corrupt();
        return n+1;
    }
    private static String id(){
        return UUID.randomUUID().toString();
    }
    private static Instant millis(Instant value){
        return value.truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    }
    private static Timestamp ts(Instant value){
        return Timestamp.from(millis(value));
    }
    private static Instant time(java.sql.ResultSet r,String name)throws java.sql.SQLException{
        Timestamp t=r.getTimestamp(name,Calendar.getInstance(TimeZone.getTimeZone("UTC")));
        return t==null?null:t.toInstant();
    }
    private static Instant min(Instant...values){
        return Arrays.stream(values).min(Comparator.naturalOrder()).orElseThrow();
    }
    private static String fmt(Instant value){
        return value==null?null:ServiceTime.format(value);
    }
    private static String digest(String...values){
        return sha(String.join("\n",values));
    }
    private static String sha(String value){
        try{
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        }
        catch(Exception e){
            throw new IllegalStateException("SHA256 unavailable");
        }
    }
    private static DeviceFailure fail(int status,String code){
        return new DeviceFailure(status,code);
    }
    private static DataIntegrityViolationException corrupt(){
        return new DataIntegrityViolationException("Device authority unavailable");
    }
}
