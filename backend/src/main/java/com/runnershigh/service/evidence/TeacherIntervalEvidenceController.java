package com.runnershigh.service.evidence;

import com.runnershigh.service.auth.AccountPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Current pre-report observations/assets. This route does not authorize an immutable report's evidence. */
@RestController
@RequestMapping(TeacherIntervalEvidenceController.ROOT)
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix="rhv.interval-evidence",name="enabled",havingValue="true")
public final class TeacherIntervalEvidenceController implements WebMvcConfigurer {
    static final String ROOT="/api/interval-evidence/{facilityId}/{serviceDate}/students/{studentId}";
    private static final String SLOT=TeacherIntervalEvidenceController.class.getName()+".slot";
    private final TeacherIntervalEvidenceReadService service;
    public TeacherIntervalEvidenceController(TeacherIntervalEvidenceReadService service){this.service=service;}
    @Override public void addInterceptors(InterceptorRegistry registry){
        registry.addInterceptor(new HandlerInterceptor(){
            @Override public boolean preHandle(HttpServletRequest request,HttpServletResponse response,Object handler)throws IOException {
                if(!(handler instanceof HandlerMethod method)||!(method.getBeanType().equals(TeacherIntervalEvidenceController.class)||method.getBeanType().equals(ReportIntervalEvidenceController.class)))return true;
                if(request.getAttribute(SLOT) instanceof TeacherIntervalEvidenceReadService.Slot)return true;
                var slot=service.admit();if(slot==null){writeError(response,503,"dependency_failure");return false;}
                request.setAttribute(SLOT,slot);return true;
            }
            @Override public void afterCompletion(HttpServletRequest request,HttpServletResponse response,Object handler,Exception exception){
                if(request.getAttribute(SLOT) instanceof TeacherIntervalEvidenceReadService.Slot slot){request.removeAttribute(SLOT);slot.close();}
            }
        }).addPathPatterns(ROOT,ROOT+"/assets/{assetId}",ReportIntervalEvidenceController.ROOT,ReportIntervalEvidenceController.ROOT+"/assets/{assetId}");
    }
    @GetMapping public ResponseEntity<?> list(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request,
            @PathVariable String facilityId,@PathVariable String serviceDate,@PathVariable String studentId){
        sameOrigin(request);if(request.getQueryString()!=null)throw new TeacherIntervalEvidenceReadService.Failure(400,"invalid_request");
        var slot=slot(request);var result=service.list(actor,request.getSession(false),TeacherIntervalEvidenceReadService.target(facilityId,serviceDate,studentId),slot);slot.check();
        return response(200).header(TeacherIntervalEvidenceReadService.PROOF_HEADER,(String)result.get("directoryVersion")).contentType(MediaType.APPLICATION_JSON).body(result);
    }
    @GetMapping("/assets/{assetId}") public ResponseEntity<?> image(@AuthenticationPrincipal AccountPrincipal actor,HttpServletRequest request,
            @PathVariable String facilityId,@PathVariable String serviceDate,@PathVariable String studentId,@PathVariable String assetId){
        sameOrigin(request);String query=request.getQueryString();
        if(query==null||query.length()>1024||!request.getParameterMap().keySet().equals(Set.of("evidenceId","contentHash"))
                ||request.getParameterValues("evidenceId").length!=1||request.getParameterValues("contentHash").length!=1)throw new TeacherIntervalEvidenceReadService.Failure(400,"invalid_request");
        var slot=slot(request);var result=service.read(actor,request.getSession(false),TeacherIntervalEvidenceReadService.target(facilityId,serviceDate,studentId),assetId,request.getParameter("evidenceId"),request.getParameter("contentHash"),slot);slot.check();
        var photo=(EvidenceAcquisitionKernel.ReadValue)result.get("value");
        return response(200).header(TeacherIntervalEvidenceReadService.PROOF_HEADER,(String)result.get("directoryVersion"))
                .contentType(MediaType.parseMediaType(photo.mimeType())).contentLength(photo.byteSize()).body(photo.body());
    }
    static TeacherIntervalEvidenceReadService.Slot slot(HttpServletRequest request){
        if(request.getAttribute(SLOT) instanceof TeacherIntervalEvidenceReadService.Slot slot){slot.check();return slot;}
        throw new TeacherIntervalEvidenceReadService.Failure(503,"dependency_failure");
    }
    private static void sameOrigin(HttpServletRequest request){
        var headers=request.getHeaders("Sec-Fetch-Site");var sites=headers==null?List.<String>of():Collections.list(headers);
        if(sites.size()>1)throw new TeacherIntervalEvidenceReadService.Failure(400,"invalid_request");
        if(!sites.isEmpty()&&!Set.of("same-origin","none").contains(sites.getFirst()))throw new TeacherIntervalEvidenceReadService.Failure(403,"forbidden");
    }
    @ExceptionHandler(TeacherIntervalEvidenceReadService.Failure.class) ResponseEntity<?> failure(TeacherIntervalEvidenceReadService.Failure failure){return error(failure.status,failure.code);}
    @ExceptionHandler(AuthenticationException.class) ResponseEntity<?> unauthenticated(){return error(401,"unauthenticated");}
    @ExceptionHandler(AccessDeniedException.class) ResponseEntity<?> forbidden(){return error(403,"forbidden");}
    @ExceptionHandler(Exception.class) ResponseEntity<?> unavailable(){return error(503,"dependency_failure");}
    private static ResponseEntity<?> error(int status,String code){return response(status).contentType(MediaType.APPLICATION_JSON).body(map("code",code));}
    private static ResponseEntity.BodyBuilder response(int status){return ResponseEntity.status(status).header("Cache-Control","private, no-store")
            .header("X-Content-Type-Options","nosniff").header("Cross-Origin-Resource-Policy","same-origin");}
    private static void writeError(HttpServletResponse response,int status,String code)throws IOException {
        response.setStatus(status);response.setContentType("application/json");response.setCharacterEncoding("UTF-8");response.setHeader("Cache-Control","private, no-store");
        response.setHeader("X-Content-Type-Options","nosniff");response.setHeader("Cross-Origin-Resource-Policy","same-origin");response.getWriter().write(encode(map("code",code)));
    }
}
