package com.runnershigh.service.evidence;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import static com.runnershigh.service.observations.ObservationValues.*;

final class EvidenceMetadataBodyFilter implements Filter {
    static final String LOCAL="/api/evidence/local", REQUESTS="/api/evidence/requests", RECEIPT="/api/evidence/receipt";
    private static final String BODY=EvidenceMetadataBodyFilter.class.getName()+".body";
    private final EvidenceUploadHttpPolicy limits;
    private final Semaphore slots;

    EvidenceMetadataBodyFilter(EvidenceUploadHttpPolicy limits) {
        this.limits=limits;
        slots=new Semaphore(limits.maxConcurrentUploads());
    }

    static Map<String,Object> body(HttpServletRequest request) {
        return object(request.getAttribute(BODY));
    }

    @Override public void doFilter(ServletRequest incoming, ServletResponse outgoing, FilterChain chain)
            throws IOException, ServletException {
        var request=(HttpServletRequest)incoming;
        var response=(HttpServletResponse)outgoing;
        if(!"POST".equals(request.getMethod())||request.getAttribute(BODY)!=null){
            chain.doFilter(incoming,outgoing);
            return;
        }
        String type=request.getContentType(),encoding=request.getHeader("Content-Encoding");
        if(request.getQueryString()!=null){send(response,400);return;}
        if(type==null||!type.matches("(?i)application/json(?:;\\s*charset=utf-8)?")||encoding!=null&&!"identity".equalsIgnoreCase(encoding)){
            send(response,415);return;
        }
        int max=limits.maxImageBytes();
        if(request.getContentLengthLong()>max){send(response,413);return;}
        if(!slots.tryAcquire()){send(response,503);return;}
        final AsyncContext async;
        try{async=request.startAsync(request,response);}
        catch(RuntimeException unsupported){slots.release();send(response,503);return;}
        var decided=new AtomicBoolean();
        var finished=new AtomicBoolean();
        class Completion {
            void fail(int status){
                if(!finished.compareAndSet(false,true))return;
                decided.set(true);
                try{send(response,status);}catch(IOException ignored){}
                finally{try{async.complete();}catch(IllegalStateException ignored){}}
            }
        }
        var completion=new Completion();
        async.addListener(new AsyncListener(){
            public void onComplete(AsyncEvent event){finished.set(true);slots.release();}
            public void onTimeout(AsyncEvent event){completion.fail(503);}
            public void onError(AsyncEvent event){completion.fail(decided.get()?503:400);}
            public void onStartAsync(AsyncEvent event){event.getAsyncContext().addListener(this);}
        });
        async.setTimeout(limits.timeout().toMillis());
        try {
            var input=request.getInputStream();
            var bytes=new ByteArrayOutputStream();
            input.setReadListener(new ReadListener(){
                public void onDataAvailable() throws IOException {
                    byte[] buffer=new byte[Math.min(max+1,4096)];
                    while(!decided.get()&&input.isReady()&&!input.isFinished()){
                        int count=input.read(buffer);
                        if(count<0)break;
                        if(count>max-bytes.size()){completion.fail(413);return;}
                        bytes.write(buffer,0,count);
                    }
                }
                public void onAllDataRead(){
                    if(decided.get())return;
                    try{
                        var body=copy(json(bytes.toByteArray()));
                        if(decided.compareAndSet(false,true)){
                            request.setAttribute(BODY,body);
                            async.dispatch();
                        }
                    }catch(RuntimeException invalid){completion.fail(400);}
                }
                public void onError(Throwable failure){completion.fail(400);}
            });
        }catch(IOException|RuntimeException failure){completion.fail(400);}
    }

    private static void send(HttpServletResponse response,int status) throws IOException {
        if(response.isCommitted())return;
        var error=StudentEvidenceController.error(status);
        response.setStatus(status);
        error.getHeaders().forEach((name,values)->values.forEach(value->response.addHeader(name,value)));
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(encode(error.getBody()));
    }
}
