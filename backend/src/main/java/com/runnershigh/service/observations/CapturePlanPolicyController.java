package com.runnershigh.service.observations;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.devices.DevicePolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.WebAsyncTask;

@RestController
@RequestMapping("/api/observations/capture-plan-policies")
@ConditionalOnProperty(prefix="rhv.capture-plan-policies",name="enabled",havingValue="true")
public final class CapturePlanPolicyController {
    private final CapturePlanPolicyService service;
    private final DevicePolicy devices;
    private final CapturePlanPolicyWorkBudget work;
    public CapturePlanPolicyController(CapturePlanPolicyService service,DevicePolicy devices,CapturePlanPolicyWorkBudget work) {
        this.service=service;this.devices=devices;this.work=work;
    }
    @PostMapping public WebAsyncTask<ResponseEntity<?>> prepare(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request) {
        var query=CapturePlanPolicyWire.request(CapturePlanPolicyBodyFilter.body(request));
        var session=request.getSession(false);String proof=proof(request);
        // Capture the authenticated principal and actual current session, never client identity assertions.
        long deadline=CapturePlanPolicyBodyFilter.deadline(request);
        var task=new WebAsyncTask<ResponseEntity<?>>(CapturePlanPolicyBodyFilter.remainingMillis(request),work.executor(),()->{
            if(deadline-System.nanoTime()<=0)return unavailable();
            var result=service.prepare(actor,session,proof,query);
            return deadline-System.nanoTime()<=0?unavailable():response(query,result);
        });
        // Timeout is an unknown acknowledgement, not evidence of rollback. Keep the original request ID/body.
        task.onTimeout(this::unavailable);task.onError(this::unavailable);return task;
    }
    private ResponseEntity<?> unavailable() {return CapturePlanPolicyErrors.error(503,"temporarily_unavailable");}
    static ResponseEntity<?> response(Map<String,Object> query,Map<String,Object> supplied) {
        final Map<String,Object> result;
        try {
            result=CapturePlanPolicyWire.result(supplied);
            if(!Objects.equals(query.get("requestId"),result.get("requestId")))throw new IllegalStateException();
            if("ready".equals(result.get("status"))) {
                var policy=ObservationValues.object(result.get("policy"));
                for(String key:new String[]{"facilityId","studentId","deviceId","captureStreamId"})
                    if(!Objects.equals(query.get(key),policy.get(key)))throw new IllegalStateException();
            }
        } catch(RuntimeException invalidServerResult) {throw new IllegalStateException("temporarily_unavailable");}
        int status=switch((String)result.get("status")) {
            case "ready"->200;case "unavailable","retryable_error"->503;case "conflict"->409;case "rejected"->403;
            default->throw new IllegalStateException("temporarily_unavailable");
        };
        return ResponseEntity.status(status).header("Cache-Control","private, no-store").header("X-Content-Type-Options","nosniff").body(result);
    }
    private String proof(HttpServletRequest request) {
        String value=null;int count=0;
        if(request.getCookies()!=null)for(var cookie:request.getCookies())if(cookie.getName().equals(devices.cookieName())){count++;value=cookie.getValue();}
        if(count>1)throw new DeviceFailure(403,"device_denied");return value;
    }
}
