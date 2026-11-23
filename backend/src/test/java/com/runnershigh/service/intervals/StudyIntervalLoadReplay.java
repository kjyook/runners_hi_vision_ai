package com.runnershigh.service.intervals;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static com.runnershigh.service.aggregation.AggregationSupport.*;

/**
 * Test-only deterministic labels; reuses the real sufficient-statistics implementation, never
 * inference accuracy.
 */
public final class StudyIntervalLoadReplay {
    private StudyIntervalLoadReplay() {}

    @FunctionalInterface
    public interface SlotAction<T> {
        void accept(T value) throws Exception;
    }

    /**
     * A client-side cohort barrier. No authority context is copied across threads; each action
     * makes genuine HTTP calls.
     */
    public static final class Slots implements AutoCloseable {
        private final int concurrency, capacity;
        private final ThreadPoolExecutor executor;
        private final AtomicInteger active = new AtomicInteger(),
                maxActive = new AtomicInteger(),
                sampledMaxQueued = new AtomicInteger();
        private final LongAdder submitted = new LongAdder(),
                completed = new LongAdder(),
                queueWaitNanos = new LongAdder();
        private final AtomicLong maxQueueWaitNanos = new AtomicLong();
        private long barriers;
        private boolean closed;

        public Slots(int concurrency, int capacity) {
            if (concurrency < 1 || concurrency > 64 || capacity < 1 || capacity > 1000)
                throw new IllegalArgumentException("invalid_load_client_bound");
            this.concurrency = concurrency;
            this.capacity = capacity;
            var ids = new AtomicInteger();
            executor =
                    concurrency == 1
                            ? null
                            : new ThreadPoolExecutor(
                                    concurrency,
                                    concurrency,
                                    0,
                                    TimeUnit.MILLISECONDS,
                                    new ArrayBlockingQueue<>(capacity),
                                    r -> new Thread(r, "load-http-client-" + ids.incrementAndGet()),
                                    new ThreadPoolExecutor.AbortPolicy());
        }

        private <T> void perform(T value, SlotAction<T> action, long queuedAt) throws Exception {
            long wait = System.nanoTime() - queuedAt;
            queueWaitNanos.add(wait);
            maxQueueWaitNanos.accumulateAndGet(wait, Math::max);
            maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                action.accept(value);
            } finally {
                active.decrementAndGet();
                completed.increment();
            }
        }

        public synchronized <T> void run(List<T> cohort, SlotAction<T> action) throws Exception {
            if (closed) throw new IllegalStateException("load_client_executor_closed");
            if (cohort.size() > capacity)
                throw new IllegalArgumentException("load_client_cohort_bound");
            var futures = new ArrayList<Future<?>>();
            Throwable failure = null;
            try {
                for (T value : cohort) {
                    long queuedAt = System.nanoTime();
                    submitted.increment();
                    if (executor == null) {
                        try {
                            perform(value, action, queuedAt);
                        } catch (Throwable e) {
                            if (failure == null) failure = e;
                        }
                    } else {
                        futures.add(
                                executor.submit(
                                        () -> {
                                            perform(value, action, queuedAt);
                                            return null;
                                        }));
                        sampledMaxQueued.accumulateAndGet(executor.getQueue().size(), Math::max);
                    }
                }
                // Drain every submitted member before advancing the shared virtual clock, STOP, or
                // report phase.
                for (var future : futures)
                    try {
                        future.get();
                    } catch (ExecutionException e) {
                        if (failure == null) failure = e.getCause();
                    }
                barriers++;
            } catch (InterruptedException e) {
                for (var f : futures) f.cancel(true);
                Thread.currentThread().interrupt();
                throw e;
            }
            if (failure instanceof Exception e) throw e;
            if (failure instanceof Error e) throw e;
            if (failure != null) throw new IllegalStateException(failure);
        }

        public synchronized Map<String, Object> snapshot() {
            return map(
                    "configuredConcurrency",
                    concurrency,
                    "cohortCapacity",
                    capacity,
                    "queueCapacity",
                    executor == null ? 0 : capacity,
                    "completedSlotBarriers",
                    barriers,
                    "submittedClientTasks",
                    submitted.sum(),
                    "completedClientTasks",
                    completed.sum(),
                    "maxActiveClientTasks",
                    maxActive.get(),
                    "sampledMaxQueuedClientTasksAtSubmission",
                    sampledMaxQueued.get(),
                    "sumClientQueueWaitNanos",
                    queueWaitNanos.sum(),
                    "maxClientQueueWaitNanos",
                    maxQueueWaitNanos.get(),
                    "scope",
                    "client executor backlog; not server admission queue or Hikari wait");
        }

