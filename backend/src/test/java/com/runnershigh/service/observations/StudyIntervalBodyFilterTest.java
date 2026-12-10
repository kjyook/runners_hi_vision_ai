package com.runnershigh.service.observations;

import com.runnershigh.service.shared.StudyAdmissionMetrics;
import jakarta.servlet.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.Ordered;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;

/** Offline servlet fixtures only. Real asynchronous Security/session behavior requires the container tests. */
class StudyIntervalBodyFilterTest {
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
        Request(byte[] data,boolean complete) {stream=new Stream(data,complete);declared=data.length;setAsyncSupported(true);setMethod("POST");setRequestURI("/api/study-intervals/prepare");setContentType("application/json");}
        @Override public ServletInputStream getInputStream(){return stream;}
        @Override public long getContentLengthLong(){return declared;}
        MockAsyncContext async(){return(MockAsyncContext)getAsyncContext();}
        void pump()throws Exception{stream.listener.onDataAvailable();if(stream.complete)stream.listener.onAllDataRead();}
    }
    static StudyIntervalHttpPolicy policy(int bytes){return new StudyIntervalHttpPolicy(bytes,1,Duration.ofSeconds(10));}
    StudyIntervalBodyFilter filter(int bytes){return new StudyIntervalBodyFilter(policy(bytes),0);}
    static final String QUERY = "{\"schemaVersion\":1,\"facilityId\":\"facility-a\",\"studentId\":\"student-a\",\"deviceId\":\"device-a\",\"model\":null}";
    Request request(String body){return new Request(body.getBytes(StandardCharsets.UTF_8),true);}
    void assertError(MockHttpServletResponse output,int status,String reason)throws Exception {
        assertEquals(status,output.getStatus());
        assertEquals(Map.of("code",reason),ObservationValues.copy(ObservationValues.json(output.getContentAsString())));
        assertEquals("private, no-store",output.getHeader("Cache-Control"));
        assertEquals("nosniff",output.getHeader("X-Content-Type-Options"));
    }
    @Test void completeBodyDispatchesAndTheValueIsDetachedDeepImmutable()throws Exception {
        var filter=filter(256);var request=request(QUERY);var response=new MockHttpServletResponse();var called=new AtomicInteger();
        FilterChain chain=(a,b)->called.incrementAndGet();filter.doFilter(request,response,chain);assertEquals(0,called.get());
        request.pump();assertNotNull(request.async().getDispatchedPath());filter.doFilter(request,response,chain);assertEquals(1,called.get());
        var value=ObservationValues.object(StudyIntervalBodyFilter.body(request));
        assertEquals("student-a",value.get("studentId"));
        assertThrows(UnsupportedOperationException.class,()->value.put("accountId","fake"));request.async().complete();
    }
    @Test void incompleteTimeoutReleasesSlotAndLateBytesCannotDispatch()throws Exception {
        var filter=filter(256);var pending=new Request(new byte[]{'{','"'},false);pending.declared=100;var output=new MockHttpServletResponse();
        filter.doFilter(pending,output,(a,b)->fail("must not invoke domain"));pending.pump();
        var rejected=request(QUERY);var rejectedOutput=new MockHttpServletResponse();filter.doFilter(rejected,rejectedOutput,(a,b)->fail());assertError(rejectedOutput,503,"temporarily_unavailable");
        for(var listener:pending.async().getListeners())listener.onTimeout(new AsyncEvent(pending.async()));assertError(output,503,"temporarily_unavailable");
        pending.stream.listener.onAllDataRead();assertNull(pending.async().getDispatchedPath());
        var next=request(QUERY);filter.doFilter(next,new MockHttpServletResponse(),(a,b)->fail());assertNotNull(next.stream.listener);next.pump();next.async().complete();
    }
    @Test void untrustedLengthCannotBypassStreamLimit()throws Exception {
        var filter=filter(4);var request=request("{\"too\":1}");request.declared=-1;var output=new MockHttpServletResponse();
        filter.doFilter(request,output,(a,b)->fail());request.pump();assertError(output,413,"invalid_payload");assertNull(request.async().getDispatchedPath());
    }
    @Test void duplicateTrailingRootAndInvalidUtf8DoNotReachDomain()throws Exception {
        for(byte[] bytes:java.util.List.of("{}{}".getBytes(StandardCharsets.UTF_8),"{\"a\":1,\"a\":1}".getBytes(StandardCharsets.UTF_8),
                (QUERY.substring(0,QUERY.length()-1)+",\"accountId\":\"forged\"}").getBytes(StandardCharsets.UTF_8), "null".getBytes(StandardCharsets.UTF_8),"[]".getBytes(StandardCharsets.UTF_8),new byte[]{(byte)0xc3,0x28})) {
            var filter=filter(256);var request=new Request(bytes,true);var output=new MockHttpServletResponse();
            filter.doFilter(request,output,(a,b)->fail());request.pump();assertError(output,400,"invalid_payload");assertNull(request.async().getDispatchedPath());
        }
    }
    @Test void earlyQueryTypeEncodingAndDeclaredLengthStatusesAreDistinct()throws Exception {
        for(String kind:java.util.List.of("query","type","encoding","repeatedEncoding","length")) {
            var filter=filter(256);var request=request(QUERY);var output=new MockHttpServletResponse();
            switch(kind){case "query"->request.setQueryString("x=1");case "type"->request.setContentType("text/plain");case "encoding"->request.addHeader("Content-Encoding","gzip");case "repeatedEncoding"->{request.addHeader("Content-Encoding","identity");request.addHeader("Content-Encoding","gzip");}case "length"->request.declared=257;}
            filter.doFilter(request,output,(a,b)->fail());assertError(output,kind.equals("query")?400:kind.equals("length")?413:415,"invalid_payload");assertNull(request.stream.listener);
        }
    }
    @Test void abortAndUnsupportedAsyncReleaseTheAdmissionSlot()throws Exception {
        var filter=filter(256);var request=new Request(new byte[]{'{'},false);var output=new MockHttpServletResponse();
        filter.doFilter(request,output,(a,b)->fail());request.stream.listener.onError(new IOException("fixture_abort"));assertError(output,400,"invalid_payload");
        var unsupported=request(QUERY);unsupported.setAsyncSupported(false);var unavailable=new MockHttpServletResponse();filter.doFilter(unsupported,unavailable,(a,b)->fail());assertError(unavailable,503,"temporarily_unavailable");
        var next=request(QUERY);filter.doFilter(next,new MockHttpServletResponse(),(a,b)->fail());assertNotNull(next.stream.listener);next.pump();next.async().complete();
    }
    @Test void deadlineExpiringDuringAsyncSetupRetainsItsCause() throws Exception {
        var request = new MockHttpServletRequest("POST", StudyIntervalBodyFilter.ROUTE) {
            @Override public AsyncContext startAsync(ServletRequest req, ServletResponse res) {
                var context = super.startAsync(req, res);
                setAttribute(StudyIntervalBodyFilter.class.getName() + ".deadline", System.nanoTime() - 1);
                return context;
            }
        };
        request.setAsyncSupported(true);
        request.setContentType("application/json");
        var response = new MockHttpServletResponse();
        filter(256).doFilter(request, response, (req, res) -> fail("expired request reached the controller"));

        assertError(response, 503, "temporarily_unavailable");
        assertNull(response.getHeader("Retry-After"));
        assertEquals(StudyAdmissionMetrics.Reason.deadline_exceeded,
                request.getAttribute(StudyAdmissionMetrics.class.getName() + ".reason"));
    }
    @Test void absoluteDeadlineStopsLateDispatchEvenWithoutATimerCallback()throws Exception {
        var request=request(QUERY);var response=new MockHttpServletResponse();var filter=filter(256);
        filter.doFilter(request,response,(a,b)->fail());
        request.setAttribute(StudyIntervalBodyFilter.class.getName()+".deadline",System.nanoTime()-1);
        request.pump();
        assertError(response,503,"temporarily_unavailable");
        assertNull(request.async().getDispatchedPath());
    }
    @Test void bodyAdmissionReleasesOnlyWhenMvcAsyncCycleCompletes()throws Exception {
        var filter=filter(256);var request=request(QUERY);var output=new MockHttpServletResponse();
        filter.doFilter(request,output,(a,b)->fail());
        request.pump();
        var bodyListener=request.async().getListeners().getFirst();
        var mvc=new MockAsyncContext(request,output);
        bodyListener.onStartAsync(new AsyncEvent(mvc));
        bodyListener.onTimeout(new AsyncEvent(mvc));
        assertEquals("",output.getContentAsString());
        var deniedOutput=new MockHttpServletResponse();
        filter.doFilter(request(QUERY),deniedOutput,(a,b)->fail());
        assertError(deniedOutput,503,"temporarily_unavailable");
        mvc.complete();
        var next=request(QUERY);
        filter.doFilter(next,new MockHttpServletResponse(),(a,b)->fail());
        assertNotNull(next.stream.listener);
        next.async().complete();
    }
    @ParameterizedTest
    @ValueSource(ints = {2, 80})
    void bufferedBodyBudgetCoversBothSubmitRoutesAndLeavesPrepareIndependent(int capacity) throws Exception {
        var filter = new StudyIntervalBodyFilter(policy(256), capacity);
        var parked = new ArrayList<Request>(capacity);
        for (int i = 0; i < capacity; i++) {
            var submission = request(QUERY);
            submission.setRequestURI(i == 0 ? StudyIntervalBodyFilter.ROUTE : StudyIntervalBodyFilter.SYNC);
            filter.doFilter(submission, new MockHttpServletResponse(), (a, b) -> fail());
            assertNotNull(submission.stream.listener);
            parked.add(submission);
        }

        var overflow = request(QUERY);
        overflow.setRequestURI(StudyIntervalBodyFilter.SYNC);
        var denied = new MockHttpServletResponse();
        filter.doFilter(overflow, denied, (a, b) -> fail());
        assertError(denied, 503, "temporarily_unavailable");
        assertNull(overflow.stream.listener, "overflow must stop before reading the body");

        var prepare = request(QUERY);
        filter.doFilter(prepare, new MockHttpServletResponse(), (a, b) -> fail());
        assertNotNull(prepare.stream.listener);
        parked.removeFirst().async().complete();

        filter.doFilter(overflow, new MockHttpServletResponse(), (a, b) -> fail());
        assertNotNull(overflow.stream.listener);
        parked.add(overflow);
        parked.add(prepare);
        for (var request : parked) request.async().complete();
    }
    @Test void bufferedSubmitWorkersWaitWithoutTakingCapacityFromOtherIntervalWork() throws Exception {
        var work = new StudyIntervalWorkBudget(policy(256), 2, 1);
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        try {
            var submissions = work.submissionExecutor();
            var first = submissions.submit(() -> {
                started.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return 1;
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var second = submissions.submit(() -> 2);
            var third = submissions.submit(() -> 3);
            assertThrows(TaskRejectedException.class, () -> submissions.submit(() -> 4));
            assertFalse(second.isDone());
            assertEquals(9, work.executor().submit(() -> 9).get(5, TimeUnit.SECONDS));
            assertEquals(8, work.receiptExecutor().submit(() -> 8).get(5, TimeUnit.SECONDS));
            release.countDown();
            assertEquals(1, first.get(5, TimeUnit.SECONDS));
            assertEquals(2, second.get(5, TimeUnit.SECONDS));
            assertEquals(3, third.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            work.close();
        }
    }
    @Test void otherRoutesAndMethodsBypassThisBodyBudget()throws Exception {
        for(String route:java.util.List.of("/api/study/session/read","/api/observations/clock/probe")) {
            var request=request(QUERY);request.setRequestURI(route);var called=new AtomicInteger();filter(4).doFilter(request,new MockHttpServletResponse(),(a,b)->called.incrementAndGet());assertEquals(1,called.get());assertNull(request.stream.listener);
        }
        var request=request(QUERY);request.setMethod("GET");var called=new AtomicInteger();filter(4).doFilter(request,new MockHttpServletResponse(),(a,b)->called.incrementAndGet());assertEquals(1,called.get());assertNull(request.stream.listener);
        var work = new StudyIntervalWorkBudget(policy(128), 0, 0);
        try {
            var registration = new StudyIntervalConfiguration().studyIntervalBodyBoundary(policy(128), work);
            assertEquals(java.util.Set.of("/api/study-intervals","/api/study-intervals/sync","/api/study-intervals/prepare"),java.util.Set.copyOf(registration.getUrlPatterns()));
            assertEquals(Ordered.LOWEST_PRECEDENCE-100, registration.getOrder());
            assertSame(work.executor(), work.submissionExecutor());
            assertSame(work.executor(), work.receiptExecutor());
        } finally { work.close(); }
    }
}
