package com.runnershigh.service.observations;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.core.task.support.TaskExecutorAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.mysql.MySQLContainer;
import static com.runnershigh.service.observations.ObservationValues.map;

/** Disposable observer. Uses a separate DB connection and passive AMQP declarations. */
final class IntervalLimitProbe implements AutoCloseable {
    private static final List<String> LANES = List.of("interval", "end", "live");
    private static final String PREFIX = "rhv.end-report-fixture.";
    private final HikariDataSource pool;
    private final MySQLContainer mysql;
    private final java.sql.Connection observer;
    private final Connection broker;
    private final Channel queues;
    private final Channel trace;
    private final Semaphore slots;
    private final int capacity;
    private final ThreadPoolExecutor workers;
    private final TaskExecutorAdapter executor;
    private final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor();
    private final Queue<Long> acquireNs = new ConcurrentLinkedQueue<>();
    private final Queue<Long> workWaitNs = new ConcurrentLinkedQueue<>();
    private final List<Map<String,Object>> samples = new ArrayList<>();
    private final Map<String,Map<ByteBuffer,Deque<Long>>> waiting = new HashMap<>();
    private final Map<String,Integer> tracedPublishes = new TreeMap<>(), tracedDeliveries = new TreeMap<>();
    private final Map<String,Long> initialLocks;
    private final long initialMysqlCpu, initialCpu, initialTime;
    private volatile boolean active;
    private ScheduledFuture<?> sampling;
    private static final com.sun.management.OperatingSystemMXBean OS =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

    IntervalLimitProbe(HikariDataSource pool, MySQLContainer mysql, GenericContainer<?> rabbit,
            StudyIntervalWorkBudget budget, Semaphore slots) throws Exception {
        this.mysql = mysql;
        this.pool = pool;
        this.slots = slots;
        this.capacity = budget.submissionLimit();
        workers = (ThreadPoolExecutor) Objects.requireNonNull(ReflectionTestUtils.getField(budget, "submitWorkers"));
        executor = (TaskExecutorAdapter)budget.submissionExecutor();
        executor.setTaskDecorator(task -> {
            long enqueued = System.nanoTime();
            return () -> {
                if (active) workWaitNs.add(System.nanoTime() - enqueued);
                task.run();
            };
        });
        pool.setMetricsTrackerFactory((name, stats) -> new IMetricsTracker() {
            @Override public void recordConnectionAcquiredNanos(long nanos) {
                if (active) acquireNs.add(nanos);
            }
        });
        observer = DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        var factory = new ConnectionFactory();
        factory.setHost(rabbit.getHost());
        factory.setPort(rabbit.getMappedPort(5672));
        factory.setUsername("ends");
        factory.setPassword("fixture-only");
        broker = factory.newConnection("limit-comparison-observer");
        queues = broker.createChannel();
        trace = broker.createChannel();
        String queue = trace.queueDeclare().getQueue();
        for (String lane : LANES) {
            waiting.put(lane, new HashMap<>());
            trace.queueBind(queue, "amq.rabbitmq.trace", "deliver." + PREFIX + lane);
        }
        trace.queueBind(queue, "amq.rabbitmq.trace", "publish.#");
        var traceOn = rabbit.execInContainer("rabbitmqctl", "trace_on");
        if (traceOn.getExitCode() != 0) throw new IllegalStateException("RabbitMQ trace setup failed");
        trace.basicConsume(queue, true, (tag, delivery) -> {
            String event = delivery.getEnvelope().getRoutingKey();
            boolean published = event.startsWith("publish.");
            String route;
            if (published) {
                var keys = delivery.getProperties().getHeaders().get("routing_keys");
                if (!(keys instanceof List<?> list) || list.isEmpty()) return;
                route = list.getFirst().toString();
            } else route = event.substring("deliver.".length());
            if (!route.startsWith(PREFIX)) return;
            String lane = route.substring(PREFIX.length());
            synchronized (waiting) {
                var byBody = waiting.get(lane);
                if (byBody == null) return;
                var key = ByteBuffer.wrap(delivery.getBody());
                if (published) {
                    tracedPublishes.merge(lane, 1, Integer::sum);
                    byBody.computeIfAbsent(key, ignored -> new ArrayDeque<>()).add(System.nanoTime());
                } else {
                    tracedDeliveries.merge(lane, 1, Integer::sum);
                    var times = byBody.get(key);
                    if (times != null && !times.isEmpty()) {
                        times.removeFirst();
                        if (times.isEmpty()) byBody.remove(key);
                    }
                }
            }
        }, tag -> {});
        initialLocks = locks();
        initialMysqlCpu = mysqlCpu();
        initialCpu = OS.getProcessCpuTime();
        initialTime = System.nanoTime();
    }

