package com.runnershigh.service.reports;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

class ReportScheduleTest {
    static Map<String,Object> schedule(){return map("period",map("facilityId","facility","serviceDate","2026-11-03","start","2026-11-02T23:00:00.000Z","end","2026-11-03T13:00:00.000Z","timezone","Asia/Seoul","dayPolicyVersion","explicit-day"),"firstDataCutoff","2026-11-03T13:00:00.000Z","supplementDataCutoff","2026-11-03T17:00:00.000Z");}
    @Test void exactFirstAndSupplementBoundariesKeepOriginalOperatingDay(){
        assertEquals("not_due",ReportSchedule.plan(schedule(),"first_22","2026-11-03T12:59:59.999Z").get("status"));assertEquals("due",ReportSchedule.plan(schedule(),"first_22","2026-11-03T13:00:00.000Z").get("status"));assertEquals("not_due",ReportSchedule.plan(schedule(),"supplement_02","2026-11-03T16:59:59.999Z").get("status"));var supplement=ReportSchedule.plan(schedule(),"supplement_02","2026-11-03T17:00:00.000Z");assertEquals("due",supplement.get("status"));assertEquals("2026-11-03",object(supplement.get("period")).get("serviceDate"));
    }
    @Test void delayedTriggerCannotAdvanceCutoffOrMintAnAdditionalCorrectionSlot(){
        var normal=ReportSchedule.plan(schedule(),"supplement_02","2026-11-03T17:00:00.000Z");var delayed=ReportSchedule.plan(schedule(),"supplement_02","2026-11-04T00:00:00.000Z");assertEquals(normal.get("scheduledAt"),delayed.get("scheduledAt"));assertEquals(normal.get("dataCutoff"),delayed.get("dataCutoff"));assertEquals("invalid_configuration",ReportSchedule.plan(schedule(),"correction_09","2026-11-04T00:00:00.000Z").get("status"));
    }
    @Test void missingPolicyOrFutureCutoffNeverReceivesImplicitOperatingDefaults(){
        var value=new LinkedHashMap<>(schedule());value.remove("firstDataCutoff");assertEquals("invalid_cutoff",ReportSchedule.plan(value,"first_22","2026-11-03T13:00:00.000Z").get("reason"));value.put("firstDataCutoff","2026-11-03T13:00:00.001Z");assertEquals("invalid_cutoff",ReportSchedule.plan(value,"first_22","2026-11-03T13:00:00.000Z").get("reason"));assertEquals("invalid_period",ReportSchedule.plan(null,"first_22","2026-11-03T13:00:00.000Z").get("reason"));
    }
}
