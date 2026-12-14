package com.runnershigh.service.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.session.jdbc.MySqlJdbcIndexedSessionRepositoryCustomizer;

/** Uses Spring Session's MySQL attribute upsert for concurrent first writes to one session. */
@Configuration(proxyBeanMethods = false)
public class MySqlSessionConfiguration {
    @Bean MySqlJdbcIndexedSessionRepositoryCustomizer mysqlSessionRepositoryCustomizer() {
        return new MySqlJdbcIndexedSessionRepositoryCustomizer();
    }
}
