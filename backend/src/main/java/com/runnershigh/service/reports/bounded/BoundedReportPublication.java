package com.runnershigh.service.reports.bounded;

import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.reports.bounded.BoundedReportPorts.*;

/** Bounded synchronous worker turn; durable rows, not this object's lifetime, own progress. */
public final class BoundedReportPublication {
    private final MysqlBoundedReportStore store;
    public BoundedReportPublication(MysqlBoundedReportStore store){this.store=Objects.requireNonNull(store);}
    public Map<String,Object> run(Request request,int maxPages){if(maxPages<1)throw new IllegalArgumentException("invalid_report_turn_budget");
        if(request.slot().equals("supplement_02")){var p=request.configuration().period();if(store.latestRevision((String)p.get("facilityId"),(String)p.get("serviceDate"))==0){var first=run(new Request(request.configuredJobId(),request.configuration(),"first_22"),maxPages);if(!Set.of("published","duplicate","unchanged").contains(first.get("status")))return first;}}
        var claim=store.claim(request,UUID.randomUUID().toString());if(claim.lease()==null)return claim.resultRevision()==null?map("status",claim.status()):map("status",claim.status(),"facilityRevision",claim.resultRevision());var lease=claim.lease();
        try{
            int pages=0;while(pages++<maxPages){lease=store.heartbeat(lease);boolean more=store.snapshotPage(lease);if(more)continue;var members=store.claimMembers(lease);if(members.isEmpty()){var result=store.finish(lease);if(!Objects.equals(result.get("status"),"pending"))return result;continue;}
                for(var member:members){lease=store.heartbeat(lease);try{var inputs=store.read(lease,member);var prepared=BoundedReportPreparation.prepare(lease.snapshot(),member,inputs);store.stage(lease,member,prepared);}catch(RuntimeException failed){store.retryMember(lease,member,"processing_failed");}}
            }
            store.yield(lease);return map("status","pending");
        }catch(RosterUnavailable unavailable){store.failSnapshot(lease,unavailable.reason());return map("status","roster_unavailable","reason",unavailable.reason());
        }catch(RuntimeException unavailable){return map("status","retryable_error");}
    }
}
