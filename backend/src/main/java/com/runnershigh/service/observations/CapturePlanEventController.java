package com.runnershigh.service.observations;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.devices.DevicePolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.WebAsyncTask;

@RestController
@ConditionalOnProperty(prefix = "rhv.capture-plan-events", name = "enabled", havingValue = "true")
final class CapturePlanEventController {
    static final String ROUTE = "/api/observations/capture-plan-events";
    private final CapturePlanEventService service;
    private final DevicePolicy devices;
    private final ObservationIntakeWorkBudget work;

    CapturePlanEventController(CapturePlanEventService service, DevicePolicy devices, ObservationIntakeWorkBudget work) {
        this.service = service; this.devices = devices; this.work = work;
    }

    @PostMapping(ROUTE)
    public WebAsyncTask<ResponseEntity<?>> receive(@AuthenticationPrincipal AccountPrincipal principal, HttpServletRequest request) {
        var input = ObservationIntakeBodyFilter.body(request);
        var session = request.getSession(false);
        String proof = proof(request);
        var task = new WebAsyncTask<ResponseEntity<?>>(ObservationIntakeBodyFilter.remainingMillis(request), work.executor(),
                () -> response(service.receive(principal, session, proof, input)));
        task.onTimeout(this::unavailable);
        task.onError(this::unavailable);
        return task;
    }

    private String proof(HttpServletRequest request) {
        String value = null;
        int count = 0;
        if (request.getCookies() != null) for (var cookie : request.getCookies()) if (cookie.getName().equals(devices.cookieName())) {
            count++; value = cookie.getValue();
        }
        if (count > 1) throw new DeviceFailure(403, "device_denied");
        return value;
    }

    private ResponseEntity<?> unavailable() {
        return ResponseEntity.status(503).header("Cache-Control", "private, no-store").body(ObservationIntakeErrors.failure("dependency_failure"));
    }

    private ResponseEntity<?> response(Map<String, Object> supplied) {
        var result = CapturePlanEventWire.result(supplied);
        int status = switch ((String) result.get("status")) {
            case "accepted" -> 201;
            case "duplicate" -> 200;
            case "conflict" -> 409;
            case "retryable_error" -> 503;
            case "rejected" -> "invalid_payload".equals(result.get("reason")) ? 400 : 403;
            default -> throw new IllegalStateException("capture_plan_event_dependency");
        };
        return ResponseEntity.status(status).header("Cache-Control", "private, no-store").body(result);
    }
}
