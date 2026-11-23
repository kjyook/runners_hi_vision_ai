package com.runnershigh.service.intervals;

import com.runnershigh.service.evidence.IntervalEvidenceAuthority;
import com.runnershigh.service.observations.MysqlStudyIntervalRepository;
import com.runnershigh.service.observations.ObservationFailure;
import com.runnershigh.service.observations.StudyIntervalPolicyRegistry;
import com.runnershigh.service.reports.ReportInputConfiguration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static com.runnershigh.service.aggregation.AggregationSupport.*;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

class StudyIntervalRenewalTest {
    private static final long DAY = Instant.parse("2026-11-18T00:00:00.000Z").toEpochMilli();
    private static final long CADENCE = 20_000L;

    @Test void acceptedRenewalsPreserveTheWholeAbsenceAndTheOriginalEvidenceEpisodes() throws Exception {
        var parts = rotated();
        var merged = StudyIntervalAggregation.merge(parts, analysis());
        assertEquals("sufficient", merged.get("quality"));
        assertEquals(1, records(merged.get("episodes")).size());
        assertEquals(56L, countValue(records(merged.get("episodes")).getFirst().get("observationCount")));
        assertEquals(1L, records(merged.get("findings")).stream().filter(f -> "single_prolonged".equals(f.get("kind"))).count());
        assertEquals(46L, countValue(object(merged.get("absence")).get("grace")));
        assertEquals(10L, countValue(object(merged.get("absence")).get("charged")));
        assertEquals(0L, countValue(object(merged.get("absence")).get("unknown")));
        var coverage = object(object(merged.get("summary")).get("captureCoverage"));
        assertEquals(60L, countValue(coverage.get("numerator")));
        assertEquals(60L, countValue(coverage.get("denominator")));
        assertFalse(strings(merged.get("limitations")).contains("interval_gap"));

        var evidence = StudyIntervalAggregation.mergeForEvidence(parts, analysis());
        assertEquals("sufficient", evidence.get("quality"));
        var originalKeys = records(evidence.get("episodes")).stream().map(e -> e.get("episodeKey")).toList();
        assertEquals(List.of("facility/student/session/stream-0/plan-0/absence_observed/4",
                "facility/student/session/stream-1/plan-1/absence_observed/0",
                "facility/student/session/stream-2/plan-2/absence_observed/0",
                "facility/student/session/stream-3/plan-3/absence_observed/0"), originalKeys);
    }

    @Test void evidenceAfterRenewalUsesTheSuccessorKeyAndReceiptEvenWhenTheSummaryHasOneEpisode() throws Exception {
        var parts = rotated();
        for(int i=0;i<parts.size();i++){
            var phone = mutable(parts.get(i));
            for(var run:records(phone.get("runs")))run.put("code",108);
            parts.set(i,refreshSummary(phone));
        }
        var renewed = mutable(parts.get(1));
        var scope = object(renewed.get("scope"));
        var originalEpisode = StudyIntervalAggregation.episodeKey(scope,"phone_interaction_observed",0);
        renewed.put("candidates",List.of(map("evidenceId","renewed-evidence","captureId","renewed-capture",
                "contentHash","c".repeat(64),"mimeType","image/jpeg","byteSize",12,"capturedAt",iso(DAY+303_000),
                "reason","phone_interaction_observed","episodeKey",originalEpisode)));
        parts.set(1,StudyIntervalWire.batch(renewed));

        var analysis = analysis();
        var period = object(renewed.get("period"));
        var schedule = map("period",period,"firstDataCutoff",period.get("end"),"supplementDataCutoff",period.get("end"));
        var aggregation = map("version","fixture-aggregate","scope","day","mode","research","modelQuality","unverified",
                "qualityEvidenceRef",null,"periodMinutes",30,"maxExpectedSlots",10000,"quality",analysis.get("quality"),
                "focus",null,"attention",null);
        var entry = new StudyIntervalPolicyRegistry.Entry(new ReportInputConfiguration(schedule,aggregation,null),analysis);
        var acceptance = new MysqlStudyIntervalRepository.Acceptance(entry.report().policyHash(),"fixture-registry-v1");
        var accepted = new ArrayList<MysqlStudyIntervalRepository.Stored>();
        for(int i=0;i<parts.size();i++){
            var batch = parts.get(i);
            String digest=StudyIntervalWire.contentHash(batch);
            var receipt=map("schemaVersion",1,"intervalId",batch.get("intervalId"),"batchId",batch.get("batchId"),
                    "revision",batch.get("revision"),"contentHash",digest,"receivedAt",period.get("end"));
            accepted.add(new MysqlStudyIntervalRepository.Stored(i+1,batch,digest,receipt,acceptance));
        }
        var source = pick(accepted.get(1).receipt(),"intervalId","revision","batchId","contentHash");
        var candidates = IntervalEvidenceAuthority.candidates(accepted,source,pick(scope,"facilityId","studentId","deviceId"),entry);
        assertEquals(1,candidates.size());
        assertEquals("renewed-evidence",candidates.getFirst().value().get("evidenceId"));
        assertEquals(originalEpisode,candidates.getFirst().value().get("episodeKey"));
        assertEquals(source,candidates.getFirst().source());
        assertNotEquals(originalEpisode,records(StudyIntervalAggregation.merge(parts,analysis).get("episodes")).getFirst().get("episodeKey"));
    }

