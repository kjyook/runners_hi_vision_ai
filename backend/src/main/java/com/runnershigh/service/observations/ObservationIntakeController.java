package com.runnershigh.service.observations;

import com.runnershigh.service.shared.LegacyStorageFixtureOnly;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.devices.DevicePolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.concurrent.Callable;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.WebAsyncTask;

@RestController
@LegacyStorageFixtureOnly
@RequestMapping("/api/observations")
public final class ObservationIntakeController {
    private final ObservationIntakeService service;
    private final DevicePolicy devices;
    private final ObservationIntakeWorkBudget work;
    public ObservationIntakeController(ObservationIntakeService service,DevicePolicy devices,ObservationIntakeWorkBudget work) {
        this.service=service;this.devices=devices;this.work=work;
    }
    @PostMapping("/captures") public WebAsyncTask<ResponseEntity<?>> capture(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request) {
        Object input=ObservationIntakeBodyFilter.body(request);var session=request.getSession(false);String proof=proof(request);
        return task(request,()->response(service.capture(actor,session,proof,input),false));
    }
    @PostMapping("/analyses") public WebAsyncTask<ResponseEntity<?>> analysis(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request) {
        Object input=ObservationIntakeBodyFilter.body(request);var session=request.getSession(false);String proof=proof(request);
        return task(request,()->response(service.observation(actor,session,proof,input),true));
    }
    private WebAsyncTask<ResponseEntity<?>> task(HttpServletRequest request,Callable<ResponseEntity<?>> action) {
        var task=new WebAsyncTask<ResponseEntity<?>>(ObservationIntakeBodyFilter.remainingMillis(request),work.executor(),action);
        // Timeout does not prove rollback. Retry the same IDs and original content to resolve its receipt.
        task.onTimeout(this::unavailable);task.onError(this::unavailable);return task;
    }
    private ResponseEntity<?> unavailable() {
        return ResponseEntity.status(503).header("Cache-Control","private, no-store").body(ObservationIntakeErrors.failure("dependency_failure"));
    }
    private ResponseEntity<?> response(Map<String,Object> supplied,boolean analysis) {
        final Map<String,Object> result;
        try {result=analysis?ObservationIntakeWire.observationResult(supplied):ObservationIntakeWire.captureResult(supplied);}
        catch(ObservationFailure invalidServerResult){throw new IllegalStateException("dependency_failure");}
        int status=switch((String)result.get("status")) {
            case "accepted"->201;case "duplicate"->200;case "conflict"->409;case "retryable_error"->503;
            case "rejected"->switch((String)result.get("reason")){case "invalid_payload"->400;default->403;};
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
