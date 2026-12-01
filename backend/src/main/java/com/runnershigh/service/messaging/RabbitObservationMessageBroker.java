package com.runnershigh.service.messaging;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

final class RabbitObservationMessageBroker implements ObservationMessageBroker, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RabbitObservationMessageBroker.class);
    private static final AMQP.BasicProperties DURABLE_JSON = new AMQP.BasicProperties.Builder()
            .contentType("application/json").deliveryMode(2).build();
    private static final long FAILED_TTL_MS = Duration.ofMinutes(10).toMillis();
    private static final int MAX_MESSAGE_BYTES = 2 * 1024 * 1024;
    private record Counters(LongAdder publishFailed, LongAdder retried, LongAdder rejected) {
        Counters() { this(new LongAdder(), new LongAdder(), new LongAdder()); }
    }
    private final Map<Lane, Counters> counters = Map.of(
            Lane.INTERVAL, new Counters(), Lane.LIVE, new Counters(), Lane.END, new Counters());
    private final ConnectionFactory factory;
    private final String prefix;
    private final long confirmMillis;
    private final long retryMillis;
    private final Map<Lane, Integer> workerCounts;
    private final Map<Lane, Semaphore> publishing;
    private final ScheduledExecutorService starter;
    private final Map<Lane, BrokerLink> publishers;
    private final Map<Lane, BrokerLink> consumers;
    private volatile boolean closed;

    RabbitObservationMessageBroker(ConnectionFactory factory, String prefix, Duration confirmTimeout, Duration retryDelay,
            int publishConcurrency, int intervalConsumers, int liveConsumers, int endPublishConcurrency, int endConsumers) {
        if (!prefix.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,62}") || confirmTimeout.toMillis() < 1
                || retryDelay.toMillis() < 1 || publishConcurrency < 1 || intervalConsumers < 1 || liveConsumers < 1
                || endPublishConcurrency < 1 || endConsumers < 1) {
            throw new IllegalArgumentException("Invalid RabbitMQ delivery limits");
        }
        this.factory = factory;
        this.prefix = prefix;
        this.confirmMillis = confirmTimeout.toMillis();
        this.retryMillis = retryDelay.toMillis();
        this.workerCounts = Map.of(Lane.INTERVAL, intervalConsumers, Lane.LIVE, liveConsumers, Lane.END, endConsumers);
        this.publishing = Map.of(Lane.INTERVAL, new Semaphore(publishConcurrency),
                Lane.LIVE, new Semaphore(publishConcurrency), Lane.END, new Semaphore(endPublishConcurrency));
        this.publishers = links("publisher");
        this.consumers = links("consumer");
        this.starter = Executors.newScheduledThreadPool(Lane.values().length,
                Thread.ofPlatform().daemon().name("observation-broker-start-", 0).factory());
    }

    @Override
    public void publish(Lane lane, byte[] body) {
        if (body.length < 1 || body.length > MAX_MESSAGE_BYTES) {
            throw new InvalidMessage("Invalid observation message size");
        }
        var permits = publishing.get(lane);
        if (!permits.tryAcquire()) {
            counters.get(lane).publishFailed().increment();
            throw new Unavailable("Observation publishing is busy");
        }
        Channel channel = null;
        var link = publishers.get(lane);
        try {
            channel = link.connection().createChannel();
            link.ensureRoute(channel, lane);
            channel.confirmSelect();
            var returned = new AtomicBoolean();
            channel.addReturnListener(message -> returned.set(true));
            channel.basicPublish("", queue(lane), true, DURABLE_JSON, body);
            if (!channel.waitForConfirms(confirmMillis) || returned.get()) {
                if (returned.get()) link.invalidateRoute();
                throw new Unavailable("Observation publish not confirmed");
            }
        } catch (InterruptedException interrupted) {
            counters.get(lane).publishFailed().increment();
            Thread.currentThread().interrupt();
            throw new Unavailable("Observation publish interrupted", interrupted);
        } catch (Exception notConfirmed) {
            counters.get(lane).publishFailed().increment();
            throw new Unavailable("Observation publish not confirmed", notConfirmed);
        } finally {
            close(channel);
            permits.release();
        }
    }

    @Override
    public AutoCloseable consume(Lane lane, Consumer<byte[]> handler) {
        var registration = new Registration(lane, handler);
        var task = starter.scheduleWithFixedDelay(registration::ensureWorkers, 0, retryMillis, TimeUnit.MILLISECONDS);
        return () -> {
            task.cancel(false);
            registration.close();
        };
    }

    @Scheduled(scheduler = "observationQueueScheduler", fixedDelayString = "${rhv.messaging.telemetry.poll-delay:PT1M}",
            initialDelayString = "${rhv.messaging.telemetry.poll-delay:PT1M}")
    void inspectQueues() {
        for (var lane : Lane.values()) {
            var result = counters.get(lane);
            Channel channel = null;
            try {
                channel = consumers.get(lane).connection().createChannel();
                var active = channel.queueDeclarePassive(queue(lane));
                int failed = channel.queueDeclarePassive(queue(lane) + ".failed").getMessageCount();
                LOG.atLevel(failed > 0 ? org.slf4j.event.Level.WARN : org.slf4j.event.Level.INFO).log(
                        "observation_queue lane={} ready={} failed_ready={} consumers={} publish_failures_total={} redelivery_requests_total={} rejected_total={}",
                        lane, active.getMessageCount(), failed, active.getConsumerCount(), result.publishFailed().sum(),
                        result.retried().sum(), result.rejected().sum());
            } catch (Exception unavailable) {
                LOG.warn("observation_queue lane={} inspection_unavailable={} publish_failures_total={}",
                        lane, unavailable.getClass().getSimpleName(), result.publishFailed().sum());
            } finally {
                close(channel);
            }
        }
    }

    private Map<Lane, BrokerLink> links(String type) {
        return Map.of(Lane.LIVE, new BrokerLink(type + ".live"), Lane.INTERVAL, new BrokerLink(type + ".interval"),
                Lane.END, new BrokerLink(type + ".end"));
    }

    private String queue(Lane lane) { return prefix + "." + lane.name().toLowerCase(Locale.ROOT); }

    private final class BrokerLink {
        private final String name;
        private Connection connection;
        private boolean routeReady;

        BrokerLink(String name) { this.name = "rhv-observations-" + name; }

        synchronized Connection connection() throws Exception {
            if (closed) throw new Unavailable("Observation broker closed");
            if (connection == null || !connection.isOpen()) {
                routeReady = false;
                connection = factory.newConnection(name);
            }
            return connection;
        }

        synchronized void ensureRoute(Channel channel, Lane lane) throws IOException {
            if (routeReady) return;
            declare(channel, lane);
            routeReady = true;
        }

        synchronized void invalidateRoute() { routeReady = false; }

        synchronized void close() { if (connection != null) connection.abort(); }
    }

    private void declare(Channel channel, Lane lane) throws IOException {
        String queue = queue(lane);
        String failed = queue + ".failed";
        channel.queueDeclare(failed, true, false, false, Map.of("x-queue-type", "quorum", "x-message-ttl", FAILED_TTL_MS));
        channel.queueDeclare(queue, true, false, false, Map.of("x-queue-type", "quorum",
                "x-dead-letter-exchange", "", "x-dead-letter-routing-key", failed, "x-delivery-limit", -1,
                "x-message-ttl", lane.messageTtl().toMillis(),
                "x-dead-letter-strategy", "at-least-once", "x-overflow", "reject-publish"));
    }

    private final class Registration {
        private final Lane lane;
        private final Consumer<byte[]> handler;
        private record Worker(Channel channel, AtomicBoolean stale) {}
        private final List<Worker> channels = new ArrayList<>();
        private boolean stopped;
        private boolean waiting;

        Registration(Lane lane, Consumer<byte[]> handler) {
            this.lane = lane;
            this.handler = handler;
        }

        synchronized void ensureWorkers() {
            if (stopped) return;
            try {
                channels.removeIf(worker -> {
                    if (!worker.stale().get()) return false;
                    RabbitObservationMessageBroker.close(worker.channel());
                    return true;
                });
                while (channels.size() < workerCounts.get(lane)) {
                    Channel channel = consumers.get(lane).connection().createChannel();
                    try {
                        declare(channel, lane);
                        channel.basicQos(1);
                        var stale = new AtomicBoolean();
                        channel.addShutdownListener(reason -> {
                            if (!reason.isInitiatedByApplication()) stale.set(true);
                        });
                        channel.basicConsume(queue(lane), false, (tag, delivery) -> deliver(channel,
                                delivery.getEnvelope().getDeliveryTag(), delivery.getBody()), tag -> {
                            stale.set(true);
                            LOG.warn("RabbitMQ consumer cancelled for {}", lane);
                        });
                        channels.add(new Worker(channel, stale));
                    } catch (Exception invalid) {
                        RabbitObservationMessageBroker.close(channel);
                        throw invalid;
                    }
                }
                waiting = false;
            } catch (Exception unavailable) {
                if (!waiting) LOG.warn("RabbitMQ consumer for {} is waiting for the broker", lane);
                waiting = true;
            }
        }

        private void deliver(Channel channel, long tag, byte[] body) throws IOException {
            try {
                if (body.length < 1 || body.length > MAX_MESSAGE_BYTES) throw new InvalidMessage("Invalid observation message size");
                handler.accept(body);
            } catch (InvalidMessage invalid) {
                counters.get(lane).rejected().increment();
                LOG.warn("RabbitMQ delivery rejected for {}", lane);
                channel.basicReject(tag, false);
                return;
            } catch (RuntimeException retry) {
                // One delivery per worker. A transient database fault cannot hot-loop on the broker.
                try {
                    Thread.sleep(retryMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                counters.get(lane).retried().increment();
                LOG.warn("RabbitMQ delivery will retry for {} ({})", lane, retry.getClass().getSimpleName());
                channel.basicNack(tag, false, true);
                return;
            }
            channel.basicAck(tag, false);
        }

        synchronized void close() {
            stopped = true;
            channels.forEach(worker -> RabbitObservationMessageBroker.close(worker.channel()));
            channels.clear();
        }
    }

    private static void close(Channel channel) {
        if (channel != null) try { channel.abort(); } catch (IOException ignored) {}
    }

    @Override
    public void close() {
        closed = true;
        starter.shutdownNow();
        consumers.values().forEach(BrokerLink::close);
        publishers.values().forEach(BrokerLink::close);
    }
}
