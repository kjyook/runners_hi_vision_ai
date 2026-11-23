package com.runnershigh.service.evidence;

import com.runnershigh.service.auth.AccountPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import static com.runnershigh.service.observations.ObservationValues.map;

@RestController
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix="rhv.evidence",name="enabled",havingValue="true")
public final class TeacherEvidenceReadController {
    private final TeacherEvidenceReadService service;

    TeacherEvidenceReadController(TeacherEvidenceReadService service){
        this.service=service;
    }

    @GetMapping("/api/reports/{facilityId}/{serviceDate}/students/{studentId}/{reportId}/revisions/{reportRevision}/evidence/{evidenceId}/{contentHash}")
    public ResponseEntity<?> read(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request,
            @PathVariable("facilityId") String facilityId,@PathVariable("serviceDate") String serviceDate,
            @PathVariable("studentId") String studentId,@PathVariable("reportId") String reportId,
            @PathVariable("reportRevision") String reportRevision,@PathVariable("evidenceId") String evidenceId,
            @PathVariable("contentHash") String contentHash){
        if(request.getQueryString()!=null)return error("invalid_request");
        var site=request.getHeader("Sec-Fetch-Site");
        if(site!=null&&!Set.of("same-origin","none").contains(site))return error("forbidden");
        Long revision=reportRevision.matches("[1-9][0-9]{0,15}")?Long.valueOf(reportRevision):null;
        var result=service.read(actor,request.getSession(false),facilityId,serviceDate,studentId,reportId,revision,evidenceId,contentHash);
        if(result.get("value") instanceof EvidenceAcquisitionKernel.ReadValue photo){
            var mime=switch(photo.mimeType()){
                case "image/jpeg" -> MediaType.IMAGE_JPEG;
                case "image/png" -> MediaType.IMAGE_PNG;
                case "image/webp" -> MediaType.parseMediaType("image/webp");
                default -> null;
            };
            if(mime==null)return error("dependency_failure");
            return response(200).contentType(mime).contentLength(photo.byteSize()).body(photo.body());
        }
        return error((String)result.get("code"));
    }

    private static ResponseEntity<?> error(String code){
        int status=switch(code){
            case "invalid_request" -> 400;
            case "unauthenticated" -> 401;
            case "forbidden" -> 403;
            case "not_found" -> 404;
            case "asset_unavailable" -> 410;
            default -> 503;
        };
        return response(status).contentType(MediaType.APPLICATION_JSON).body(map("code",code));
    }

    private static ResponseEntity.BodyBuilder response(int status){
        return ResponseEntity.status(status).header("Cache-Control","private, no-store")
                .header("X-Content-Type-Options","nosniff").header("Cross-Origin-Resource-Policy","same-origin");
    }
}
