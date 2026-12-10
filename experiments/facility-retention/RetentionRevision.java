package com.runnershigh.service.retention;

import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;

/** One class loader for the alternate revision, sharing the test DB and the JDBC driver. */
final class RetentionRevision extends URLClassLoader {
    static final String NAMESPACE = "com.runnershigh.service.retention.";
    RetentionRevision(Path alternateClasses) throws Exception {
        super(new URL[] {alternateClasses.toUri().toURL(), location(FacilityRetentionBenchmark.class),
                location(StudyRetentionJob.class)}, FacilityRetentionBenchmark.class.getClassLoader());
        var cleanup = loadClass(NAMESPACE + "StudyRetentionCleanup");
        if (!location(cleanup).equals(alternateClasses.toUri().toURL())) {
            throw new IllegalArgumentException("Original cleanup class missing from " + alternateClasses);
        }
    }

    private static URL location(Class<?> type) {
        return type.getProtectionDomain().getCodeSource().getLocation();
    }

    @Override
    protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (!name.startsWith(NAMESPACE)) return super.loadClass(name, resolve);
        Class<?> type = findLoadedClass(name);
        if (type == null) type = findClass(name);
        if (resolve) resolveClass(type);
        return type;
    }

    void measure(String mode, int scale, int batch, int workers, String variant, int round, int order,
            HikariDataSource pool) throws Exception {
        var entry = loadClass(NAMESPACE + "FacilityRetentionBenchmark").getMethod("measureRevision",
                String.class, int.class, int.class, int.class, String.class, int.class, int.class, HikariDataSource.class);
        try {
            entry.invoke(null, mode, scale, batch, workers, variant, round, order, pool);
        } catch (InvocationTargetException wrapper) {
            if (wrapper.getCause() instanceof Exception failure) throw failure;
            if (wrapper.getCause() instanceof Error failure) throw failure;
            throw wrapper;
        }
    }
}
