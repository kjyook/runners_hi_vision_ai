package com.runnershigh.service.evidence;

import jakarta.servlet.*;
import java.io.*;
import java.time.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

class IntervalEvidenceUploadBodyFilterTest {
    static final Instant NOW=Instant.parse("2026-11-18T01:00:00.000Z");
    static Map<String,Object> permit(){return map("schemaVersion",1,"permitId","permit","fence",1,"source",map("intervalId","interval","revision",1,"batchId","batch","contentHash","a".repeat(64)),"facilityId","f","studentId","s","deviceId","d","captureId","c","evidenceId","e","contentHash","b".repeat(64),"capturedAt","2026-11-18T01:00:00.000Z","mimeType","image/jpeg","byteSize",5,"reason","phone_interaction_observed","episodeKey","episode","requestedAt","2026-11-18T01:00:00.000Z","expiresAt","2026-11-18T01:02:00.000Z");}
    static class Stream extends ServletInputStream {byte[] data={(byte)255,(byte)216,(byte)255,(byte)255,(byte)217};int at;ReadListener listener;public boolean isReady(){return at<data.length;}public boolean isFinished(){return at==data.length;}public int read(){return at<data.length?data[at++]&255:-1;}public void setReadListener(ReadListener listener){this.listener=listener;}}
    static class Request extends MockHttpServletRequest {int opens;long declared=5;Stream stream=new Stream();Request(){setMethod("POST");setRequestURI(IntervalEvidenceUploadBodyFilter.ROUTE);setContentType("image/jpeg");setAsyncSupported(true);}@Override public long getContentLengthLong(){return declared;}@Override public ServletInputStream getInputStream(){opens++;return stream;}void pump()throws Exception{stream.listener.onDataAvailable();stream.listener.onAllDataRead();}}
    IntervalEvidenceUploadBodyFilter filter(IntervalEvidenceUploadBodyFilter.Admission admission,Instant now){return new IntervalEvidenceUploadBodyFilter(new EvidenceUploadHttpPolicy(1024,1,Duration.ofSeconds(5)),admission,Clock.fixed(now,ZoneOffset.UTC));}
    @Test void deniedPermitAndExpiredFenceReadZeroBinaryBytes()throws Exception {
        for(int status:new int[]{401,403,409,410}){var request=new Request();var response=new MockHttpServletResponse();filter(r->{throw new IntervalEvidenceUploadBodyFilter.AdmissionFailure(status);},NOW).doFilter(request,response,(a,b)->fail());assertEquals(status,response.getStatus());assertEquals(0,request.opens);}
        var request=new Request();var response=new MockHttpServletResponse();filter(r->new IntervalEvidenceUploadBodyFilter.Permit(permit()),NOW.plusSeconds(120)).doFilter(request,response,(a,b)->fail());assertEquals(410,response.getStatus());assertEquals(0,request.opens);
    }
    @Test void exactAdmittedBytesDispatchOnlyAfterFullBoundedBody()throws Exception {
        var request=new Request();var response=new MockHttpServletResponse();var filter=filter(r->new IntervalEvidenceUploadBodyFilter.Permit(permit()),NOW);filter.doFilter(request,response,(a,b)->fail());assertEquals(1,request.opens);request.pump();assertNotNull(((MockAsyncContext)request.getAsyncContext()).getDispatchedPath());
        filter.doFilter(request,response,(a,b)->assertArrayEquals(request.stream.data,IntervalEvidenceUploadBodyFilter.payload(request).bytes()));((MockAsyncContext)request.getAsyncContext()).complete();
    }
    @Test void wrongMimeOrLengthIsRejectedBeforeOpeningStream()throws Exception {
        for(boolean mime:new boolean[]{true,false}){var request=new Request();if(mime)request.setContentType("image/png");else request.declared=6;var response=new MockHttpServletResponse();filter(r->new IntervalEvidenceUploadBodyFilter.Permit(permit()),NOW).doFilter(request,response,(a,b)->fail());assertEquals(mime?415:400,response.getStatus());assertEquals(0,request.opens);}
    }
}
