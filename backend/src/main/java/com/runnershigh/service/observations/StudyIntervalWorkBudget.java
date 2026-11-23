package com.runnershigh.service.observations;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.support.TaskExecutorAdapter;

/** Private policy preparation request budget, not an Executor bean or the global MVC executor. */
public final class StudyIntervalWorkBudget {
    private final ThreadPoolExecutor workers;
    private final AsyncTaskExecutor executor;
    public StudyIntervalWorkBudget(StudyIntervalHttpPolicy policy) {
        var sequence=new AtomicInteger();
        workers=new ThreadPoolExecutor(0,policy.maxConcurrentRequests(),60,TimeUnit.SECONDS,new SynchronousQueue<>(),
                work->{var thread=new Thread(work,"study-interval-"+sequence.incrementAndGet());thread.setDaemon(false);return thread;},new ThreadPoolExecutor.AbortPolicy());
        executor=new TaskExecutorAdapter(workers);
    }
    public AsyncTaskExecutor executor() {return executor;}
    @PreDestroy public void close() {workers.shutdownNow();}
}
