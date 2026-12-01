package com.runnershigh.service.messaging;

import java.time.Duration;
import java.util.function.Consumer;

/** Keeper of confirmed delivery and consumer settlement. No HTTP or device credentials cross this boundary. */
public interface ObservationMessageBroker {
    enum Lane {
        INTERVAL(Duration.ofHours(6)), LIVE(Duration.ofMinutes(3)), END(Duration.ofHours(6));

        private final Duration messageTtl;

        Lane(Duration messageTtl) { this.messageTtl = messageTtl; }

        public Duration messageTtl() { return messageTtl; }
    }

    void publish(Lane lane, byte[] body);

    /** A normal return acknowledges the delivery. Retry and InvalidMessage request redelivery and dead-lettering. */
    AutoCloseable consume(Lane lane, Consumer<byte[]> handler);

    class Unavailable extends RuntimeException {
        public Unavailable(String message) { super(message); }
        public Unavailable(String message, Throwable cause) { super(message, cause); }
    }

    class Retry extends RuntimeException {
        public Retry(String message) { super(message); }
        public Retry(String message, Throwable cause) { super(message, cause); }
    }

    class InvalidMessage extends RuntimeException {
        public InvalidMessage(String message) { super(message); }
        public InvalidMessage(String message, Throwable cause) { super(message, cause); }
    }
}
