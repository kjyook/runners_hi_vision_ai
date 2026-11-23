package com.runnershigh.service.reports;

import com.runnershigh.service.aggregation.AggregationInput;
import com.runnershigh.service.aggregation.StudyReadModels;
import java.util.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.canonical;

/** Server-supplied immutable day/aggregation/selection policies; supplies no operating defaults. */
public final class ReportInputConfiguration {
    private final Map<String,Object> schedule,period,aggregationPolicy;
    private final Map<String,Object> evidencePolicy;
    private final String policyHash;
    public ReportInputConfiguration(Object schedule,Object aggregationPolicy,Object evidencePolicy){
        try{
            this.schedule=copy(schedule);this.period=StudyReadModels.period(this.schedule.get("period"));
            var check=ReportSchedule.plan(this.schedule,"first_22",period.get("end"));
            if(Objects.equals(check.get("status"),"invalid_configuration")||!AggregationInput.isPolicy(aggregationPolicy)
                ||!Objects.equals(object(aggregationPolicy).get("scope"),"day")||!ReportPublicationEngine.validEvidencePolicy(evidencePolicy))throw new IllegalArgumentException();
            this.aggregationPolicy=copy(aggregationPolicy);this.evidencePolicy=evidencePolicy==null?null:copy(evidencePolicy);
            policyHash=ReportPublicationEngine.policyHash(this.schedule,this.aggregationPolicy,this.evidencePolicy);
        }catch(RuntimeException invalid){throw new IllegalArgumentException("invalid_report_input_configuration");}
    }
    public Map<String,Object> period(){return period;}
    public Map<String,Object> schedule(){return schedule;}
    public Map<String,Object> aggregationPolicy(){return aggregationPolicy;}
    public Map<String,Object> evidencePolicy(){return evidencePolicy;}
    public String policyHash(){return policyHash;}
    public void requireRequest(Map<String,Object> query){
        if(!keys(query,"period","dataCutoff")||!canonical(query.get("period")).equals(canonical(period))
            ||!Objects.equals(query.get("dataCutoff"),schedule.get("firstDataCutoff"))&&!Objects.equals(query.get("dataCutoff"),schedule.get("supplementDataCutoff")))throw new IllegalArgumentException("report_input_scope_mismatch");
    }
}
