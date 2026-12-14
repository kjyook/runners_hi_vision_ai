package com.runnershigh.service.study;

import com.runnershigh.service.shared.StudyAdmissionMetrics;

import com.runnershigh.service.devices.DeviceFailure;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice(basePackages="com.runnershigh.service.study")
public final class StudyErrors {
    @ExceptionHandler(StudyFailure.class) public ResponseEntity<?> domain(StudyFailure failure) { return error(failure.status(),failure.getMessage()); }
    @ExceptionHandler(DeviceFailure.class) public ResponseEntity<?> device(DeviceFailure failure) { return error(failure.status()==403?403:503,failure.status()==403?"device_denied":"dependency_failure"); }
    @ExceptionHandler(AuthenticationException.class) public ResponseEntity<?> authentication(AuthenticationException failure) { return ResponseEntity.status(401).header("Cache-Control","private, no-store").body(StudyWire.map("code","unauthenticated")); }
    @ExceptionHandler(AccessDeniedException.class) public ResponseEntity<?> access(AccessDeniedException failure) { return error(403,"unauthorized"); }
    @ExceptionHandler(DataAccessException.class) public ResponseEntity<?> storage(DataAccessException failure) { StudyAdmissionMetrics.markFailure(failure); return error(503,"dependency_failure"); }
    @ExceptionHandler(Exception.class) public ResponseEntity<?> unexpected(Exception failure) { StudyAdmissionMetrics.markFailure(failure); return error(503,"dependency_failure"); }
    private ResponseEntity<?> error(int status,String reason) { return ResponseEntity.status(status).header("Cache-Control","private, no-store").body(StudyWire.failure(reason)); }
}
