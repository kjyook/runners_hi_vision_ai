package com.runnershigh.service.observations;

import com.runnershigh.service.devices.DeviceFailure;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.*;

/** Scoped to this endpoint; future clock endpoints and existing services keep their own boundaries. */
@RestControllerAdvice(assignableTypes=CaptureStreamController.class)
public final class CaptureStreamErrors {
    @ExceptionHandler(ObservationFailure.class) public ResponseEntity<?> invalid(ObservationFailure failure) {return error(400,"invalid_payload");}
    @ExceptionHandler(DeviceFailure.class) public ResponseEntity<?> device(DeviceFailure failure) {return error(failure.status()==403?403:503,failure.status()==403?"device_denied":"dependency_failure");}
    @ExceptionHandler(AuthenticationException.class) public ResponseEntity<?> authentication(AuthenticationException failure) {
        return ResponseEntity.status(401).header("Cache-Control","private, no-store").body(Map.of("code","unauthenticated"));
    }
    @ExceptionHandler(AccessDeniedException.class) public ResponseEntity<?> access(AccessDeniedException failure) {return error(403,"unauthorized");}
    @ExceptionHandler(DataAccessException.class) public ResponseEntity<?> storage(DataAccessException failure) {return error(503,"dependency_failure");}
    @ExceptionHandler(Exception.class) public ResponseEntity<?> unexpected(Exception failure) {return error(503,"dependency_failure");}
    static Map<String,Object> failure(String reason) {
        return ObservationCaptureStreamWire.result(ObservationValues.map("status","dependency_failure".equals(reason)?"retryable_error":"rejected","reason",reason));
    }
    private ResponseEntity<?> error(int status,String reason) {
        return ResponseEntity.status(status).header("Cache-Control","private, no-store").body(failure(reason));
    }
}
