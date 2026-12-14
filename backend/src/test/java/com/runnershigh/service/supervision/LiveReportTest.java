package com.runnershigh.service.supervision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.runnershigh.service.supervision.engine.Observation;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LiveReportTest {

    static Map<String, Object> body() {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("person_visible", "yes");
        f.put("phone_interaction", "no");
        f.put("head_down", "unknown");
        f.put("reading_or_writing", "yes");
        f.put("desk_resting", "no");
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("schemaVersion", 1);
        b.put("facilityId", "facility");
        b.put("studentId", "student");
        b.put("sessionId", "session-1");
        b.put("deviceId", "device-1");
        b.put("reportId", "r-1");
        b.put("capturedAt", "2026-11-23T01:00:00Z");
        b.put("analysis", "ok");
        b.put("factors", f);
        b.put("evidenceRef", null);
        return b;
    }

    @Test
    void 정상_보고를_읽는다() {
        LiveReport r = LiveReport.parse(body());
        assertEquals("student", r.studentId());
        assertEquals(Observation.UNKNOWN, r.factors().headDown());
        assertNull(r.evidenceRef());
    }

    @Test
    void 분석_실패면_관찰값이_없어야_한다() {
        Map<String, Object> b = body();
        b.put("analysis", "unavailable");
        assertThrows(IllegalArgumentException.class, () -> LiveReport.parse(b));
        b.put("factors", null);
        assertEquals(false, LiveReport.parse(b).analysisOk());
    }

    @Test
    void 형식이_틀리면_거부한다() {
        for (String key : new String[] {"facilityId", "capturedAt", "analysis"}) {
            Map<String, Object> b = new HashMap<>(body());
            b.put(key, "bad value!");
            assertThrows(IllegalArgumentException.class, () -> LiveReport.parse(b), key);
        }
        Map<String, Object> extra = new HashMap<>(body());
        extra.put("image", "base64");
        assertThrows(IllegalArgumentException.class, () -> LiveReport.parse(extra), "사진은 받지 않는다");
        Map<String, Object> badFactor = body();
        @SuppressWarnings("unchecked")
        Map<String, Object> f = (Map<String, Object>) badFactor.get("factors");
        f.put("person_visible", "maybe");
        assertThrows(IllegalArgumentException.class, () -> LiveReport.parse(badFactor));
        Map<String, Object> version = body();
        version.put("schemaVersion", 2);
        assertThrows(IllegalArgumentException.class, () -> LiveReport.parse(version));
    }
}
