package com.runnershigh.service.observations;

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
@RequestMapping("/api/observations/clock")
public final class CaptureClockController {
    private final CaptureClockService service;
    private final DevicePolicy devices;
    private final CaptureClockWorkBudget work;
    public CaptureClockController(CaptureClockService service,DevicePolicy devices,CaptureClockWorkBudget work) {
        this.service=service;this.devices=devices;this.work=work;
    }
    @PostMapping("/probe") public WebAsyncTask<ResponseEntity<?>> probe(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request) {
        Object input=CaptureClockBodyFilter.body(request);var session=request.getSession(false);String proof=proof(request);
        return task(request,()->response(service.probe(actor,session,proof,input),false));
    }
    @PostMapping("/commit") public WebAsyncTask<ResponseEntity<?>> commit(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request) {
        Object input=CaptureClockBodyFilter.body(request);var session=request.getSession(false);String proof=proof(request);
        return task(request,()->response(service.commit(actor,session,proof,input),true));
    }
    private WebAsyncTask<ResponseEntity<?>> task(HttpServletRequest request,Callable<ResponseEntity<?>> action) {
        var task=new WebAsyncTask<ResponseEntity<?>>(CaptureClockBodyFilter.remainingMillis(request),work.executor(),action);
        // A timeout does not prove rollback. A matching nonce can commit a terminal 400/409 receipt too.
        task.onTimeout(this::unavailable);task.onError(this::unavailable);return task;
    }
    private ResponseEntity<?> unavailable() {
        return ResponseEntity.status(503).header("Cache-Control","private, no-store").body(CaptureClockErrors.failure("dependency_failure"));
    }
    private ResponseEntity<?> response(Map<String,Object> supplied,boolean commit) {
        final Map<String,Object> result;
        try {result=commit?ObservationCaptureClockWire.commitResult(supplied):ObservationCaptureClockWire.probeResult(supplied);}
        catch(ObservationFailure invalidServerResult){throw new IllegalStateException("dependency_failure");}
        int status=switch((String)result.get("status")) {
            case "issued","recorded","duplicate"->200;case "conflict"->409;case "retryable_error"->503;
            case "rejected"->switch((String)result.get("reason")){case "invalid_payload","invalid_measurement"->400;default->403;};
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
