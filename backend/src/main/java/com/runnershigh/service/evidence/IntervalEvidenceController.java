package com.runnershigh.service.evidence;

import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix="rhv.interval-evidence",name="enabled",havingValue="true")
public final class IntervalEvidenceController {
    private final StudyIntervalEvidenceService service;private final IntervalEvidenceAdmission admission;private final IntervalEvidenceUploadBodyFilter upload;
    public IntervalEvidenceController(StudyIntervalEvidenceService service,IntervalEvidenceAdmission admission,IntervalEvidenceUploadBodyFilter upload){this.service=service;this.admission=admission;this.upload=upload;}
    @PostMapping("/api/interval-evidence/select") public ResponseEntity<?> select(HttpServletRequest request){return metadata(request,"select");}
    @PostMapping("/api/interval-evidence/receipt") public ResponseEntity<?> receipt(HttpServletRequest request){return metadata(request,"receipt");}
    @PostMapping("/api/interval-evidence/release") public ResponseEntity<?> release(HttpServletRequest request){return metadata(request,"release");}
    private ResponseEntity<?> metadata(HttpServletRequest request,String action){
        IntervalEvidenceBodyFilter.remainingMillis(request);var actor=IntervalEvidenceAdmission.actor();var session=request.getSession(false);var proof=admission.proof(request);var body=IntervalEvidenceBodyFilter.body(request);
        var result=switch(action){case "select"->service.select(actor,session,proof,body);case "receipt"->service.receipt(actor,session,proof,body);default->service.release(actor,session,proof,body);};
        IntervalEvidenceBodyFilter.remainingMillis(request);return response(result);
    }
    @PostMapping("/api/interval-evidence/content") public ResponseEntity<?> content(HttpServletRequest request){upload.remainingMillis(request);var result=admission.upload(request);upload.remainingMillis(request);return response(result);}
    private static ResponseEntity<?> response(Map<String,Object> body){int status=switch((String)body.get("status")){case "permitted","stored","released"->200;case "rejected"->Objects.equals(body.get("reason"),"invalid_payload")?400:403;case "unavailable"->409;default->503;};return ResponseEntity.status(status).header("Cache-Control","private, no-store").header("X-Content-Type-Options","nosniff").body(body);}
}
