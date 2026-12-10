package com.runnershigh.service.observations;

import com.runnershigh.service.shared.StudyAdmissionMetrics;
import com.runnershigh.service.shared.StudyAdmissionMetrics.Reason;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded nonblocking body admission after authentication and CSRF. */
public final class StudyIntervalBodyFilter implements Filter {
    static final String ROUTE="/api/study-intervals";
    static final String SYNC=ROUTE+"/sync";
    static final java.util.Set<String> ROUTES=java.util.Set.of(ROUTE,SYNC,ROUTE+"/prepare");
    private static final String BODY=StudyIntervalBodyFilter.class.getName()+".body";
    private static final String DEADLINE=StudyIntervalBodyFilter.class.getName()+".deadline";
    private final StudyIntervalHttpPolicy policy;
    private final Semaphore permits;
    private final Semaphore submissionPermits;
    StudyIntervalBodyFilter(StudyIntervalHttpPolicy policy,int submissionLimit) {
        this.policy=policy;
        permits=new Semaphore(policy.maxConcurrentRequests());
        submissionPermits=submissionLimit==0?permits:new Semaphore(submissionLimit);
    }
    private static boolean submissionRoute(String path) {return ROUTE.equals(path)||SYNC.equals(path);}
    public static Object body(HttpServletRequest request) {
        var value=request.getAttribute(BODY);
        if(value==null)throw new ObservationFailure("invalid_shape","studyInterval");
        return value;
    }
    static long deadline(HttpServletRequest request) {
        if(!(request.getAttribute(DEADLINE) instanceof Long deadline))throw new IllegalStateException("temporarily_unavailable");
        return deadline;
    }
    static long remainingMillis(HttpServletRequest request) {
        long remaining=deadline(request)-System.nanoTime();
        if(remaining<=0) {StudyAdmissionMetrics.mark(request, Reason.deadline_exceeded);throw new IllegalStateException("temporarily_unavailable");}
        return Math.max(1,TimeUnit.NANOSECONDS.toMillis(remaining));
    }
    @Override public void doFilter(ServletRequest incoming,ServletResponse outgoing,FilterChain chain) throws IOException,ServletException {
        var request=(HttpServletRequest)incoming;var response=(HttpServletResponse)outgoing;
        if(!ROUTES.contains(request.getRequestURI())||!request.getMethod().equals("POST")) {
            chain.doFilter(request,response);return;
        }
        if(request.getAttribute(BODY)!=null) {
            if(expired(request)) {StudyAdmissionMetrics.mark(request, Reason.deadline_exceeded);send(response,503,"temporarily_unavailable");}
            else chain.doFilter(request,response);
            return;
        }
        if(request.getQueryString()!=null) {send(response,400,"invalid_payload");return;}
        if(request.getContentType()==null||!request.getContentType().matches("(?i)application/json(?:;\\s*charset=utf-8)?")
                ||invalidEncoding(request)) {
            send(response,415,"invalid_payload");return;
        }
        if(request.getContentLengthLong() < -1) {send(response,400,"invalid_payload");return;}
        if(request.getContentLengthLong()>policy.maxJsonBytes()) {send(response,413,"invalid_payload");return;}
        var admission=submissionRoute(request.getRequestURI())?submissionPermits:permits;
        if(!admission.tryAcquire()) {StudyAdmissionMetrics.mark(request, Reason.slots_full);send(response,503,"temporarily_unavailable");return;}
        request.setAttribute(DEADLINE,System.nanoTime()+policy.requestTimeout().toNanos());
        var released=new AtomicBoolean();Runnable release=()->{if(released.compareAndSet(false,true))admission.release();};
        AsyncContext async;
        try {async=request.startAsync(request,response);}
        catch(RuntimeException unsupported) {release.run();send(response,503,"temporarily_unavailable");return;}
        var decided=new AtomicBoolean();var finished=new AtomicBoolean();
        class Completion {
            void timeout() { fail(503, "temporarily_unavailable", Reason.deadline_exceeded); }
            void fail(int status,String reason) { fail(status, reason, null); }
            void fail(int status,String reason, Reason cause) {
                if(!finished.compareAndSet(false,true))return;decided.set(true);
                // Leave an earlier cause intact. The completion logger supplies other when none was recorded.
                if(cause != null) StudyAdmissionMetrics.mark(request, cause);
                try {send(response,status,reason);}catch(IOException ignored){}
                finally {try{async.complete();}catch(IllegalStateException ignored){}finally{release.run();}}
            }
        }
        var completion=new Completion();
        try {
            async.setTimeout(remainingMillis(request));
            async.addListener(new AsyncListener() {
                private volatile boolean workerDispatch;
                public void onComplete(AsyncEvent event) {finished.set(true);release.run();}
                public void onTimeout(AsyncEvent event) {
                    if(!workerDispatch)completion.timeout();
                }
                public void onError(AsyncEvent event) {
                    if(!workerDispatch) {
                        boolean dispatching=decided.get();
                        completion.fail(dispatching?503:400,dispatching?"temporarily_unavailable":"invalid_payload");
                    }
                }
                public void onStartAsync(AsyncEvent event) {
                    // MVC now owns timeout/error responses. Retain the admission slot until its async cycle completes.
                    workerDispatch=true;
                    event.getAsyncContext().addListener(this);
                }
            });
        }catch(RuntimeException setupFailure) {completion.fail(503,"temporarily_unavailable");return;}
        try {
            var input=request.getInputStream();var bytes=new ByteArrayOutputStream();
            input.setReadListener(new ReadListener() {
                public void onDataAvailable() throws IOException {
                    if(expired(request)) {completion.timeout();return;}
                    byte[] buffer=new byte[Math.min(4096,policy.maxJsonBytes()+1)];
                    while(!decided.get()&&input.isReady()&&!input.isFinished()) {
                        int count=input.read(buffer);if(count<=0)break;
                        if(bytes.size()+count>policy.maxJsonBytes()) {completion.fail(413,"invalid_payload");return;}
                        bytes.write(buffer,0,count);
                    }
                }
                public void onAllDataRead() {
                    if(decided.get())return;
                    if(expired(request)) {completion.timeout();return;}
                    final Object body;
                    try {
                        String decoded=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
                        if(decoded.startsWith("\uFEFF"))decoded=decoded.substring(1);
                        body=parse(request.getRequestURI(),ObservationValues.json(decoded));
                    }catch(Exception malformed) {completion.fail(400,"invalid_payload");return;}
                    if(expired(request)) {completion.timeout();return;}
                    if(decided.compareAndSet(false,true)) {
                        try {request.setAttribute(BODY,body);async.dispatch();}
                        catch(RuntimeException dispatchFailure){completion.fail(503,"temporarily_unavailable");}
                    }
                }
                public void onError(Throwable failure) {completion.fail(400,"invalid_payload");}
            });
        }catch(RuntimeException|IOException failure) {completion.fail(400,"invalid_payload");}
    }
    private static Object parse(String route,Object raw) {
        return switch(route) {
            case ROUTE -> com.runnershigh.service.intervals.StudyIntervalWire.batch(raw);
            case SYNC -> com.runnershigh.service.intervals.StudyIntervalSyncWire.submission(raw);
            case ROUTE+"/prepare" -> com.runnershigh.service.intervals.StudyIntervalSyncWire.prepareRequest(raw);
            default -> throw new ObservationFailure("invalid_shape","studyInterval");
        };
    }
    static boolean expired(HttpServletRequest request) {return !(request.getAttribute(DEADLINE) instanceof Long deadline)||deadline-System.nanoTime()<=0;}
    private static boolean invalidEncoding(HttpServletRequest request) {
        var values=request.getHeaders("Content-Encoding");
        if(values==null||!values.hasMoreElements())return false;
        String value=values.nextElement();
        return values.hasMoreElements()||!"identity".equalsIgnoreCase(value);
    }
    private static void send(HttpServletResponse response,int status,String reason) throws IOException {
        if(response.isCommitted())return;
        response.setStatus(status);response.setContentType("application/json");response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control","private, no-store");response.setHeader("X-Content-Type-Options","nosniff");
        response.getWriter().write(ObservationValues.encode(java.util.Map.of("code",reason)));
    }
}
