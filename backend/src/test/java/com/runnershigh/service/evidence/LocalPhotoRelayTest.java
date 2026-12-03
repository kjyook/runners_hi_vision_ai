package com.runnershigh.service.evidence;

import com.runnershigh.service.auth.AccountPrincipal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

import static org.assertj.core.api.Assertions.assertThat;

class LocalPhotoRelayTest {
    @Test
    void anUnclaimedOfferReturnsToTheQueueWithoutReleasingAnUploadInProgress() {
        var clock = new AdvanceableClock();
        var relay = new LocalPhotoRelay(clock, Duration.ofSeconds(35), Duration.ofSeconds(4));
        var admin = new AccountPrincipal("admin", "admin", 1, clock.instant());
        var session = new MockHttpSession();
        var tickets = new ArrayList<LocalPhotoRelay.Ticket>();
        for (int index = 0; index < 5; index++) {
            String capture = "capture-" + index;
            var owner = new LocalPhotoRelayTargets.Owner("facility", "student", "device-" + index);
            var photo = new LocalPhotoRelayTargets.Photo(owner, capture, null, clock.instant().toString(), null, null);
            var request = new LocalPhotoRelayTargets.Request("facility", "student", "alert", capture, null, null, null, "alert");
            var ticket = relay.create(admin, session, request, photo);
            relay.waitForPhoto(ticket, session);
            tickets.add(ticket);
        }
        for (var ticket : tickets.subList(0, 4)) assertThat(relay.reserveOffer(ticket)).isTrue();
        var fifth = tickets.getLast();
        assertThat(relay.reserveOffer(fifth)).isFalse();
        var uploading = tickets.getFirst();
        var abandoned = tickets.get(1);
        assertThat(relay.startUpload(uploading)).isTrue();
        assertThat(relay.startUpload(uploading)).isFalse();
        clock.now = clock.now.plusSeconds(4);

        assertThat(relay.startUpload(abandoned)).isFalse();
        assertThat(relay.candidate(abandoned.photo.owner())).isSameAs(abandoned);
        assertThat(relay.candidate(uploading.photo.owner())).isNull();
        assertThat(relay.reserveOffer(fifth)).isTrue();
        assertThat(relay.reserveOffer(abandoned)).isTrue();
        assertThat(relay.reserveOffer(tickets.get(2))).isTrue();
        assertThat(relay.reserveOffer(tickets.get(3))).isFalse();
        relay.endUpload(uploading, false);
    }

    private static final class AdvanceableClock extends Clock {
        private Instant now = Instant.parse("2026-12-03T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
