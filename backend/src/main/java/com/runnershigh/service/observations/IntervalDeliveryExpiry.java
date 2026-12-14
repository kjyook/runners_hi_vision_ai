package com.runnershigh.service.observations;

import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/** Cleans staged observations even when interval ingestion switches to synchronous mode. */
final class IntervalDeliveryExpiry {
    private static final Logger LOG = LoggerFactory.getLogger(IntervalDeliveryExpiry.class);
    private final StudyIntervalDeliveryRepository deliveries;
    private final Clock clock;
    private final boolean supported;

    IntervalDeliveryExpiry(StudyIntervalDeliveryRepository deliveries, Clock clock, boolean supported) {
        this.deliveries = deliveries;
        this.clock = clock;
        this.supported = supported;
    }

    @Scheduled(scheduler = "observationQueueScheduler", fixedDelayString = "${rhv.study-intervals.delivery-expiry.poll-delay:PT15S}",
            initialDelayString = "${rhv.study-intervals.delivery-expiry.poll-delay:PT15S}")
    void run() {
        if (!supported) return;
        int expired = deliveries.discardExpired(clock.millis());
        if (expired > 0) LOG.info("interval_delivery_expiry expired={}", expired);
    }
}
