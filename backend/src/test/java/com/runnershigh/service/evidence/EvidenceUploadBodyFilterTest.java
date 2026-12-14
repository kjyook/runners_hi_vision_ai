package com.runnershigh.service.evidence;

import jakarta.servlet.*;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.evidence.EvidenceAcquisitionKernelTest.*;

/** Pure servlet fixtures. Does not prove actual Security/Servlet container or network behavior. */
class EvidenceUploadBodyFilterTest {
    static class Stream extends ServletInputStream {
        final byte[] bytes;int position;boolean complete;ReadListener listener;
        Stream(byte[] bytes,boolean complete){this.bytes=bytes;this.complete=complete;}
        public boolean isFinished(){return complete&&position==bytes.length;}
        public boolean isReady(){return position<bytes.length;}
        public int read(){return position<bytes.length?bytes[position++]&255:-1;}
        public void setReadListener(ReadListener listener){this.listener=listener;}
    }
    static class Request extends MockHttpServletRequest {
        final Stream stream;long declared;boolean touched;boolean duplicateType;
        Request(byte[] bytes,boolean complete){stream=new Stream(bytes,complete);declared=bytes.length;setAsyncSupported(true);setMethod("POST");setRequestURI(EvidenceUploadBodyFilter.ROUTE);setContentType("image/png");}
        @Override public ServletInputStream getInputStream(){touched=true;return stream;}
        @Override public long getContentLengthLong(){return declared;}
        @Override public java.util.Enumeration<String> getHeaders(String name){return duplicateType&&name.equalsIgnoreCase("Content-Type")?java.util.Collections.enumeration(java.util.List.of("image/png","image/jpeg")):super.getHeaders(name);}
        MockAsyncContext async(){return (MockAsyncContext)getAsyncContext();}
        void pump()throws Exception{stream.listener.onDataAvailable();if(stream.complete)stream.listener.onAllDataRead();}
    }
    static class Setup {
        final Fixture f=new Fixture();final Map<String,Object> request;final long[] nanos={0};final AtomicInteger authorizations=new AtomicInteger();
        Setup(){f.register();request=f.create();}
        EvidenceUploadBodyFilter filter(){return filter(r->{authorizations.incrementAndGet();return new EvidenceUploadBodyFilter.Permit(request);});}
        EvidenceUploadBodyFilter filter(EvidenceUploadBodyFilter.Admission admission){return new EvidenceUploadBodyFilter(new EvidenceUploadHttpPolicy(100,1,Duration.ofMillis(100)),admission,f.clock,()->nanos[0]);}
        Request body(){return new Request(new byte[]{1,2,3},true);}
    }
    static void error(MockHttpServletResponse response,int status)throws Exception {
        assertEquals(status,response.getStatus());assertEquals("private, no-store",response.getHeader("Cache-Control"));
        assertFalse(response.getContentAsString().contains("student"));assertFalse(response.getContentAsString().contains("/"));
    }
    @Test void authorizedBodyDispatchesOnlyExactBytesAndRetainsSlotUntilDomainCompletion()throws Exception {
        var s=new Setup();var filter=s.filter();var request=s.body();var response=new MockHttpServletResponse();
        filter.doFilter(request,response,(a,b)->fail());assertEquals(1,s.authorizations.get());assertTrue(request.touched);request.pump();
        assertEquals(EvidenceUploadBodyFilter.ROUTE,request.async().getDispatchedPath());var payload=EvidenceUploadBodyFilter.payload(request);
        byte[] bytes=payload.bytes();bytes[0]=99;assertArrayEquals(new byte[]{1,2,3},payload.bytes());assertFalse(payload.toString().contains("capture"));
        var busy=new MockHttpServletResponse();filter.doFilter(s.body(),busy,(a,b)->fail());error(busy,503);
        var calls=new AtomicInteger();filter.doFilter(request,response,(a,b)->calls.incrementAndGet());assertEquals(1,calls.get());assertEquals(1,s.authorizations.get());
        request.async().complete();var next=s.body();filter.doFilter(next,new MockHttpServletResponse(),(a,b)->fail());next.pump();next.async().complete();
    }
    @Test void rejectedCurrentAuthorityNeverOpensTheImageStreamOrLeaksItsException()throws Exception {
        var s=new Setup();for(int status:new int[]{401,403,409,410,503}){
            var filter=s.filter(r->{throw new EvidenceUploadBodyFilter.AdmissionFailure(status);});var request=s.body();var response=new MockHttpServletResponse();
            filter.doFilter(request,response,(a,b)->fail());error(response,status);assertFalse(request.touched);assertFalse(request.isAsyncStarted());
        }
        var filter=s.filter(r->{throw new IllegalStateException("secret/private/path");});var response=new MockHttpServletResponse();filter.doFilter(s.body(),response,(a,b)->fail());error(response,503);
    }
    @Test void hostileLengthAndDeclaredMismatchFailBeforeStreamAccess()throws Exception {
        var s=new Setup();var filter=s.filter();for(long length:new long[]{101,4,0}){
            var request=s.body();request.declared=length;var response=new MockHttpServletResponse();filter.doFilter(request,response,(a,b)->fail());error(response,length>100?413:400);assertFalse(request.touched);
        }
        var unknown=s.body();unknown.declared=-1;filter.doFilter(unknown,new MockHttpServletResponse(),(a,b)->fail());unknown.pump();assertNotNull(unknown.async().getDispatchedPath());unknown.async().complete();
    }
    @Test void actualStreamLengthCannotUseChunkingToExceedOrUndershootSelectedSize()throws Exception {
        for(byte[] body:new byte[][]{new byte[]{1,2,3,4},new byte[]{1,2},new byte[0]}){
            var s=new Setup();var request=new Request(body,true);request.declared=-1;var response=new MockHttpServletResponse();s.filter().doFilter(request,response,(a,b)->fail());request.pump();error(response,body.length>3?413:400);assertNull(request.async().getDispatchedPath());
        }
    }
    @Test void timeoutLateCallbacksAndStreamErrorNeverDispatchAndReleaseTheSlot()throws Exception {
        for(boolean timeout:new boolean[]{true,false}){
            var s=new Setup();var filter=s.filter();var request=new Request(new byte[]{1},false);request.declared=-1;var response=new MockHttpServletResponse();filter.doFilter(request,response,(a,b)->fail());
            if(timeout)for(var listener:request.async().getListeners())listener.onTimeout(new AsyncEvent(request.async()));else request.stream.listener.onError(new IOException("private_failure"));
            error(response,timeout?503:400);request.stream.listener.onAllDataRead();assertNull(request.async().getDispatchedPath());
            var next=s.body();filter.doFilter(next,new MockHttpServletResponse(),(a,b)->fail());next.pump();next.async().complete();
        }
    }
    @Test void admissionTimeAndCallbackBudgetAreIncludedButDoNotFalsifyRequestExpiry()throws Exception {
        var s=new Setup();var slow=s.filter(r->{s.nanos[0]=100_000_000L;return new EvidenceUploadBodyFilter.Permit(s.request);});
        var request=s.body();var response=new MockHttpServletResponse();slow.doFilter(request,response,(a,b)->fail());error(response,503);assertFalse(request.touched);
        s.nanos[0]=0;var filter=s.filter();request=s.body();response=new MockHttpServletResponse();filter.doFilter(request,response,(a,b)->fail());s.nanos[0]=100_000_000L;request.pump();error(response,503);assertNull(request.async().getDispatchedPath());
    }
    @Test void selectedRequestExpiryBlocksInitialStreamingAndAlreadyCollectedBody()throws Exception {
        var s=new Setup();var filter=s.filter();var request=s.body();var response=new MockHttpServletResponse();filter.doFilter(request,response,(a,b)->fail());request.pump();
        s.f.clock.current=Instant.parse((String)s.request.get("expiresAt"));filter.doFilter(request,response,(a,b)->fail());error(response,410);request.async().complete();
        request=s.body();response=new MockHttpServletResponse();filter.doFilter(request,response,(a,b)->fail());error(response,410);assertFalse(request.touched);
    }
    @Test void queryEncodingMimeAndDuplicateHeadersAreNotAdmitted()throws Exception {
        for(String kind:java.util.List.of("query","encoding","mime","duplicate","wrong_expected_mime")){
            var s=new Setup();var request=s.body();switch(kind){case "query"->request.setQueryString("path=private");case "encoding"->request.addHeader("Content-Encoding","gzip");case "mime"->request.setContentType("application/json");case "duplicate"->request.duplicateType=true;case "wrong_expected_mime"->request.setContentType("image/jpeg");}
            var response=new MockHttpServletResponse();s.filter().doFilter(request,response,(a,b)->fail());error(response,kind.equals("query")||kind.equals("duplicate")?400:415);assertFalse(request.touched);
        }
    }
    @Test void unsupportedAsyncAndForeignRoutesCannotConsumeTheBodyBudget()throws Exception {
        var s=new Setup();var filter=s.filter();var request=s.body();request.setAsyncSupported(false);var response=new MockHttpServletResponse();filter.doFilter(request,response,(a,b)->fail());error(response,503);
        var next=s.body();filter.doFilter(next,new MockHttpServletResponse(),(a,b)->fail());next.pump();next.async().complete();
        for(String route:java.util.List.of("/api/auth/login","/api/evidence/content/other")){
            request=s.body();request.setRequestURI(route);var calls=new AtomicInteger();filter.doFilter(request,new MockHttpServletResponse(),(a,b)->calls.incrementAndGet());assertEquals(1,calls.get());assertFalse(request.touched);
        }
    }
    @Test void noImplicitPolicyAndNoReadyPermitOrArbitraryPayload() {
        assertThrows(IllegalArgumentException.class,()->new EvidenceUploadHttpPolicy(0,1,Duration.ofMillis(1)));
        assertThrows(IllegalArgumentException.class,()->new EvidenceUploadHttpPolicy(1,0,Duration.ofMillis(1)));
        assertThrows(IllegalArgumentException.class,()->new EvidenceUploadHttpPolicy(1,1,Duration.ZERO));
        var s=new Setup();assertThrows(IllegalArgumentException.class,()->new EvidenceUploadBodyFilter.Permit(edit(s.request,"status","ready","assetId","asset")));
        assertThrows(IllegalArgumentException.class,()->new EvidenceUploadBodyFilter.Payload(new EvidenceUploadBodyFilter.Permit(s.request),new byte[2]));
        assertThrows(IllegalStateException.class,()->EvidenceUploadBodyFilter.payload(s.body()));
    }
}
