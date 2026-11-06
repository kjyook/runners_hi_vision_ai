package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.shared.ServiceTime;
import com.runnershigh.service.study.StudyWire;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Real authority orchestration. No client-supplied account, role, expiry or association proof. */
@Service
public final class CaptureStreamService {
    private final SessionBoundTransactions transactions;
    private final DeviceService devices;
    private final MysqlCaptureStreamRepository repository;
    private final CaptureStreamPolicy policy;
    private final Supplier<String> ids;
    @Autowired public CaptureStreamService(SessionBoundTransactions transactions,DeviceService devices,
            MysqlCaptureStreamRepository repository,CaptureStreamPolicy policy) {
        this(transactions,devices,repository,policy,()->UUID.randomUUID().toString());
    }
    CaptureStreamService(SessionBoundTransactions transactions,DeviceService devices,
            MysqlCaptureStreamRepository repository,CaptureStreamPolicy policy,Supplier<String> ids) {
        this.transactions=Objects.requireNonNull(transactions);this.devices=Objects.requireNonNull(devices);
        this.repository=Objects.requireNonNull(repository);this.policy=Objects.requireNonNull(policy);this.ids=Objects.requireNonNull(ids);
    }
    public Map<String,Object> issue(AccountPrincipal actor,HttpSession session,String proof,Object input) {
        var request=ObservationCaptureStreamWire.request(input);
        return transactions.execute(actor,session,"observation.write",text(request,"facilityId"),text(request,"studentId"),ctx->{
            devices.authorizeObservation(ctx,text(request,"facilityId"),text(request,"studentId"),text(request,"deviceId"),proof);
            return repository.access(ctx,access->{
                var prior=access.byRequest(text(request,"requestId"));
                if(prior!=null) {
                    var original=CaptureStreamRecords.stored(prior);
                    if(!original.get("accountId").equals(access.accountId())||!original.get("request").equals(request))return conflict("idempotency_conflict");
                    var facts=access.facts(request);String observed=now(ctx);
                    boolean usable=usable(original,request,facts,access.effectiveEnd(original),observed,access.authSessionKeyHash());
                    return success("duplicate",request,object(original.get("binding")),observed,usable);
                }
                var facts=access.facts(request);String mismatch=conflictReason(request,facts);
                if(mismatch!=null)return conflict(mismatch);
                var original=prepare(request,facts,access.accountId(),access.now(),ServiceTime.format(ctx.sessionExpiresAt()),
                        access.directoryVersion(),access.authSessionKeyHash(),policy,nextId(),"binding-"+nextId());
                String observed=now(ctx);require(compare(observed,object(original.get("binding")).get("validUntil"))<0);
                access.insert(original,policy.maxRecords());
                ctx.beforeCommit(()->repository.access(ctx,current->{
                    var stored=current.byId(text(object(original.get("binding")),"captureStreamId"));
                    require(stored!=null&&CaptureStreamRecords.stored(stored).equals(original));
                    require(usable(original,request,current.facts(request),current.effectiveEnd(original),now(ctx),current.authSessionKeyHash()));
                    return Boolean.TRUE;
                }));
                return success("issued",request,object(original.get("binding")),now(ctx),true);
            });
        });
    }
    private String nextId() {String result=ids.get();require(id(result));return result;}
    private static void require(boolean value) {if(!value)throw new IllegalStateException("dependency_failure");}
    private static String text(Map<String,Object> value,String key) {Object text=value.get(key);require(text instanceof String);return (String)text;}
    private static String now(SessionBoundTransactions.Context context) {
        String result=ServiceTime.format(context.now());require(instant(result));return result;
    }
    private static Map<String,Object> state(Map<String,Object> facts) {
        try {
            require(keys(facts,"studyState","membership","registration","connection","opening"));
            var state=StudyWire.state(facts.get("studyState"));
            var membership=object(facts.get("membership"));var registration=object(facts.get("registration"));var connection=object(facts.get("connection"));
            require(keys(membership,"membershipId","validFrom","validUntil")&&id(membership.get("membershipId"))&&instant(membership.get("validFrom")));
            require(membership.get("validUntil")==null||(instant(membership.get("validUntil"))&&compare(membership.get("validFrom"),membership.get("validUntil"))<0));
            require(keys(registration,"revision","registeredAt","expiresAt")&&count(registration.get("revision"),1)
                    &&instant(registration.get("registeredAt"))&&instant(registration.get("expiresAt"))&&compare(registration.get("registeredAt"),registration.get("expiresAt"))<0);
            require(keys(connection,"connectionId","revision","authVersion","connectedAt","expiresAt")&&id(connection.get("connectionId"))&&count(connection.get("revision"),1)
                    &&positiveLongString(connection.get("authVersion"))&&instant(connection.get("connectedAt"))&&instant(connection.get("expiresAt"))
                    &&compare(connection.get("connectedAt"),connection.get("expiresAt"))<0&&compare(registration.get("registeredAt"),connection.get("connectedAt"))<=0
                    &&compare(connection.get("expiresAt"),registration.get("expiresAt"))<=0);
            boolean active=state.get("session")!=null&&object(state.get("session")).get("state").equals("active");
            if(active) {
                var opening=object(facts.get("opening"));
                require(keys(opening,"commandId","eventId","eventRevision","sequence")&&id(opening.get("commandId"))&&id(opening.get("eventId"))
                        &&Long.valueOf(1).equals(opening.get("eventRevision"))&&count(opening.get("sequence"),1)
                        &&Objects.equals(opening.get("sequence"),object(state.get("session")).get("lastSequence")));
            }else require(facts.get("opening")==null);
            return state;
        }catch(RuntimeException failure){throw new IllegalStateException("dependency_failure");}
    }
    private static boolean positiveLongString(Object value) {
        if(!(value instanceof String text)||!text.matches("[1-9][0-9]{0,18}"))return false;
        try {return Long.parseLong(text)>0;}catch(NumberFormatException bad){return false;}
    }
    static String conflictReason(Map<String,Object> request,Map<String,Object> facts) {
        var current=state(facts);
        require(Objects.equals(current.get("facilityId"),request.get("facilityId"))&&Objects.equals(current.get("studentId"),request.get("studentId")));
        if(!Objects.equals(current.get("revision"),request.get("sessionRevision")))return "revision_conflict";
        if(current.get("session")==null)return "session_inactive";
        var session=object(current.get("session"));
        if(!Objects.equals(session.get("sessionId"),request.get("sessionId")))return "session_conflict";
        if(!session.get("state").equals("active"))return "session_inactive";
        if(!Objects.equals(session.get("deviceId"),request.get("deviceId"))||!Objects.equals(session.get("writerInstanceId"),request.get("clientInstanceId")))return "writer_conflict";
        return null;
    }
    static boolean usable(Map<String,Object> input,Map<String,Object> request,Map<String,Object> facts,
            String effectiveEnd,String observedAt,String authSessionKeyHash) {
        var original=CaptureStreamRecords.stored(input);var binding=object(original.get("binding"));
        require(instant(observedAt)&&instant(effectiveEnd)&&compare(observedAt,binding.get("issuedAt"))>=0&&compare(effectiveEnd,binding.get("validUntil"))<=0);
        if(!original.get("request").equals(request)||conflictReason(request,facts)!=null)return false;
        var connection=object(facts.get("connection"));var registration=object(facts.get("registration"));
        return compare(observedAt,effectiveEnd)<0&&compare(observedAt,binding.get("validUntil"))<0
                &&Objects.equals(original.get("connectionId"),connection.get("connectionId"))
                &&Objects.equals(original.get("connectionRevision"),connection.get("revision"))
                &&Objects.equals(original.get("connectionAuthVersion"),connection.get("authVersion"))
                &&Objects.equals(original.get("authSessionKeyHash"),authSessionKeyHash)
                &&Objects.equals(original.get("registrationRevision"),registration.get("revision"));
    }
    static Map<String,Object> prepare(Map<String,Object> request,Map<String,Object> facts,String accountId,String issuedAt,
            String authExpiresAt,String directoryVersion,String sessionHash,CaptureStreamPolicy policy,String streamId,String bindingRevision) {
        try {return prepareChecked(request,facts,accountId,issuedAt,authExpiresAt,directoryVersion,sessionHash,policy,streamId,bindingRevision);}
        catch(RuntimeException failure){throw new IllegalStateException("dependency_failure");}
    }
    private static Map<String,Object> prepareChecked(Map<String,Object> request,Map<String,Object> facts,String accountId,String issuedAt,
            String authExpiresAt,String directoryVersion,String sessionHash,CaptureStreamPolicy policy,String streamId,String bindingRevision) {
        require(conflictReason(request,facts)==null&&instant(issuedAt)&&instant(authExpiresAt));
        var membership=object(facts.get("membership"));var registration=object(facts.get("registration"));
        var connection=object(facts.get("connection"));var opening=object(facts.get("opening"));
        final Instant ttlEnd;
        try {ttlEnd=Instant.parse(issuedAt).plus(policy.bindingTtl());}catch(RuntimeException failure){throw new IllegalStateException("dependency_failure");}
        Instant until=ttlEnd;
        for(Object end:new Object[]{authExpiresAt,membership.get("validUntil"),registration.get("expiresAt"),connection.get("expiresAt")}) {
            if(end==null)continue;require(instant(end));Instant value=Instant.parse((String)end);if(value.isBefore(until))until=value;
        }
        String validUntil=ServiceTime.format(until);require(instant(validUntil)&&compare(issuedAt,validUntil)<0);
        var binding=ObservationCaptureStreamWire.binding(map("schemaVersion",1L,"captureStreamId",streamId,"bindingRevision",bindingRevision,
                "facilityId",request.get("facilityId"),"studentId",request.get("studentId"),"deviceId",request.get("deviceId"),"sessionId",request.get("sessionId"),
                "sessionRevision",request.get("sessionRevision"),"clientInstanceId",request.get("clientInstanceId"),"issuedAt",issuedAt,"validUntil",validUntil));
        return CaptureStreamRecords.stored(map("binding",binding,"accountId",accountId,"request",request,"directoryVersion",directoryVersion,
                "membershipId",membership.get("membershipId"),"membershipValidFrom",membership.get("validFrom"),"membershipValidUntil",membership.get("validUntil"),
                "registrationRevision",registration.get("revision"),"registrationRegisteredAt",registration.get("registeredAt"),"registrationExpiresAt",registration.get("expiresAt"),
                "connectionId",connection.get("connectionId"),"connectionRevision",connection.get("revision"),"connectionAuthVersion",connection.get("authVersion"),
                "connectionConnectedAt",connection.get("connectedAt"),"connectionExpiresAt",connection.get("expiresAt"),"authSessionKeyHash",sessionHash,
                "openingCommandId",opening.get("commandId"),"openingEventId",opening.get("eventId"),"openingEventRevision",opening.get("eventRevision"),
                "openingSequence",opening.get("sequence"),"policyVersion",policy.version()));
    }
    private static Map<String,Object> success(String status,Map<String,Object> request,Map<String,Object> binding,String observedAt,boolean usable) {
        try {return ObservationCaptureStreamWire.result(map("status",status,"requestId",request.get("requestId"),"binding",binding,"observedAt",observedAt,"usable",usable));}
        catch(RuntimeException failure){throw new IllegalStateException("dependency_failure");}
    }
    private static Map<String,Object> conflict(String reason) {return ObservationCaptureStreamWire.result(map("status","conflict","reason",reason));}
}
