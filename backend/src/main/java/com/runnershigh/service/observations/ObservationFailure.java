package com.runnershigh.service.observations;

import java.util.List;
import java.util.Map;

/** Contract validation details only; never includes the supplied payload. */
public final class ObservationFailure extends RuntimeException {
    private final List<Map<String,Object>> issues;
    public ObservationFailure(String code,String path) {
        super("invalid_payload");
        issues=List.of(Map.of("code",code,"path",path));
    }
    public List<Map<String,Object>> issues(){return issues;}
}
