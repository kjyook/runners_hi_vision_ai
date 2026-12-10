package com.runnershigh.service.observations;

import java.net.HttpCookie;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.utility.MountableFile;
import static com.runnershigh.service.observations.ObservationValues.*;

/** The private run directory holds synthetic Testcontainers data for the duration of one series. */
final class IntervalLimitFixture {
    private static final String DB = "study_interval_http";
    private static final String DUMP = "/tmp/rhv-limit-fixture.sql";
    private final Path dbFile, clientsFile;

    IntervalLimitFixture(Path directory, int students) {
        dbFile = directory.resolve(students + "-fixture.sql");
        clientsFile = directory.resolve(students + "-clients.json");
    }

    boolean prepared() { return Files.isRegularFile(clientsFile) && Files.isRegularFile(dbFile); }

    void save(MySQLContainer mysql, Map<String,Object> clients) throws Exception {
        if (!DB.equals(mysql.getDatabaseName())) throw new IllegalArgumentException("unexpected fixture database");
        // Data only. Schema and migrations come from a new application on each run.
        var command = "exec mysqldump -utest -pfixture-only --single-transaction --no-create-info --skip-triggers "
                + "--replace --skip-add-locks --skip-disable-keys --hex-blob --set-gtid-purged=OFF --no-tablespaces "
                + "--ignore-table=study_interval_http.flyway_schema_history study_interval_http > " + DUMP;
        if (mysql.execInContainer("sh", "-c", command).getExitCode() != 0)
            throw new IllegalStateException("could not snapshot synthetic fixture");
        mysql.copyFileFromContainer(DUMP, dbFile.toString());
        Files.writeString(clientsFile, encode(clients));
    }

    Map<String,Object> restore(MySQLContainer mysql) throws Exception {
        if (!DB.equals(mysql.getDatabaseName())) throw new IllegalArgumentException("unexpected fixture database");
        mysql.copyFileToContainer(MountableFile.forHostPath(dbFile), DUMP);
        var list = mysql.execInContainer("mysql","-utest","-pfixture-only","--batch","--skip-column-names",DB,"-e","SHOW TABLES");
        if (list.getExitCode()!=0) throw new IllegalStateException("cannot enumerate fresh fixture tables");
        var clear = new StringBuilder("SET FOREIGN_KEY_CHECKS=0;\n");
        for (var table : list.getStdout().lines().toList()) {
            if (table.equals("flyway_schema_history")) continue;
            if (!table.matches("[a-zA-Z0-9_]+")) throw new IllegalStateException("unexpected fixture table");
            clear.append("DELETE FROM ").append(table).append(";\n");
        }
        var reset = mysql.execInContainer("sh","-c",
                "(printf '%s' \"$1\" && cat " + DUMP + ") | mysql -utest -pfixture-only " + DB, "reset-fixture", clear.toString());
        if (reset.getExitCode()!=0) throw new IllegalStateException("cannot restore disposable fixture: " + reset.getStderr());
        return object(json(Files.readString(clientsFile)));
    }

    static List<Map<String,Object>> cookies(CaptureClockHttpIntegrationTest.Client client) {
        var result = new ArrayList<Map<String,Object>>();
        for (var cookie : client.cookies().getCookieStore().getCookies()) {
            result.add(map("name", cookie.getName(), "value", cookie.getValue(), "domain", cookie.getDomain(),
                    "path", cookie.getPath(), "version", cookie.getVersion(), "secure", cookie.getSecure()));
        }
        return result;
    }

    static CaptureClockHttpIntegrationTest.Active device(CaptureClockHttpIntegrationTest http, Map<String,Object> row) {
        var client = http.client();
        var uri = URI.create("http://127.0.0.1:" + http.port);
        for (Object raw : (List<?>)row.get("cookies")) {
            var c = object(raw);
            var cookie = new HttpCookie((String)c.get("name"), (String)c.get("value"));
            cookie.setVersion(((Number)c.get("version")).intValue());
            cookie.setPath((String)c.get("path"));
            cookie.setDomain((String)c.get("domain"));
            cookie.setSecure((boolean)c.get("secure"));
            client.cookies().getCookieStore().add(uri, cookie);
        }
        return new CaptureClockHttpIntegrationTest.Active(client, (String)row.get("device"), (String)row.get("session"));
    }
}
