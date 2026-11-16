package com.runnershigh.service.reports;

import com.runnershigh.service.auth.AccountPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

import static com.runnershigh.service.observations.ObservationValues.map;

@RestController
@RequestMapping("/api/reports/{facilityId}/{serviceDate}")
public final class ReportReadController {
    private final SessionReportReadService reports;

    public ReportReadController(SessionReportReadService reports) {
        this.reports = reports;
    }

    @GetMapping
    public ResponseEntity<?> read(@AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest request,
            @PathVariable("facilityId") String facilityId, @PathVariable("serviceDate") String serviceDate,
            @RequestParam MultiValueMap<String,String> params) {
        if (!Set.of("studentId", "facilityRevision").containsAll(params.keySet())
                || params.values().stream().anyMatch(values -> values.size() != 1)) {
            return invalid();
        }
        String rawRevision = params.getFirst("facilityRevision");
        Long revision = revision(rawRevision);
        if (rawRevision != null && revision == null) return invalid();
        return response(reports.read(actor, request.getSession(false), map("facilityId", facilityId,
                "serviceDate", serviceDate, "studentId", params.getFirst("studentId"), "revision", revision)));
    }

    @GetMapping("/students/{studentId}/{reportId}/revisions/{reportRevision}")
    public ResponseEntity<?> readStudentRevision(@AuthenticationPrincipal AccountPrincipal actor,
            HttpServletRequest request, @PathVariable("facilityId") String facilityId, @PathVariable("serviceDate") String serviceDate,
            @PathVariable("studentId") String studentId, @PathVariable("reportId") String reportId, @PathVariable("reportRevision") String reportRevision,
            @RequestParam MultiValueMap<String,String> params) {
        if (!params.isEmpty()) return invalid();
        return response(reports.readStudentRevision(actor, request.getSession(false), facilityId, serviceDate,
                studentId, reportId, revision(reportRevision)));
    }

    private static Long revision(String value) {
        return value != null && value.matches("[1-9][0-9]{0,15}") ? Long.valueOf(value) : null;
    }

    private static ResponseEntity<?> invalid() {
        return response(map("status", "invalid_request"));
    }

    private static ResponseEntity<?> response(Map<String,Object> result) {
        int status = switch ((String) result.get("status")) {
            case "available", "roster_unavailable" -> 200;
            case "invalid_request" -> 400;
            case "forbidden" -> "unauthenticated".equals(result.get("reason")) ? 401 : 403;
            case "not_found" -> 404;
            default -> 503;
        };
        return ResponseEntity.status(status).header("Cache-Control", "private, no-store").body(result);
    }
}
