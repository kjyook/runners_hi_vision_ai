package com.runnershigh.service.observations;
import java.util.*;
import org.junit.jupiter.api.Test;
import static com.runnershigh.service.observations.ObservationValues.*;
import static org.junit.jupiter.api.Assertions.*;
class StudyIntervalPayloadTest {
 @Test void boundedCanonicalRoundTripRejectsDeclaredSizeHashTrailingCompressedAndBomb(){var value=map("schemaVersion",1,"repeated","abc".repeat(1000));var packed=StudyIntervalPayload.pack(value,8192);assertEquals(value,StudyIntervalPayload.unpack(packed.bytes(),packed.canonicalBytes(),8192,packed.hash()));assertThrows(IllegalStateException.class,()->StudyIntervalPayload.unpack(packed.bytes(),packed.canonicalBytes()-1,8192,packed.hash()));assertThrows(IllegalStateException.class,()->StudyIntervalPayload.unpack(packed.bytes(),packed.canonicalBytes()+1,8192,packed.hash()));assertThrows(IllegalStateException.class,()->StudyIntervalPayload.unpack(packed.bytes(),packed.canonicalBytes(),8192,"a".repeat(64)));assertThrows(IllegalStateException.class,()->StudyIntervalPayload.unpack(Arrays.copyOf(packed.bytes(),packed.bytes().length+1),packed.canonicalBytes(),8192,packed.hash()));assertThrows(IllegalStateException.class,()->StudyIntervalPayload.unpack(packed.bytes(),128,128,packed.hash()));assertThrows(IllegalStateException.class,()->StudyIntervalPayload.pack(value,128));var returned=packed.bytes();returned[0]^=127;assertEquals(value,StudyIntervalPayload.unpack(packed.bytes(),packed.canonicalBytes(),8192,packed.hash()));}
}
