package com.runnershigh.service.observations;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.devices.DevicePolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.WebAsyncTask;

@RestController
@RequestMapping("/api/observations/capture-streams")
public final class CaptureStreamController {
    private final CaptureStreamService service;
    private final DevicePolicy devices;
    private final CaptureStreamWorkBudget work;
    public CaptureStreamController(CaptureStreamService service,DevicePolicy devices,CaptureStreamWorkBudget work) {
        this.service=service;this.devices=devices;this.work=work;
    }
    @PostMapping public WebAsyncTask<ResponseEntity<?>> issue(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request) {
        Object input=CaptureStreamBodyFilter.body(request);var session=request.getSession(false);String proof=proof(request);
        var task=new WebAsyncTask<ResponseEntity<?>>(CaptureStreamBodyFilter.remainingMillis(request),work.executor(),
                ()->response(service.issue(actor,session,proof,input)));
        // A timed-out response is not evidence of rollback; retry the exact original request ID/body.
        task.onTimeout(this::unavailable);task.onError(this::unavailable);return task;
    }
    private ResponseEntity<?> unavailable() {
        return ResponseEntity.status(503).header("Cache-Control","private, no-store").body(CaptureStreamErrors.failure("dependency_failure"));
    }
    private ResponseEntity<?> response(Map<String,Object> supplied) {
        final Map<String,Object> result;
        try {result=ObservationCaptureStreamWire.result(supplied);}
        catch(ObservationFailure invalidServerResult){throw new IllegalStateException("dependency_failure");}
        int status=switch((String)result.get("status")) {
            case "issued","duplicate"->200;case "conflict"->409;case "retryable_error"->503;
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
