package com.runnershigh.service.observations;

import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Receipt-cutoff selection. Persistence, as-of quarantine history and authority are separate ports. */
public final class ObservationSelector {
    private ObservationSelector(){}
    private static Map<String,Object> unresolved(String reason){return map("status","unresolved","reason",reason);}
    public static Map<String,Object> select(Object recordsInput,Object optionsInput){
        if(!(recordsInput instanceof List<?> inputs)||!keys(optionsInput,"captureId","dataCutoff","compatibility"))return unresolved("invalid_input");
        var options=object(optionsInput);if(!id(options.get("captureId"))||!instant(options.get("dataCutoff"))||!member(options.get("compatibility"),"compatible_only","all"))return unresolved("invalid_input");
        var policy=copy(options);
        try{
            var records=new ArrayList<Map<String,Object>>();
            for(Object raw:inputs){var record=ObservationWire.scopedObservation(raw);var revision=object(record.get("revision"));var submission=object(revision.get("submission"));if(submission.get("captureId").equals(policy.get("captureId"))&&compare(revision.get("receivedAt"),policy.get("dataCutoff"))<=0)records.add(record);}
            if(records.stream().anyMatch(r->Objects.equals(r.get("captureLink"),"scope_conflict"))||records.stream().anyMatch(r->!r.get("scope").equals(records.getFirst().get("scope"))))return unresolved("identity_conflict");
            var byRevision=new LinkedHashMap<Long,Map<String,Object>>();
            for(var record:records){var rev=object(record.get("revision"));long key=countValue(object(rev.get("submission")).get("analysisRevision"));var previous=byRevision.get(key);
                if(previous==null){byRevision.put(key,record);continue;}
                var before=object(previous.get("revision"));if(!before.get("submission").equals(rev.get("submission"))||!before.get("compatibility").equals(rev.get("compatibility")))return unresolved("conflicting_revision");
                if(Objects.equals(previous.get("captureLink"),"linked")&&Objects.equals(record.get("captureLink"),"linked")&&!previous.get("captureReceivedAt").equals(record.get("captureReceivedAt")))return unresolved("conflicting_revision");
                var linked=Objects.equals(previous.get("captureLink"),"linked")?previous:Objects.equals(record.get("captureLink"),"linked")?record:null;
                byRevision.put(key,map("scope",previous.get("scope"),"revision",map("submission",before.get("submission"),"compatibility",before.get("compatibility"),"receivedAt",compare(before.get("receivedAt"),rev.get("receivedAt"))<0?before.get("receivedAt"):rev.get("receivedAt")),"captureLink",linked==null?"pending_capture":"linked","captureReceivedAt",linked==null?null:linked.get("captureReceivedAt")));
            }
            Map<String,Object> selected=null;long highest=-1;
            for(var record:byRevision.values()){var revision=object(record.get("revision"));long n=countValue(object(revision.get("submission")).get("analysisRevision"));if(Objects.equals(record.get("captureLink"),"linked")&&compare(record.get("captureReceivedAt"),policy.get("dataCutoff"))<=0&&(Objects.equals(policy.get("compatibility"),"all")||Objects.equals(revision.get("compatibility"),"compatible"))&&n>highest){highest=n;selected=record;}}
            return selected==null?map("status","unavailable","reason","no_eligible_revision","policy",policy):map("status","selected","record",selected,"policy",policy);
        }catch(ObservationFailure invalid){return unresolved("invalid_input");}
    }
}
