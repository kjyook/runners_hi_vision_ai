package com.runnershigh.service.evidence;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DevicePolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.security.core.context.SecurityContextHolder;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Header locators and cookies are checked against the current session and persisted fenced permit before body read. */
public final class IntervalEvidenceAdmission implements IntervalEvidenceUploadBodyFilter.Admission {
    private final StudyIntervalEvidenceService service;private final DevicePolicy devices;
    public IntervalEvidenceAdmission(StudyIntervalEvidenceService service,DevicePolicy devices){this.service=service;this.devices=devices;}
    private static IntervalEvidenceUploadBodyFilter.AdmissionFailure denied(int status){return new IntervalEvidenceUploadBodyFilter.AdmissionFailure(status);}
    static AccountPrincipal actor(){var auth=SecurityContextHolder.getContext().getAuthentication();if(auth==null||!auth.isAuthenticated()||!(auth.getPrincipal() instanceof AccountPrincipal actor))throw denied(401);return actor;}
    static String header(HttpServletRequest request,String name){var values=request.getHeaders(name);var list=values==null?List.<String>of():Collections.list(values);if(list.size()!=1||!id(list.getFirst()))throw denied(400);return list.getFirst();}
    String proof(HttpServletRequest request){String value=null;int count=0;if(request.getCookies()!=null)for(var cookie:request.getCookies())if(cookie.getName().equals(devices.cookieName())){value=cookie.getValue();count++;}if(count!=1||value==null||value.isEmpty())throw denied(403);return value;}
    @Override public IntervalEvidenceUploadBodyFilter.Permit authorize(HttpServletRequest request){
        var actor=actor();var session=request.getSession(false);if(session==null)throw denied(401);
        var scope=map("facilityId",header(request,"X-RHV-Facility"),"studentId",header(request,"X-RHV-Student"),"deviceId",header(request,"X-RHV-Device"));
        String fence=header(request,"X-RHV-Evidence-Fence");if(!fence.matches("[1-9][0-9]{0,15}"))throw denied(400);long n;try{n=Long.parseLong(fence);}catch(NumberFormatException invalid){throw denied(400);}if(n>MAX)throw denied(400);
        var input=IntervalEvidenceWire.command(map("schemaVersion",1,"scope",scope,"permitId",header(request,"X-RHV-Evidence-Permit"),"fence",n));
        final Map<String,Object> result;
        try{result=service.authorizeUpload(actor,session,proof(request),input);}
        catch(org.springframework.security.core.AuthenticationException denied){throw denied(401);}
        catch(org.springframework.security.access.AccessDeniedException denied){throw denied(403);}
        catch(com.runnershigh.service.devices.DeviceFailure invalid){throw denied(invalid.status()==403?403:503);}
        if(!Objects.equals(result.get("status"),"permitted"))throw denied(Objects.equals(result.get("status"),"stored")?409:Objects.equals(result.get("reason"),"permit_expired")?410:403);
        return new IntervalEvidenceUploadBodyFilter.Permit(object(result.get("permit")));
    }
    Map<String,Object> upload(HttpServletRequest request){var payload=IntervalEvidenceUploadBodyFilter.payload(request);return service.upload(actor(),request.getSession(false),proof(request),payload.permit().request(),payload.bytes());}
}
