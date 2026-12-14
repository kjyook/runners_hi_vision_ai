package com.runnershigh.service.evidence;

import com.runnershigh.service.devices.DevicePolicy;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.evidence.EvidenceAcquisitionKernelTest.*;
import static com.runnershigh.service.evidence.SessionEvidenceServiceTest.*;

/** Actual request parser + application/kernel orchestration; fake session/metadata boundary, no HTTP server. */
class SessionEvidenceUploadAdmissionTest {
    static DevicePolicy devices(){return new DevicePolicy(Duration.ofDays(1),Duration.ofMinutes(1),Duration.ofMinutes(1),1,10,10,10,1000,"RHV_DEVICE_LOCAL",false);}
    static void login(){SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(ACTOR,null,List.of()));}
    static class Setup {
        final Harness h=new Harness();final java.util.Map<String,Object> selected;final SessionEvidenceUploadAdmission admission;
        Setup(){value(h.register());selected=value(h.create());admission=new SessionEvidenceUploadAdmission(h.service,devices(),facility->h.f.policy);}
        EvidenceUploadBodyFilterTest.Request request(){
            var r=new EvidenceUploadBodyFilterTest.Request(h.f.bytes,true);r.setSession(SESSION);r.setCookies(new Cookie("RHV_DEVICE_LOCAL","cookie-proof"));
            r.addHeader(SessionEvidenceUploadAdmission.FACILITY,h.f.scope.get("facilityId"));r.addHeader(SessionEvidenceUploadAdmission.STUDENT,h.f.scope.get("studentId"));r.addHeader(SessionEvidenceUploadAdmission.DEVICE,h.f.scope.get("deviceId"));r.addHeader(SessionEvidenceUploadAdmission.REQUEST,selected.get("requestId"));return r;
        }
        EvidenceUploadBodyFilter filter(){return new EvidenceUploadBodyFilter(new EvidenceUploadHttpPolicy(100,1,Duration.ofSeconds(2)),admission,h.f.clock);}
    }
    @Test void selectedRequestPassesActualParserCollectorFacadeAndKernelWithoutPublicCredentials()throws Exception {
        login();try{
            var s=new Setup();var r=s.request();var response=new MockHttpServletResponse();s.filter().doFilter(r,response,(a,b)->fail());r.pump();
            assertEquals(EvidenceUploadBodyFilter.ROUTE,r.async().getDispatchedPath());var ack=value(s.admission.upload(r,s.h.store(),()->"uploaded_asset"));
            assertEquals(s.selected.get("requestId"),ack.get("requestId"));assertEquals(1,s.h.f.blob.puts);assertEquals(1,s.h.f.repo.assets.size());assertFalse(ack.containsKey("storageKey"));r.async().complete();
        }finally{SecurityContextHolder.clearContext();}
    }
    @Test void selectionRevokedAfterPreflightCannotPublishFileOrAck()throws Exception {
        login();try{
            var s=new Setup();var r=s.request();s.filter().doFilter(r,new MockHttpServletResponse(),(a,b)->fail());r.pump();s.h.selected=false;
            no(s.admission.upload(r,s.h.store(),()->"asset"));assertEquals(0,s.h.f.blob.puts);assertTrue(s.h.f.repo.assets.isEmpty());r.async().complete();
        }finally{SecurityContextHolder.clearContext();}
    }
    @Test void authenticationRemovedAfterCollectionCannotReachKernel()throws Exception {
        login();try{
            var s=new Setup();var r=s.request();s.filter().doFilter(r,new MockHttpServletResponse(),(a,b)->fail());r.pump();SecurityContextHolder.clearContext();
            var denied=assertThrows(EvidenceUploadBodyFilter.AdmissionFailure.class,()->s.admission.upload(r,s.h.store(),()->"asset"));assertEquals(401,denied.status());assertEquals(0,s.h.f.blob.puts);r.async().complete();
        }finally{SecurityContextHolder.clearContext();}
    }
    @Test void missingAuthenticationAndDuplicateIdentityHeaderOrCookieNeverReadBytes()throws Exception {
        for(String failure:List.of("auth","header","cookie","proof")){
            login();try{
                var s=new Setup();var r=s.request();switch(failure){case "auth"->SecurityContextHolder.clearContext();case "header"->r.addHeader(SessionEvidenceUploadAdmission.REQUEST,"second");case "cookie"->r.setCookies(new Cookie("RHV_DEVICE_LOCAL","cookie-proof"),new Cookie("RHV_DEVICE_LOCAL","other"));case "proof"->r.setCookies(new Cookie("RHV_DEVICE_LOCAL",""));}
                var response=new MockHttpServletResponse();s.filter().doFilter(r,response,(a,b)->fail());assertEquals(failure.equals("auth")?401:failure.equals("header")?400:403,response.getStatus());assertFalse(r.touched);assertEquals(0,s.h.f.blob.puts);
            }finally{SecurityContextHolder.clearContext();}
        }
    }
    @Test void missingPolicyOrPolicyFailureIsUnavailableWithoutFallbackOrStreamRead()throws Exception {
        login();try{
            var s=new Setup();for(boolean failure:new boolean[]{true,false}){
                var admission=new SessionEvidenceUploadAdmission(s.h.service,devices(),facility->{if(failure)throw new IllegalStateException("secret/path");return null;});
                var r=s.request();var denied=assertThrows(EvidenceUploadBodyFilter.AdmissionFailure.class,()->admission.authorize(r));assertEquals(503,denied.status());assertFalse(r.touched);assertFalse(denied.toString().contains("secret"));
            }
        }finally{SecurityContextHolder.clearContext();}
    }
    @Test void malformedRecordHeadersCannotCreateServerSelectionOrInvokeDomain()throws Exception {
        login();try{
            var s=new Setup();int before=s.h.transactions;var r=s.request();r.removeHeader(SessionEvidenceUploadAdmission.DEVICE);r.addHeader(SessionEvidenceUploadAdmission.DEVICE,"../../private");
            var response=new MockHttpServletResponse();s.filter().doFilter(r,response,(a,b)->fail());assertEquals(400,response.getStatus());assertFalse(r.touched);assertEquals(before,s.h.transactions);
            assertFalse(SessionEvidenceUploadAdmission.class.isAnnotationPresent(org.springframework.stereotype.Component.class));
            assertThrows(NullPointerException.class,()->new SessionEvidenceUploadAdmission(s.h.service,devices(),null));
        }finally{SecurityContextHolder.clearContext();}
    }
    @Test void mimeWithdrawalAfterCollectionCannotPublishAndSameRequestRetriesAfterRestoration()throws Exception {
        login();try{
            var s=new Setup();var r=s.request();s.filter().doFilter(r,new MockHttpServletResponse(),(a,b)->fail());r.pump();var original=s.h.f.policy;
            s.h.f.policy=new EvidencePolicy("local-v1","server-v2",DAYS,3600000,100,List.of("image/jpeg"));
            var denied=s.admission.upload(r,s.h.store(),()->"asset");no(denied);assertEquals("invalid_image",denied.get("reason"));assertEquals(0,s.h.f.blob.puts);assertTrue(s.h.f.repo.assets.isEmpty());
            s.h.f.policy=original;var ack=value(s.admission.upload(r,s.h.store(),()->"restored_asset"));assertEquals(s.selected.get("requestId"),ack.get("requestId"));assertEquals(1,s.h.f.blob.puts);r.async().complete();
        }finally{SecurityContextHolder.clearContext();}
    }

}
