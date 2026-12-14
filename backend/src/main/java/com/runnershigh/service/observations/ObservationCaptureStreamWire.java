package com.runnershigh.service.observations;

import java.util.Map;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Exact public capture-provenance.ts shapes. Validation is not authorization or issuance. */
public final class ObservationCaptureStreamWire {
    private ObservationCaptureStreamWire() {}
    private static ObservationFailure invalid() {return new ObservationFailure("invalid_shape","captureStream");}
    private static void require(boolean condition) {if(!condition)throw invalid();}
    private static Map<String,Object> checked(Object value,String... names) {
        require(keys(value,names));try{return copy(value);}catch(ObservationFailure bad){throw invalid();}
    }
    private static void owner(Map<String,Object> value) {
        for(String key:new String[]{"facilityId","studentId","deviceId","sessionId","clientInstanceId"})require(id(value.get(key)));
    }
    public static Map<String,Object> request(Object input) {
        var value=checked(input,"schemaVersion","requestId","facilityId","studentId","deviceId","sessionId","sessionRevision","clientInstanceId");
        require(Long.valueOf(1).equals(value.get("schemaVersion"))&&id(value.get("requestId"))&&count(value.get("sessionRevision"),1));owner(value);return value;
    }
    public static Map<String,Object> binding(Object input) {
        var value=checked(input,"schemaVersion","captureStreamId","bindingRevision","facilityId","studentId","deviceId","sessionId","sessionRevision","clientInstanceId","issuedAt","validUntil");
        require(Long.valueOf(1).equals(value.get("schemaVersion"))&&id(value.get("captureStreamId"))&&version(value.get("bindingRevision"))
                &&count(value.get("sessionRevision"),1)&&instant(value.get("issuedAt"))&&instant(value.get("validUntil"))
                &&compare(value.get("validUntil"),value.get("issuedAt"))>0);owner(value);return value;
    }
    public static Map<String,Object> result(Object input) {
        require(record(input));
        if(keys(input,"status","reason")) {
            var value=checked(input,"status","reason");Object status=value.get("status"),reason=value.get("reason");
            require(("rejected".equals(status)&&member(reason,"invalid_payload","unauthorized","device_denied"))
                    ||("conflict".equals(status)&&member(reason,"idempotency_conflict","session_conflict","revision_conflict","writer_conflict","session_inactive"))
                    ||("retryable_error".equals(status)&&"dependency_failure".equals(reason)));return value;
        }
        var value=checked(input,"status","requestId","binding","observedAt","usable");
        require(member(value.get("status"),"issued","duplicate")&&id(value.get("requestId"))&&instant(value.get("observedAt"))&&value.get("usable") instanceof Boolean);
        var receipt=binding(value.get("binding"));boolean usable=Boolean.TRUE.equals(value.get("usable"));
        require(compare(value.get("observedAt"),receipt.get("issuedAt"))>=0&&(!usable||compare(value.get("observedAt"),receipt.get("validUntil"))<0)
                &&(!"issued".equals(value.get("status"))||usable));
        return map("status",value.get("status"),"requestId",value.get("requestId"),"binding",receipt,"observedAt",value.get("observedAt"),"usable",usable);
    }
    public static Map<String,Object> validate(String kind,Object input) {
        try {return map("ok",true,"value",switch(kind){case "request"->request(input);case "binding"->binding(input);case "result"->result(input);default->throw new IllegalArgumentException("Unknown capture stream kind");});}
        catch(ObservationFailure failure){return map("ok",false,"issues",invalid().issues());}
    }
}
