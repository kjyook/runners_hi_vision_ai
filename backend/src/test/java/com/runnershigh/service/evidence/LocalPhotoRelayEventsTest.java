package com.runnershigh.service.evidence;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

class LocalPhotoRelayEventsTest {
    @Test
    void oneStreamPerOwnerAndTotalCapacityAreEnforcedWithLeaseBoundTimeout() throws Exception {
        var events = new LocalPhotoRelayEvents(2);
        try {
            var first = owner("first");
            assertThat(events.subscribe(first, 1_000, () -> true).getTimeout()).isEqualTo(1_000L);
            assertThatExceptionOfType(LocalPhotoRelay.Failure.class)
                    .isThrownBy(() -> events.subscribe(first, 60_000, () -> true))
                    .withMessage("busy");
            assertThat(events.subscribe(owner("second"), 60_000, () -> true).getTimeout()).isEqualTo(45_000L);
            assertThatExceptionOfType(LocalPhotoRelay.Failure.class)
                    .isThrownBy(() -> events.subscribe(owner("third"), 60_000, () -> true))
                    .withMessage("busy");
        } finally {
            events.stop();
        }
    }

    @Test
    void newRequestsOnlyRevalidateTheOriginalOwnerAndDiscardRevokedStreams() throws Exception {
        var events = new LocalPhotoRelayEvents(2);
        try {
            var first = owner("first");
            var second = owner("second");
            assertThat(events.photoRequested(first)).isFalse();
            var firstWoken = new CountDownLatch(1);
            var secondWoken = new CountDownLatch(1);
            events.subscribe(first, 60_000, () -> {
                firstWoken.countDown();
                return false;
            });
            events.subscribe(second, 60_000, () -> {
                secondWoken.countDown();
                return true;
            });

            assertThat(events.photoRequested(first)).isTrue();
            assertThat(firstWoken.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(secondWoken.getCount()).isEqualTo(1);
            await().untilAsserted(() ->
                    assertThat(events.subscribe(first, 60_000, () -> true).getTimeout()).isEqualTo(45_000L));

            assertThat(events.photoRequested(second)).isTrue();
            assertThat(secondWoken.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            events.stop();
        }
    }

    @Test
    void shutdownCompletesExistingStreamsAndRejectsNewSubscriptions() throws Exception {
        var events = new LocalPhotoRelayEvents(2);
        var first = owner("first");
        var woken = new CountDownLatch(1);
        var emitter = events.subscribe(first, 60_000, () -> {
            woken.countDown();
            return true;
        });

        events.stop();
        events.stop();
        assertThat(events.photoRequested(first)).isFalse();

        assertThatExceptionOfType(LocalPhotoRelay.Failure.class)
                .isThrownBy(() -> events.subscribe(first, 60_000, () -> true))
                .withMessage("temporarily_unavailable");
        await().untilAsserted(() -> assertThatExceptionOfType(IllegalStateException.class)
                .isThrownBy(() -> emitter.send("after-shutdown")));
        assertThat(woken.getCount()).isEqualTo(1);
    }

    private static LocalPhotoRelayTargets.Owner owner(String device) {
        return new LocalPhotoRelayTargets.Owner("facility", "student", device);
    }
}
