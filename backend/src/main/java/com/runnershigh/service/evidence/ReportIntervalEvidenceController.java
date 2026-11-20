package com.runnershigh.service.evidence;

import com.runnershigh.service.auth.AccountPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import static com.runnershigh.service.observations.ObservationValues.*;

@RestController
@RequestMapping(ReportIntervalEvidenceController.ROOT)
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix="rhv.interval-evidence",name="enabled",havingValue="true")
public final class ReportIntervalEvidenceController {
    static final String ROOT="/api/reports/{facilityId}/{serviceDate}/students/{studentId}/{reportId}/revisions/{revision}/evidence";
    private final ReportIntervalEvidenceReadService service;
    public ReportIntervalEvidenceController(ReportIntervalEvidenceReadService service){this.service=service;}
    @GetMapping public ResponseEntity<?> list(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request,
            @PathVariable String facilityId,@PathVariable String serviceDate,@PathVariable String studentId,@PathVariable String reportId,@PathVariable String revision){
        query(request,Set.of("facilityRevision"));var slot=TeacherIntervalEvidenceController.slot(request);
        var target=target(request,facilityId,serviceDate,studentId,reportId,revision);var value=service.list(actor,request.getSession(false),target,slot);slot.check();
        return response(200).header(TeacherIntervalEvidenceReadService.PROOF_HEADER,(String)value.get("directoryVersion")).contentType(MediaType.APPLICATION_JSON).body(value);
    }
    // The required discriminator preserves old raw /evidence/{evidenceId}/{hash} URLs with evidenceId="assets".
    @GetMapping(path="/assets/{assetId}",params="facilityRevision") public ResponseEntity<?> image(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request,
            @PathVariable String facilityId,@PathVariable String serviceDate,@PathVariable String studentId,@PathVariable String reportId,@PathVariable String revision,@PathVariable String assetId){
        query(request,Set.of("facilityRevision","evidenceId","contentHash"));var slot=TeacherIntervalEvidenceController.slot(request);
        var target=target(request,facilityId,serviceDate,studentId,reportId,revision);var result=service.read(actor,request.getSession(false),target,assetId,request.getParameter("evidenceId"),request.getParameter("contentHash"),slot);slot.check();
        var photo=(EvidenceAcquisitionKernel.ReadValue)result.get("value");
        return response(200).header(TeacherIntervalEvidenceReadService.PROOF_HEADER,(String)result.get("directoryVersion")).contentType(MediaType.parseMediaType(photo.mimeType())).contentLength(photo.byteSize()).body(photo.body());
    }
    private static Map<String,Object> target(HttpServletRequest request,String facility,String date,String student,String report,String revision){return ReportIntervalEvidenceReadService.target(map("facilityId",facility,"serviceDate",date,"facilityRevision",positive(request.getParameter("facilityRevision")),"studentId",student,"reportId",report,"revision",positive(revision)));}
    private static long positive(String value){if(value==null||!value.matches("[1-9][0-9]{0,15}"))throw new TeacherIntervalEvidenceReadService.Failure(400,"invalid_request");long result=Long.parseLong(value);if(result>MAX)throw new TeacherIntervalEvidenceReadService.Failure(400,"invalid_request");return result;}
    private static void query(HttpServletRequest request,Set<String> fields){
        var site=request.getHeaders("Sec-Fetch-Site");var sites=site==null?List.<String>of():Collections.list(site);if(sites.size()>1)throw new TeacherIntervalEvidenceReadService.Failure(400,"invalid_request");
        if(!sites.isEmpty()&&!Set.of("same-origin","none").contains(sites.getFirst()))throw new TeacherIntervalEvidenceReadService.Failure(403,"forbidden");
        String raw=request.getQueryString();if(raw==null||raw.length()>1024||!request.getParameterMap().keySet().equals(fields)||fields.stream().anyMatch(f->request.getParameterValues(f).length!=1))throw new TeacherIntervalEvidenceReadService.Failure(400,"invalid_request");
    }
    @ExceptionHandler(TeacherIntervalEvidenceReadService.Failure.class) ResponseEntity<?> failure(TeacherIntervalEvidenceReadService.Failure failure){return error(failure.status,failure.code);}
    @ExceptionHandler(AuthenticationException.class) ResponseEntity<?> unauthenticated(){return error(401,"unauthenticated");}
    @ExceptionHandler(AccessDeniedException.class) ResponseEntity<?> forbidden(){return error(403,"forbidden");}
    @ExceptionHandler(Exception.class) ResponseEntity<?> unavailable(){return error(503,"dependency_failure");}
    private static ResponseEntity<?> error(int status,String code){return response(status).contentType(MediaType.APPLICATION_JSON).body(map("code",code));}
    private static ResponseEntity.BodyBuilder response(int status){return ResponseEntity.status(status).header("Cache-Control","private, no-store").header("X-Content-Type-Options","nosniff").header("Cross-Origin-Resource-Policy","same-origin");}
}
