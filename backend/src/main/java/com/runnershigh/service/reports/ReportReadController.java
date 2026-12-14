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
    private static final String REPORT_VIEW_HEADER = "X-RHV-Report-View";
    private static final String DAY_TIMELINE_VIEW = "day-timeline-v1";
    private static final String REPORT_OBSERVATIONS_HEADER = "X-RHV-Report-Observations";
    private final SessionReportReadService reports;
    private final SessionBoundedReportReadService bounded;
    public ReportReadController(SessionReportReadService reports){this(reports,null);}
    @org.springframework.beans.factory.annotation.Autowired
    public ReportReadController(SessionReportReadService reports,SessionBoundedReportReadService bounded){this.reports=reports;this.bounded=bounded;}

    @GetMapping("/index")
    public ResponseEntity<?> index(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request,
            @PathVariable("facilityId")String facility,@PathVariable("serviceDate")String date,
            @RequestParam MultiValueMap<String,String> params){
        if(bounded==null||!Set.of("facilityRevision","afterStudentId","limit").containsAll(params.keySet())||params.values().stream().anyMatch(v->v.size()!=1))return invalid();
        String raw=params.getFirst("facilityRevision"),rawLimit=params.getFirst("limit");Long rev=revision(raw);
        if(raw!=null&&rev==null||rawLimit!=null&&!rawLimit.matches("[1-9][0-9]{0,2}"))return invalid();
        int limit=rawLimit==null?50:Integer.parseInt(rawLimit);
        return response(bounded.index(actor,request.getSession(false),facility,date,rev,params.getFirst("afterStudentId"),limit));
    }

    @GetMapping("/end-reports")
    public ResponseEntity<?> ended(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request,
            @PathVariable("facilityId")String facility,@PathVariable("serviceDate")String date,
            @RequestParam MultiValueMap<String,String> params) {
        if (bounded == null || !Set.of("afterStudentId").containsAll(params.keySet())
                || params.values().stream().anyMatch(v -> v.size() != 1)) return invalid();
        return response(bounded.ended(actor,request.getSession(false),facility,date,params.getFirst("afterStudentId")));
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
        if (bounded != null) {
            boolean dayTimeline = DAY_TIMELINE_VIEW.equals(request.getHeader(REPORT_VIEW_HEADER));
            boolean showObservations = "1".equals(request.getHeader(REPORT_OBSERVATIONS_HEADER));
            var value = bounded.detail(actor, request.getSession(false), facilityId, serviceDate, studentId,
                    reportId, revision(reportRevision), dayTimeline, showObservations);
            if (!"legacy".equals(value.get("status"))) return response(value, REPORT_VIEW_HEADER, REPORT_OBSERVATIONS_HEADER);
        }
        return response(reports.readStudentRevision(actor, request.getSession(false), facilityId, serviceDate,
                studentId, reportId, revision(reportRevision)), REPORT_VIEW_HEADER);
    }

    private static Long revision(String value) {
        return value != null && value.matches("[1-9][0-9]{0,15}") ? Long.valueOf(value) : null;
    }

    private static ResponseEntity<?> invalid() {
        return response(map("status", "invalid_request"));
    }

    private static ResponseEntity<?> response(Map<String,Object> result, String... varies) {
        int status = switch ((String) result.get("status")) {
            case "available", "roster_unavailable", "legacy" -> 200;
            case "invalid_request" -> 400;
            case "forbidden" -> "unauthenticated".equals(result.get("reason")) ? 401 : 403;
            case "not_found" -> 404;
            default -> 503;
        };
        var body=new java.util.LinkedHashMap<>(result);Object version=body.remove("_directoryVersion");
        var response=ResponseEntity.status(status).header("Cache-Control","private, no-store");
        if (varies.length > 0) response.varyBy(varies);
        if(version instanceof String v&&v.matches("directory-v[1-9][0-9]*"))response.header("X-RHV-Directory-Version",v);
        return response.body(body);
    }
}
