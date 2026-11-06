package com.runnershigh.service.study;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.support.TaskExecutorAdapter;
import org.springframework.stereotype.Component;

/** Not an Executor bean: this budget is private to study requests, not global MVC execution. */
@Component
public final class StudyWorkBudget {
    private final ThreadPoolExecutor workers;
    private final AsyncTaskExecutor executor;
    public StudyWorkBudget(StudyPolicy policy) {
        var sequence=new AtomicInteger();
        workers=new ThreadPoolExecutor(0,policy.maxConcurrentRequests(),60,TimeUnit.SECONDS,new SynchronousQueue<>(),
                work->{var thread=new Thread(work,"study-command-"+sequence.incrementAndGet());thread.setDaemon(false);return thread;},new ThreadPoolExecutor.AbortPolicy());
        executor=new TaskExecutorAdapter(workers);
    }
    public AsyncTaskExecutor executor() { return executor; }
    @PreDestroy public void close() { workers.shutdownNow(); }
}
