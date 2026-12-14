package com.runnershigh.service.observations;

import com.runnershigh.service.intervals.StudyIntervalSyncWire;
import com.runnershigh.service.reports.ReportInputConfiguration;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.canonical;
import static com.runnershigh.service.aggregation.AggregationSupport.records;

/** Explicit server-owned operating days; an absent day is unavailable, never a default policy. */
public final class StudyIntervalPolicyRegistry {
    public record Entry(ReportInputConfiguration report, Map<String,Object> recentAnalysisPolicy) {
        public Entry {
            Objects.requireNonNull(report);
            recentAnalysisPolicy=StudyIntervalSyncWire.recentAnalysisPolicy(recentAnalysisPolicy);
            if(object(report.aggregationPolicy()).get("focus")!=null)
                throw new IllegalArgumentException("study_interval_focus_not_supported");
        }
    }
    private final String version;
    private final Map<List<String>,Entry> entries;
    public StudyIntervalPolicyRegistry(String raw) {
        try {
            var doc=copy(json(raw));
            if(!keys(doc,"schemaVersion","version","entries")||!count(doc.get("schemaVersion"),1)||countValue(doc.get("schemaVersion"))!=1
                    ||!ObservationValues.version(doc.get("version"))||!(doc.get("entries") instanceof List<?> list)||list.size()>1024)
                throw new IllegalArgumentException();
            var accepted=new LinkedHashMap<List<String>,Entry>();
            for(var value:records(doc.get("entries"))) {
                if(!keys(value,"schedule","aggregationPolicy","evidencePolicy","recentAnalysisPolicy"))throw new IllegalArgumentException();
                var entry=new Entry(new ReportInputConfiguration(value.get("schedule"),value.get("aggregationPolicy"),value.get("evidencePolicy")),object(value.get("recentAnalysisPolicy")));
                var p=entry.report().period();var key=List.of((String)p.get("facilityId"),(String)p.get("serviceDate"));
                if(accepted.putIfAbsent(key,entry)!=null)throw new IllegalArgumentException();
            }
            var ordered=accepted.values().stream().sorted(Comparator.comparing(e->canonical(e.report().period()))).toList();
            for(int i=0;i<ordered.size();i++)for(int j=i+1;j<ordered.size();j++) {
                var a=ordered.get(i).report().period();var b=ordered.get(j).report().period();
                if(Objects.equals(a.get("facilityId"),b.get("facilityId"))&&compare(a.get("start"),b.get("end"))<0&&compare(b.get("start"),a.get("end"))<0)
                    throw new IllegalArgumentException();
            }
            version=(String)doc.get("version");entries=Map.copyOf(accepted);
        }catch(RuntimeException bad){throw new IllegalArgumentException("invalid_study_interval_policy_registry");}
    }
    public String version(){return version;}
    public Set<String> facilities(){var out=new HashSet<String>();entries.keySet().forEach(k->out.add(k.getFirst()));return Set.copyOf(out);}
    public Entry forPeriod(Map<String,Object> period){
        var entry=entries.get(List.of((String)period.get("facilityId"),(String)period.get("serviceDate")));
        return entry!=null&&canonical(entry.report().period()).equals(canonical(period))?entry:null;
    }
    /** Exact configured operating day; no inferred period or fallback. */
    public Entry forFacilityDate(String facility,String serviceDate){
        return entries.get(List.of(facility,serviceDate));
    }
    public Entry current(String facility,String now){
        return entries.values().stream().filter(e->{var p=e.report().period();return Objects.equals(p.get("facilityId"),facility)&&compare(now,p.get("start"))>=0&&compare(now,p.get("end"))<0;}).findFirst().orElse(null);
    }
}
