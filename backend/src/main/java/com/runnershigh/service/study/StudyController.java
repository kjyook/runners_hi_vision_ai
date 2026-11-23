package com.runnershigh.service.study;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DevicePolicy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.WebAsyncTask;

@RestController
@RequestMapping("/api/study/session")
public final class StudyController {
    private final StudyService service;
    private final DevicePolicy devices;
    private final StudyWorkBudget work;
    public StudyController(StudyService service,DevicePolicy devices,StudyWorkBudget work) { this.service=service;this.devices=devices;this.work=work; }
    @PostMapping("/read") public WebAsyncTask<ResponseEntity<?>> read(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request) {
        Object input=StudyBodyFilter.body(request);var session=request.getSession(false);String proof=proof(request);
        return task(request,()->response(service.read(actor,session,proof,input)));
    }
    @PostMapping("/commands") public WebAsyncTask<ResponseEntity<?>> command(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request) {
        Object input=StudyBodyFilter.body(request);var session=request.getSession(false);String proof=proof(request);
        return task(request,()->response(service.command(actor,session,proof,input)));
    }
    private WebAsyncTask<ResponseEntity<?>> task(HttpServletRequest request,java.util.concurrent.Callable<ResponseEntity<?>> action) {
        var task=new WebAsyncTask<ResponseEntity<?>>(StudyBodyFilter.remainingMillis(request),work.executor(),action);
        task.onTimeout(this::unavailable);task.onError(this::unavailable);return task;
    }
    private ResponseEntity<?> unavailable() { return ResponseEntity.status(503).header("Cache-Control","private, no-store").body(StudyWire.failure("dependency_failure")); }
    private ResponseEntity<?> response(java.util.Map<String,Object> result) { return ResponseEntity.status("conflict".equals(result.get("status"))?409:200).header("Cache-Control","private, no-store").body(result); }
    private String proof(HttpServletRequest request) {
        String proof=null;int count=0;
        if(request.getCookies()!=null)for(var cookie:request.getCookies())if(cookie.getName().equals(devices.cookieName())){count++;proof=cookie.getValue();}
        if(count>1)throw new StudyFailure(403,"device_denied");return proof;
    }
}
