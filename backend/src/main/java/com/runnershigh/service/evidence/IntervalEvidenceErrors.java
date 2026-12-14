package com.runnershigh.service.evidence;

import com.runnershigh.service.observations.ObservationFailure;
import com.runnershigh.service.devices.DeviceFailure;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.*;
import static com.runnershigh.service.observations.ObservationValues.map;

@RestControllerAdvice(assignableTypes=IntervalEvidenceController.class)
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix="rhv.interval-evidence",name="enabled",havingValue="true")
public final class IntervalEvidenceErrors {
    @ExceptionHandler(ObservationFailure.class) public ResponseEntity<?> invalid(){return error(400,"invalid_payload");}
    @ExceptionHandler(AuthenticationException.class) public ResponseEntity<?> auth(){return error(401,"unauthorized");}
    @ExceptionHandler(AccessDeniedException.class) public ResponseEntity<?> denied(){return error(403,"unauthorized");}
    @ExceptionHandler(DeviceFailure.class) public ResponseEntity<?> device(DeviceFailure failure){return failure.status()==403?error(403,"unauthorized"):error(503,"dependency_failure");}
    @ExceptionHandler(IntervalEvidenceUploadBodyFilter.AdmissionFailure.class) public ResponseEntity<?> admission(IntervalEvidenceUploadBodyFilter.AdmissionFailure denied){return error(denied.status(),denied.status()==401||denied.status()==403?"unauthorized":"invalid_payload");}
    @ExceptionHandler(Exception.class) public ResponseEntity<?> unavailable(){return error(503,"dependency_failure");}
    private ResponseEntity<?> error(int status,String reason){return ResponseEntity.status(status).header("Cache-Control","private, no-store").header("X-Content-Type-Options","nosniff").body(map("status",status==503?"retryable_error":"rejected","reason",reason));}
}
