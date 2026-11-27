package com.runnershigh.service.evidence;

import com.runnershigh.service.auth.AccountPrincipal;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.async.DeferredResult;

import static com.runnershigh.service.observations.ObservationValues.map;

/** Single-instance rendezvous. Only an authenticated, live console response can receive bytes. */
@Component
final class LocalPhotoRelay {
    static final int MAX_IMAGE_BYTES = 16_777_216;
    private static final int MAX_REQUESTS = 32;
    private final Clock clock;
    private final Duration wait;
    private final LinkedHashMap<String, Ticket> tickets = new LinkedHashMap<>();
    private final Semaphore uploads = new Semaphore(4);

    static final class Failure extends RuntimeException {
        final int status;
        final String code;

        Failure(int status, String code) {
            super(code);
            this.status = status;
            this.code = code;
        }
    }

    static final class Ticket {
        final String id = UUID.randomUUID().toString();
        final AccountPrincipal admin;
        final String sessionId;
        final LocalPhotoRelayTargets.Request source;
        final LocalPhotoRelayTargets.Photo photo;
        final Instant expiresAt;
        private DeferredResult<ResponseEntity<?>> view;
        private HttpSession viewSession;
        private boolean delivering;
        private boolean releaseUploadOnClose;

        Ticket(AccountPrincipal admin, String sessionId, LocalPhotoRelayTargets.Request source,
               LocalPhotoRelayTargets.Photo photo, Instant expiresAt) {
            this.admin = admin;
            this.sessionId = sessionId;
            this.source = source;
            this.photo = photo;
            this.expiresAt = expiresAt;
        }

        private boolean ownedBy(AccountPrincipal actor, String session) {
            return actor != null && admin.accountId().equals(actor.accountId()) && sessionId.equals(session);
        }
    }

    LocalPhotoRelay(Clock clock, @Value("${rhv.local-photos.request-ttl:35s}") Duration wait) {
        if (wait.compareTo(Duration.ofSeconds(2)) < 0 || wait.compareTo(Duration.ofSeconds(60)) > 0) {
            throw new IllegalArgumentException("Local photo relay request TTL must be between 2s and 60s");
        }
        this.clock = clock;
        this.wait = wait;
    }

    synchronized Ticket create(AccountPrincipal admin, HttpSession session, LocalPhotoRelayTargets.Request source,
                               LocalPhotoRelayTargets.Photo photo) {
        var now = clock.instant();
        tickets.values().removeIf(ticket -> ticket.view == null && !now.isBefore(ticket.expiresAt));
        if (!now.isBefore(photo.expiry())) throw new Failure(410, "expired");
        var sessionId = session.getId();
        long activeForAccount = tickets.values().stream()
                .filter(ticket -> ticket.admin.accountId().equals(admin.accountId())).count();
        if (tickets.size() >= MAX_REQUESTS || activeForAccount >= 2) throw new Failure(429, "busy");
        var end = now.plus(wait);
        var ticket = new Ticket(admin, sessionId, source, photo, photo.expiry().isBefore(end) ? photo.expiry() : end);
        tickets.put(ticket.id, ticket);
        return ticket;
    }

    synchronized Ticket exactAdmin(String id, AccountPrincipal actor, HttpSession session) {
        var ticket = tickets.get(id);
        if (ticket == null || session == null || !ticket.ownedBy(actor, session.getId())) throw new Failure(404, "not_found");
        return ticket;
    }

    synchronized DeferredResult<ResponseEntity<?>> waitForPhoto(Ticket ticket, HttpSession session) {
        if (tickets.get(ticket.id) != ticket || ticket.view != null || !valid(ticket)) throw new Failure(404, "not_found");
        var view = new DeferredResult<ResponseEntity<?>>(Math.max(1, Duration.between(clock.instant(), ticket.expiresAt).toMillis()));
        ticket.viewSession = session;
        ticket.view = view;
        view.onTimeout(() -> complete(ticket, error(clock.instant().isBefore(ticket.photo.expiry())
                ? new Failure(504, "device_unavailable") : new Failure(410, "expired"))));
        view.onError(ignored -> close(ticket));
        view.onCompletion(() -> close(ticket));
        return view;
    }

    synchronized Ticket offer(LocalPhotoRelayTargets.Owner owner) {
        return tickets.values().stream()
                .filter(ticket -> waiting(ticket) && ticket.photo.owner().equals(owner)).findFirst().orElse(null);
    }

    synchronized Ticket waiting(String id) {
        var ticket = tickets.get(id);
        return ticket != null && waiting(ticket) ? ticket : null;
    }

    synchronized HttpSession activeViewSession(Ticket ticket) {
        if (tickets.get(ticket.id) != ticket || !waiting(ticket)) throw new Failure(404, "not_found");
        return ticket.viewSession;
    }

    synchronized boolean waiting(Ticket ticket) {
        return valid(ticket) && ticket.view != null && !ticket.view.isSetOrExpired() && !ticket.delivering;
    }

    synchronized void cancel(Ticket ticket) {
        if (ticket.view == null) close(ticket);
        else complete(ticket, error(new Failure(409, "cancelled")));
    }

    synchronized boolean complete(Ticket ticket, ResponseEntity<?> response) {
        if (tickets.get(ticket.id) != ticket || ticket.view == null || ticket.delivering) return false;
        ticket.delivering = true;
        ticket.viewSession = null;
        return ticket.view.setResult(response);
    }

    synchronized boolean completeImage(Ticket ticket, byte[] image) {
        if (!valid(ticket) || tickets.get(ticket.id) != ticket || !waiting(ticket)) return false;
        ticket.releaseUploadOnClose = true;
        if (complete(ticket, response(200).contentType(MediaType.IMAGE_JPEG)
                .contentLength(image.length).body(image))) return true;
        ticket.releaseUploadOnClose = false;
        return false;
    }

    private synchronized void close(Ticket ticket) {
        tickets.remove(ticket.id, ticket);
        ticket.viewSession = null;
        if (ticket.releaseUploadOnClose) {
            ticket.releaseUploadOnClose = false;
            endUpload();
        }
    }

    boolean valid(Ticket ticket) { return clock.instant().isBefore(ticket.expiresAt); }
    boolean startUpload() { return uploads.tryAcquire(); }
    void endUpload() { uploads.release(); }

    static ResponseEntity.BodyBuilder response(int status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore().cachePrivate())
                .header("X-Content-Type-Options", "nosniff").header("X-Accel-Buffering", "no")
                .header("Cross-Origin-Resource-Policy", "same-origin");
    }

    static ResponseEntity<?> error(Failure failure) {
        return response(failure.status).body(map("code", failure.code));
    }
}
