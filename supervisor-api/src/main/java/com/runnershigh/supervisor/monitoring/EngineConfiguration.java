package com.runnershigh.supervisor.monitoring;

import com.runnershigh.supervisor.monitoring.engine.MonitoringEngine;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class EngineConfiguration {

    @Bean
    MonitoringEngine monitoringEngine(MonitoringProperties properties) {
        return new MonitoringEngine(properties.toEngineConfig());
    }
}
