package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.shared.ServiceTime;
import jakarta.servlet.http.HttpSession;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Reads explicit settings within the actual current account, session and device transaction. */
@Service
public final class StudentCaptureSettingsService {
    private final SessionBoundTransactions transactions;
    private final DeviceService devices;
    private final StudentCaptureSettingsRegistry registry;
    private final CaptureClockPolicy clockPolicy;
    private final ObservationIntakePolicy intakePolicy;

    public StudentCaptureSettingsService(SessionBoundTransactions transactions,DeviceService devices,
            StudentCaptureSettingsRegistry registry,CaptureClockPolicy clockPolicy,ObservationIntakePolicy intakePolicy) {
        this.transactions=Objects.requireNonNull(transactions);this.devices=Objects.requireNonNull(devices);
        this.registry=Objects.requireNonNull(registry);this.clockPolicy=Objects.requireNonNull(clockPolicy);
        this.intakePolicy=Objects.requireNonNull(intakePolicy);
    }

    public Map<String,Object> read(AccountPrincipal actor,HttpSession session,String proof,Object input) {
        final Map<String,Object> query;
        try {query=StudentCaptureSettingsWire.query(input);}
        catch(ObservationFailure invalid) {return map("status","rejected","reason","invalid_payload");}
        String facility=(String)query.get("facilityId"),student=(String)query.get("studentId"),device=(String)query.get("deviceId");
        return transactions.execute(actor,session,"observation.write",facility,student,context->{
            devices.authorizeObservation(context,facility,student,device,proof);
            var configured=registry.select(facility);
            if(configured==null)return StudentCaptureSettingsWire.result(map("status","unavailable","reason","settings_not_configured"));
            // Clock limits always originate from the policies used by the actual server assessment.
            var clock=map("maxWallJumpMs",clockPolicy.maxWallJumpMs(),"frameTimingBudgetMs",intakePolicy.frameTimingBudgetMs(),
                    "maxUncertaintyMs",intakePolicy.maxUncertaintyMs());
            var settings=StudentCaptureSettingsWire.settings(map("schemaVersion",1L,"policyVersion",registry.version(),
                    "facilityId",facility,"studentId",student,"deviceId",device,"capture",configured.get("capture"),
                    "storage",configured.get("storage"),"camera",configured.get("camera"),"clock",clock,
                    "delivery",configured.get("delivery"),"maintenanceIntervalMs",configured.get("maintenanceIntervalMs")));
            return StudentCaptureSettingsWire.result(map("status","ready","settings",settings,"observedAt",ServiceTime.format(context.now())));
        });
    }
}
