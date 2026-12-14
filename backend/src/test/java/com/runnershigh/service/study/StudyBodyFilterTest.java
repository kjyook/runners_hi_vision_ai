package com.runnershigh.service.study;

import jakarta.servlet.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;

/** Offline servlet fixtures; actual asynchronous container/security behavior is covered separately. */
class StudyBodyFilterTest {
    static final class Stream extends ServletInputStream {
        final byte[] data;int at;boolean complete;ReadListener listener;
        Stream(byte[] data,boolean complete){this.data=data;this.complete=complete;}
        public boolean isFinished(){return complete&&at==data.length;}
        public boolean isReady(){return at<data.length;}
        public void setReadListener(ReadListener listener){this.listener=listener;}
        public int read(){return at<data.length?data[at++]&255:-1;}
    }
    static final class Request extends MockHttpServletRequest {
        final Stream stream;long declared;
        Request(byte[] data,boolean complete) {stream=new Stream(data,complete);declared=data.length;setAsyncSupported(true);setMethod("POST");setRequestURI("/api/study/session/read");setContentType("application/json");}
        @Override public ServletInputStream getInputStream(){return stream;}
        @Override public long getContentLengthLong(){return declared;}
        MockAsyncContext async(){return(MockAsyncContext)getAsyncContext();}
        void pump()throws Exception{stream.listener.onDataAvailable();if(stream.complete)stream.listener.onAllDataRead();}
    }
    StudyBodyFilter filter(int bytes) {return new StudyBodyFilter(new StudyPolicy(bytes,1,Duration.ofMillis(100)));}
    Request request(String body) {return new Request(body.getBytes(StandardCharsets.UTF_8),true);}
    @Test void completeBodyDispatchesThenInvokesChainWithImmutableDetachedValue()throws Exception {
        var f=filter(128);var request=request("{\"value\":1}");var response=new MockHttpServletResponse();var called=new AtomicInteger();
        FilterChain chain=(a,b)->called.incrementAndGet();f.doFilter(request,response,chain);assertEquals(0,called.get());request.pump();assertNotNull(request.async().getDispatchedPath());
        f.doFilter(request,response,chain);assertEquals(1,called.get());assertEquals(1,StudyWire.object(StudyBodyFilter.body(request)).get("value"));assertThrows(UnsupportedOperationException.class,()->StudyWire.object(StudyBodyFilter.body(request)).put("value",2));request.async().complete();
    }
    @Test void incompleteTimeoutReleasesSlotAndLateBodyCannotDispatch()throws Exception {
        var f=filter(128);var pending=new Request(new byte[]{'{', '"'},false);pending.declared=100;var output=new MockHttpServletResponse();f.doFilter(pending,output,(a,b)->fail("must not reach domain"));pending.pump();
        var rejected=request("{}");var rejectedOutput=new MockHttpServletResponse();f.doFilter(rejected,rejectedOutput,(a,b)->fail());assertEquals(503,rejectedOutput.getStatus());
        for(var listener:pending.async().getListeners())listener.onTimeout(new AsyncEvent(pending.async()));assertEquals(503,output.getStatus());pending.stream.listener.onAllDataRead();assertNull(pending.async().getDispatchedPath());
        var next=request("{}");var nextOutput=new MockHttpServletResponse();f.doFilter(next,nextOutput,(a,b)->fail());assertNotNull(next.stream.listener);next.pump();next.async().complete();
    }
    @Test void streamByteLimitIsEnforcedWithoutTrustedContentLength()throws Exception {
        var f=filter(4);var request=request("{\"too\":1}");request.declared=-1;var output=new MockHttpServletResponse();f.doFilter(request,output,(a,b)->fail());request.pump();assertEquals(400,output.getStatus());assertNull(request.async().getDispatchedPath());
    }
    @Test void malformedDuplicateTrailingRootAndUtf8NeverDispatch()throws Exception {
        for(byte[] bytes:java.util.List.of("{}{}".getBytes(StandardCharsets.UTF_8),"{\"a\":1,\"a\":1}".getBytes(StandardCharsets.UTF_8),"null".getBytes(StandardCharsets.UTF_8),"[]".getBytes(StandardCharsets.UTF_8),new byte[]{(byte)0xc3,0x28})) {
            var f=filter(128);var request=new Request(bytes,true);var output=new MockHttpServletResponse();f.doFilter(request,output,(a,b)->fail());request.pump();assertEquals(400,output.getStatus());assertNull(request.async().getDispatchedPath());
        }
    }
    @Test void urlQueryTypeEncodingAndDeclaredSizeHaveDistinctBoundaryStatuses()throws Exception {
        for(String type:java.util.List.of("query","type","encoding","length")) {
            var f=filter(4);var request=request("{}");var output=new MockHttpServletResponse();
            switch(type){case "query"->request.setQueryString("x=1");case "type"->request.setContentType("text/plain");case "encoding"->request.addHeader("Content-Encoding","gzip");case "length"->request.declared=5;}
            f.doFilter(request,output,(a,b)->fail());assertEquals(type.equals("query")?400:type.equals("length")?413:415,output.getStatus());assertNull(request.stream.listener);
        }
    }
    @Test void abortedBodyReleasesSlotWithoutInventingACommand()throws Exception {
        var f=filter(128);var request=new Request(new byte[]{'{'},false);var output=new MockHttpServletResponse();f.doFilter(request,output,(a,b)->fail());request.stream.listener.onError(new IOException("fixture_abort"));assertEquals(400,output.getStatus());
        var next=request("{}");f.doFilter(next,new MockHttpServletResponse(),(a,b)->fail());assertNotNull(next.stream.listener);next.pump();next.async().complete();
    }
}
