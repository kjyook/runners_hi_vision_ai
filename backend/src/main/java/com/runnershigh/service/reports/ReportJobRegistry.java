package com.runnershigh.service.reports;

import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.snapshot;

/** Explicit internal server configuration. No default jobs, user principals or HTTP DTO grants. */
public final class ReportJobRegistry {
    private final String version;
    private final List<Map<String,Object>> entries;
    public ReportJobRegistry(String version,List<?> configured){
        if(!com.runnershigh.service.observations.ObservationValues.version(version)||configured==null)throw new IllegalArgumentException("invalid_report_job_registry");this.version=version;
        var entries=new ArrayList<Map<String,Object>>();var keys=new HashSet<List<Object>>();var ids=new HashSet<Object>();
        for(Object raw:configured){if(!keys(raw,"jobId","facilityId","serviceDate","policyHash","validFrom","validUntil"))throw new IllegalArgumentException("invalid_report_job_registry");var e=object(raw);
            if(!id(e.get("jobId"))||!id(e.get("facilityId"))||!(e.get("serviceDate") instanceof String date)||!date.matches("\\d{4}-\\d{2}-\\d{2}")||!instant(date+"T00:00:00.000Z")||!hash(e.get("policyHash"))||!instant(e.get("validFrom"))||!instant(e.get("validUntil"))||compare(e.get("validFrom"),e.get("validUntil"))>=0
                    ||!keys.add(List.of(e.get("facilityId"),date))||!ids.add(e.get("jobId")))throw new IllegalArgumentException("invalid_report_job_registry");entries.add(copy(snapshot(e)));}
        this.entries=List.copyOf(entries);
    }
    public String version(){return version;}
    public Map<String,Object> select(String facilityId,String serviceDate,String at){
        if(!id(facilityId)||!instant(at))return null;
        return entries.stream().filter(e->Objects.equals(e.get("facilityId"),facilityId)&&Objects.equals(e.get("serviceDate"),serviceDate)&&compare(e.get("validFrom"),at)<=0&&compare(at,e.get("validUntil"))<0).findFirst().orElse(null);
    }
    @Override public String toString(){return "ReportJobRegistry[configured="+entries.size()+"]";}
}