    @Test void unprovenGapsUnknownObservationsAndAnUnselectedPredecessorDoNotBridge() throws Exception {
        var parts = rotated();
        var old = parts.getFirst();
        var next = parts.get(1);
        for(String change : List.of("missing-proof", "wrong-plan", "missed-ordinal", "unknown", "unverified",
                "different-policy", "stop-not-selected", "different-session", "too-late")) {
            var changed = mutable(next);
            var renewal = object(changed.get("renewal"));
            var run = records(changed.get("runs")).getFirst();
            var coverage = object(changed.get("coverage"));
            switch(change) {
                case "missing-proof" -> changed.remove("renewal");
                case "wrong-plan" -> renewal.put("previousPlanId", "other-plan");
                case "missed-ordinal" -> {
                    run.put("firstSlotOrdinal", 1);
                    run.put("firstAt", iso(DAY + 323_000));
                    run.put("count", 14);
                    run.put("historyOriginKnown", false);
                    coverage.put("expectedCapturedObservations", 14);
                    coverage.put("coveredPresenceObservations", 14);
                }
                case "unknown" -> run.put("code", 122);
                case "unverified" -> changed.put("clock", map("clockSyncId", null, "clockUncertaintyMs", null));
                case "different-policy" -> object(changed.get("policy")).put("analysisScheduleVersion", "other-schedule");
                case "stop-not-selected" -> renewal.put("previousPlanStoppedAt", iso(DAY + 299_000));
                case "different-session" -> object(changed.get("scope")).put("sessionId", "other-session");
                case "too-late" -> {
                    object(changed.get("window")).put("start", iso(DAY + 321_000));
                    object(changed.get("window")).put("end", iso(DAY + 621_000));
                    run.put("firstAt", iso(DAY + 321_000));
                }
                default -> throw new AssertionError(change);
            }
            var revised = refreshSummary(changed);
            var result = StudyIntervalAggregation.merge(List.of(old, revised), analysis());
            assertTrue(strings(result.get("limitations")).contains("interval_gap"), change);
            assertEquals(0L, countValue(object(result.get("absence")).get("charged")), change);
            assertTrue(countValue(records(result.get("episodes")).getFirst().get("observationCount")) <= 11L, change);
        }
        var missingFirst = StudyIntervalAggregation.merge(parts.subList(1, parts.size()), analysis());
        assertEquals(0L, countValue(object(missingFirst.get("absence")).get("charged")));
    }

