package com.runnershigh.service.evidence;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Nonblocking image admission. Register after Security/CSRF only when a real Admission provider exists.
 * No automatic Bean/filter/controller registration, no arbitrary file or URL input. */
public final class EvidenceUploadBodyFilter implements Filter {
    public static final String ROUTE="/api/evidence/content";
    private static final String PAYLOAD=EvidenceUploadBodyFilter.class.getName()+".payload";
    private static final String DEADLINE=EvidenceUploadBodyFilter.class.getName()+".deadline";
    @FunctionalInterface public interface Admission {
        /** Current authenticated session, exact device proof, requested binding and selection before any stream read. */
        Permit authorize(HttpServletRequest request);
    }
    public record Permit(Map<String,Object> request) {
        public Permit {
            request=EvidenceWire.request(request);
            if(member(request.get("status"),"ready","expired"))throw new IllegalArgumentException("invalid_upload_permit");
        }
        @Override public String toString(){return "EvidenceUploadPermit[private]";}
    }
    public record Payload(Permit permit,byte[] bytes) {
        public Payload {Objects.requireNonNull(permit);bytes=bytes.clone();if(bytes.length!=countValue(permit.request().get("byteSize")))throw new IllegalArgumentException("invalid_upload_body");}
        @Override public byte[] bytes(){return bytes.clone();}
        @Override public String toString(){return "EvidenceUploadPayload[private]";}
    }
    public static final class AdmissionFailure extends RuntimeException {
        private final int status;
        public AdmissionFailure(int status){super("evidence_upload_denied");if(!java.util.Set.of(400,401,403,409,410,413,415,503).contains(status))throw new IllegalArgumentException("invalid_admission_failure");this.status=status;}
        public int status(){return status;}
    }
    private final EvidenceUploadHttpPolicy policy;
    private final Admission admission;
    private final Clock clock;
    private final LongSupplier nanos;
    private final Semaphore permits;
    public EvidenceUploadBodyFilter(EvidenceUploadHttpPolicy policy,Admission admission,Clock clock){this(policy,admission,clock,System::nanoTime);}
    EvidenceUploadBodyFilter(EvidenceUploadHttpPolicy policy,Admission admission,Clock clock,LongSupplier nanos){
        this.policy=Objects.requireNonNull(policy);this.admission=Objects.requireNonNull(admission);this.clock=Objects.requireNonNull(clock);this.nanos=Objects.requireNonNull(nanos);permits=new Semaphore(policy.maxConcurrentUploads());
    }
    public static Payload payload(HttpServletRequest request){if(request.getAttribute(PAYLOAD) instanceof Payload result)return result;throw new IllegalStateException("evidence_upload_not_admitted");}
    public long remainingMillis(HttpServletRequest request){
        if(!(request.getAttribute(DEADLINE) instanceof Long deadline))throw new IllegalStateException("evidence_upload_not_admitted");
        long left=deadline-nanos.getAsLong();if(left<=0)throw new IllegalStateException("evidence_upload_expired");return Math.max(1,TimeUnit.NANOSECONDS.toMillis(left));
    }
    private static boolean single(HttpServletRequest request,String name){var values=request.getHeaders(name);return values==null||Collections.list(values).size()<=1;}
    private boolean unexpired(Permit permit){return clock.instant().isBefore(Instant.parse((String)permit.request().get("expiresAt")));}
    @Override public void doFilter(ServletRequest incoming,ServletResponse outgoing,FilterChain chain)throws IOException,ServletException {
        var request=(HttpServletRequest)incoming;var response=(HttpServletResponse)outgoing;
        if(!ROUTE.equals(request.getRequestURI())||!"POST".equals(request.getMethod())){chain.doFilter(request,response);return;}
        if(request.getAttribute(PAYLOAD) instanceof Payload payload){
            if(!unexpired(payload.permit())){send(response,410);return;}if(remainingOrZero(request)<=0){send(response,503);return;}chain.doFilter(request,response);return;
        }
        long deadline=nanos.getAsLong()+policy.timeout().toNanos();
        if(request.getQueryString()!=null||!single(request,"Content-Type")||!single(request,"Content-Length")||!single(request,"Content-Encoding")){send(response,400);return;}
        String mime=request.getContentType(),encoding=request.getHeader("Content-Encoding");
        if(!java.util.Set.of("image/jpeg","image/png","image/webp").contains(mime==null?"":mime.toLowerCase(java.util.Locale.ROOT))
                ||encoding!=null&&!"identity".equalsIgnoreCase(encoding)){send(response,415);return;}
        if(request.getContentLengthLong()>policy.maxImageBytes()){send(response,413);return;}
        // Keep the bounded slot through authentication, body admission, domain execution and completion.
        if(!permits.tryAcquire()){send(response,503);return;}
        var released=new AtomicBoolean();Runnable release=()->{if(released.compareAndSet(false,true))permits.release();};
        final Permit permit;
        try {
            permit=Objects.requireNonNull(admission.authorize(request));
            if(!unexpired(permit)){release.run();send(response,410);return;}
            if(deadline-nanos.getAsLong()<=0){release.run();send(response,503);return;}
            long expected=countValue(permit.request().get("byteSize"));
            if(expected>policy.maxImageBytes()){release.run();send(response,413);return;}
            if(!mime.equalsIgnoreCase((String)permit.request().get("mimeType"))){release.run();send(response,415);return;}
            if(request.getContentLengthLong()>=0&&request.getContentLengthLong()!=expected){release.run();send(response,400);return;}
        }catch(AdmissionFailure denied){release.run();send(response,denied.status());return;}
        catch(RuntimeException unavailable){release.run();send(response,503);return;}
        request.setAttribute(DEADLINE,deadline);
        final AsyncContext async;
        try{async=request.startAsync(request,response);}catch(RuntimeException unsupported){release.run();send(response,503);return;}
        var decided=new AtomicBoolean();var finished=new AtomicBoolean();
        class Completion {
            void fail(int status){if(!finished.compareAndSet(false,true))return;decided.set(true);try{send(response,status);}catch(IOException ignored){}finally{try{async.complete();}catch(IllegalStateException ignored){}}}
            boolean current(){if(finished.get()||decided.get())return false;if(!unexpired(permit)){fail(410);return false;}if(deadline-nanos.getAsLong()<=0){fail(503);return false;}return true;}
        }
        var completion=new Completion();
        async.setTimeout(Math.max(1,TimeUnit.NANOSECONDS.toMillis(Math.max(1,deadline-nanos.getAsLong()))));
        async.addListener(new AsyncListener(){
            public void onComplete(AsyncEvent event){finished.set(true);release.run();}
            public void onTimeout(AsyncEvent event){completion.fail(503);}
            public void onError(AsyncEvent event){completion.fail(decided.get()?503:400);}
            public void onStartAsync(AsyncEvent event){event.getAsyncContext().addListener(this);}
        });
        try{
            var input=request.getInputStream();var bytes=new ByteArrayOutputStream();int expected=(int)countValue(permit.request().get("byteSize"));
            input.setReadListener(new ReadListener(){
                public void onDataAvailable()throws IOException {
                    byte[] buffer=new byte[Math.min(8192,expected+1)];
                    while(completion.current()&&input.isReady()&&!input.isFinished()){
                        int count=input.read(buffer);if(count<0)break;
                        if(count>expected-bytes.size()){completion.fail(413);return;}bytes.write(buffer,0,count);
                    }
                }
                public void onAllDataRead(){
                    if(!completion.current())return;
                    if(bytes.size()!=expected){completion.fail(400);return;}
                    if(decided.compareAndSet(false,true)){
                        request.setAttribute(PAYLOAD,new Payload(permit,bytes.toByteArray()));
                        try{async.dispatch();}catch(RuntimeException failed){completion.fail(503);}
                    }
                }
                public void onError(Throwable failure){completion.fail(400);}
            });
        }catch(RuntimeException|IOException failure){completion.fail(400);}
    }
    private long remainingOrZero(HttpServletRequest request){try{return remainingMillis(request);}catch(RuntimeException expired){return 0;}}
    private static void send(HttpServletResponse response,int status)throws IOException {
        if(response.isCommitted())return;response.setStatus(status);response.setContentType("application/json");response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control","private, no-store");response.setHeader("X-Content-Type-Options","nosniff");
        String reason=status==401||status==403?"unauthorized":status==503?"dependency_failure":status==410?"request_unavailable":status==409?"receipt_available":"invalid_payload";
        response.getWriter().write(encode(map("status",status==503?"retryable_error":status==409?"conflict":"rejected","reason",reason)));
    }
}
