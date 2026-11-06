package com.runnershigh.service.evidence;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.devices.DevicePolicy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Actual request/session/cookie adapter, explicitly constructed only after genuine selection/policy
 * providers exist. Headers identify requested records; they never act as credentials. No Bean or route registration. */
public final class SessionEvidenceUploadAdmission implements EvidenceUploadBodyFilter.Admission {
    public static final String FACILITY="X-RHV-Facility",STUDENT="X-RHV-Student",DEVICE="X-RHV-Device",REQUEST="X-RHV-Evidence-Request";
    private final SessionEvidenceService service;
    private final DevicePolicy devicePolicy;
    private final Function<String,EvidencePolicy> policies;
    public SessionEvidenceUploadAdmission(SessionEvidenceService service,DevicePolicy devicePolicy,Function<String,EvidencePolicy> policies){
        this.service=Objects.requireNonNull(service);this.devicePolicy=Objects.requireNonNull(devicePolicy);this.policies=Objects.requireNonNull(policies);
    }
    private static EvidenceUploadBodyFilter.AdmissionFailure denied(int status){return new EvidenceUploadBodyFilter.AdmissionFailure(status);}
    static AccountPrincipal actor(){
        var authentication=SecurityContextHolder.getContext().getAuthentication();
        if(authentication==null||!authentication.isAuthenticated()||!(authentication.getPrincipal() instanceof AccountPrincipal actor))throw denied(401);
        return actor;
    }
    private static String header(HttpServletRequest request,String name){
        var headers=request.getHeaders(name);var values=headers==null?java.util.List.<String>of():Collections.list(headers);
        if(values.size()!=1||!id(values.getFirst()))throw denied(400);return values.getFirst();
    }
    private static Map<String,Object> scope(HttpServletRequest request){return map("facilityId",header(request,FACILITY),"studentId",header(request,STUDENT),"deviceId",header(request,DEVICE));}
    String proof(HttpServletRequest request){
        String proof=null;int count=0;var cookies=request.getCookies();
        if(cookies!=null)for(var cookie:cookies)if(devicePolicy.cookieName().equals(cookie.getName())){proof=cookie.getValue();count++;}
        if(count!=1||proof==null||proof.isEmpty())throw denied(403);return proof;
    }
    EvidencePolicy policy(HttpServletRequest request,Map<String,Object> scope){
        var actor=actor();var session=request.getSession(false);if(session==null)throw denied(401);
        return policy(actor,session,proof(request),scope);
    }
    private EvidencePolicy policy(AccountPrincipal actor,HttpSession session,String proof,Map<String,Object> scope){
        final EvidencePolicy selected;
        try{selected=service.policyForStudent(actor,session,proof,scope,policies);}
        catch(AuthenticationException unauthenticated){throw denied(401);}
        catch(AccessDeniedException forbidden){throw denied(403);}
        catch(DeviceFailure failure){throw denied(failure.status()==401?401:failure.status()==403?403:503);}
        catch(RuntimeException unavailable){throw denied(503);}
        if(selected==null)throw denied(503);return selected;
    }
    @Override public EvidenceUploadBodyFilter.Permit authorize(HttpServletRequest request){
        var actor=actor();var session=request.getSession(false);if(session==null)throw denied(401);
        var scope=scope(request);String id=header(request,REQUEST),proof=proof(request);
        var policy=policy(actor,session,proof,scope);
        var result=service.authorizeUpload(actor,session,proof,scope,id,policy);
        if(!Objects.equals(result.get("status"),"ok"))throw denied(switch((String)result.get("reason")){
            case "dependency_failure" -> 503;
            case "unauthenticated" -> 401;
            case "receipt_available" -> 409;
            case "request_expired","local_source_unavailable" -> 410;
            default -> 403;
        });
        final Map<String,Object> selected;
        try{selected=EvidenceWire.request(result.get("value"));}catch(RuntimeException malformed){throw denied(503);}
        if(!Objects.equals(selected.get("requestId"),id)||!pick(selected,"facilityId","studentId","deviceId").equals(scope))throw denied(503);
        return new EvidenceUploadBodyFilter.Permit(selected);
    }
    /** Called after bounded collection. Re-resolve the current principal/session/device and policy;
     * the kernel revalidates request, canonical capture, selection and expiry before file publication/ACK. */
    public Map<String,Object> upload(HttpServletRequest request,EvidenceBlobStore blobs,Supplier<String> ids){
        var actor=actor();var session=request.getSession(false);if(session==null)throw denied(401);
        String proof=proof(request);
        var body=EvidenceUploadBodyFilter.payload(request);var selected=body.permit().request();
        var scope=pick(selected,"facilityId","studentId","deviceId");
        return service.upload(actor,session,proof,scope,(String)selected.get("requestId"),body.bytes(),
                policy(actor,session,proof,scope),blobs,ids);
    }
}
