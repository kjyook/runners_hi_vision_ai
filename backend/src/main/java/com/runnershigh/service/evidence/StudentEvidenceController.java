package com.runnershigh.service.evidence;

import com.runnershigh.service.observations.ObservationFailure;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import static com.runnershigh.service.observations.ObservationValues.*;

@RestController
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix="rhv.evidence", name="enabled", havingValue="true")
public final class StudentEvidenceController {
    private final SessionEvidenceService service;
    private final SessionEvidenceUploadAdmission admission;
    private final EvidenceUploadBodyFilter uploadBoundary;
    private final EvidenceBlobStore blobs;
    private final Supplier<String> ids=()->UUID.randomUUID().toString();

    public StudentEvidenceController(SessionEvidenceService service, SessionEvidenceUploadAdmission admission,
            EvidenceUploadBodyFilter uploadBoundary, EvidenceBlobStore blobs) {
        this.service=service;
        this.admission=admission;
        this.uploadBoundary=uploadBoundary;
        this.blobs=blobs;
    }

    @PostMapping(EvidenceMetadataBodyFilter.LOCAL)
    public ResponseEntity<?> register(HttpServletRequest request) {
        return metadata(request, body->{
            var ref=EvidenceWire.local(body);
            return service.registerLocal(SessionEvidenceUploadAdmission.actor(),request.getSession(false),
                    admission.proof(request),ref,admission.policy(request,ref),blobs,ids);
        });
    }

    @PostMapping(EvidenceMetadataBodyFilter.REQUESTS)
    public ResponseEntity<?> poll(HttpServletRequest request) {
        return metadata(request, body->{
            var scope=scope(body);
            return service.poll(SessionEvidenceUploadAdmission.actor(),request.getSession(false),
                    admission.proof(request),scope,admission.policy(request,scope),blobs,ids);
        });
    }

    @PostMapping(EvidenceMetadataBodyFilter.RECEIPT)
    public ResponseEntity<?> receipt(HttpServletRequest request) {
        return metadata(request, body->{
            if(!keys(body,"facilityId","studentId","deviceId","requestId")||!id(body.get("requestId")))
                throw new EvidenceUploadBodyFilter.AdmissionFailure(400);
            var scope=scope(pick(body,"facilityId","studentId","deviceId"));
            return service.receipt(SessionEvidenceUploadAdmission.actor(),request.getSession(false),
                    admission.proof(request),scope,(String)body.get("requestId"),admission.policy(request,scope),blobs,ids);
        });
    }

    @PostMapping(EvidenceUploadBodyFilter.ROUTE)
    public ResponseEntity<?> upload(HttpServletRequest request) {
        try {
            uploadBoundary.remainingMillis(request);
            var result=admission.upload(request,blobs,ids);
            uploadBoundary.remainingMillis(request);
            return result(result);
        } catch(EvidenceUploadBodyFilter.AdmissionFailure failure) {
            return error(failure.status());
        } catch(IllegalStateException unavailable) {
            return error(503);
        }
    }

    private ResponseEntity<?> metadata(HttpServletRequest request,
            java.util.function.Function<Map<String,Object>,Map<String,Object>> operation) {
        try {
            SessionEvidenceUploadAdmission.actor();
            if(request.getSession(false)==null)return error(401);
            admission.proof(request);
            return result(operation.apply(EvidenceMetadataBodyFilter.body(request)));
        } catch(ObservationFailure invalid) {
            return error(400);
        } catch(EvidenceUploadBodyFilter.AdmissionFailure failure) {
            return error(failure.status());
        }
    }

    private static Map<String,Object> scope(Map<String,Object> value) {
        if(!keys(value,"facilityId","studentId","deviceId")||!value.values().stream().allMatch(com.runnershigh.service.observations.ObservationValues::id))
            throw new EvidenceUploadBodyFilter.AdmissionFailure(400);
        return value;
    }

    private static ResponseEntity<?> result(Map<String,Object> value) {
        int status=switch((String)value.get("status")){
            case "ok" -> 200;
            case "conflict" -> 409;
            case "retryable_error" -> 503;
            case "rejected" -> switch((String)value.get("reason")){
                case "unauthenticated" -> 401;
                case "invalid_payload","invalid_image","invalid_local_reference","invalid_scope","local_policy_mismatch" -> 400;
                default -> 403;
            };
            case "unavailable" -> switch((String)value.get("reason")){
                case "receipt_pending" -> 409;
                case "request_expired","local_source_unavailable","asset_unavailable" -> 410;
                case "request_unavailable" -> 404;
                default -> 503;
            };
            default -> 503;
        };
        return response(status,value);
    }

    static ResponseEntity<?> error(int status) {
        String reason=switch(status){
            case 401 -> "unauthenticated";
            case 403 -> "device_not_authorized";
            case 503 -> "dependency_failure";
            default -> "invalid_payload";
        };
        return response(status,map("status",status==503?"retryable_error":"rejected","reason",reason));
    }

    private static ResponseEntity<?> response(int status,Map<String,Object> body) {
        return ResponseEntity.status(status).header("Cache-Control","private, no-store")
                .header("X-Content-Type-Options","nosniff").body(body);
    }
}
