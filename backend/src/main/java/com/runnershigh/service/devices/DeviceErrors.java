package com.runnershigh.service.devices;
import org.springframework.dao.DataAccessException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
@RestControllerAdvice(basePackages="com.runnershigh.service.devices")
public final class DeviceErrors {
    @ExceptionHandler(DeviceFailure.class) public ResponseEntity<?> domain(DeviceFailure failure){
        return error(failure.status(),failure.getMessage());
    }
    @ExceptionHandler(AuthenticationException.class) public ResponseEntity<?> auth(AuthenticationException failure){
        return error(401,"unauthenticated");
    }
    @ExceptionHandler(AccessDeniedException.class) public ResponseEntity<?> deny(AccessDeniedException failure){
        return error(403,"forbidden");
    }
    @ExceptionHandler(DataAccessException.class) public ResponseEntity<?> unavailable(DataAccessException failure){
        return error(503,"temporarily_unavailable");
    }
    @ExceptionHandler(Exception.class) public ResponseEntity<?> unexpected(Exception failure){
        return error(503,"temporarily_unavailable");
    }
    private ResponseEntity<?> error(int status,String code){
        return ResponseEntity.status(status).header("Cache-Control","no-store").body(DeviceService.map("code",code));
    }
}
