package com.runnershigh.service.evidence;

import com.runnershigh.service.access.AccessDecision;
import com.runnershigh.service.access.DirectoryTransactions;
import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.reports.MysqlReportPublicationRepository;
import com.runnershigh.service.reports.ReportJobRegistry;
import com.runnershigh.service.reports.ReportJobTransactions;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.evidence.EvidenceMetadata.blob;
import static com.runnershigh.service.evidence.EvidenceMetadata.key;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class EvidenceRetentionMysqlTest {
    @Container static final MySQLContainer MYSQL =
            new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902")
                    .withCommand("--skip-log-bin").withDatabaseName("evidence_retention")
                    .withUsername("test").withPassword("test");

    private static final String FACILITY = "facility-a";
    private static final String CONTENT_HASH = (String) new EvidenceAcquisitionKernelTest.Fixture(
            EvidenceKernelFileIntegrationTest.PNG).binding.get("contentHash");
    private static final List<String> REPORT_TABLES = List.of("rhv_report_day", "rhv_report_bundle", "rhv_report_student",
            "rhv_report_slot", "rhv_report_evidence_selection", "rhv_report_evidence_intent");

    private static HikariDataSource datasource;
    private static JdbcTemplate jdbc;
    private static DataSourceTransactionManager manager;

    @TempDir Path temporary;
    private Path root;
    private FileEvidenceBlobStore blobs;
    private EvidenceAcquisitionKernelTest.MutableClock clock;
    private MysqlEvidenceRetentionRepository repository;

    @BeforeAll static void setupDatabase() {
        var config = new HikariConfig();
        config.setJdbcUrl(MYSQL.getJdbcUrl());
        config.setUsername(MYSQL.getUsername());
        config.setPassword(MYSQL.getPassword());
        config.setMaximumPoolSize(4);
        datasource = new HikariDataSource(config);
        jdbc = new JdbcTemplate(datasource);
        manager = new DataSourceTransactionManager(datasource);
        Flyway.configure().dataSource(datasource).target("44").load().migrate();
    }

    @AfterAll static void closeDatabase() {
        if (datasource != null) datasource.close();
    }

    @BeforeEach void reset() throws IOException {
        jdbc.update("DELETE FROM rhv_evidence_request");
        jdbc.update("DELETE FROM rhv_evidence_asset");
        for (String table : REPORT_TABLES.reversed()) jdbc.update("DELETE FROM " + table);
        clock = new EvidenceAcquisitionKernelTest.MutableClock();
        root = temporary.toRealPath().resolve("evidence");
        blobs = new FileEvidenceBlobStore(root, clock, 4096);
        repository = new MysqlEvidenceRetentionRepository(jdbc, manager);
    }

    @Test void exactExpiryPhysicallyDeletesAndPreservesReadyRequestAndPublishedReport() throws Exception {
        String reportId = publishReport();
        var asset = seed("asset-a", FACILITY, reportId);
        var outOfScope = seed("asset-foreign", "facility-b", "foreign-report");
        var requests = jdbc.queryForList("SELECT * FROM rhv_evidence_request ORDER BY request_id");
        var reports = reportSnapshot();
        var batch = new EvidenceRetentionService(repository, blobs, clock, FACILITY, 2);
        var expiry = Instant.parse(asset.serverExpiresAt());

        clock.current = Instant.parse(asset.storedAt()).plusSeconds(3600);
        assertEquals(0, batch.runOnce().scanned(), "request TTL cannot delete a valid asset");
        assertEquals("available", state("asset-a"));
        clock.current = expiry.minusMillis(1);
        assertEquals(0, batch.runOnce().scanned());
        try (var lease = blobs.open(asset)) {
            assertArrayEquals(EvidenceKernelFileIntegrationTest.PNG, lease.bytes());
        }
        clock.current = expiry;
        assertEquals("expired", assertThrows(EvidenceBlobStore.Failure.class, () -> blobs.open(asset)).code());
        assertEquals(new EvidenceRetentionService.Result(1, 1, 0, 0, 0), batch.runOnce());
        assertFalse(Files.exists(image(asset)));
        assertEquals("deleted", state("asset-a"));
        var tombstone = blobs.inspect(asset.binding());
        assertEquals("deleted", tombstone.state());
        assertEquals(asset.storedAt(), tombstone.storedAt());
        assertEquals(asset.serverExpiresAt(), tombstone.serverExpiresAt());
        assertEquals(tombstone, put(blobs, asset.binding()));
        assertEquals("available", state("asset-foreign"));
        assertTrue(Files.exists(image(outOfScope)));
        assertEquals(requests, jdbc.queryForList("SELECT * FROM rhv_evidence_request ORDER BY request_id"));
        assertEquals(reports, reportSnapshot());
    }

    @Test void databaseFinalizeFailureRetriesAfterFileDeletion() {
        var asset = seed("asset-a", FACILITY, "report-a");
        var batch = new EvidenceRetentionService(repository, blobs, clock, FACILITY, 1);
        clock.current = Instant.parse(asset.serverExpiresAt());
        jdbc.execute("""
                CREATE TRIGGER reject_evidence_finalize BEFORE UPDATE ON rhv_evidence_asset FOR EACH ROW
                BEGIN
                    IF NEW.state = 'deleted' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'fixture'; END IF;
                END
                """);
        try {
            var result = batch.runOnce();
            assertEquals(1, result.retry() + result.failed());
            assertEquals("expired", state("asset-a"));
            assertFalse(Files.exists(image(asset)));
            assertEquals("deleted", blobs.inspect(asset.binding()).state());
        } finally {
            jdbc.execute("DROP TRIGGER reject_evidence_finalize");
        }
        assertEquals(1, batch.runOnce().deleted());
        assertEquals("deleted", state("asset-a"));
        assertEquals("ready", jdbc.queryForObject("SELECT state FROM rhv_evidence_request", String.class));
    }

    @Test void storageInterruptionLeavesExpiredMetadataAndResumesWithOriginalReceipt() {
        var asset = seed("asset-a", FACILITY, "report-a");
        var failOnce = new AtomicBoolean(true);
        var instrumented = new FileEvidenceBlobStore(root, clock, 4096, checkpoint -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            if ("after_image_delete".equals(checkpoint) && failOnce.getAndSet(false)) {
                throw new IllegalStateException("fixture_interruption");
            }
        });
        var batch = new EvidenceRetentionService(repository, instrumented, clock, FACILITY, 1);
        clock.current = Instant.parse(asset.serverExpiresAt());
        assertEquals(1, batch.runOnce().retry());
        assertEquals("expired", state("asset-a"));
        assertFalse(Files.exists(image(asset)));
        assertEquals("deleting", blobs.inspect(asset.binding()).state());
        assertEquals(1, batch.runOnce().deleted());
        assertEquals("deleted", state("asset-a"));
        assertEquals(asset.serverExpiresAt(), blobs.inspect(asset.binding()).serverExpiresAt());
    }

    @Test void busyFirstLeaseDoesNotStarveNextAssetAndWorkersDoNotDuplicateFinalization() throws Exception {
        var first = seed("asset-a", FACILITY, "report-a");
        var second = seed("asset-b", FACILITY, "report-b");
        var batch = new EvidenceRetentionService(repository, blobs, clock, FACILITY, 1);
        try (var lease = blobs.open(first)) {
            clock.current = Instant.parse(first.serverExpiresAt());
            assertEquals(1, batch.runOnce().retry());
            assertEquals("expired", state("asset-a"));
            assertTrue(Files.exists(image(first)));
            assertEquals(1, batch.runOnce().deleted());
            assertFalse(Files.exists(image(second)));
        }
        var other = new EvidenceRetentionService(new MysqlEvidenceRetentionRepository(jdbc, manager),
                new FileEvidenceBlobStore(root, clock, 4096), clock, FACILITY, 1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var a = workers.submit(batch::runOnce);
            var b = workers.submit(other::runOnce);
            assertEquals(1, a.get(10, TimeUnit.SECONDS).deleted() + b.get(10, TimeUnit.SECONDS).deleted());
        }
        assertFalse(Files.exists(image(first)));
        assertEquals("deleted", state("asset-a"));
        assertEquals(2L, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_evidence_request WHERE state='ready'", Long.class));
    }

    @Test void restoredOldFilesStayUnreadableWithCurrentOrRestoredDatabaseMetadata() throws Exception {
        var asset = seed("asset-a", FACILITY, "report-a");
        var file = image(asset);
        var savedReceipt = Files.readAllBytes(file.resolveSibling("receipt.json"));
        var savedRow = jdbc.queryForMap("SELECT state,record_json,blob_json FROM rhv_evidence_asset WHERE asset_id='asset-a'");
        var batch = new EvidenceRetentionService(repository, blobs, clock, FACILITY, 1);
        clock.current = Instant.parse(asset.serverExpiresAt());
        assertEquals(1, batch.runOnce().deleted());

        for (boolean restoreDatabase : List.of(false, true)) {
            if (restoreDatabase) {
                jdbc.update("UPDATE rhv_evidence_asset SET state=?,record_json=?,blob_json=? WHERE asset_id='asset-a'",
                        savedRow.get("state"), savedRow.get("record_json"), savedRow.get("blob_json"));
            }
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.write(file, EvidenceKernelFileIntegrationTest.PNG);
            Files.write(file.resolveSibling("receipt.json"), savedReceipt);
            assertTrue(Files.exists(file));
            assertEquals("expired", assertThrows(EvidenceBlobStore.Failure.class, () -> blobs.open(asset)).code());
            if (restoreDatabase) assertEquals(1, batch.runOnce().deleted());
            else {
                assertEquals(0, batch.runOnce().scanned());
                assertEquals(1, batch.reconcileOnce().scanned());
                assertEquals(0, batch.reconcileOnce().scanned(), "recovery scan reaches a distinct end");
            }
            assertFalse(Files.exists(file));
            assertEquals("deleted", state("asset-a"));
            var replay = put(blobs, asset.binding());
            assertEquals("deleted", replay.state());
            assertEquals(asset.storedAt(), replay.storedAt());
            assertEquals(asset.serverExpiresAt(), replay.serverExpiresAt());
        }
    }

    @Test void internalEntryPointRunsOnlyInOptedInLocalProfile() throws Exception {
        for (String profile : List.of("production", "local")) {
            try (var context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().setActiveProfiles(profile);
                if ("production".equals(profile)) {
                    TestPropertyValues.of("rhv.evidence-retention.enabled=true").applyTo(context);
                }
                context.register(DevelopmentEvidenceRetentionConfiguration.class);
                context.refresh();
                assertTrue(context.getBeansOfType(EvidenceRetentionService.class).isEmpty());
            }
        }
        var asset = seed("asset-a", FACILITY, "report-a");
        var image = image(asset);
        var receipt = image.resolveSibling("receipt.json");
        var availableReceipt = Files.readAllBytes(receipt);
        clock.current = Instant.parse(asset.serverExpiresAt());
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().setActiveProfiles("local");
            TestPropertyValues.of("spring.flyway.target=44", "rhv.evidence-retention.enabled=true", "rhv.evidence-retention.facility-id=" + FACILITY,
                    "rhv.evidence-retention.batch-size=1", "rhv.evidence-retention.interval-ms=60000",
                    "rhv.evidence.private-root=" + root, "rhv.evidence.max-image-bytes=4096").applyTo(context);
            context.registerBean(JdbcTemplate.class, () -> jdbc);
            context.registerBean(PlatformTransactionManager.class, () -> manager);
            context.registerBean(Clock.class, () -> clock);
            context.register(DevelopmentEvidenceRetentionConfiguration.class);
            context.refresh();
            var batch = context.getBean(DevelopmentEvidenceRetentionConfiguration.RetentionBatch.class);
            batch.run();
            assertFalse(Files.exists(image));
            assertEquals("deleted", state("asset-a"));
            var deletedReceipt = Files.readAllBytes(receipt);

            for (byte[] restoredReceipt : List.of(availableReceipt, deletedReceipt)) {
                Files.write(receipt, restoredReceipt);
                Files.createFile(image, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                Files.write(image, EvidenceKernelFileIntegrationTest.PNG);
                assertThrows(EvidenceBlobStore.Failure.class, () -> blobs.open(asset));
                // The regular scheduled bean uses bounded directory pages, including the lock directory.
                for (int pass = 0; pass < 8 && Files.exists(image); pass++) batch.run();
                assertFalse(Files.exists(image), "the scheduled batch must delete the verified restored photo");
                assertEquals("deleted", state("asset-a"));
                assertArrayEquals(deletedReceipt, Files.readAllBytes(receipt));
            }

            Files.createFile(image, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.write(image, new byte[]{9,8,7});
            for (int pass = 0; pass < 8; pass++) batch.run();
            assertArrayEquals(new byte[]{9,8,7}, Files.readAllBytes(image));
            assertThrows(EvidenceBlobStore.Failure.class, () -> blobs.open(asset));
        }
    }

    @Test void outerTransactionCannotReachTheFilesystemOrCloseAsset() {
        var asset = seed("asset-a", FACILITY, "report-a");
        var batch = new EvidenceRetentionService(repository, blobs, clock, FACILITY, 1);
        clock.current = Instant.parse(asset.serverExpiresAt());
        new TransactionTemplate(manager).executeWithoutResult(status ->
                assertThrows(IllegalStateException.class, batch::runOnce));
        assertEquals("available", state("asset-a"));
        assertTrue(Files.exists(image(asset)));
    }

    @Test void actualUploadCommitFailureLeavesOriginalReceiptForBoundedOrphanCleanup() {
        var fixture = new EvidenceAcquisitionKernelTest.Fixture(EvidenceKernelFileIntegrationTest.PNG);
        var metadata = new MysqlEvidenceRepository(jdbc);
        var transaction = new TransactionTemplate(manager);
        var uploadMetadata = new EvidenceRepository() {
            @Override public <T> T transaction(Function<Transaction,T> operation) {
                return transaction.execute(status -> {
                    jdbc.queryForObject("SELECT current_revision FROM rhv_report_roster_history WHERE directory_revision=0 FOR UPDATE", Long.class);
                    return metadata.access(uploadContext(), operation);
                });
            }
        };
        fixture.kernel = new EvidenceAcquisitionKernel(new EvidenceAcquisitionKernel.Ports(clock, fixture.auth,
                uploadMetadata, blobs, fixture.policy, () -> "upload-" + (++fixture.seq)));
        fixture.register();
        var request = fixture.create();
        jdbc.execute("""
                CREATE TRIGGER reject_evidence_upload BEFORE INSERT ON rhv_evidence_asset FOR EACH ROW
                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'fixture'
                """);
        try {
            assertEquals("retryable_error", fixture.upload(request).get("status"));
        } finally {
            jdbc.execute("DROP TRIGGER reject_evidence_upload");
        }
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_evidence_asset", Long.class));
        var requests = jdbc.queryForList("SELECT * FROM rhv_evidence_request ORDER BY request_id");
        assertEquals("storing", requests.getFirst().get("state"));
        var orphan = blobs.inspect(fixture.binding);
        assertNotNull(orphan);
        assertTrue(Files.exists(image(orphan)));
        assertEquals(0, new EvidenceRetentionService(repository, blobs, clock, "facility", 1).runOnce().scanned());

        try (var reconciliation = new EvidenceOrphanReconciliation(blobs, repository, clock, "facility", 16)) {
            clock.current = Instant.parse(orphan.serverExpiresAt()).minusMillis(1);
            assertEquals(0, reconciliation.runOnce().deleted());
            assertTrue(Files.exists(image(orphan)));
            try (var lease = blobs.open(orphan)) {
                clock.current = Instant.parse(orphan.serverExpiresAt());
                assertEquals(1, reconciliation.runOnce().retry());
                assertTrue(Files.exists(image(orphan)));
            }
            assertEquals(1, reconciliation.runOnce().deleted());
        }
        assertFalse(Files.exists(image(orphan)));
        var replay = put(blobs, fixture.binding);
        assertEquals("deleted", replay.state());
        assertEquals(orphan.storedAt(), replay.storedAt());
        assertEquals(orphan.serverExpiresAt(), replay.serverExpiresAt());
        assertEquals(requests, jdbc.queryForList("SELECT * FROM rhv_evidence_request ORDER BY request_id"));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM rhv_evidence_asset", Long.class));
    }

    @Test void orphanScanProtectsTrackedForeignAndInvalidFilesAndNeverTreatsDatabaseFailureAsAbsence() throws Exception {
        var tracked = seed("asset-tracked", FACILITY, "report-a");
        var orphan = put(blobs, binding("orphan", FACILITY));
        var foreign = put(blobs, binding("orphan-foreign", "facility-b"));
        var tampered = put(blobs, binding("orphan-tampered", FACILITY));
        var malformed = put(blobs, binding("orphan-malformed", FACILITY));
        Files.write(image(tampered), new byte[]{9,8,7});
        Files.writeString(image(malformed).resolveSibling("receipt.json"), "{invalid");
        clock.current = Instant.parse(orphan.serverExpiresAt());

        try (var reconciliation = new EvidenceOrphanReconciliation(blobs, repository, clock, FACILITY, 32)) {
            jdbc.execute("RENAME TABLE rhv_evidence_asset TO rhv_evidence_asset_fixture_unavailable");
            try {
                var failed = reconciliation.runOnce();
                assertEquals(0, failed.deleted());
                assertTrue(failed.failed() > 0);
                assertTrue(Files.exists(image(orphan)));
                assertTrue(Files.exists(image(tracked)));
            } finally {
                jdbc.execute("RENAME TABLE rhv_evidence_asset_fixture_unavailable TO rhv_evidence_asset");
            }
            var result = reconciliation.runOnce();
            assertEquals(1, result.deleted());
            assertEquals(1, result.tracked());
            assertEquals(2, result.failed());
        }
        assertFalse(Files.exists(image(orphan)));
        assertTrue(Files.exists(image(tracked)));
        assertTrue(Files.exists(image(foreign)));
        assertArrayEquals(new byte[]{9,8,7}, Files.readAllBytes(image(tampered)));
        assertTrue(Files.exists(image(malformed)));
        assertEquals("available", state("asset-tracked"));
    }

    @Test void orphanPagesBoundExaminedEntriesAndMakeProgress() {
        var first = put(blobs, binding("orphan-first", FACILITY));
        var second = put(blobs, binding("orphan-second", FACILITY));
        clock.current = Instant.parse(first.serverExpiresAt());
        int deleted = 0;
        try (var reconciliation = new EvidenceOrphanReconciliation(blobs, repository, clock, FACILITY, 1)) {
            for (int index = 0; index < 5 && deleted < 2; index++) {
                var result = reconciliation.runOnce();
                assertTrue(result.examined() <= 1);
                deleted += result.deleted();
            }
        }
        assertEquals(2, deleted);
        assertFalse(Files.exists(image(first)));
        assertFalse(Files.exists(image(second)));
    }

    private SessionBoundTransactions.Context uploadContext() {
        try {
            var allowed = (AccessDecision.Allowed) AccessDecision.students("account", "directory-v1", "facility", List.of("student"));
            var authority = new SessionBoundTransactions(null, null, null, null, jdbc, clock);
            var validation = Class.forName("com.runnershigh.service.access.SessionBoundTransactions$Validation")
                    .getDeclaredConstructors()[0];
            validation.setAccessible(true);
            var context = SessionBoundTransactions.Context.class.getDeclaredConstructors()[0];
            context.setAccessible(true);
            return (SessionBoundTransactions.Context) context.newInstance(authority,
                    new DirectoryTransactions.Context(1, clock.instant(), allowed), "a".repeat(64), "observation.write",
                    validation.newInstance(clock.instant().plusSeconds(1200), allowed));
        } catch (ReflectiveOperationException unavailable) {
            throw new AssertionError(unavailable);
        }
    }

    private EvidenceBlobStore.Descriptor seed(String id, String facility, String reportId) {
        var binding = binding(id, facility);
        var receipt = put(blobs, binding);
        var usage = map("purpose", "teacher_evidence", "targetRef", map("kind", "report", "reportId", reportId, "revision", 1L));
        var asset = new LinkedHashMap<>(binding);
        asset.putAll(map("schemaVersion", 1L, "assetId", id, "capturedAt", receipt.storedAt(), "captureTimeTrust", "verified",
                "byteSize", receipt.byteSize(), "mimeType", receipt.mimeType(), "storedAt", receipt.storedAt(),
                "serverExpiresAt", receipt.serverExpiresAt(), "serverRetentionPolicyVersion", receipt.serverRetentionPolicyVersion(),
                "storageStatus", "available", "usageRefs", List.of(usage)));
        var row = new EvidenceRepository.StoredAsset(asset, receipt);
        jdbc.update("""
                INSERT INTO rhv_evidence_asset(binding_key,facility_id,student_id,device_id,capture_id,evidence_id,content_hash,
                    asset_id,storage_key,state,expires_at_ms,record_json,blob_json) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, key(asset), facility, binding.get("studentId"), binding.get("deviceId"), binding.get("captureId"),
                binding.get("evidenceId"), binding.get("contentHash"), id, receipt.storageKey(), "available",
                Instant.parse(receipt.serverExpiresAt()).toEpochMilli(), encode(row.asset()), encode(blob(receipt)));

        var request = new LinkedHashMap<>(binding);
        request.remove("contentHash");
        var requestExpiry = Instant.parse(receipt.storedAt()).plusSeconds(3600);
        request.putAll(map("schemaVersion", 1L, "requestId", "request-" + id, "expectedHash", binding.get("contentHash"),
                "capturedAt", receipt.storedAt(), "captureTimeTrust", "verified", "mimeType", receipt.mimeType(), "byteSize", receipt.byteSize(),
                "requesterScope", map("kind", "teacher", "facilityId", facility, "studentId", "student", "accountId", "teacher"),
                "requestedAt", receipt.storedAt(), "expiresAt", EvidenceAcquisitionKernelTest.at(requestExpiry),
                "status", "ready", "assetId", id));
        request.putAll(usage);
        jdbc.update("""
                INSERT INTO rhv_evidence_request(binding_key,facility_id,student_id,device_id,capture_id,evidence_id,content_hash,
                    request_id,deduplication_key,state,expires_at_ms,asset_id,server_retention_ms,server_policy_version,record_json)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, key(request), facility, binding.get("studentId"), binding.get("deviceId"), binding.get("captureId"),
                binding.get("evidenceId"), binding.get("contentHash"), request.get("requestId"), key(request), "ready",
                requestExpiry.toEpochMilli(), id, EvidenceBlobStore.SEVEN_DAYS_MS, receipt.serverRetentionPolicyVersion(),
                encode(EvidenceWire.request(request)));
        return receipt;
    }

    private static Map<String,Object> binding(String id, String facility) {
        return map("facilityId", facility, "studentId", "student", "deviceId", "device",
                "captureId", "capture-" + id, "evidenceId", "evidence-" + id,
                "contentHash", CONTENT_HASH);
    }

    private static EvidenceBlobStore.Descriptor put(FileEvidenceBlobStore store, Map<String,Object> binding) {
        return store.put(binding, "image/png", EvidenceKernelFileIntegrationTest.PNG, "retention-fixture",
                EvidenceBlobStore.SEVEN_DAYS_MS);
    }

    private Path image(EvidenceBlobStore.Descriptor receipt) {
        return root.resolve(receipt.storageKey()).resolve("image.bin");
    }

    private String state(String id) {
        return jdbc.queryForObject("SELECT state FROM rhv_evidence_asset WHERE asset_id=?", String.class, id);
    }

    private Map<String,List<Map<String,Object>>> reportSnapshot() {
        var snapshot = new LinkedHashMap<String,List<Map<String,Object>>>();
        for (String table : REPORT_TABLES) snapshot.put(table, jdbc.queryForList("SELECT * FROM " + table));
        return snapshot;
    }

    private String publishReport() throws IOException {
        Map<String,Object> trace;
        try (var resource = getClass().getResourceAsStream("/report-publication-golden.json")) {
            assertNotNull(resource);
            trace = records(object(json(resource.readAllBytes())).get("cases")).stream()
                    .filter(row -> "run-3".equals(row.get("name"))).findFirst().orElseThrow();
        }
        var call = records(trace.get("events")).stream().filter(row -> "transaction".equals(row.get("name")))
                .findFirst().orElseThrow();
        var writes = new LinkedHashMap<String,List<?>>();
        for (var child : records(call.get("children"))) writes.put((String) child.get("name"), (List<?>) child.get("args"));
        var bundle = object(writes.get("putBundle").getFirst());
        var intents = records(writes.get("putBundle").get(1));
        var selection = object(writes.get("putEvidenceSelection").getFirst());
        var slot = object(writes.get("putSlot").getFirst());
        var first = intents.getFirst();
        assertEquals(FACILITY, first.get("facilityId"));
        String date = (String) first.get("serviceDate");
        var publishedAt = Instant.parse((String) object(bundle.get("facility")).get("publishedAt"));
        var registry = new ReportJobRegistry("retention-fixture", List.of(map(
                "jobId", "retention-report-fixture", "facilityId", FACILITY, "serviceDate", date,
                "policyHash", object(bundle.get("metadata")).get("policyHash"),
                "validFrom", EvidenceAcquisitionKernelTest.at(publishedAt.minusSeconds(60)),
                "validUntil", EvidenceAcquisitionKernelTest.at(publishedAt.plusSeconds(60)))));
        jdbc.update("INSERT INTO rhv_facility(facility_id,display_name,status) VALUES (?,?,'active') ON DUPLICATE KEY UPDATE status='active'",
                FACILITY, "Synthetic retention report");
        var jobs = new ReportJobTransactions(jdbc, manager, Clock.fixed(publishedAt, ZoneOffset.UTC), () -> registry);
        new MysqlReportPublicationRepository(jdbc, jobs).transaction(FACILITY, date, tx -> {
            tx.putBundle(bundle, intents);
            tx.putEvidenceSelection(selection);
            tx.putSlot(slot);
            return null;
        });
        return (String) first.get("reportId");
    }
}