    void start() {
        active = true;
        sampling = sampler.scheduleWithFixedDelay(() -> {
            try { sample(); }
            catch (Exception failure) { throw new IllegalStateException("server sampling failed", failure); }
        }, 0, 100, TimeUnit.MILLISECONDS);
    }

    private synchronized void sample() throws Exception {
        long now = System.nanoTime();
        var ready = new TreeMap<String,Integer>();
        var age = new TreeMap<String,Long>();
        for (var lane : LANES) {
            ready.put(lane, queues.queueDeclarePassive(PREFIX + lane).getMessageCount());
            synchronized (waiting) {
                long oldest = waiting.get(lane).values().stream().mapToLong(Deque::getFirst).min().orElse(now);
                age.put(lane, Math.max(0L, now - oldest) / 1_000_000);
            }
        }
        samples.add(map("ms", (now - initialTime) / 1_000_000, "slots", capacity - slots.availablePermits(),
                "workQueue", workers.getQueue().size(), "dbPending", pool.getHikariPoolMXBean().getThreadsAwaitingConnection(),
                "rabbitReady", ready, "oldestTracedReadyMs", age));
    }

    private Map<String, Long> locks() throws Exception {
        var result = new TreeMap<String, Long>();
        try (var statement = observer.createStatement(); var rows = statement.executeQuery(
                "SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits','Innodb_row_lock_time')")) {
            while (rows.next()) result.put(rows.getString(1), rows.getLong(2));
        }
        if (result.size() != 2) throw new IllegalStateException("missing InnoDB lock counters");
        return result;
    }

    private long mysqlCpu() throws Exception {
        var result = mysql.execInContainer("cat", "/sys/fs/cgroup/cpu.stat");
        for (var line : result.getStdout().lines().toList()) {
            if (line.startsWith("usage_usec ")) return Long.parseLong(line.substring(11).trim());
        }
        throw new IllegalStateException("missing MySQL container CPU counter");
    }

    Map<String,Object> finish() throws Exception {
        active = false;
        if (sampling.isDone()) sampling.get();
        sampling.cancel(false);
        sampler.shutdown();
        if (!sampler.awaitTermination(10,TimeUnit.SECONDS)) throw new IllegalStateException("sampler timeout");
        long elapsed = System.nanoTime() - initialTime;
        long cpu = OS.getProcessCpuTime() - initialCpu;
        long mysqlUsed = mysqlCpu() - initialMysqlCpu;
        var lockDelta = locks();
        initialLocks.forEach((k,v) -> lockDelta.compute(k, (key,end) -> end-v));
        synchronized (waiting) {
            return map("samples", List.copyOf(samples), "dbAcquireUs", micros(acquireNs), "workerWaitUs", micros(workWaitNs),
                    "rowLockDelta", lockDelta, "jvmCpuPctOneCore", 100.0 * cpu / elapsed,
                    "mysqlCpuPctOneCore", 100000.0 * mysqlUsed / elapsed,
                    "tracePublishes", Map.copyOf(tracedPublishes), "traceDeliveries", Map.copyOf(tracedDeliveries),
                    "maxHeapBytes", Runtime.getRuntime().maxMemory(), "jvmArguments",
                    ManagementFactory.getRuntimeMXBean().getInputArguments().stream().filter(s -> s.startsWith("-X")).toList(),
                    "dbPool", pool.getMaximumPoolSize(), "dbTimeoutMs", pool.getConnectionTimeout(),
                    "workers", workers.getMaximumPoolSize(), "limit", capacity);
        }
    }

    private static Map<String,Object> micros(Collection<Long> values) {
        var list = values.stream().sorted().toList();
        if (list.isEmpty()) throw new IllegalStateException("empty timing sample");
        return map("n",list.size(), "p50",list.get((list.size()-1)/2)/1000.0,
                "p95",list.get((int)Math.ceil(list.size()*.95)-1)/1000.0, "max",list.getLast()/1000.0);
    }

    @Override public void close() throws Exception {
        active = false;
        sampler.shutdownNow();
        executor.setTaskDecorator(null);
        broker.close();
        observer.close();
    }
}
