package com.runnershigh.supervisor.score;

import java.util.Collection;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class NoScoreProvider {

    @Bean
    @ConditionalOnMissingBean(NonFocusScoreProvider.class)
    NonFocusScoreProvider nonFocusScoreProvider() {
        return (Collection<Long> studentIds) -> Map.of();
    }
}
