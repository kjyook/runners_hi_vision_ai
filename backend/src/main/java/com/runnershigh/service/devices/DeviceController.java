package com.runnershigh.service.devices;
import com.runnershigh.service.auth.AccountPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
@RestController
@RequestMapping("/api/student-devices")
public final class DeviceController {
    private final DeviceService service;
    private final DeviceInput input;
    private final DevicePolicy policy;
    private final Clock clock;
    public DeviceController(DeviceService service,DeviceInput input,DevicePolicy policy,Clock clock){
        this.service=service;
        this.input=input;
        this.policy=policy;
        this.clock=clock;
    }
    @PostMapping("/register") public ResponseEntity<?> register(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request){
        var b=input.body(request,"facilityId","studentId","requestId");
        var result=service.register(actor,request.getSession(false),proof(request),DeviceInput.id(b,"facilityId"),DeviceInput.id(b,"studentId"),DeviceInput.id(b,"requestId"));
        var response=ResponseEntity.status(result.status()).header("Cache-Control","no-store");
        if(result.newCookie()!=null){
            Duration age=Duration.between(clock.instant(),result.cookieExpires());
            if(age.isNegative()||age.isZero())throw new DeviceFailure(403,"proof_required");
            response.header("Set-Cookie",ResponseCookie.from(policy.cookieName(),result.newCookie()).httpOnly(true).secure(policy.cookieSecure()).sameSite("Lax").path("/").maxAge(age).build().toString());
        }
        return response.body(result.view());
    }
    @PostMapping("/{deviceId}/connect") public Object connect(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String deviceId,HttpServletRequest request){
        var b=input.connectBody(request);
        Long renewal=b.containsKey("renewalOfConnectionRevision")?DeviceInput.revision(b,"renewalOfConnectionRevision"):null;
        return service.connect(actor,request.getSession(false),proof(request),DeviceInput.id(b,"facilityId"),DeviceInput.id(b,"studentId"),DeviceInput.id(deviceId),DeviceInput.id(b,"requestId"),DeviceInput.revision(b,"expectedRegistrationRevision"),renewal);
    }
    @GetMapping("/{deviceId}/connection") public Object connection(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String deviceId,HttpServletRequest request){
        DeviceInput.query(request,"facilityId","studentId");
        return service.connection(actor,request.getSession(false),proof(request),DeviceInput.id(request.getParameter("facilityId")),DeviceInput.id(request.getParameter("studentId")),DeviceInput.id(deviceId));
    }
    @PostMapping("/{deviceId}/disconnect") public Object disconnect(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String deviceId,HttpServletRequest request){
        var b=input.body(request,"facilityId","studentId","requestId","expectedRegistrationRevision","expectedConnectionRevision");
        return service.disconnect(actor,request.getSession(false),proof(request),DeviceInput.id(b,"facilityId"),DeviceInput.id(b,"studentId"),DeviceInput.id(deviceId),DeviceInput.id(b,"requestId"),DeviceInput.revision(b,"expectedRegistrationRevision"),DeviceInput.revision(b,"expectedConnectionRevision"));
    }
    @PostMapping("/{deviceId}/revoke") public Object revoke(@AuthenticationPrincipal AccountPrincipal actor,@PathVariable String deviceId,HttpServletRequest request){
        var b=input.body(request,"facilityId","studentId","requestId","expectedRegistrationRevision");
        return service.revoke(actor,request.getSession(false),proof(request),DeviceInput.id(b,"facilityId"),DeviceInput.id(b,"studentId"),DeviceInput.id(deviceId),DeviceInput.id(b,"requestId"),DeviceInput.revision(b,"expectedRegistrationRevision"));
    }
    private String proof(HttpServletRequest request){
        String value=null;
        int count=0;
        var cookies=request.getCookies();
        if(cookies!=null)for(var c:cookies)if(c.getName().equals(policy.cookieName())){
            count++;
            value=c.getValue();
        }
        if(count>1)throw new DeviceFailure(403,"proof_required");
        return value;
    }
}
