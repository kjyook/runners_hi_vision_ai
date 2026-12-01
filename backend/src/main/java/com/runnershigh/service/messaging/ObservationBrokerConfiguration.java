package com.runnershigh.service.messaging;

import com.rabbitmq.client.ConnectionFactory;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
class ObservationBrokerConfiguration {
    @Bean(name = "observationQueueScheduler", defaultCandidate = false)
    ThreadPoolTaskScheduler observationQueueScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("observation-maintenance-");
        return scheduler;
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "rhv.messaging", name = "enabled", havingValue = "true")
    RabbitObservationMessageBroker observationMessageBroker(
            @Value("${rhv.messaging.uri}") String uri,
            @Value("${rhv.messaging.queue-prefix}") String queuePrefix,
            @Value("${rhv.messaging.confirm-timeout}") Duration confirmTimeout,
            @Value("${rhv.messaging.retry-delay}") Duration retryDelay,
            @Value("${rhv.messaging.publish-concurrency}") int publishConcurrency,
            @Value("${rhv.messaging.interval-consumers}") int intervalConsumers,
            @Value("${rhv.messaging.live-consumers}") int liveConsumers,
            @Value("${rhv.messaging.end-consumers:2}") int endConsumers,
            @Value("${rhv.study.max-concurrent-end-requests:128}") int endPublishConcurrency) {
        var factory = new ConnectionFactory();
        try {
            factory.setUri(uri);
        } catch (Exception invalid) {
            throw new IllegalArgumentException("Invalid RabbitMQ connection settings");
        }
        factory.setConnectionTimeout(Math.toIntExact(confirmTimeout.toMillis()));
        factory.setHandshakeTimeout(Math.toIntExact(confirmTimeout.toMillis()));
        factory.setChannelRpcTimeout(Math.toIntExact(confirmTimeout.toMillis()));
        // The per-lane registrar replaces closed channels, so Rabbit must not recover duplicate consumers.
        factory.setAutomaticRecoveryEnabled(false);
        return new RabbitObservationMessageBroker(factory, queuePrefix, confirmTimeout, retryDelay,
                publishConcurrency, intervalConsumers, liveConsumers, endPublishConcurrency, endConsumers);
    }
}
