package com.runnershigh.supervisor.db;

import org.hibernate.boot.model.naming.PhysicalNamingStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class DbConfiguration {

    /** Spring Boot 가 이 빈을 Hibernate 이름 규칙으로 사용한다. */
    @Bean
    PhysicalNamingStrategy physicalNamingStrategy(SupervisorDbProperties properties) {
        return new TableNameOverrideNamingStrategy(properties.tableNames());
    }
}
