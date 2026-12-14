package com.runnershigh.service.roster;

import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import com.runnershigh.service.auth.AccountPrincipal;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/facilities/{facilityId}")
public class RosterController {
    private final RosterService service; private final RosterInput input;
    public RosterController(RosterService service,RosterInput input) { this.service=service;this.input=input; }
    @PostMapping("/roster-snapshots") public Object snapshot(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String facilityId,HttpServletRequest request) {
        var body=input.body(request,"limit"); return service.createSnapshot(actor,RosterInput.id(facilityId),RosterInput.limit(body));
    }
    @GetMapping("/roster-snapshots/{snapshotId}") public Object page(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String facilityId,@PathVariable String snapshotId,HttpServletRequest request) {
        RosterInput.query(request,"offset"); return service.page(actor,RosterInput.id(facilityId),RosterInput.id(snapshotId),RosterInput.offset(request.getParameter("offset")));
    }
    @GetMapping("/managed-accounts") public Object managed(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String facilityId,HttpServletRequest request) { RosterInput.query(request); return service.managed(actor,RosterInput.id(facilityId)); }
    @PostMapping("/students") public ResponseEntity<?> createStudent(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String facilityId,HttpServletRequest request) {
        var b=input.body(request,"expectedDirectoryVersion","displayName","loginId","initialPassword");
        return ResponseEntity.status(201).body(service.create(actor,RosterInput.id(facilityId),RosterInput.version(b),RosterInput.login(b),RosterInput.password(b,"initialPassword"),RosterInput.name(b)));
    }
    @PostMapping("/teachers") public ResponseEntity<?> createTeacher(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String facilityId,HttpServletRequest request) {
        var b=input.body(request,"expectedDirectoryVersion","loginId","initialPassword");
        return ResponseEntity.status(201).body(service.create(actor,RosterInput.id(facilityId),RosterInput.version(b),RosterInput.login(b),RosterInput.password(b,"initialPassword"),null));
    }
    @PutMapping("/students/{studentId}") public Object update(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String facilityId,@PathVariable String studentId,HttpServletRequest request) {
        var b=input.body(request,"expectedDirectoryVersion","displayName","status"); String status=RosterInput.text(b,"status"); if(!status.equals("active") && !status.equals("inactive")) throw RosterInput.invalid();
        return service.updateStudent(actor,RosterInput.id(facilityId),RosterInput.id(studentId),RosterInput.version(b),RosterInput.name(b),status);
    }
    @PutMapping("/students/{studentId}/teachers") public Object assign(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String facilityId,@PathVariable String studentId,HttpServletRequest request) {
        var b=input.body(request,"expectedDirectoryVersion","teacherAccountIds"); return service.assign(actor,RosterInput.id(facilityId),RosterInput.id(studentId),RosterInput.version(b),RosterInput.teacherIds(b));
    }
    @PostMapping("/teacher-memberships/{membershipId}/end") public Object end(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String facilityId,@PathVariable String membershipId,HttpServletRequest request) {
        var b=input.body(request,"expectedDirectoryVersion"); return service.endTeacher(actor,RosterInput.id(facilityId),RosterInput.id(membershipId),RosterInput.version(b));
    }
    @PostMapping("/teachers/{accountId}/activate") public Object activate(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String facilityId,@PathVariable String accountId,HttpServletRequest request) {
        var b=input.body(request,"expectedDirectoryVersion"); return service.activateTeacher(actor,RosterInput.id(facilityId),RosterInput.id(accountId),RosterInput.version(b));
    }
    @PostMapping("/managed-accounts/{accountId}/password-reset") public ResponseEntity<?> reset(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String facilityId,@PathVariable String accountId,HttpServletRequest request) {
        var b=input.body(request,"expectedDirectoryVersion","newPassword"); service.reset(actor,RosterInput.id(facilityId),RosterInput.id(accountId),RosterInput.version(b),RosterInput.password(b,"newPassword")); return ResponseEntity.noContent().header("Cache-Control","no-store").build();
    }
}
