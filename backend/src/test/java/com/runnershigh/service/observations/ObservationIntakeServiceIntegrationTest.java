package com.runnershigh.service.observations;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.shared.ServiceTime;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.session.SessionRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.mysql.MySQLContainer;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Prepared real MySQL/authority service tests. Login and enrollment use actual HTTP.
 * Only the servlet HttpSession handle is a MockHttpSession using the real persisted session ID.
 * There is no new label HTTP endpoint here; these tests call the real intake service directly. */
@Testcontainers
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.flyway.target=44",
    "spring.datasource.hikari.maximum-pool-size=2","server.servlet.session.cookie.secure=false","rhv.bootstrap.enabled=false",
    "rhv.auth.login-max-attempts=10000","rhv.auth.login-window=1m","rhv.auth.login-max-tracked-origins=100","rhv.auth.login-max-concurrent=2",
    "rhv.observation-intake.policy-version=intake-integration-v1","rhv.observation-intake.max-uncertainty-ms=20000",
    "rhv.observation-intake.frame-timing-budget-ms=0","rhv.observation-intake.max-audit-records=1000",
    "rhv.observation-intake.model-registry-json={\"schemaVersion\":1,\"registryVersion\":\"registry-integration-v1\",\"entries\":[]}"
})
class ObservationIntakeServiceIntegrationTest {
    @Container static final MySQLContainer MYSQL=new MySQLContainer("mysql@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902").withCommand("--skip-log-bin")
            .withDatabaseName("observation_intake_service").withUsername("test").withPassword("test")
            .withUrlParam("connectionTimeZone","UTC").withUrlParam("forceConnectionTimeZoneToSession","true");
    @DynamicPropertySource static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url",MYSQL::getJdbcUrl);properties.add("spring.datasource.username",MYSQL::getUsername);properties.add("spring.datasource.password",MYSQL::getPassword);
    }
    @Value("${local.server.port}")int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired SessionRepository<?> sessions;
    @Autowired SessionBoundTransactions transactions;
    @Autowired DeviceService devices;
    @Autowired MysqlObservationRepository observations;
    @Autowired MysqlCaptureStreamRepository streams;
    @Autowired MysqlCaptureClockRepository clocks;
    @Autowired MysqlObservationAuditRepository audits;
    @Autowired ObservationIntakePolicy policy;
    @Autowired ObservationIntakeService service;
    CaptureClockHttpIntegrationTest fixture;
    record Actor(AccountPrincipal principal,MockHttpSession session,String proof,CaptureClockHttpIntegrationTest.Active active) {}
    @BeforeEach void seed() {
        // Clear only this disposable test DB. Audit FKs precede the previous fixture's cleanup.
        for(String table:List.of("rhv_observation_assessment_audit","rhv_capture_assessment_audit","rhv_observation_alias","rhv_observation_state","rhv_observation","rhv_observation_key","rhv_capture","rhv_intake_event_commit"))jdbc.update("DELETE FROM "+table);
        jdbc.update("UPDATE rhv_intake_revision SET revision=0 WHERE singleton=1");
        assertEquals(0L,jdbc.queryForObject("SELECT legacy_max_revision FROM rhv_assessment_legacy_boundary WHERE singleton=1",Long.class));
        fixture=new CaptureClockHttpIntegrationTest();fixture.jdbc=jdbc;fixture.encoder=encoder;fixture.port=port;fixture.seed();
    }
    Actor actor()throws Exception {
        var active=fixture.active();
        String id=jdbc.queryForObject("SELECT SESSION_ID FROM SPRING_SESSION WHERE PRINCIPAL_NAME='student'",String.class);
        var persisted=sessions.findById(id);assertNotNull(persisted);
        SecurityContext security=persisted.getAttribute("SPRING_SECURITY_CONTEXT");assertNotNull(security);
        assertInstanceOf(AccountPrincipal.class,security.getAuthentication().getPrincipal());
        String proof=active.client().cookies().getCookieStore().getCookies().stream().filter(cookie->cookie.getName().equals("RHV_DEVICE_LOCAL")).findFirst().orElseThrow().getValue();
        return new Actor((AccountPrincipal)security.getAuthentication().getPrincipal(),new MockHttpSession(null,id),proof,active);
    }
    Map<String,Object> capture(Actor actor,String id) {
        return map("schemaVersion",1L,"captureId",id,"deviceId",actor.active().device(),"captureSequence",0L,
                "facilityId","facility","studentId","student","sessionId",actor.active().session(),"capturedAt",ServiceTime.format(Instant.now()),
                "captureStreamId","unknown-stream","capturePurpose","study_analysis","samplingPolicyVersion","fixture-v1",
                "analysisScheduleVersion",null,"analysisSlotId",null,"analysisEligibility","eligible","clockSyncId",null,"clockUncertaintyMs",null,
                "targetScope","assigned_study_place","imageRef",null);
    }
    Map<String,Object> model(){return map("modelId","fixture-model","modelArtifactSha256","a".repeat(64),"preprocessVersion","fixture-v1","decisionPolicyHash","b".repeat(64));}
    Map<String,Object> observation(Actor actor,String id,String captureId) {
        return map("scope",map("facilityId","facility","studentId","student","deviceId",actor.active().device()),"submission",
                map("schemaVersion",1L,"observationId",id,"captureId",captureId,"analysisRevision",1L,"analyzedAt",ServiceTime.format(Instant.now()),
                        "inferenceStatus","success","factors",map("person_visible","yes","phone_interaction","unknown","head_down","unknown","reading_or_writing","unknown","desk_resting","no"),
                        "failureReason",null,"model",model(),"focus",null));
    }
    Map<String,Object> capture(ObservationIntakeService selected,Actor actor,Object input){return selected.capture(actor.principal(),actor.session(),actor.proof(),input);}
    Map<String,Object> observation(ObservationIntakeService selected,Actor actor,Object input){return selected.observation(actor.principal(),actor.session(),actor.proof(),input);}
    long count(String table){return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Long.class);}
    String audit(String table){return jdbc.queryForObject("SELECT record_json FROM "+table,String.class);}
    @Test void acceptedMetadataAndFirstAuditCommitTogetherAndReplayDoesNotReassessRegistry()throws Exception {
        var actor=actor();var capture=capture(actor,"capture");var first=capture(service,actor,capture);assertEquals("accepted",first.get("status"));
        var captured=object(first.get("record"));assertEquals("unresolved",captured.get("associationStatus"));assertEquals("unverified",captured.get("timeTrust"));
        assertEquals(1,count("rhv_capture"));assertEquals(1,count("rhv_capture_assessment_audit"));String originalCaptureAudit=audit("rhv_capture_assessment_audit");
        var input=observation(actor,"observation","capture");var observed=observation(service,actor,input);assertEquals("accepted",observed.get("status"));
        assertEquals("unverified",object(object(observed.get("record")).get("revision")).get("compatibility"));String originalAudit=audit("rhv_observation_assessment_audit");
        var changedPolicy=new ObservationIntakePolicy("intake-replacement-v2",20000,0,1000,
                encode(map("schemaVersion",1L,"registryVersion","registry-replacement-v2","entries",List.of(map("model",model(),"compatibility","incompatible")))));
        var replacement=new ObservationIntakeService(transactions,devices,observations,streams,clocks,audits,changedPolicy);
        var duplicate=capture(replacement,actor,capture);assertEquals("duplicate",duplicate.get("status"));assertEquals(captured,duplicate.get("record"));
        var replay=observation(replacement,actor,input);assertEquals("duplicate",replay.get("status"));assertEquals(observed.get("record"),replay.get("record"));
        assertEquals(originalCaptureAudit,audit("rhv_capture_assessment_audit"));assertEquals(originalAudit,audit("rhv_observation_assessment_audit"));
        var alias=object(json(encode(input)));object(alias.get("submission")).put("observationId","alias");
        assertEquals("duplicate",observation(replacement,actor,alias).get("status"));assertEquals(1,count("rhv_observation_alias"));assertEquals(1,count("rhv_observation_assessment_audit"));
        assertEquals(originalAudit,audit("rhv_observation_assessment_audit"));
    }
    @Test void lateCaptureLinkKeepsOriginalPendingObservationAudit()throws Exception {
        var actor=actor();var input=observation(actor,"pending-observation","late-capture");var pending=observation(service,actor,input);
        assertEquals("pending_capture",object(pending.get("record")).get("captureLink"));String original=audit("rhv_observation_assessment_audit");
        assertEquals("accepted",capture(service,actor,capture(actor,"late-capture")).get("status"));
        var duplicate=observation(service,actor,input);assertEquals("duplicate",duplicate.get("status"));assertEquals("linked",object(duplicate.get("record")).get("captureLink"));
        assertEquals(original,audit("rhv_observation_assessment_audit"));assertEquals(1,count("rhv_observation_assessment_audit"));
    }
    @Test void missingRequiredAuditCannotMasqueradeAsLegacyOnDuplicate()throws Exception {
        var actor=actor();var raw=capture(actor,"capture");assertEquals("accepted",capture(service,actor,raw).get("status"));
        jdbc.update("DELETE FROM rhv_capture_assessment_audit");var failure=assertThrows(IllegalStateException.class,()->capture(service,actor,raw));assertEquals("dependency_failure",failure.getMessage());
        assertEquals(1,count("rhv_capture"));assertEquals(0,count("rhv_capture_assessment_audit"));
        var input=observation(actor,"observation","other-capture");assertEquals("accepted",observation(service,actor,input).get("status"));
        jdbc.update("DELETE FROM rhv_observation_assessment_audit");failure=assertThrows(IllegalStateException.class,()->observation(service,actor,input));assertEquals("dependency_failure",failure.getMessage());
        assertEquals(1,count("rhv_observation"));assertEquals(0,count("rhv_observation_assessment_audit"));
    }
    @Test void auditWriteFailureRollsBackMetadataRevisionAliasAndState()throws Exception {
        var actor=actor();var failingAudits=new MysqlObservationAuditRepository(jdbc,streams,clocks,stage->{throw new IllegalStateException("injected_audit_failure");});
        var failing=new ObservationIntakeService(transactions,devices,observations,streams,clocks,failingAudits,policy);
        assertThrows(IllegalStateException.class,()->capture(failing,actor,capture(actor,"capture")));
        assertEquals(0,count("rhv_capture"));assertEquals(0,count("rhv_capture_assessment_audit"));assertEquals(0L,jdbc.queryForObject("SELECT revision FROM rhv_intake_revision",Long.class));
        assertThrows(IllegalStateException.class,()->observation(failing,actor,observation(actor,"observation","missing-capture")));
        for(String table:List.of("rhv_observation","rhv_observation_key","rhv_observation_state","rhv_observation_alias","rhv_observation_assessment_audit"))assertEquals(0,count(table),table);
        assertEquals(0L,jdbc.queryForObject("SELECT revision FROM rhv_intake_revision",Long.class));
    }
    @Test void currentDeviceProofAndScopeAreRequiredBeforeMetadataOrAuditWrites()throws Exception {
        var actor=actor();var raw=capture(actor,"capture");
        var denied=assertThrows(DeviceFailure.class,()->service.capture(actor.principal(),actor.session(),"invalid-proof",raw));assertEquals(403,denied.status());
        var foreign=object(json(encode(raw)));foreign.put("studentId","other");
        assertThrows(AccessDeniedException.class,()->capture(service,actor,foreign));
        for(String table:List.of("rhv_capture","rhv_capture_assessment_audit","rhv_observation","rhv_observation_assessment_audit"))assertEquals(0,count(table),table);
    }
}