    @Test void onlyTheFirstIntervalCanCarryOneStrictPredecessorReference() throws Exception {
        var valid = rotated().get(1);
        assertEquals(valid, StudyIntervalWire.batch(valid));
        for(String change : List.of("null", "extra", "self-stream", "self-plan", "ordinal", "legacy-coverage", "bad-time", "after-start", "zero-expected")) {
            var changed = mutable(valid);
            var renewal = object(changed.get("renewal"));
            switch(change) {
                case "null" -> changed.put("renewal", null);
                case "extra" -> renewal.put("extra", true);
                case "self-stream" -> renewal.put("previousCaptureStreamId", object(valid.get("scope")).get("captureStreamId"));
                case "self-plan" -> renewal.put("previousPlanId", object(valid.get("scope")).get("planId"));
                case "ordinal" -> object(changed.get("coverage")).put("expectedFirstSlotOrdinal", 1);
                case "legacy-coverage" -> object(changed.get("coverage")).remove("expectedFirstSlotOrdinal");
                case "bad-time" -> renewal.put("previousPlanStoppedAt", "2026-11-18T00:05:00Z");
                case "after-start" -> renewal.put("previousPlanStoppedAt", iso(DAY+304_000));
                case "zero-expected" -> object(changed.get("coverage")).putAll(map("expectedObservations",0,
                        "expectedCapturedObservations",0,"coveredPresenceObservations",0));
                default -> throw new AssertionError(change);
            }
            assertThrows(ObservationFailure.class, () -> StudyIntervalWire.batch(changed), change);
        }
    }

    private static List<Map<String,Object>> rotated() throws Exception {
        long[] start = {0, 303_000, 606_000, 900_000};
        long[] end = {300_000, 603_000, 900_000, 1_200_000};
        var parts = new ArrayList<Map<String,Object>>();
        for(int i=0;i<start.length;i++){
            var batch = mutable(example("normal").get("input"));
            batch.put("intervalId", "interval-" + i);
            batch.put("batchId", "batch-" + i);
            batch.put("window", map("start", iso(DAY + start[i]), "end", iso(DAY + end[i])));
            object(batch.get("scope")).putAll(map("captureStreamId", "stream-"+i, "planId", "plan-"+i));
            batch.put("coverage", map("expectedFirstSlotOrdinal", 0, "expectedObservations", 15,
                    "expectedCapturedObservations", 15, "coveredPresenceObservations", 15));
            batch.put("runs", i==0 ? List.of(run(start[i],0,4,84),run(start[i]+4*CADENCE,4,11,121))
                    : List.of(run(start[i],0,15,121)));
            if(i>0)batch.put("renewal", map("previousCaptureStreamId", "stream-"+(i-1),
                    "previousPlanId", "plan-"+(i-1),"previousPlanStoppedAt",iso(DAY + end[i-1])));
            parts.add(refreshSummary(batch));
        }
        return parts;
    }

    private static Map<String,Object> run(long starts, long ordinal, long count, long code) {
        return map("firstAt",iso(DAY+starts),"stepMs",CADENCE,"firstSlotOrdinal",ordinal,"count",count,
                "status","eligible","code",code,"captured",true,"received",true,"targetEligible",true,"compatible",true,
                "authorizedPhoneStudy",false,"contiguousToPrevious",ordinal>0,"historyOriginKnown",ordinal==0,"exclusionReasons",List.of());
    }

    private static Map<String,Object> refreshSummary(Map<String,Object> batch) {
        batch.put("summary",StudyIntervalWire.summarize(batch,records(batch.get("runs"))));
        return StudyIntervalWire.batch(batch);
    }

    private static Map<String,Object> analysis() throws Exception {
        return object(example("proof-base-and-five-minute-profile-boundaries").get("policy"));
    }

    private static Map<String,Object> example(String name) throws Exception {
        var fixture = object(json(Files.readString(Path.of("src/test/resources/study-interval-golden.json"))));
        return records(fixture.get("cases")).stream().filter(c -> name.equals(c.get("name"))).findFirst().orElseThrow();
    }

    private static Map<String,Object> mutable(Object value) {
        return new LinkedHashMap<>(object(json(encode(value))));
    }
}
