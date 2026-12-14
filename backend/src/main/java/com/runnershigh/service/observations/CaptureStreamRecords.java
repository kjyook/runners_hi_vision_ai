package com.runnershigh.service.observations;

import java.util.Map;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Private immutable authority snapshot. Never returned as the public binding view. */
public final class CaptureStreamRecords {
    private CaptureStreamRecords() {}
    private static void require(boolean value) {if(!value)throw new IllegalStateException("dependency_failure");}
    private static void time(Map<String,Object> value,String key) {require(instant(value.get(key)));}
    private static void period(Map<String,Object> value,String start,String end) {time(value,start);time(value,end);require(compare(value.get(start),value.get(end))<0);}
    private static boolean positiveLongString(Object value) {
        if(!(value instanceof String text)||!text.matches("[1-9][0-9]{0,18}"))return false;
        try {return Long.parseLong(text)>0;}catch(NumberFormatException bad){return false;}
    }
    public static Map<String,Object> stored(Object input) {
        try {
            require(keys(input,"binding","accountId","request","directoryVersion","membershipId","membershipValidFrom","membershipValidUntil",
                    "registrationRevision","registrationRegisteredAt","registrationExpiresAt","connectionId","connectionRevision","connectionAuthVersion",
                    "connectionConnectedAt","connectionExpiresAt","authSessionKeyHash","openingCommandId","openingEventId","openingEventRevision","openingSequence","policyVersion"));
            var value=copy(input);var binding=ObservationCaptureStreamWire.binding(value.get("binding"));var request=ObservationCaptureStreamWire.request(value.get("request"));
            for(String field:new String[]{"facilityId","studentId","deviceId","sessionId","sessionRevision","clientInstanceId"})require(binding.get(field).equals(request.get(field)));
            for(String field:new String[]{"accountId","membershipId","connectionId","openingCommandId","openingEventId"})require(id(value.get(field)));
            require(value.get("directoryVersion") instanceof String directory&&directory.startsWith("directory-v")&&positiveLongString(directory.substring(11)));
            require(version(value.get("policyVersion"))&&hash(value.get("authSessionKeyHash"))&&positiveLongString(value.get("connectionAuthVersion")));
            for(String field:new String[]{"registrationRevision","connectionRevision","openingSequence"})require(count(value.get(field),1));
            require(Long.valueOf(1).equals(value.get("openingEventRevision"))&&countValue(value.get("openingSequence"))<=countValue(binding.get("sessionRevision")));
            time(value,"membershipValidFrom");
            Object membershipEnd=value.get("membershipValidUntil");
            require(membershipEnd==null||(instant(membershipEnd)&&compare(value.get("membershipValidFrom"),membershipEnd)<0&&compare(binding.get("validUntil"),membershipEnd)<=0));
            period(value,"registrationRegisteredAt","registrationExpiresAt");period(value,"connectionConnectedAt","connectionExpiresAt");
            for(String start:new String[]{"membershipValidFrom","registrationRegisteredAt","connectionConnectedAt"})require(compare(value.get(start),binding.get("issuedAt"))<=0);
            require(compare(value.get("registrationRegisteredAt"),value.get("connectionConnectedAt"))<=0);
            require(compare(value.get("connectionExpiresAt"),value.get("registrationExpiresAt"))<=0);
            for(String end:new String[]{"registrationExpiresAt","connectionExpiresAt"})require(compare(binding.get("validUntil"),value.get(end))<=0);
            return value;
        }catch(RuntimeException failure){throw new IllegalStateException("dependency_failure");}
    }
}
