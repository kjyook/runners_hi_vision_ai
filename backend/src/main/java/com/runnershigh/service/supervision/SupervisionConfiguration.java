package com.runnershigh.service.supervision;

import com.runnershigh.service.supervision.engine.Behavior;
import com.runnershigh.service.supervision.engine.BehaviorThreshold;
import com.runnershigh.service.supervision.engine.EngineConfig;
import com.runnershigh.service.supervision.engine.MonitoringEngine;
import com.runnershigh.service.supervision.engine.ReasonPolicy;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SupervisionProperties.class)
public class SupervisionConfiguration {

    @Bean
    MonitoringEngine supervisionEngine(SupervisionProperties p) {
        return new MonitoringEngine(engineConfig(p));
    }

    static EngineConfig engineConfig(SupervisionProperties p) {
        return new EngineConfig(
                Map.of(
                        Behavior.ABSENCE, new BehaviorThreshold(p.absenceSuspect(), p.absenceNonFocus()),
                        Behavior.LYING_DOWN, new BehaviorThreshold(p.lyingSuspect(), p.lyingNonFocus()),
                        Behavior.PHONE_USAGE, new BehaviorThreshold(p.phoneSuspect(), p.phoneNonFocus())),
                p.normalReportsToClose(),
                p.maxReportGap(),
                p.staleAfter(),
                ReasonPolicy.LONGEST_DURATION,
                List.of(Behavior.PHONE_USAGE, Behavior.LYING_DOWN, Behavior.ABSENCE));
    }
}
