package com.runnershigh.service.accounts;

import jakarta.servlet.http.HttpServletRequest;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.roster.RosterInput;
import com.runnershigh.service.roster.RosterService;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
public class AccountPasswordController {
    private final RosterService service;private final RosterInput input;
    public AccountPasswordController(RosterService service,RosterInput input) {this.service=service;this.input=input;}
    @PostMapping("/api/auth/change-password") public ResponseEntity<?> change(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request) {
        var body=input.body(request,"currentPassword","newPassword"); String current=RosterInput.text(body,"currentPassword");
        if(current.isEmpty() || current.length()>1024) throw RosterInput.invalid();
        service.changePassword(actor,current,RosterInput.password(body,"newPassword"));
        return ResponseEntity.noContent().header("Cache-Control","no-store").build();
    }
}
