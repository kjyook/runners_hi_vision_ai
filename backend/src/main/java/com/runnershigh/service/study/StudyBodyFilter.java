package com.runnershigh.service.study;

import com.runnershigh.service.shared.StudyAdmissionMetrics;
import com.runnershigh.service.shared.StudyAdmissionMetrics.Reason;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/** Nonblocking bounded body collection: an incomplete body never invokes the domain service. */
public final class StudyBodyFilter implements Filter {
    private static final String BODY=StudyBodyFilter.class.getName()+".body";
    private static final String DEADLINE=StudyBodyFilter.class.getName()+".deadline";
    static final String END_ROUTE="/api/study/session/end";
    static final String END_RECEIPT_ROUTE=END_ROUTE+"/receipt";
    private static final Set<String> ROUTES=Set.of("/api/study/session/read","/api/study/session/commands",END_ROUTE,END_RECEIPT_ROUTE);
    private final StudyPolicy policy;
    private final Semaphore permits;
    private final StudyEndQueuePolicy endPolicy;
    private final Semaphore endPermits;
    StudyBodyFilter(StudyPolicy policy) { this(policy, new StudyEndQueuePolicy(false,1,Duration.ofSeconds(1))); }
    StudyBodyFilter(StudyPolicy policy,StudyEndQueuePolicy endPolicy) {
        this.policy=policy;
        this.permits=new Semaphore(policy.maxConcurrentRequests());
        this.endPolicy=endPolicy;
        this.endPermits=new Semaphore(endPolicy.maxRequests());
    }
    public static Object body(HttpServletRequest request) { var value=request.getAttribute(BODY);if(value==null)throw StudyFailure.invalid();return value; }
    public static long remainingMillis(HttpServletRequest request) {
        if(!(request.getAttribute(DEADLINE) instanceof Long deadline))throw StudyFailure.dependency();
        long remaining=deadline-System.nanoTime();if(remaining<=0) {StudyAdmissionMetrics.mark(request, Reason.deadline_exceeded); throw StudyFailure.dependency();}
        return Math.max(1,TimeUnit.NANOSECONDS.toMillis(remaining));
    }
    @Override public void doFilter(ServletRequest incoming,ServletResponse outgoing,FilterChain chain) throws IOException,ServletException {
        var request=(HttpServletRequest)incoming;var response=(HttpServletResponse)outgoing;
        if(!ROUTES.contains(request.getRequestURI())||!request.getMethod().equals("POST")||request.getAttribute(BODY)!=null) { chain.doFilter(request,response);return; }
        if(request.getQueryString()!=null) { send(response,400,"invalid_payload");return; }
        if(request.getContentType()==null
                ||!request.getContentType().matches("(?i)application/json(?:;\\s*charset=utf-8)?")
                ||(request.getHeader("Content-Encoding")!=null&&!request.getHeader("Content-Encoding").equals("identity"))) { send(response,415,"invalid_payload");return; }
        if(request.getContentLengthLong()>policy.maxJsonBytes()) { send(response,413,"invalid_payload");return; }
        boolean queuedEnd=endPolicy.enabled()&&END_ROUTE.equals(request.getRequestURI());
        Semaphore budget=queuedEnd?endPermits:permits;
        Duration timeout=queuedEnd?endPolicy.timeout():policy.requestTimeout();
        if(!budget.tryAcquire()) { StudyAdmissionMetrics.mark(request, Reason.slots_full); send(response,503,"dependency_failure");return; }
        request.setAttribute(DEADLINE,System.nanoTime()+timeout.toNanos());
        var released=new AtomicBoolean();Runnable release=()->{if(released.compareAndSet(false,true))budget.release();};
        AsyncContext async;
        try { async=request.startAsync(request,response); }
        catch(RuntimeException unsupported) { release.run();send(response,503,"dependency_failure");return; }
        var decided=new AtomicBoolean();var finished=new AtomicBoolean();
        class Completion {
            void fail(int status,String reason) {
                if(!finished.compareAndSet(false,true))return;decided.set(true);
                try { send(response,status,reason); }catch(IOException ignored){}finally { try{async.complete();}catch(IllegalStateException ignored){} }
            }
        }
        var completion=new Completion();
        async.setTimeout(timeout.toMillis());
        async.addListener(new AsyncListener() {
            public void onComplete(AsyncEvent event) { finished.set(true);release.run(); }
            public void onTimeout(AsyncEvent event) { StudyAdmissionMetrics.mark(request, Reason.deadline_exceeded); completion.fail(503,"dependency_failure"); }
            public void onError(AsyncEvent event) { completion.fail(decided.get()?503:400,decided.get()?"dependency_failure":"invalid_payload"); }
            public void onStartAsync(AsyncEvent event) { event.getAsyncContext().addListener(this); }
        });
        try {
            var input=request.getInputStream();var bytes=new ByteArrayOutputStream();
            input.setReadListener(new ReadListener() {
                public void onDataAvailable() throws IOException {
                    byte[] buffer=new byte[Math.min(4096,policy.maxJsonBytes()+1)];
                    while(!decided.get()&&input.isReady()&&!input.isFinished()) {
                        int count=input.read(buffer);if(count<0)break;
                        if(bytes.size()+count>policy.maxJsonBytes()) { completion.fail(400,"invalid_payload");return; }
                        bytes.write(buffer,0,count);
                    }
                }
                public void onAllDataRead() {
                    if(decided.get())return;
                    try {
                        String decoded=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
                        if(decoded.startsWith("\uFEFF"))decoded=decoded.substring(1);
                        Object body=StudyWire.freeze(StudyWire.object(StudyWire.json(decoded)));
                        if(decided.compareAndSet(false,true)) { request.setAttribute(BODY,body);async.dispatch(); }
                    }catch(Exception malformed) { completion.fail(400,"invalid_payload"); }
                }
                public void onError(Throwable failure) { completion.fail(400,"invalid_payload"); }
            });
        }catch(RuntimeException|IOException failure) { completion.fail(400,"invalid_payload"); }
    }
    private static void send(HttpServletResponse response,int status,String reason) throws IOException {
        if(response.isCommitted())return;
        response.setStatus(status);response.setContentType("application/json");response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control","private, no-store");response.setHeader("X-Content-Type-Options","nosniff");response.getWriter().write(StudyWire.encode(StudyWire.failure(reason)));
    }
    @Configuration(proxyBeanMethods=false)
    public static class Registration {
        @Bean FilterRegistrationBean<StudyBodyFilter> studyBodyBoundary(StudyPolicy policy, StudyEndQueuePolicy endPolicy) {
            var registration=new FilterRegistrationBean<>(new StudyBodyFilter(policy,endPolicy));registration.setAsyncSupported(true);
            registration.setDispatcherTypes(DispatcherType.REQUEST,DispatcherType.ASYNC);
            registration.addUrlPatterns("/api/study/session/*");
            // After Spring Security/session filters: failed authentication/CSRF never consumes a body slot.
            registration.setOrder(Ordered.LOWEST_PRECEDENCE-100);return registration;
        }
    }
}
