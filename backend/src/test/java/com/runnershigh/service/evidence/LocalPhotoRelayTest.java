package com.runnershigh.service.evidence;

import com.runnershigh.service.auth.AccountPrincipal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpSession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class LocalPhotoRelayTest {
    private final LocalPhotoRelayEvents events = mock(LocalPhotoRelayEvents.class);

    @Test
    void anUnclaimedOfferReturnsToTheQueueWithoutReleasingAnUploadInProgress() {
        var clock = new AdvanceableClock();
        var relay = new LocalPhotoRelay(clock, Duration.ofSeconds(35), Duration.ofSeconds(4), events);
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

    @Test
    void aTimelineImageThatExpiresDuringUploadReturnsExpiredToTheViewer() {
        var clock = new AdvanceableClock();
        var relay = new LocalPhotoRelay(clock, Duration.ofSeconds(35), Duration.ofSeconds(8), events);
        var admin = new AccountPrincipal("admin", "admin", 1, clock.instant());
        var session = new MockHttpSession();
        String capturedAt = "2026-11-26T00:00:01.000Z";
        var window = new LocalPhotoRelayTargets.Window("study", capturedAt, "2026-11-26T00:00:20.000Z", capturedAt);
        var owner = new LocalPhotoRelayTargets.Owner("facility", "student", "device");
        var photo = new LocalPhotoRelayTargets.Photo(owner, null, null, null, null, null, window);
        var request = new LocalPhotoRelayTargets.Request("facility", "student", "timeline", null,
                "2026-11-26", "report", 1L, null, 0L, capturedAt);
        var ticket = relay.create(admin, session, request, photo);
        var view = relay.waitForPhoto(ticket, session);
        assertThat(relay.reserveOffer(ticket)).isTrue();
        assertThat(relay.startUpload(ticket)).isTrue();

        clock.now = clock.now.plusSeconds(1);

        assertThat(relay.completeImage(ticket, new byte[0], capturedAt)).isFalse();
        assertThat(view.getResult()).isInstanceOfSatisfying(ResponseEntity.class,
                result -> assertThat(result.getStatusCode().value()).isEqualTo(410));
        relay.endUpload(ticket, false);
    }

    @Test
    void releasingASlotWakesOneStillWaitingOwnerInOrder() {
        var clock = new AdvanceableClock();
        var relay = new LocalPhotoRelay(clock, Duration.ofSeconds(35), Duration.ofSeconds(8), events);
        when(events.photoRequested(any())).thenReturn(true);
        var tickets = fullRelayWithWaiters(relay, clock);
        var cancelled = tickets.get(4);
        var first = tickets.get(5);
        var second = tickets.get(6);
        assertThat(relay.reserveOffer(first)).isFalse();
        relay.cancel(cancelled);
        releaseUpload(relay, tickets.get(0));
        verify(events).photoRequested(first.photo.owner());
        verifyNoMoreInteractions(events);
        assertThat(relay.reserveOffer(first)).isTrue();
        releaseUpload(relay, tickets.get(1));
        verify(events).photoRequested(second.photo.owner());
        verifyNoMoreInteractions(events);
        assertThat(relay.reserveOffer(second)).isTrue();
    }

    @Test
    void expiredOrDisconnectedWaitersDoNotHoldASlot() {
        var clock = new AdvanceableClock();
        var relay = new LocalPhotoRelay(clock, Duration.ofSeconds(35), Duration.ofSeconds(8), events);
        var tickets = fullRelayWithWaiters(relay, clock);
        var expired = tickets.get(4);
        var offline = tickets.get(5);
        var online = tickets.get(6);
        when(events.photoRequested(online.photo.owner())).thenReturn(true);
        clock.now = clock.now.plusSeconds(1);
        assertThat(relay.waiting(expired)).isFalse();
        releaseUpload(relay, tickets.getFirst());
        verify(events).photoRequested(offline.photo.owner());
        verify(events).photoRequested(online.photo.owner());
        verifyNoMoreInteractions(events);
        // A fallback poll can still take the available permit before the notified device does.
        assertThat(relay.reserveOffer(offline)).isTrue();
        assertThat(relay.reserveOffer(online)).isFalse();
        releaseUpload(relay, tickets.get(1));
        assertThat(relay.reserveOffer(online)).isTrue();
    }

    private static void releaseUpload(LocalPhotoRelay relay, LocalPhotoRelay.Ticket ticket) {
        assertThat(relay.startUpload(ticket)).isTrue();
        relay.cancel(ticket);
        relay.endUpload(ticket, false);
    }

    private static ArrayList<LocalPhotoRelay.Ticket> fullRelayWithWaiters(LocalPhotoRelay relay, Clock clock) {
        var admin = new AccountPrincipal("admin", "admin", 1, clock.instant());
        var session = new MockHttpSession();
        var tickets = new ArrayList<LocalPhotoRelay.Ticket>();
        for (int i = 0; i < 7; i++) {
            var owner = new LocalPhotoRelayTargets.Owner("facility", "student-" + i, "device-" + i);
            // The first waiter reaches the seven-day photo retention limit one second later.
            var capturedAt = i == 4 ? clock.instant().minus(Duration.ofDays(7)).plusSeconds(1) : clock.instant();
            var photo = new LocalPhotoRelayTargets.Photo(owner, "capture", null, capturedAt.toString(), null, null);
            var request = new LocalPhotoRelayTargets.Request("facility", owner.studentId(), "alert", "capture",
                    null, null, null, "alert");
            var ticket = relay.create(admin, session, request, photo);
            relay.waitForPhoto(ticket, session);
            tickets.add(ticket);
            assertThat(relay.reserveOffer(ticket)).isEqualTo(i < 4);
        }
        return tickets;
    }

    private static final class AdvanceableClock extends Clock {
        private Instant now = Instant.parse("2026-12-03T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
