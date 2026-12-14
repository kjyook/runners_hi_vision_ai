package com.runnershigh.service.roster;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.runnershigh.service.access.DirectoryTransactions;

@RestControllerAdvice(basePackages={"com.runnershigh.service.roster","com.runnershigh.service.accounts"})
public class RosterErrors {
    @ExceptionHandler(RosterFailure.class) public ResponseEntity<?> domain(RosterFailure failure,HttpServletRequest request) { return error(failure.status(),failure.getMessage(),request); }
    @ExceptionHandler(AuthenticationException.class) public ResponseEntity<?> auth(AuthenticationException failure,HttpServletRequest request) { return error(401,"unauthenticated",request); }
    @ExceptionHandler(AccessDeniedException.class) public ResponseEntity<?> denied(AccessDeniedException failure,HttpServletRequest request) { return error(403,"forbidden",request); }
    @ExceptionHandler(DirectoryTransactions.VersionConflict.class) public ResponseEntity<?> conflict(DirectoryTransactions.VersionConflict failure,HttpServletRequest request) { return error(409,"version_conflict",request); }
    @ExceptionHandler(DataAccessException.class) public ResponseEntity<?> unavailable(DataAccessException failure,HttpServletRequest request) { return error(503,"temporarily_unavailable",request); }
    @ExceptionHandler(Exception.class) public ResponseEntity<?> unexpected(Exception failure,HttpServletRequest request) { return error(503,"temporarily_unavailable",request); }
    private ResponseEntity<?> error(int status,String code,HttpServletRequest request) {
        Object body=RosterService.map("code",code);
        if(request.getRequestURI().contains("/roster-snapshots") && (code.equals("forbidden") || code.equals("snapshot_expired") || status==503)) {
            String[] parts=request.getRequestURI().split("/"); String facility=parts.length>3?parts[3]:"invalid";
            body=RosterService.map("status","unavailable","facilityId",facility,"reason",status==503?"provider_error":status==403?"permission_denied":"snapshot_expired");
        }
        return ResponseEntity.status(status).header("Cache-Control","no-store").body(body);
    }
}
