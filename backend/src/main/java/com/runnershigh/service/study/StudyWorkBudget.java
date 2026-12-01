package com.runnershigh.service.study;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.support.TaskExecutorAdapter;
import org.springframework.stereotype.Component;

/** Not an Executor bean: this budget is private to study requests, not global MVC execution. */
@Component
public final class StudyWorkBudget {
    private final ThreadPoolExecutor workers;
    private final ThreadPoolExecutor endPublishers;
    private final AsyncTaskExecutor executor;
    private final AsyncTaskExecutor endExecutor;
    public StudyWorkBudget(StudyPolicy policy) { this(policy,new StudyEndQueuePolicy(false,1,Duration.ofSeconds(1))); }
    @Autowired StudyWorkBudget(StudyPolicy policy, StudyEndQueuePolicy endPolicy) {
        var sequence=new AtomicInteger();
        workers=new ThreadPoolExecutor(0,policy.maxConcurrentRequests(),60,TimeUnit.SECONDS,new SynchronousQueue<>(),
                work->{var thread=new Thread(work,"study-command-"+sequence.incrementAndGet());thread.setDaemon(false);return thread;},new ThreadPoolExecutor.AbortPolicy());
        executor=new TaskExecutorAdapter(workers);
        endPublishers=new ThreadPoolExecutor(0,endPolicy.maxRequests(),60,TimeUnit.SECONDS,new SynchronousQueue<>(),
                Thread.ofVirtual().name("study-end-admission-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
        endExecutor=new TaskExecutorAdapter(endPublishers);
    }
    public AsyncTaskExecutor executor() { return executor; }
    AsyncTaskExecutor endExecutor() { return endExecutor; }
    @PreDestroy public void close() { workers.shutdownNow(); endPublishers.shutdownNow(); }
}
