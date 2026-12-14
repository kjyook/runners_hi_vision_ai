package com.runnershigh.service.observations;

import com.runnershigh.service.shared.StudyAdmissionMetrics;
import com.runnershigh.service.shared.StudyAdmissionMetrics.Reason;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.devices.DevicePolicy;
import com.runnershigh.service.intervals.StudyIntervalSyncWire;
import com.runnershigh.service.intervals.StudyIntervalWire;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.WebAsyncTask;

@RestController
@RequestMapping("/api/study-intervals")
@ConditionalOnProperty(prefix="rhv.study-intervals",name="enabled",havingValue="true")
public final class StudyIntervalController {
    private static final String RECEIPTS = "/api/study-intervals/deliveries/";
    private final StudyIntervalService service;private final DevicePolicy devices;private final StudyIntervalWorkBudget work;
    private final ObjectProvider<StudyIntervalQueue> intervalQueue;
    public StudyIntervalController(StudyIntervalService service,DevicePolicy devices,StudyIntervalWorkBudget work,
            ObjectProvider<StudyIntervalQueue> intervalQueue){
        this.service=service;this.devices=devices;this.work=work;this.intervalQueue=intervalQueue;
    }
    @PostMapping public WebAsyncTask<ResponseEntity<?>> receive(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){
        var body=StudyIntervalWire.batch(StudyIntervalBodyFilter.body(request));var session=request.getSession(false);var proof=proof(request);
        return task(request,work.submissionExecutor(),()->{
            var queue = intervalQueue.getIfAvailable();
            if (queue == null) return response(StudyIntervalWire.result(service.receive(actor,session,proof,body)),false);
            var submission = StudyIntervalSyncWire.submission(ObservationValues.map("schemaVersion",1,"batch",body,"recentState",null));
            var result = queue.submit(actor,session,proof,submission);
            if ("queued".equals(result.get("status"))) return queued(result, submission);
            return response(ObservationValues.object(result.get("batch")),false);
        });
    }
    @PostMapping("/sync") public WebAsyncTask<ResponseEntity<?>> sync(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){
        var body=StudyIntervalSyncWire.submission(StudyIntervalBodyFilter.body(request));var session=request.getSession(false);var proof=proof(request);
        return task(request,work.submissionExecutor(),()->{
            var queue = intervalQueue.getIfAvailable();
            if (queue == null) return response(StudyIntervalSyncWire.result(service.sync(actor,session,proof,body)),true);
            var result = queue.submit(actor,session,proof,body);
            return "queued".equals(result.get("status")) ? queued(result, body) : response(result,true);
        });
    }
    @GetMapping("/deliveries/{id}")
    public WebAsyncTask<ResponseEntity<?>> receipt(@AuthenticationPrincipal AccountPrincipal actor,
            HttpServletRequest request, @PathVariable("id") String id) {
        var session = request.getSession(false);
        var deviceProof = proof(request);
        boolean invalid = !ObservationValues.hash(id) || request.getQueryString() != null;
        var timeout = work.requestTimeout();
        return task(request, System.nanoTime() + timeout.toNanos(), timeout.toMillis(), work.receiptExecutor(), () -> {
            if (invalid) return StudyIntervalErrors.error(400, "invalid_payload");
            var queue = intervalQueue.getIfAvailable();
            if (queue == null) return StudyIntervalErrors.error(404, "not_found");
            var result = queue.receipt(actor, session, deviceProof, id);
            if (result == null) return StudyIntervalErrors.error(404, "not_found");
            if ("pending".equals(result.get("status")))
                return ResponseEntity.accepted().header("Retry-After", "5").header("Cache-Control", "private, no-store")
                        .header("X-Content-Type-Options", "nosniff").body(result);
            return json(200, result);
        });
    }

    @PostMapping("/prepare") public WebAsyncTask<ResponseEntity<?>> prepare(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){
        var body=StudyIntervalSyncWire.prepareRequest(StudyIntervalBodyFilter.body(request));var session=request.getSession(false);var proof=proof(request);
        return task(request,work.executor(),()->{
            var result=StudyIntervalSyncWire.prepareResult(service.prepare(actor,session,proof,body));
            int status=switch((String)result.get("status")){case "ready"->200;case "rejected"->403;default->503;};return json(status,result);
        });
    }
    private WebAsyncTask<ResponseEntity<?>> task(HttpServletRequest request, AsyncTaskExecutor executor,
            Supplier<ResponseEntity<?>> action) {
        return task(request, StudyIntervalBodyFilter.deadline(request), StudyIntervalBodyFilter.remainingMillis(request), executor, action);
    }
    private WebAsyncTask<ResponseEntity<?>> task(HttpServletRequest request, long deadline, long timeoutMillis, AsyncTaskExecutor executor,
            Supplier<ResponseEntity<?>> action) {
        var task=new WebAsyncTask<ResponseEntity<?>>(timeoutMillis,executor,()->{
            if(deadline-System.nanoTime()<=0)return deadlineExceeded(request);
            var result=action.get();return deadline-System.nanoTime()<=0?deadlineExceeded(request):result;
        });task.onTimeout(() -> deadlineExceeded(request));task.onError(this::unavailable);return task;
    }
    private ResponseEntity<?> deadlineExceeded(HttpServletRequest request) {
        StudyAdmissionMetrics.mark(request, Reason.deadline_exceeded);
        return unavailable();
    }
    private ResponseEntity<?> unavailable(){return StudyIntervalErrors.error(503,"temporarily_unavailable");}
    static ResponseEntity<?> response(Map<String,Object> result,boolean sync){
        var base=sync?ObservationValues.object(result.get("batch")):result;
        int status=switch((String)base.get("status")){case "accepted"->201;case "duplicate"->200;case "conflict"->409;case "rejected"->"invalid_payload".equals(base.get("reason"))?400:403;default->503;};
        return json(status,result);
    }
    private static ResponseEntity<?> queued(Map<String,Object> result, Map<String,Object> submission) {
        return ResponseEntity.accepted().header("Location", RECEIPTS + StudyIntervalQueue.deliveryId(submission))
                .header("Retry-After", "5").header("Cache-Control", "private, no-store")
                .header("X-Content-Type-Options", "nosniff").body(StudyIntervalSyncWire.queued(result));
    }
    private static ResponseEntity<?> json(int status,Object result){return ResponseEntity.status(status).header("Cache-Control","private, no-store").header("X-Content-Type-Options","nosniff").body(result);}
    private String proof(HttpServletRequest request){String value=null;int count=0;if(request.getCookies()!=null)for(var cookie:request.getCookies())if(cookie.getName().equals(devices.cookieName())){value=cookie.getValue();count++;}if(count>1)throw new DeviceFailure(403,"device_denied");return value;}
}
