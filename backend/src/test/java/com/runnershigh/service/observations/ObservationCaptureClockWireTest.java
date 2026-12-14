package com.runnershigh.service.observations;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;

class ObservationCaptureClockWireTest {
    private List<?> cases() throws Exception {
        try(var input=getClass().getResourceAsStream("/capture-clock-golden.json")) {
            assertNotNull(input);byte[] bytes=input.readAllBytes();
            assertEquals("8766be81e89e8e6cc7dfb4633a72ac202f3c171760beccdcbe94d0e390d28545",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
            return (List<?>)json(new String(bytes,StandardCharsets.UTF_8));
        }
    }
    @Test void everyOriginalTypescriptOutputMatchesWithoutJavaGeneratedExpectations() throws Exception {
        var inputs=cases();assertEquals(952,inputs.size());int index=0;
        for(var raw:inputs) {
            var row=object(raw);var actual=ObservationCaptureClockWire.validate((String)row.get("kind"),row.get("input"));
            assertEquals(copy(row.get("expected")),actual,"clock wire case "+index++);
        }
    }
    private Map<String,Object> valid(String kind) throws Exception {
        return cases().stream().map(ObservationValues::object)
                .filter(row->row.get("kind").equals(kind)&&Boolean.TRUE.equals(object(row.get("expected")).get("ok")))
                .map(row->object(row.get("input"))).findFirst().orElseThrow();
    }
    @Test void returnedNestedReceiptsAreDetachedAndDeeplyImmutable() throws Exception {
        for(String kind:List.of("probeResult","commitResult")) {
            var raw=valid(kind);String nested=kind.equals("probeResult")?"challenge":"measurement";
            var result=object(ObservationCaptureClockWire.validate(kind,raw).get("value"));var receipt=object(result.get(nested));
            Object original=receipt.get("captureStreamId");object(raw.get(nested)).put("captureStreamId","changed");
            assertEquals(original,receipt.get("captureStreamId"));
            assertThrows(UnsupportedOperationException.class,()->receipt.put("captureStreamId","changed"));
            assertThrows(UnsupportedOperationException.class,()->result.put("usable",false));
        }
    }
    @Test void nonfiniteDirectValuesAreRejectedWithoutChangingTheJsonOracle() throws Exception {
        for(double bad:new double[]{Double.NaN,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY}) {
            var probe=new LinkedHashMap<>(valid("probeRequest"));probe.put("clientSentMonoMs",bad);
            assertEquals(Boolean.FALSE,ObservationCaptureClockWire.validate("probeRequest",probe).get("ok"));
            var measure=new LinkedHashMap<>(valid("measurement"));measure.put("maxDriftPpm",bad);
            assertEquals(Boolean.FALSE,ObservationCaptureClockWire.validate("measurement",measure).get("ok"));
        }
    }
}
