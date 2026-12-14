package com.runnershigh.service.observations;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Expectations originate in actual TypeScript validators, with direct Java-only boundary checks kept separate. */
class StudentCaptureSettingsWireTest {
    static List<?> cases() throws Exception {
        try(var input=StudentCaptureSettingsWireTest.class.getResourceAsStream("/student-capture-settings-golden.json")) {
            assertNotNull(input);return (List<?>)json(new String(input.readAllBytes(),StandardCharsets.UTF_8));
        }
    }
    static Map<String,Object> fixture(String kind) throws Exception {
        for(Object item:cases()) {var row=object(item);if(("valid-"+kind).equals(row.get("name")))return object(json(encode(row.get("input"))));}
        throw new AssertionError("missing fixture");
    }
    @Test void allTypescriptJsonCasesAgree() throws Exception {
        var cases=cases();assertTrue(cases.size()>=1600);
        for(Object item:cases) {
            var row=object(item);assertEquals(freeze(row.get("expected")),StudentCaptureSettingsWire.validate((String)row.get("kind"),row.get("input")),(String)row.get("name"));
        }
    }
    @Test void snapshotsAreDetachedDeeplyImmutableAndDoNotFreezeCallers() throws Exception {
        var input=fixture("settings");var checked=StudentCaptureSettingsWire.settings(input);
        object(input.get("capture")).put("cadenceMs",1L);
        assertEquals(20000L,object(checked.get("capture")).get("cadenceMs"));
        assertThrows(UnsupportedOperationException.class,()->object(checked.get("clock")).put("maxUncertaintyMs",1L));
        assertThrows(UnsupportedOperationException.class,()->checked.put("studentId","changed"));
        var outer=StudentCaptureSettingsWire.result(fixture("result"));
        assertThrows(UnsupportedOperationException.class,()->object(object(outer.get("settings")).get("storage")).put("retentionDays",1L));
    }
    @Test void privateExtraFieldsUnsupportedObjectsAndCyclesAreSanitized() throws Exception {
        var expected=map("ok",false,"issues",List.of(map("code","invalid_shape","path","captureSettings")));
        for(String field:List.of("localPath","nonce","imageBytes","accountId","modelConfidence")) {
            var input=fixture("settings");object(input.get("camera")).put(field,"private");
            assertEquals(expected,StudentCaptureSettingsWire.validate("settings",input));
        }
        for(Object value:List.of(Double.NaN,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY,new Object(),new Date(),new int[]{1})) {
            var input=fixture("settings");object(input.get("camera")).put("jpegQuality",value);
            assertEquals(expected,StudentCaptureSettingsWire.validate("settings",input));
        }
        var cycle=fixture("settings");cycle.put("clock",cycle);
        assertEquals(expected,StudentCaptureSettingsWire.validate("settings",cycle));
        var deep=fixture("settings");Map<String,Object> cursor=deep;
        for(int n=0;n<80;n++){var next=new LinkedHashMap<String,Object>();cursor.put("private",next);cursor=next;}
        assertEquals(expected,StudentCaptureSettingsWire.validate("settings",deep));
        var nonstring=new LinkedHashMap<Object,Object>();nonstring.putAll(fixture("query"));nonstring.put(1,"private");
        assertEquals(expected,StudentCaptureSettingsWire.validate("query",nonstring));
        assertFalse(encode(StudentCaptureSettingsWire.validate("settings",cycle)).contains("private"));
    }
    @Test void fractionalClockAndCameraValuesRemainNumbersButWholeCountersRemainIntegers() throws Exception {
        var input=fixture("settings");object(input.get("clock")).put("maxWallJumpMs",0.25d);
        object(input.get("clock")).put("frameTimingBudgetMs",0.5d);object(input.get("clock")).put("maxUncertaintyMs",Double.MIN_VALUE);
        assertEquals(0.25d,object(StudentCaptureSettingsWire.settings(input).get("clock")).get("maxWallJumpMs"));
        object(input.get("capture")).put("cadenceMs",20000.5d);
        assertThrows(ObservationFailure.class,()->StudentCaptureSettingsWire.settings(input));
    }
}