        @Override
        public synchronized void close() throws InterruptedException {
            closed = true;
            if (executor == null) return;
            executor.shutdown();
            try {
                if (!executor.awaitTermination(40, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                    if (!executor.awaitTermination(40, TimeUnit.SECONDS))
                        throw new IllegalStateException("load_client_tasks_not_drained");
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
                throw e;
            }
        }
    }

    public static Map<String, Object> semanticVector() {
        try {
            var scenario =
                    object(
                            json(
                                    java.nio.file.Files.readString(
                                            java.nio.file.Path.of(
                                                    "test/support/device-first-load/replay-scenario.json"))));
            var seconds = (List<?>) scenario.get("vectorSeconds");
            var codes = seconds.stream().map(v -> code(countValue(v) * 1000)).toList();
            if (!canonical(codes).equals(canonical(scenario.get("vectorCodes"))))
                throw new IllegalStateException("load_scenario_vector_mismatch");
            var vector = map("seconds", seconds, "codes", codes);
            return map("seconds", seconds, "codes", codes, "sha256", manifestHash(vector));
        } catch (java.io.IOException missing) {
            throw new IllegalStateException(missing);
        }
    }

    public static int code(long relativeMs) {
        return new int[] {84, 117, 121, 242}[(int) ((relativeMs / 120000) % 4)];
    }

    public static List<long[]> windows(long anchor, long end, long periodStart) {
        var out = new ArrayList<long[]>();
        for (long left = anchor; left < end; ) {
            long right = Math.min(end, periodStart + ((left - periodStart) / 900000 + 1) * 900000);
            out.add(new long[] {left, right});
            left = right;
        }
        return out;
    }

    public static Map<String, Object> batch(
            Map<String, Object> scope,
            Map<String, Object> period,
            Map<String, Object> policy,
            Map<String, Object> clock,
            String id,
            long anchor,
            long left,
            long right,
            Integer firstCode) {
        long cadence = countValue(policy.get("cadenceMs")),
                first = ceil(left - anchor, cadence),
                after = ceil(right - anchor, cadence);
        var runs = new ArrayList<Map<String, Object>>();
        for (long ordinal = first; ordinal < after; ordinal++) {
            long at = anchor + ordinal * cadence;
            int code = ordinal == 0 && firstCode != null ? firstCode : code(ordinal * cadence);
            if (!runs.isEmpty() && countValue(runs.getLast().get("code")) == code) {
                var last = runs.getLast();
                last.put("count", countValue(last.get("count")) + 1);
                last.put("stepMs", cadence);
            } else
                runs.add(
                        new LinkedHashMap<>(
                                map(
                                        "firstAt",
                                        iso(at),
                                        "stepMs",
                                        0,
                                        "firstSlotOrdinal",
                                        ordinal,
                                        "count",
                                        1,
                                        "status",
                                        "eligible",
                                        "code",
                                        code,
                                        "captured",
                                        true,
                                        "received",
                                        true,
                                        "targetEligible",
                                        true,
                                        "compatible",
                                        true,
                                        "authorizedPhoneStudy",
                                        false,
                                        "contiguousToPrevious",
                                        ordinal > 0,
                                        "historyOriginKnown",
                                        ordinal == 0,
                                        "exclusionReasons",
                                        List.of())));
        }
        long knownPresence =
                runs.stream()
                        .filter(
                                r ->
                                        !"unknown"
                                                .equals(
                                                        StudyIntervalWire.factors(
                                                                        countValue(r.get("code")))
                                                                .get("person_visible")))
                        .mapToLong(r -> countValue(r.get("count")))
                        .sum();
        var header =
                new LinkedHashMap<>(
                        map(
                                "schemaVersion",
                                1,
                                "mode",
                                "interval-v1",
                                "batchId",
                                "batch-" + id,
                                "intervalId",
                                "interval-" + id,
                                "revision",
                                1,
                                "previousRevisionHash",
                                null,
                                "scope",
                                scope,
                                "period",
                                period,
                                "window",
                                map("start", iso(left), "end", iso(right)),
                                "policy",
                                policy,
                                "clock",
                                clock,
                                "coverage",
                                map(
                                        "expectedFirstSlotOrdinal",
                                        first,
                                        "expectedObservations",
                                        after - first,
                                        "expectedCapturedObservations",
                                        after - first,
                                        "coveredPresenceObservations",
                                        knownPresence),
                                "sessionState",
                                "observed",
                                "candidates",
                                List.of(),
                                "limitations",
                                List.of()));
        header.put("runs", runs);
        header.put("summary", StudyIntervalWire.summarize(header, runs));
        return StudyIntervalWire.batch(header);
    }

    private static long ceil(long a, long b) {
        return a / b + (a % b == 0 ? 0 : 1);
    }
}
