package com.runnershigh.service.observations;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Public metadata receipt boundary. Wire validity alone never verifies ownership or model quality. */
public final class ObservationIntakeWire {
    private ObservationIntakeWire() {}
    private static final String[] REJECTED={"invalid_payload","unauthorized","device_denied","device_unverified","device_scope_mismatch",
            "untrusted_context","invalid_request","stale_context","unauthenticated","session_not_started","session_expired","session_revoked",
            "account_disabled","facility_unavailable","forbidden","student_inactive"};
    private static final String[] ISSUE_CODES={"invalid_shape","invalid_id","invalid_enum","invalid_time","invalid_period","duplicate_id",
            "missing_reference","scope_mismatch","overlapping_binding","snapshot_mismatch","invalid_pagination","duplicate_student"};
    private static void require(boolean value) {if(!value)throw new ObservationFailure("invalid_shape","intakeWire");}
    private static Map<String,Object> boundary(Supplier<Map<String,Object>> action) {
        try {return copy(action.get());}
        catch(RuntimeException invalid){throw new ObservationFailure("invalid_shape","intakeWire");}
    }
    public static Map<String,Object> scope(Object input) {return boundary(()->ObservationWire.scope(input));}
    public static Map<String,Object> envelope(Object input) {return boundary(()->ObservationWire.envelope(input));}
    public static Map<String,Object> scopedObservation(Object input) {return boundary(()->ObservationWire.scopedObservation(input));}
    public static Map<String,Object> captureResult(Object input) {return boundary(()->result(input,true));}
    public static Map<String,Object> observationResult(Object input) {return boundary(()->result(input,false));}
    private static Map<String,Object> result(Object input,boolean capture) {
        require(input instanceof Map<?,?>);var value=object(input);
        if(member(value.get("status"),"accepted","duplicate")) {
            require(keys(value,"status","record"));
            if(capture)ObservationWire.storedCapture(value.get("record"));else ObservationWire.scopedObservation(value.get("record"));
        } else if("rejected".equals(value.get("status"))) {
            require(member(value.get("reason"),REJECTED));
            if(value.containsKey("issues")) {
                require(keys(value,"status","reason","issues")&&"invalid_payload".equals(value.get("reason"))
                        &&value.get("issues") instanceof List<?> issues&&!issues.isEmpty()&&issues.size()<=32);
                for(Object raw:(List<?>)value.get("issues")) {
                    require(keys(raw,"code","path"));var issue=object(raw);
                    require(member(issue.get("code"),ISSUE_CODES)&&path(issue.get("path")));
                }
            } else require(keys(value,"status","reason"));
        } else {
            require(keys(value,"status","reason"));
            require("conflict".equals(value.get("status"))?member(value.get("reason"),"identity_conflict","content_conflict","sequence_conflict"):
                    "retryable_error".equals(value.get("status"))&&"dependency_failure".equals(value.get("reason")));
        }
        return value;
    }
    private static boolean path(Object input) {
        if(!(input instanceof String value)||value.isEmpty()||value.length()>256)return false;
        return value.chars().noneMatch(c->c<=31||(c>=127&&c<=159)||c==0x2028||c==0x2029);
    }
    public static Map<String,Object> parse(String kind,Object input) {
        return switch(kind) {
            case "scope" -> scope(input);case "envelope" -> envelope(input);case "scopedObservation" -> scopedObservation(input);
            case "captureResult" -> captureResult(input);case "observationResult" -> observationResult(input);
            default -> throw new IllegalArgumentException("unknown_intake_wire_kind");
        };
    }
    public static Map<String,Object> validate(String kind,Object input) {
        try {return map("ok",true,"value",parse(kind,input));}
        catch(ObservationFailure invalid){return map("ok",false,"issues",invalid.issues());}
    }
}
