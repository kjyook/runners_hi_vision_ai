package com.runnershigh.service.observations;

import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.manifestHash;

/** Private immutable source receipts. Public DTO validity never supplies authority. */
public final class CapturePlanPolicyRecords {
    private CapturePlanPolicyRecords(){}
    private static void require(boolean yes){if(!yes)throw new IllegalStateException("capture_plan_policy_unavailable");}
    public static Map<String,Object> policy(Object raw){try{
        require(keys(raw,"policy","accountId","authSessionKeyHash","streamRecordHash"));var value=copy(raw);var p=CapturePlanPolicyWire.policy(value.get("policy"));
        require(id(value.get("accountId"))&&hash(value.get("authSessionKeyHash"))&&hash(value.get("streamRecordHash"))
            &&Objects.equals(p.get("policyHash"),manifestHash(p.get("capture"))));return value;
    }catch(RuntimeException bad){throw new IllegalStateException("capture_plan_policy_unavailable");}}
    public static Map<String,Object> request(Object raw){try{
        require(keys(raw,"accountId","authSessionKeyHash","request","policyReceiptId","receivedAt"));var value=copy(raw);CapturePlanPolicyWire.request(value.get("request"));
        require(id(value.get("accountId"))&&hash(value.get("authSessionKeyHash"))&&id(value.get("policyReceiptId"))&&instant(value.get("receivedAt")));return value;
    }catch(RuntimeException bad){throw new IllegalStateException("capture_plan_policy_unavailable");}}
    public static void link(Map<String,Object> rawRequest,Map<String,Object> rawPolicy){
        var r=request(rawRequest);var p=policy(rawPolicy);var publicPolicy=object(p.get("policy"));var q=object(r.get("request"));
        require(Objects.equals(r.get("accountId"),p.get("accountId"))&&Objects.equals(r.get("authSessionKeyHash"),p.get("authSessionKeyHash"))
            &&Objects.equals(r.get("policyReceiptId"),publicPolicy.get("policyReceiptId"))&&compare(r.get("receivedAt"),publicPolicy.get("issuedAt"))>=0);
        for(String k:new String[]{"facilityId","studentId","deviceId","captureStreamId"})require(Objects.equals(q.get(k),publicPolicy.get(k)));
    }
    public static void source(Map<String,Object> rawPolicy,Map<String,Object> rawStream){
        var p=policy(rawPolicy);var stream=CaptureStreamRecords.stored(rawStream);var b=object(stream.get("binding"));var v=object(p.get("policy"));
        require(Objects.equals(p.get("accountId"),stream.get("accountId"))&&Objects.equals(p.get("authSessionKeyHash"),stream.get("authSessionKeyHash"))
            &&Objects.equals(p.get("streamRecordHash"),manifestHash(stream))&&Objects.equals(v.get("validUntil"),b.get("validUntil"))&&compare(v.get("issuedAt"),b.get("issuedAt"))>=0);
        for(String k:new String[]{"facilityId","studentId","deviceId","sessionId","sessionRevision","clientInstanceId","captureStreamId","bindingRevision"})require(Objects.equals(v.get(k),b.get(k)));
    }
}
