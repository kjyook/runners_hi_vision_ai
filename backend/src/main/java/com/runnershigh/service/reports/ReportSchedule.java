package com.runnershigh.service.reports;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import com.runnershigh.service.aggregation.StudyReadModels;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/** Explicit internal job planning; no operating-day, receipt cutoff or automatic correction default. */
public final class ReportSchedule {
    private ReportSchedule(){}
    private static Map<String,Object> invalid(String reason){return map("status","invalid_configuration","reason",reason);}
    public static Map<String,Object> plan(Object rawSchedule,Object slot,Object now){
        if(!record(rawSchedule))return invalid("invalid_period");var schedule=object(rawSchedule);final Map<String,Object> period;
        try{period=StudyReadModels.period(schedule.get("period"));}catch(RuntimeException bad){return invalid("invalid_period");}
        if(!instant(now)||!member(slot,"first_22","supplement_02"))return invalid("invalid_trigger");
        String first=iso(LocalDate.parse((String)period.get("serviceDate")).atTime(22,0).toInstant(ZoneOffset.ofHours(9)).toEpochMilli());
        String supplement=iso(ms(first)+4*3600000L);Object firstCutoff=schedule.get("firstDataCutoff"),secondCutoff=schedule.get("supplementDataCutoff");
        if(!instant(firstCutoff)||!instant(secondCutoff)||compare(firstCutoff,period.get("end"))<0||compare(firstCutoff,first)>0||compare(secondCutoff,firstCutoff)<0||compare(secondCutoff,supplement)>0)return invalid("invalid_cutoff");
        String at=slot.equals("first_22")?first:supplement;if(compare(now,at)<0)return map("status","not_due","scheduledAt",at);
        return map("status","due","slot",slot,"scheduledAt",at,"period",period,"dataCutoff",slot.equals("first_22")?firstCutoff:secondCutoff,"triggeredAt",now);
    }
}
