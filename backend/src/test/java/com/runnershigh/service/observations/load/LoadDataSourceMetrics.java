package com.runnershigh.service.observations.load;

import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.AbstractDataSource;

/**
 * Test-only forwarding boundary. Measures all application JDBC executions; never interprets elapsed
 * JDBC as lock wait.
 */
public final class LoadDataSourceMetrics extends AbstractDataSource {
    private final DataSource delegate;
    private volatile String phase = "setup";
    private final Map<String, Counters> counters = new ConcurrentHashMap<>();

    private static final class Counters {
        final LongAdder calls = new LongAdder(),
                nanos = new LongAdder(),
                rows = new LongAdder(),
                failures = new LongAdder(),
                batchStatements = new LongAdder();
    }

    public LoadDataSourceMetrics(DataSource delegate) {
        this.delegate = Objects.requireNonNull(delegate);
    }

    public void phase(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("phase");
        phase = value;
    }

    public DataSource underlying() {
        return delegate;
    }

    private Counters count(String selected, String operation, String sql) {
        return counters.computeIfAbsent(
                selected + "|" + operation + "|" + sql.replaceAll("\\s+", " ").trim(),
                k -> new Counters());
    }

    public Map<String, Object> snapshot() {
        var out = new TreeMap<String, Object>();
        counters.forEach(
                (k, v) ->
                        out.put(
                                k,
                                Map.of(
                                        "calls",
                                        v.calls.sum(),
                                        "nanos",
                                        v.nanos.sum(),
                                        "rowsIteratedOrUpdated",
                                        v.rows.sum(),
                                        "failures",
                                        v.failures.sum(),
                                        "batchLogicalStatements",
                                        v.batchStatements.sum())));
        return Map.of(
                "scope",
                "application JDBC through this DataSource; SQL execution/fetch time is not lock"
                    + " wait; no bound values logged",
                "phase",
                phase,
                "operations",
                out);
    }

    @Override
    public Connection getConnection() throws SQLException {
        return connection(delegate.getConnection());
    }

    @Override
    public Connection getConnection(String user, String password) throws SQLException {
        return connection(delegate.getConnection(user, password));
    }

    @Override
    public <T> T unwrap(Class<T> type) throws SQLException {
        if (type.isInstance(this)) return type.cast(this);
        return delegate.unwrap(type);
    }

    @Override
    public boolean isWrapperFor(Class<?> type) throws SQLException {
        return type.isInstance(this) || delegate.isWrapperFor(type);
    }

    private Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private Connection connection(Connection actual) {
        return (Connection)
                Proxy.newProxyInstance(
                        Connection.class.getClassLoader(),
                        new Class<?>[] {Connection.class},
                        (proxy, method, args) -> {
                            String name = method.getName();
                            if (name.equals("unwrap") && ((Class<?>) args[0]).isInstance(proxy))
                                return proxy;
                            if (name.equals("isWrapperFor")
                                    && ((Class<?>) args[0]).isInstance(proxy)) return true;
                            if (Set.of(
                                            "commit",
                                            "rollback",
                                            "setSavepoint",
                                            "releaseSavepoint",
                                            "setTransactionIsolation",
                                            "setAutoCommit",
                                            "close")
                                    .contains(name)) {
                                var c = count(phase, "connection." + name, "");
                                long at = System.nanoTime();
                                c.calls.increment();
                                try {
                                    return invoke(actual, method, args);
                                } catch (Throwable failure) {
                                    c.failures.increment();
                                    throw failure;
                                } finally {
                                    c.nanos.add(System.nanoTime() - at);
                                }
                            }
                            var result = invoke(actual, method, args);
                            if (result instanceof Statement statement)
                                return statement(
                                        statement,
                                        (Connection) proxy,
                                        args != null
                                                        && args.length > 0
                                                        && args[0] instanceof String text
                                                ? text
                                                : "");
                            return result;
                        });
    }

    private Statement statement(Statement actual, Connection owner, String prepared) {
        Class<?> type =
                actual instanceof CallableStatement
                        ? CallableStatement.class
                        : actual instanceof PreparedStatement
                                ? PreparedStatement.class
                                : Statement.class;
        var sets = new IdentityHashMap<ResultSet, ResultSet>();
        long[] pending = {0};
        return (Statement)
                Proxy.newProxyInstance(
                        type.getClassLoader(),
                        new Class<?>[] {type},
                        (proxy, method, args) -> {
                            String name = method.getName();
                            if (name.equals("getConnection")) return owner;
                            if (name.equals("unwrap") && ((Class<?>) args[0]).isInstance(proxy))
                                return proxy;
                            if (name.equals("isWrapperFor")
                                    && ((Class<?>) args[0]).isInstance(proxy)) return true;
                            if (name.equals("addBatch")) pending[0]++;
                            if (name.equals("clearBatch")) pending[0] = 0;
                            boolean execution = name.startsWith("execute");
                            String sql =
                                    prepared.isEmpty()
                                                    && args != null
                                                    && args.length > 0
                                                    && args[0] instanceof String text
                                            ? text
                                            : prepared;
                            String selected = phase;
                            var c = execution ? count(selected, name, sql) : null;
                            long at = execution ? System.nanoTime() : 0;
                            if (c != null) {
                                c.calls.increment();
                                if (name.contains("Batch")) {
                                    c.batchStatements.add(pending[0]);
                                    pending[0] = 0;
                                }
                            }
                            try {
                                Object result = invoke(actual, method, args);
                                if (c != null) {
                                    if (result instanceof Integer n && n > 0) c.rows.add(n);
                                    else if (result instanceof Long n && n > 0) c.rows.add(n);
                                    else if (result instanceof int[] values) {
                                        for (int n : values) if (n > 0) c.rows.add(n);
                                    } else if (result instanceof long[] values) {
                                        for (long n : values) if (n > 0) c.rows.add(n);
                                    }
                                }
                                if (result instanceof ResultSet rows)
                                    return sets.computeIfAbsent(
                                            rows,
                                            key ->
                                                    resultSet(
                                                            key,
                                                            (Statement) proxy,
                                                            count(selected, "fetch.next", sql)));
                                return result;
                            } catch (Throwable failure) {
                                if (c != null) c.failures.increment();
                                throw failure;
                            } finally {
                                if (c != null) c.nanos.add(System.nanoTime() - at);
                                if (name.equals("close")) sets.clear();
                            }
                        });
    }

    private ResultSet resultSet(ResultSet actual, Statement owner, Counters c) {
        return (ResultSet)
                Proxy.newProxyInstance(
                        ResultSet.class.getClassLoader(),
                        new Class<?>[] {ResultSet.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("getStatement")) return owner;
                            if (method.getName().equals("next")) {
                                long at = System.nanoTime();
                                c.calls.increment();
                                try {
                                    Object next = invoke(actual, method, args);
                                    if (Boolean.TRUE.equals(next)) c.rows.increment();
                                    return next;
                                } catch (Throwable failure) {
                                    c.failures.increment();
                                    throw failure;
                                } finally {
                                    c.nanos.add(System.nanoTime() - at);
                                }
                            }
                            return invoke(actual, method, args);
                        });
    }
}
