package com.runnershigh.service.observations;

import java.util.Map;

/** Mandatory historical/quality providers; no permissive default implementation. */
public interface ObservationAssessments {
    Object assessCapture(Map<String,Object> submission, Map<String,Object> context);
    Object assessSessionEvent(Map<String,Object> submission, Map<String,Object> context);
    /** Explicit compatible, incompatible or unverified string; null is a provider failure. */
    Object assessCompatibility(Map<String,Object> submission);
}
