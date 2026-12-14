package com.runnershigh.service.observations;

import jakarta.servlet.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;

/** Offline servlet fixtures only. Real asynchronous Security/session behavior requires the container tests. */
class ObservationIntakeBodyFilterTest {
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
        Request(byte[] data,boolean complete) {stream=new Stream(data,complete);declared=data.length;setAsyncSupported(true);setMethod("POST");setRequestURI("/api/observations/captures");setContentType("application/json");}
        @Override public ServletInputStream getInputStream(){return stream;}
        @Override public long getContentLengthLong(){return declared;}
        MockAsyncContext async(){return(MockAsyncContext)getAsyncContext();}
        void pump()throws Exception{stream.listener.onDataAvailable();if(stream.complete)stream.listener.onAllDataRead();}
    }
    static ObservationIntakeHttpPolicy policy(int bytes){return new ObservationIntakeHttpPolicy(bytes,1,Duration.ofMillis(100));}
    ObservationIntakeBodyFilter filter(int bytes){return new ObservationIntakeBodyFilter(policy(bytes));}
    Request request(String body){return new Request(body.getBytes(StandardCharsets.UTF_8),true);}
    void assertError(MockHttpServletResponse output,int status,String reason)throws Exception {
        assertEquals(status,output.getStatus());
        assertEquals(ObservationIntakeErrors.failure(reason),ObservationValues.copy(ObservationValues.json(output.getContentAsString())));
        assertEquals("private, no-store",output.getHeader("Cache-Control"));
    }
    @Test void completeBodyDispatchesAndTheValueIsDetachedDeepImmutable()throws Exception {
        for(String route:java.util.List.of("/api/observations/captures","/api/observations/analyses","/api/observations/capture-settings")) {
        var filter=filter(256);var request=request("{\"nested\":{\"value\":1}}");var response=new MockHttpServletResponse();var called=new AtomicInteger();
        request.setRequestURI(route);
        FilterChain chain=(a,b)->called.incrementAndGet();filter.doFilter(request,response,chain);assertEquals(0,called.get());
        request.pump();assertNotNull(request.async().getDispatchedPath());filter.doFilter(request,response,chain);assertEquals(1,called.get());
        var value=ObservationValues.object(ObservationIntakeBodyFilter.body(request));
        assertEquals(1L,ObservationValues.object(value.get("nested")).get("value"));
        assertThrows(UnsupportedOperationException.class,()->ObservationValues.object(value.get("nested")).put("value",2));request.async().complete();
        }
    }
    @Test void incompleteTimeoutReleasesSlotAndLateBytesCannotDispatch()throws Exception {
        var filter=filter(128);var pending=new Request(new byte[]{'{','"'},false);pending.declared=100;var output=new MockHttpServletResponse();
        filter.doFilter(pending,output,(a,b)->fail("must not invoke domain"));pending.pump();
        var rejected=request("{}");rejected.setRequestURI("/api/observations/capture-settings");var rejectedOutput=new MockHttpServletResponse();filter.doFilter(rejected,rejectedOutput,(a,b)->fail());assertError(rejectedOutput,503,"dependency_failure");
        for(var listener:pending.async().getListeners())listener.onTimeout(new AsyncEvent(pending.async()));assertError(output,503,"dependency_failure");
        pending.stream.listener.onAllDataRead();assertNull(pending.async().getDispatchedPath());
        var next=request("{}");filter.doFilter(next,new MockHttpServletResponse(),(a,b)->fail());assertNotNull(next.stream.listener);next.pump();next.async().complete();
    }
    @Test void untrustedLengthCannotBypassStreamLimit()throws Exception {
        var filter=filter(4);var request=request("{\"too\":1}");request.declared=-1;var output=new MockHttpServletResponse();
        filter.doFilter(request,output,(a,b)->fail());request.pump();assertError(output,400,"invalid_payload");assertNull(request.async().getDispatchedPath());
    }
    @Test void duplicateTrailingRootAndInvalidUtf8DoNotReachDomain()throws Exception {
        for(byte[] bytes:java.util.List.of("{}{}".getBytes(StandardCharsets.UTF_8),"{\"a\":1,\"a\":1}".getBytes(StandardCharsets.UTF_8),
                "null".getBytes(StandardCharsets.UTF_8),"[]".getBytes(StandardCharsets.UTF_8),new byte[]{(byte)0xc3,0x28})) {
            var filter=filter(128);var request=new Request(bytes,true);var output=new MockHttpServletResponse();
            filter.doFilter(request,output,(a,b)->fail());request.pump();assertError(output,400,"invalid_payload");assertNull(request.async().getDispatchedPath());
        }
    }
    @Test void earlyQueryTypeEncodingAndDeclaredLengthStatusesAreDistinct()throws Exception {
        for(String kind:java.util.List.of("query","type","encoding","length")) {
            var filter=filter(4);var request=request("{}");var output=new MockHttpServletResponse();
            switch(kind){case "query"->request.setQueryString("x=1");case "type"->request.setContentType("text/plain");case "encoding"->request.addHeader("Content-Encoding","gzip");case "length"->request.declared=5;}
            filter.doFilter(request,output,(a,b)->fail());assertError(output,kind.equals("query")?400:kind.equals("length")?413:415,"invalid_payload");assertNull(request.stream.listener);
        }
    }
    @Test void abortAndUnsupportedAsyncReleaseTheAdmissionSlot()throws Exception {
        var filter=filter(128);var request=new Request(new byte[]{'{'},false);var output=new MockHttpServletResponse();
        filter.doFilter(request,output,(a,b)->fail());request.stream.listener.onError(new IOException("fixture_abort"));assertError(output,400,"invalid_payload");
        var unsupported=request("{}");unsupported.setAsyncSupported(false);var unavailable=new MockHttpServletResponse();filter.doFilter(unsupported,unavailable,(a,b)->fail());assertError(unavailable,503,"dependency_failure");
        var next=request("{}");filter.doFilter(next,new MockHttpServletResponse(),(a,b)->fail());assertNotNull(next.stream.listener);next.pump();next.async().complete();
    }
    @Test void otherRoutesAndMethodsBypassThisBodyBudget()throws Exception {
        for(String route:java.util.List.of("/api/study/session/read","/api/observations/capture-streams")) {
            var request=request("{}");request.setRequestURI(route);var called=new AtomicInteger();filter(4).doFilter(request,new MockHttpServletResponse(),(a,b)->called.incrementAndGet());assertEquals(1,called.get());assertNull(request.stream.listener);
        }
        var request=request("{}");request.setMethod("GET");var called=new AtomicInteger();filter(4).doFilter(request,new MockHttpServletResponse(),(a,b)->called.incrementAndGet());assertEquals(1,called.get());assertNull(request.stream.listener);
        var registration=ObservationIntakeBodyFilter.Registration.registration(policy(128),true);
        assertEquals(java.util.Set.of("/api/observations/captures","/api/observations/analyses","/api/observations/capture-settings","/api/observations/capture-plan-events"),java.util.Set.copyOf(registration.getUrlPatterns()));
        assertEquals(Ordered.LOWEST_PRECEDENCE-100,registration.getOrder());
        var current=ObservationIntakeBodyFilter.Registration.registration(policy(128),false);
        assertEquals(java.util.Set.of("/api/observations/capture-settings","/api/observations/capture-plan-events"),
                java.util.Set.copyOf(current.getUrlPatterns()));
    }
}
