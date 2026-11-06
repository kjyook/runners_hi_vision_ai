package com.runnershigh.service.reports;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Function;

/** Explicit shared bounded worker budget. A timed-out noncooperative provider retains its slot until
 * it actually exits, so retries cannot create unbounded threads or a hidden work queue. */
public final class ReportEvidenceCalls implements AutoCloseable {
    public static final class Cancellation {
        private final long deadline;
        private final AtomicBoolean cancelled=new AtomicBoolean();
        private volatile Thread thread;
        private final CompletableFuture<Object> result=new CompletableFuture<>();
        private Cancellation(long deadline){this.deadline=deadline;}
        public boolean isCancelled(){return cancelled.get()||deadline-System.nanoTime()<=0;}
        public void throwIfCancelled(){if(isCancelled())throw new IllegalStateException("evidence_timeout");}
        private void cancel(){cancelled.set(true);result.completeExceptionally(new IllegalStateException("evidence_timeout"));Thread running=thread;if(running!=null)running.interrupt();}
    }
    private final ThreadPoolExecutor executor;
    private final Semaphore slots;
    private final Set<Cancellation> active=ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed=new AtomicBoolean();
    public ReportEvidenceCalls(int maxConcurrentCalls){
        if(maxConcurrentCalls<1||maxConcurrentCalls>1000)throw new IllegalArgumentException("invalid_evidence_call_budget");
        slots=new Semaphore(maxConcurrentCalls);var ids=new AtomicInteger();
        executor=new ThreadPoolExecutor(maxConcurrentCalls,maxConcurrentCalls,30,TimeUnit.SECONDS,new SynchronousQueue<>(),r->{var t=new Thread(r,"report-evidence-"+ids.incrementAndGet());t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
    }
    public Object run(long timeoutMs,Function<Cancellation,Object> operation){
        Objects.requireNonNull(operation);if(timeoutMs<1||timeoutMs>2147483647L)throw new IllegalArgumentException("invalid_evidence_timeout");
        if(closed.get()||!slots.tryAcquire())throw new IllegalStateException("evidence_call_budget_unavailable");
        var cancellation=new Cancellation(System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs));active.add(cancellation);
        try{executor.execute(()->{
            cancellation.thread=Thread.currentThread();
            try{cancellation.throwIfCancelled();Object value=operation.apply(cancellation);cancellation.throwIfCancelled();cancellation.result.complete(value);}
            catch(Throwable failed){cancellation.result.completeExceptionally(failed);}
            finally{cancellation.thread=null;active.remove(cancellation);slots.release();}
        });}catch(RejectedExecutionException denied){active.remove(cancellation);slots.release();throw new IllegalStateException("evidence_call_budget_unavailable");}
        try{long remaining=cancellation.deadline-System.nanoTime();if(remaining<=0)throw new TimeoutException();return cancellation.result.get(remaining,TimeUnit.NANOSECONDS);}
        catch(InterruptedException interrupted){cancellation.cancel();Thread.currentThread().interrupt();throw new IllegalStateException("evidence_timeout");}
        catch(TimeoutException timeout){cancellation.cancel();throw new IllegalStateException("evidence_timeout");}
        catch(ExecutionException failed){throw new IllegalStateException("evidence_call_failed");}
    }
    @Override public void close(){if(closed.compareAndSet(false,true)){for(var cancellation:active)cancellation.cancel();executor.shutdownNow();}}
}
