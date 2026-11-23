package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.shared.ServiceTime;
import jakarta.servlet.http.HttpSession;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Authoritative clock protocol. A normal terminal result may commit nonce consumption. */
@Service
public final class CaptureClockService {
    private final SessionBoundTransactions transactions;
    private final DeviceService devices;
    private final MysqlCaptureStreamRepository streams;
    private final MysqlCaptureClockRepository repository;
    private final CaptureClockPolicy policy;
    private final Supplier<String> ids,nonces;
    @Autowired public CaptureClockService(SessionBoundTransactions transactions,DeviceService devices,MysqlCaptureStreamRepository streams,
            MysqlCaptureClockRepository repository,CaptureClockPolicy policy) {
        this(transactions,devices,streams,repository,policy,()->UUID.randomUUID().toString(),secureNonceSupplier());
    }
    CaptureClockService(SessionBoundTransactions transactions,DeviceService devices,MysqlCaptureStreamRepository streams,
            MysqlCaptureClockRepository repository,CaptureClockPolicy policy,Supplier<String> ids,Supplier<String> nonces) {
        this.transactions=Objects.requireNonNull(transactions);this.devices=Objects.requireNonNull(devices);this.streams=Objects.requireNonNull(streams);
        this.repository=Objects.requireNonNull(repository);this.policy=Objects.requireNonNull(policy);this.ids=Objects.requireNonNull(ids);this.nonces=Objects.requireNonNull(nonces);
    }
    private static Supplier<String> secureNonceSupplier() {
        var random=new SecureRandom();return ()->{byte[] value=new byte[32];random.nextBytes(value);return Base64.getUrlEncoder().withoutPadding().encodeToString(value);};
    }
    public Map<String,Object> probe(AccountPrincipal actor,HttpSession session,String proof,Object input) {
        var request=ObservationCaptureClockWire.probeRequest(input);
        return transactions.execute(actor,session,"observation.write",text(request,"facilityId"),text(request,"studentId"),ctx->{
            devices.authorizeObservation(ctx,text(request,"facilityId"),text(request,"studentId"),text(request,"deviceId"),proof);
            return repository.access(ctx,clock->streams.access(ctx,current->{
                var prior=clock.byProbeRequest(text(request,"requestId"));
                if(prior!=null) {
                    var original=CaptureClockRecords.challenge(prior);
                    if(!original.get("request").equals(request)||!original.get("accountId").equals(clock.accountId()))return conflict("idempotency_conflict");
                    var stream=current.byId(text(request,"captureStreamId"));require(stream!=null&&ownsStream(stream,request,clock.accountId()));
                    require(object(stream.get("binding")).get("bindingRevision").equals(original.get("bindingRevision")));
                    String observed=now(ctx);var challenge=object(original.get("challenge"));
                    boolean usable=streamUsable(current,stream,observed)&&compare(observed,challenge.get("expiresAt"))<0
                            &&clock.receiptForChallenge(text(challenge,"challengeId"))==null;
                    return probeResult("duplicate",original,observed,usable);
                }
                var stream=current.byId(text(request,"captureStreamId"));
                if(stream==null)return conflict("stream_inactive");if(!ownsStream(stream,request,clock.accountId()))return conflict("identity_conflict");
                String sent=now(ctx);if(!streamUsable(current,stream,sent))return conflict("stream_inactive");
                var stored=prepareChallenge(request,clock.accountId(),clock.authSessionKeyHash(),text(object(stream.get("binding")),"bindingRevision"),
                        clock.now(),sent,current.effectiveEnd(stream),ServiceTime.format(ctx.sessionExpiresAt()),policy,nextId(),nonces.get());
                clock.insertChallenge(stored,policy.maxChallenges());
                ctx.beforeCommit(()->repository.access(ctx,last->streams.access(ctx,latest->{
                    var recorded=last.byChallenge(text(object(stored.get("challenge")),"challengeId"));require(stored.equals(recorded));
                    var binding=latest.byId(text(request,"captureStreamId"));String checked=now(ctx);
                    require(binding!=null&&ownsStream(binding,request,last.accountId())&&streamUsable(latest,binding,checked)
                            &&compare(checked,object(stored.get("challenge")).get("serverSentAt"))>=0&&compare(checked,object(stored.get("challenge")).get("expiresAt"))<0);
                    return Boolean.TRUE;
                })));
                return probeResult("issued",stored,now(ctx),true);
            }));
        });
    }
    public Map<String,Object> commit(AccountPrincipal actor,HttpSession session,String proof,Object input) {
        var request=ObservationCaptureClockWire.commitRequest(input);
        return transactions.execute(actor,session,"observation.write",text(request,"facilityId"),text(request,"studentId"),ctx->{
            devices.authorizeObservation(ctx,text(request,"facilityId"),text(request,"studentId"),text(request,"deviceId"),proof);
            return repository.access(ctx,clock->streams.access(ctx,current->{
                var prior=clock.byCommitRequest(text(request,"requestId"));
                if(prior!=null) {
                    var original=CaptureClockRecords.receipt(prior);
                    if(!original.get("request").equals(request)||!original.get("accountId").equals(clock.accountId()))return conflict("idempotency_conflict");
                    String observed=now(ctx);require(compare(observed,original.get("serverAssessedAt"))>=0);
                    boolean usable=false;
                    if("recorded".equals(original.get("outcome"))) {
                        var stream=current.byId(text(request,"captureStreamId"));require(stream!=null&&ownsStream(stream,request,clock.accountId()));
                        usable=streamUsable(current,stream,observed)&&compare(observed,object(original.get("measurement")).get("validUntil"))<0;
                    }
                    return receiptResult("duplicate",original,observed,usable);
                }
                var rawChallenge=clock.byChallenge(text(request,"challengeId"));
                if(rawChallenge==null||!matchesChallenge(rawChallenge,request,clock.accountId()))return conflict("identity_conflict");
                var challenge=CaptureClockRecords.challenge(rawChallenge);
                if(clock.receiptForChallenge(text(request,"challengeId"))!=null)return conflict("challenge_consumed");
                var stream=current.byId(text(request,"captureStreamId"));require(stream!=null&&ownsStream(stream,request,clock.accountId()));
                require(object(stream.get("binding")).get("bindingRevision").equals(challenge.get("bindingRevision")));
                String assessed=now(ctx);require(compare(assessed,object(challenge.get("challenge")).get("serverSentAt"))>=0);
                boolean usable=streamUsable(current,stream,assessed);String end=current.effectiveEnd(stream);
                var receipt=prepareReceipt(challenge,request,clock.authSessionKeyHash(),assessed,end,usable,nextId());
                clock.insertReceipt(receipt,policy.maxReceipts());
                if("recorded".equals(receipt.get("outcome")))ctx.beforeCommit(()->repository.access(ctx,last->streams.access(ctx,latest->{
                    require(receipt.equals(last.byCommitRequest(text(request,"requestId"))));
                    var binding=latest.byId(text(request,"captureStreamId"));String checked=now(ctx);var measurement=object(receipt.get("measurement"));
                    require(binding!=null&&ownsStream(binding,request,last.accountId())&&streamUsable(latest,binding,checked)
                            &&compare(checked,measurement.get("validFrom"))>=0&&compare(checked,measurement.get("validUntil"))<0);
                    return Boolean.TRUE;
                })));
                return receiptResult("recorded",receipt,now(ctx),"recorded".equals(receipt.get("outcome")));
            }));
        });
    }
    private String nextId() {String value=ids.get();require(id(value));return value;}
    private static void require(boolean value) {if(!value)throw new IllegalStateException("dependency_failure");}
    private static String text(Map<String,Object> value,String key) {Object raw=value.get(key);require(raw instanceof String);return (String)raw;}
    private static String now(SessionBoundTransactions.Context context) {String value=ServiceTime.format(context.now());require(instant(value));return value;}
    static boolean ownsStream(Object input,Map<String,Object> request,String accountId) {
        var stream=CaptureStreamRecords.stored(input);var binding=object(stream.get("binding"));
        if(!Objects.equals(stream.get("accountId"),accountId))return false;
        for(String key:new String[]{"facilityId","studentId","deviceId","captureStreamId"})if(!Objects.equals(binding.get(key),request.get(key)))return false;
        return true;
    }
    private static boolean streamUsable(MysqlCaptureStreamRepository.Access access,Map<String,Object> stream,String now) {
        var request=object(stream.get("request"));return CaptureStreamService.usable(stream,request,access.facts(request),access.effectiveEnd(stream),now,access.authSessionKeyHash());
    }
    static boolean matchesChallenge(Object input,Map<String,Object> request,String accountId) {
        var stored=CaptureClockRecords.challenge(input);var probe=object(stored.get("request"));var challenge=object(stored.get("challenge"));
        if(!Objects.equals(stored.get("accountId"),accountId)||!Objects.equals(challenge.get("challengeId"),request.get("challengeId"))
                ||!CaptureClockRecords.sameNonce(text(challenge,"nonce"),text(request,"nonce")))return false;
        for(String key:new String[]{"facilityId","studentId","deviceId","captureStreamId","clientClockGeneration"})if(!Objects.equals(probe.get(key),request.get(key)))return false;
        return true;
    }
    static Map<String,Object> prepareChallenge(Map<String,Object> request,String accountId,String sessionHash,String bindingRevision,
            String received,String sent,String bindingEnd,String authEnd,CaptureClockPolicy policy,String challengeId,String nonce) {
        try {
            require(instant(received)&&instant(sent)&&instant(bindingEnd)&&instant(authEnd)&&compare(received,sent)<=0);
            Instant until=Instant.parse(sent).plus(policy.challengeTtl());
            for(String end:new String[]{bindingEnd,authEnd})if(Instant.parse(end).isBefore(until))until=Instant.parse(end);
            var challenge=ObservationCaptureClockWire.challenge(map("schemaVersion",1L,"requestId",request.get("requestId"),"challengeId",challengeId,
                    "captureStreamId",request.get("captureStreamId"),"clientClockGeneration",request.get("clientClockGeneration"),"serverReceivedAt",received,
                    "serverSentAt",sent,"expiresAt",ServiceTime.format(until),"nonce",nonce));
            return CaptureClockRecords.challenge(map("accountId",accountId,"request",request,"challenge",challenge,"authSessionKeyHash",sessionHash,
                    "bindingRevision",bindingRevision,"policy",CaptureClockRecords.policySnapshot(policy.calibration())));
        }catch(RuntimeException invalid){throw new IllegalStateException("dependency_failure");}
    }
    static Map<String,Object> prepareReceipt(Object challengeInput,Map<String,Object> request,String sessionHash,String assessed,
            String bindingEnd,boolean streamUsable,String syncId) {
        try {
            var stored=CaptureClockRecords.challenge(challengeInput);require(matchesChallenge(stored,request,text(stored,"accountId")));
            var challenge=object(stored.get("challenge"));var probe=object(stored.get("request"));var policy=CaptureClockRecords.calibrationPolicy(stored.get("policy"));
            require(instant(assessed)&&instant(bindingEnd)&&compare(assessed,challenge.get("serverSentAt"))>=0);
            String outcome="stream_inactive";Map<String,Object> measurement=null;
            if(streamUsable) {
                ObservationClockCalibration.Measurement computed=null;
                try {computed=ObservationClockCalibration.calibrate(policy,new ObservationClockCalibration.Exchange(text(challenge,"serverReceivedAt"),text(challenge,"serverSentAt"),assessed,
                        text(challenge,"expiresAt"),bindingEnd,text(probe,"clientSentWallAt"),text(request,"clientReceivedWallAt"),
                        ((Number)probe.get("clientSentMonoMs")).doubleValue(),((Number)request.get("clientReceivedMonoMs")).doubleValue()));}
                catch(ObservationClockCalibration.InvalidMeasurement invalidClaim){outcome="invalid_measurement";}
                if(computed!=null) {
                    outcome="recorded";measurement=ObservationCaptureClockWire.measurement(map("schemaVersion",1L,"clockSyncId",syncId,"captureStreamId",request.get("captureStreamId"),
                            "clientClockGeneration",request.get("clientClockGeneration"),"clientReceivedMonoMs",computed.clientReceivedMonoMs(),
                            "estimatedServerAtClientReceive",computed.estimatedServerAtClientReceive(),"uncertaintyMs",computed.uncertaintyMs(),"validFrom",computed.validFrom(),
                            "validUntil",computed.validUntil(),"policyVersion",computed.policyVersion(),"maxDriftPpm",computed.maxDriftPpm()));
                }
            }
            return CaptureClockRecords.linkedReceipt(map("accountId",stored.get("accountId"),"request",request,"outcome",outcome,"measurement",measurement,
                    "serverAssessedAt",assessed,"authSessionKeyHash",sessionHash,"bindingRevision",stored.get("bindingRevision"),"policyVersion",policy.version(),"bindingEndAtAssessment",bindingEnd),stored);
        }catch(RuntimeException invalid){throw new IllegalStateException("dependency_failure");}
    }
    static Map<String,Object> probeResult(String status,Object input,String observed,boolean usable) {
        try {var stored=CaptureClockRecords.challenge(input);return ObservationCaptureClockWire.probeResult(map("status",status,"challenge",stored.get("challenge"),"observedAt",observed,"usable",usable));}
        catch(RuntimeException invalid){throw new IllegalStateException("dependency_failure");}
    }
    static Map<String,Object> receiptResult(String status,Object input,String observed,boolean usable) {
        try {
            var receipt=CaptureClockRecords.receipt(input);require(instant(observed)&&compare(observed,receipt.get("serverAssessedAt"))>=0);
            if("recorded".equals(receipt.get("outcome")))return ObservationCaptureClockWire.commitResult(map("status",status,"requestId",object(receipt.get("request")).get("requestId"),
                    "measurement",receipt.get("measurement"),"observedAt",observed,"usable",usable));
            return "stream_inactive".equals(receipt.get("outcome"))?conflict("stream_inactive"):ObservationCaptureClockWire.commitResult(map("status","rejected","reason","invalid_measurement"));
        }catch(RuntimeException invalid){throw new IllegalStateException("dependency_failure");}
    }
    private static Map<String,Object> conflict(String reason) {return ObservationCaptureClockWire.commitResult(map("status","conflict","reason",reason));}
}
