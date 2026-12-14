package com.runnershigh.service.observations;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Explicit deployment inputs; development examples never attest model or capture accuracy. */
@Component
public record ObservationIntakePolicy(String version,double maxUncertaintyMs,double frameTimingBudgetMs,
        int maxAuditRecords,String modelRegistryJson) {
    public ObservationIntakePolicy(@Value("${rhv.observation-intake.policy-version}") String version,
            @Value("${rhv.observation-intake.max-uncertainty-ms}") double maxUncertaintyMs,
            @Value("${rhv.observation-intake.frame-timing-budget-ms}") double frameTimingBudgetMs,
            @Value("${rhv.observation-intake.max-audit-records}") int maxAuditRecords,
            @Value("${rhv.observation-intake.model-registry-json}") String modelRegistryJson) {
        try {
            new ObservationCaptureAssessment.Policy(version,maxUncertaintyMs,frameTimingBudgetMs);
            if(maxAuditRecords<1||modelRegistryJson==null||modelRegistryJson.length()>65536)
                throw new IllegalArgumentException();
            ObservationModelRegistry.fromJson(modelRegistryJson);
        }catch(RuntimeException invalid){throw new IllegalArgumentException("invalid_observation_intake_policy");}
        this.version=version;this.maxUncertaintyMs=maxUncertaintyMs;this.frameTimingBudgetMs=frameTimingBudgetMs;
        this.maxAuditRecords=maxAuditRecords;this.modelRegistryJson=modelRegistryJson;
    }
    public ObservationCaptureAssessment.Policy capturePolicy() {
        return new ObservationCaptureAssessment.Policy(version,maxUncertaintyMs,frameTimingBudgetMs);
    }
    public ObservationModelRegistry registry() {return ObservationModelRegistry.fromJson(modelRegistryJson);}
}
