package com.runnershigh.service.observations;

import com.runnershigh.service.shared.LegacyStorageFixtureOnly;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Keep the durable protocol boundary when new intake is disabled or a legacy client reconnects. */
@Configuration(proxyBeanMethods=false)
@LegacyStorageFixtureOnly
public class StudyInputModeConfiguration {
    @Bean StudyInputModeGuard studyInputModeGuard(JdbcTemplate jdbc){return new StudyInputModeGuard(jdbc);}
}
