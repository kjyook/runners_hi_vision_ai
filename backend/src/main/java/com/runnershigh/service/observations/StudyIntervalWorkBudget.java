package com.runnershigh.service.observations;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.concurrent.*;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.support.TaskExecutorAdapter;

/** Private interval work pools. MQ submissions and receipt reads have independent bounded queues. */
public final class StudyIntervalWorkBudget {
    private static final int MAX_BUFFERED_SUBMISSIONS = 256;
    private final ThreadPoolExecutor workers;
    private final ThreadPoolExecutor submitWorkers;
    private final ThreadPoolExecutor receiptWorkers;
    private final AsyncTaskExecutor executor;
    private final AsyncTaskExecutor submitExecutor;
    private final AsyncTaskExecutor receiptExecutor;
    private final Duration requestTimeout;
    private final int submissionLimit;

    StudyIntervalWorkBudget(StudyIntervalHttpPolicy policy, int submissionLimit, int submitConcurrency) {
        if (submissionLimit < 0 || submissionLimit > MAX_BUFFERED_SUBMISSIONS || submitConcurrency < 0
                || submitConcurrency > submissionLimit || (submissionLimit > 0 && submitConcurrency == 0)) {
            throw new IllegalArgumentException("invalid_study_interval_submission_budget");
        }
        this.submissionLimit = submissionLimit;
        requestTimeout = policy.requestTimeout();
        workers = pool(0, policy.maxConcurrentRequests(), new SynchronousQueue<>(), "study-interval-");
        executor = new TaskExecutorAdapter(workers);
        if (submissionLimit == 0) {
            submitWorkers = null;
            receiptWorkers = null;
            submitExecutor = executor;
            receiptExecutor = executor;
        } else {
            // The body filter caps total HTTP submissions, from reading the body through writing
            // the response. The bounded queue also caps tasks whose HTTP requests timed out.
            submitWorkers = bufferedPool(submitConcurrency, submissionLimit, "study-interval-submit-");
            int readConcurrency = Math.min(submitConcurrency, policy.maxConcurrentRequests());
            receiptWorkers = bufferedPool(readConcurrency, submissionLimit, "study-interval-receipt-");
            submitExecutor = new TaskExecutorAdapter(submitWorkers);
            receiptExecutor = new TaskExecutorAdapter(receiptWorkers);
        }
    }

    private static ThreadPoolExecutor bufferedPool(int workers, int capacity, String threadName) {
        var pool = pool(workers, workers, new ArrayBlockingQueue<>(capacity), threadName);
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private static ThreadPoolExecutor pool(int core, int max, BlockingQueue<Runnable> queue, String threadName) {
        return new ThreadPoolExecutor(core, max, 60, TimeUnit.SECONDS, queue,
                Thread.ofPlatform().daemon(false).name(threadName, 1).factory(), new ThreadPoolExecutor.AbortPolicy());
    }

    AsyncTaskExecutor executor() { return executor; }
    AsyncTaskExecutor submissionExecutor() { return submitExecutor; }
    AsyncTaskExecutor receiptExecutor() { return receiptExecutor; }
    int submissionLimit() { return submissionLimit; }
    Duration requestTimeout() { return requestTimeout; }

    @PreDestroy public void close() {
        workers.shutdownNow();
        if (submitWorkers != null) submitWorkers.shutdownNow();
        if (receiptWorkers != null) receiptWorkers.shutdownNow();
    }
}
