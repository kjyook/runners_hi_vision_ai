package com.runnershigh.service.observations;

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
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/** Bounded nonblocking body admission after authentication/CSRF, before metadata intake. */
public final class ObservationIntakeBodyFilter implements Filter {
    private static final java.util.Set<String> ROUTES=java.util.Set.of("/api/observations/captures","/api/observations/analyses","/api/observations/capture-settings",CapturePlanEventController.ROUTE);
    private static final String BODY=ObservationIntakeBodyFilter.class.getName()+".body";
    private static final String DEADLINE=ObservationIntakeBodyFilter.class.getName()+".deadline";
    private final ObservationIntakeHttpPolicy policy;
    private final Semaphore permits;
    ObservationIntakeBodyFilter(ObservationIntakeHttpPolicy policy) {this.policy=policy;permits=new Semaphore(policy.maxConcurrentRequests());}
    public static Object body(HttpServletRequest request) {
        var value=request.getAttribute(BODY);
        if(value==null)throw new ObservationFailure("invalid_shape","observationIntake");
        return value;
    }
    public static long remainingMillis(HttpServletRequest request) {
        if(!(request.getAttribute(DEADLINE) instanceof Long deadline))throw new IllegalStateException("dependency_failure");
        long remaining=deadline-System.nanoTime();
        if(remaining<=0)throw new IllegalStateException("dependency_failure");
        return Math.max(1,TimeUnit.NANOSECONDS.toMillis(remaining));
    }
    @Override public void doFilter(ServletRequest incoming,ServletResponse outgoing,FilterChain chain) throws IOException,ServletException {
        var request=(HttpServletRequest)incoming;var response=(HttpServletResponse)outgoing;
        if(!ROUTES.contains(request.getRequestURI())||!request.getMethod().equals("POST")||request.getAttribute(BODY)!=null) {
            chain.doFilter(request,response);return;
        }
        if(request.getQueryString()!=null) {send(response,400,"invalid_payload");return;}
        if(request.getContentType()==null||!request.getContentType().matches("(?i)application/json(?:;\\s*charset=utf-8)?")
                ||(request.getHeader("Content-Encoding")!=null&&!request.getHeader("Content-Encoding").equals("identity"))) {
            send(response,415,"invalid_payload");return;
        }
        if(request.getContentLengthLong()>policy.maxJsonBytes()) {send(response,413,"invalid_payload");return;}
        if(!permits.tryAcquire()) {send(response,503,"dependency_failure");return;}
        request.setAttribute(DEADLINE,System.nanoTime()+policy.requestTimeout().toNanos());
        var released=new AtomicBoolean();Runnable release=()->{if(released.compareAndSet(false,true))permits.release();};
        AsyncContext async;
        try {async=request.startAsync(request,response);}
        catch(RuntimeException unsupported) {release.run();send(response,503,"dependency_failure");return;}
        var decided=new AtomicBoolean();var finished=new AtomicBoolean();
        class Completion {
            void fail(int status,String reason) {
                if(!finished.compareAndSet(false,true))return;decided.set(true);
                try {send(response,status,reason);}catch(IOException ignored){}
                finally {try{async.complete();}catch(IllegalStateException ignored){}}
            }
        }
        var completion=new Completion();
        async.setTimeout(policy.requestTimeout().toMillis());
        async.addListener(new AsyncListener() {
            public void onComplete(AsyncEvent event) {finished.set(true);release.run();}
            public void onTimeout(AsyncEvent event) {completion.fail(503,"dependency_failure");}
            public void onError(AsyncEvent event) {completion.fail(decided.get()?503:400,decided.get()?"dependency_failure":"invalid_payload");}
            public void onStartAsync(AsyncEvent event) {event.getAsyncContext().addListener(this);}
        });
        try {
            var input=request.getInputStream();var bytes=new ByteArrayOutputStream();
            input.setReadListener(new ReadListener() {
                public void onDataAvailable() throws IOException {
                    byte[] buffer=new byte[Math.min(4096,policy.maxJsonBytes()+1)];
                    while(!decided.get()&&input.isReady()&&!input.isFinished()) {
                        int count=input.read(buffer);if(count<0)break;
                        if(bytes.size()+count>policy.maxJsonBytes()) {completion.fail(400,"invalid_payload");return;}
                        bytes.write(buffer,0,count);
                    }
                }
                public void onAllDataRead() {
                    if(decided.get())return;
                    try {
                        String decoded=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
                        if(decoded.startsWith("\uFEFF"))decoded=decoded.substring(1);
                        Object body=ObservationValues.copy(ObservationValues.json(decoded));
                        if(decided.compareAndSet(false,true)) {request.setAttribute(BODY,body);async.dispatch();}
                    }catch(Exception malformed) {completion.fail(400,"invalid_payload");}
                }
                public void onError(Throwable failure) {completion.fail(400,"invalid_payload");}
            });
        }catch(RuntimeException|IOException failure) {completion.fail(400,"invalid_payload");}
    }
    private static void send(HttpServletResponse response,int status,String reason) throws IOException {
        if(response.isCommitted())return;
        response.setStatus(status);response.setContentType("application/json");response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control","private, no-store");response.setHeader("X-Content-Type-Options","nosniff");
        response.getWriter().write(ObservationValues.encode(ObservationIntakeErrors.failure(reason)));
    }
    @Configuration(proxyBeanMethods=false)
    public static class Registration {
        @Bean FilterRegistrationBean<ObservationIntakeBodyFilter> observationIntakeBodyBoundary(ObservationIntakeHttpPolicy policy,
                ObjectProvider<ObservationIntakeService> legacy) {
            return registration(policy,legacy.getIfAvailable()!=null);
        }

        static FilterRegistrationBean<ObservationIntakeBodyFilter> registration(ObservationIntakeHttpPolicy policy,boolean legacy) {
            var registration=new FilterRegistrationBean<>(new ObservationIntakeBodyFilter(policy));registration.setAsyncSupported(true);
            registration.setDispatcherTypes(DispatcherType.REQUEST,DispatcherType.ASYNC);
            var routes=ROUTES.stream().filter(path->legacy||!(path.equals("/api/observations/captures")||path.equals("/api/observations/analyses")));
            registration.addUrlPatterns(routes.toArray(String[]::new));
            // Authentication and CSRF failures must not consume a metadata body/admission slot.
            registration.setOrder(Ordered.LOWEST_PRECEDENCE-100);return registration;
        }
    }
}
