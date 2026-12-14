package com.runnershigh.service.observations;

import com.runnershigh.service.shared.StudyAdmissionMetrics;

import com.runnershigh.service.devices.DeviceFailure;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.*;

/** Pre-domain errors have no request ID and disclose no exception or credential details. */
@RestControllerAdvice(assignableTypes=StudyIntervalController.class)
@ConditionalOnProperty(prefix="rhv.study-intervals",name="enabled",havingValue="true")
public final class StudyIntervalErrors {
    @ExceptionHandler(ObservationFailure.class) public ResponseEntity<?> invalid(ObservationFailure failure) {return error(400,"invalid_payload");}
    @ExceptionHandler(DeviceFailure.class) public ResponseEntity<?> device(DeviceFailure failure) {return error(failure.status()==403?403:503,failure.status()==403?"device_denied":"temporarily_unavailable");}
    @ExceptionHandler(AuthenticationException.class) public ResponseEntity<?> authentication(AuthenticationException failure) {return error(401,"unauthenticated");}
    @ExceptionHandler(AccessDeniedException.class) public ResponseEntity<?> access(AccessDeniedException failure) {return error(403,"forbidden");}
    @ExceptionHandler(DataAccessException.class) public ResponseEntity<?> storage(DataAccessException failure) { StudyAdmissionMetrics.markFailure(failure);return error(503,"temporarily_unavailable");}
    @ExceptionHandler(Exception.class) public ResponseEntity<?> unexpected(Exception failure) { StudyAdmissionMetrics.markFailure(failure);return error(503,"temporarily_unavailable");}
    static ResponseEntity<?> error(int status,String code) {
        return ResponseEntity.status(status).header("Cache-Control","private, no-store").header("X-Content-Type-Options","nosniff").body(Map.of("code",code));
    }
}
