package com.runnershigh.service.observations;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

class ObservationCaptureStreamWireTest {
    private List<?> cases() throws Exception {
        try(var input=getClass().getResourceAsStream("/capture-provenance-golden.json")) {
            assertNotNull(input);return (List<?>)json(new String(input.readAllBytes(),StandardCharsets.UTF_8));
        }
    }
    @Test void originalTypescriptValidatorOutputsMatchEveryJsonCase() throws Exception {
        var inputs=cases();assertEquals(314,inputs.size());
        for(var raw:inputs) {
            var test=object(raw);var actual=ObservationCaptureStreamWire.validate((String)test.get("kind"),test.get("input"));
            assertEquals(copy(test.get("expected")),actual,"capture stream case "+inputs.indexOf(raw));
        }
    }
    @Test void nestedReceiptIsDetachedAndImmutable() throws Exception {
        Map<String,Object> raw=cases().stream().map(ObservationValues::object)
                .filter(test->test.get("kind").equals("result")&&Boolean.TRUE.equals(object(test.get("expected")).get("ok")))
                .map(test->object(test.get("input"))).findFirst().orElseThrow();
        var result=ObservationCaptureStreamWire.result(raw);var receipt=object(result.get("binding"));
        var original=receipt.get("studentId");object(raw.get("binding")).put("studentId","changed");
        assertEquals(original,receipt.get("studentId"));
        assertThrows(UnsupportedOperationException.class,()->receipt.put("studentId","changed"));
        assertThrows(UnsupportedOperationException.class,()->result.put("usable",false));
    }
}
