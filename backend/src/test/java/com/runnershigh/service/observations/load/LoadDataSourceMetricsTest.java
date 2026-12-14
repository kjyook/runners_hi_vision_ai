package com.runnershigh.service.observations.load;

import com.runnershigh.service.intervals.StudyIntervalLoadReplay;
import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.AbstractDataSource;
import static org.junit.jupiter.api.Assertions.*;

class LoadDataSourceMetricsTest {
    @Test
    void fourClientsAreBoundedAndEveryVirtualSlotDrainsBeforeTheNext() throws Exception {
        var entered = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        var seen = new ConcurrentHashMap<Integer, AtomicInteger>();
        var caller = Executors.newSingleThreadExecutor();
        try (var slots = new StudyIntervalLoadReplay.Slots(4, 10)) {
            var work =
                    caller.submit(
                            () -> {
                                slots.run(
                                        java.util.stream.IntStream.range(0, 10).boxed().toList(),
                                        i -> {
                                            entered.countDown();
                                            if (!release.await(5, TimeUnit.SECONDS))
                                                throw new IllegalStateException(
                                                        "test_release_missing");
                                            seen.computeIfAbsent(i, k -> new AtomicInteger())
                                                    .incrementAndGet();
                                        });
                                return null;
                            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertFalse(
                        work.isDone(),
                        "a virtual clock boundary must wait for every outstanding client");
                assertTrue(seen.isEmpty(), "the first four clients are still in flight");
            } finally {
                release.countDown();
            }
            work.get(5, TimeUnit.SECONDS);
            assertEquals(10, seen.size());
            assertTrue(seen.values().stream().allMatch(n -> n.get() == 1));
            slots.run(
                    List.of(10),
                    i -> {
                        assertEquals(10, seen.size(), "previous slot has settled");
                        seen.put(i, new AtomicInteger(1));
                    });
            var measured = slots.snapshot();
            assertEquals(4L, measured.get("maxActiveClientTasks"));
            assertEquals(11L, measured.get("completedClientTasks"));
            assertEquals(2L, measured.get("completedSlotBarriers"));
            assertTrue(
                    ((Number) measured.get("sampledMaxQueuedClientTasksAtSubmission")).intValue()
                            <= 10);
        } finally {
            release.countDown();
            caller.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void failedClientStillDrainsCohortAndDefaultOneStaysOnCaller() throws Exception {
        var completed = new AtomicInteger();
        try (var slots = new StudyIntervalLoadReplay.Slots(4, 10)) {
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            slots.run(
                                    List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9),
                                    i -> {
                                        completed.incrementAndGet();
                                        if (i == 0)
                                            throw new IllegalStateException("fixture_http_failure");
                                    }));
            assertEquals(10, completed.get());
            assertEquals(10L, slots.snapshot().get("completedClientTasks"));
        }
        var caller = Thread.currentThread();
        var serial = new StudyIntervalLoadReplay.Slots(1, 1);
        try (serial) {
            serial.run(List.of(1), i -> assertSame(caller, Thread.currentThread()));
            assertEquals(0L, serial.snapshot().get("queueCapacity"));
            assertThrows(IllegalArgumentException.class, () -> serial.run(List.of(1, 2), i -> {}));
        }
        assertThrows(IllegalStateException.class, () -> serial.run(List.of(1), i -> {}));
        try (var expanded = new StudyIntervalLoadReplay.Slots(5, 10)) {
            assertEquals(5L, expanded.snapshot().get("configuredConcurrency"));
        }
        assertThrows(
                IllegalArgumentException.class, () -> new StudyIntervalLoadReplay.Slots(65, 10));
    }

    @SuppressWarnings("unchecked")
    static <T> T fake(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler);
    }

    @Test
    void forwardsTransactionsBatchResultsRowsAndFailuresWithoutKeepingBoundValues()
            throws Exception {
        var closes = new AtomicInteger();
        var next = new AtomicInteger();
        var rows =
                fake(
                        ResultSet.class,
                        (p, m, a) ->
                                m.getName().equals("next") ? next.incrementAndGet() <= 2 : null);
        var statement =
                fake(
                        PreparedStatement.class,
                        (p, m, a) ->
                                switch (m.getName()) {
                                    case "executeQuery" -> rows;
                                    case "executeBatch" -> new int[] {1, 1};
                                    case "executeUpdate" -> throw new SQLException("fixture");
                                    case "close" -> {
                                        closes.incrementAndGet();
                                        yield null;
                                    }
                                    default -> null;
                                });
        var connection =
                fake(
                        Connection.class,
                        (p, m, a) -> m.getName().equals("prepareStatement") ? statement : null);
        DataSource source =
                new AbstractDataSource() {
                    public Connection getConnection() {
                        return connection;
                    }

                    public Connection getConnection(String u, String p) {
                        return connection;
                    }
                };
        var metrics = new LoadDataSourceMetrics(source);
        assertSame(metrics, metrics.unwrap(LoadDataSourceMetrics.class));
        metrics.phase("intake");
        try (var c = metrics.getConnection();
                var s = c.prepareStatement("SELECT secret FROM fixture WHERE password=?")) {
            s.setString(1, "not-for-logs");
            assertSame(c, s.getConnection());
            try (var r = s.executeQuery()) {
                assertSame(s, r.getStatement());
                assertTrue(r.next());
                assertTrue(r.next());
                assertFalse(r.next());
            }
            s.addBatch();
            s.addBatch();
            assertArrayEquals(new int[] {1, 1}, s.executeBatch());
            assertThrows(SQLException.class, s::executeUpdate);
            c.commit();
            c.rollback();
        }
        String result = metrics.snapshot().toString();
        assertTrue(result.contains("batchLogicalStatements=2"));
        assertTrue(result.contains("rowsIteratedOrUpdated=2"));
        assertTrue(result.contains("connection.commit"));
        assertTrue(result.contains("connection.rollback"));
        assertTrue(result.contains("failures=1"));
        assertFalse(result.contains("not-for-logs"));
        assertEquals(1, closes.get());
    }
}
