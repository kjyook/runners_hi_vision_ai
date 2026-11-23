package com.runnershigh.service.observations;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.devices.DevicePolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.WebAsyncTask;

/** Metadata settings share the bounded intake admission and current HTTP authority. */
@RestController
@RequestMapping("/api/observations")
public final class StudentCaptureSettingsController {
    private final StudentCaptureSettingsService service;
    private final DevicePolicy devices;
    private final ObservationIntakeWorkBudget work;
    public StudentCaptureSettingsController(StudentCaptureSettingsService service,DevicePolicy devices,ObservationIntakeWorkBudget work) {
        this.service=Objects.requireNonNull(service);this.devices=Objects.requireNonNull(devices);this.work=Objects.requireNonNull(work);
    }

    @PostMapping("/capture-settings")
    public WebAsyncTask<ResponseEntity<?>> read(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request) {
        Object input=ObservationIntakeBodyFilter.body(request);var session=request.getSession(false);String proof=proof(request);
        Callable<ResponseEntity<?>> action=()->response(service.read(actor,session,proof,input));
        var task=new WebAsyncTask<ResponseEntity<?>>(ObservationIntakeBodyFilter.remainingMillis(request),work.executor(),action);
        task.onTimeout(this::unavailable);task.onError(this::unavailable);return task;
    }

    private ResponseEntity<?> unavailable() {
        return ResponseEntity.status(503).header("Cache-Control","private, no-store")
                .body(StudentCaptureSettingsWire.result(ObservationValues.map("status","retryable_error","reason","dependency_failure")));
    }
    private ResponseEntity<?> response(Map<String,Object> supplied) {
        final Map<String,Object> result;
        try {result=StudentCaptureSettingsWire.result(supplied);}
        catch(ObservationFailure invalidServerResult) {throw new IllegalStateException("dependency_failure");}
        int status=switch((String)result.get("status")) {
            case "ready"->200;case "unavailable","retryable_error"->503;
            case "rejected"->"invalid_payload".equals(result.get("reason"))?400:403;
            default->throw new IllegalStateException("dependency_failure");
        };
        return ResponseEntity.status(status).header("Cache-Control","private, no-store").body(result);
    }
    private String proof(HttpServletRequest request) {
        String value=null;int count=0;
        if(request.getCookies()!=null)for(var cookie:request.getCookies())if(cookie.getName().equals(devices.cookieName())){count++;value=cookie.getValue();}
        if(count>1)throw new DeviceFailure(403,"device_denied");return value;
    }
}
