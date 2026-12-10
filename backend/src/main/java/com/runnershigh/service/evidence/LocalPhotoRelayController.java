package com.runnershigh.service.evidence;

import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.devices.DeviceFailure;
import com.runnershigh.service.devices.DevicePolicy;
import com.runnershigh.service.devices.DeviceService;
import com.runnershigh.service.shared.ServiceTime;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static com.runnershigh.service.evidence.LocalPhotoRelay.*;
import static com.runnershigh.service.observations.ObservationValues.count;
import static com.runnershigh.service.observations.ObservationValues.countValue;
import static com.runnershigh.service.observations.ObservationValues.hash;
import static com.runnershigh.service.observations.ObservationValues.id;
import static com.runnershigh.service.observations.ObservationValues.instant;
import static com.runnershigh.service.observations.ObservationValues.map;

@RestController
@RequestMapping("/api/local-photos")
final class LocalPhotoRelayController {
    private static final MediaType JPEG = MediaType.IMAGE_JPEG;
    private static final Set<String> REPORT_KEYS = Set.of("facilityId", "studentId", "kind", "evidenceId", "serviceDate", "reportId", "revision");
    private static final Set<String> TIMELINE_KEYS = Set.of("facilityId", "studentId", "kind", "serviceDate", "reportId", "revision", "segment", "at");
    private static final Set<String> ALERT_KEYS = Set.of("facilityId", "studentId", "kind", "evidenceId", "alertId");
    private static final Set<String> LIVE_KEYS = Set.of("facilityId", "studentId", "kind");
    private static final Set<String> LIVE_REFRESH_KEYS = Set.of("facilityId", "studentId", "kind", "after");
    private static final Set<String> OWNER_KEYS = Set.of("facilityId", "studentId", "deviceId");
    private static final Set<String> LOCAL_FAILURES = Set.of("permission_required", "not_found", "expired");
    private final LocalPhotoRelay relay;
    private final LocalPhotoRelayEvents events;
    private final LocalPhotoRelayTargets targets;
    private final DeviceService devices;
    private final DevicePolicy policy;

    LocalPhotoRelayController(LocalPhotoRelay relay, LocalPhotoRelayEvents events, LocalPhotoRelayTargets targets,
                              DeviceService devices, DevicePolicy policy) {
        this.relay = relay;
        this.events = events;
        this.targets = targets;
        this.devices = devices;
        this.policy = policy;
    }

    @PostMapping("/requests")
    ResponseEntity<?> create(@AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest http, @RequestBody Map<String, Object> body) {
        var target = selection(body);
        var session = http.getSession(false);
        var photo = targets.resolve(actor, session, target);
        if (photo == null) throw new Failure(404, "not_found");
        var ticket = relay.create(actor, session, target, photo);
        return response(201).body(map("requestId", ticket.id, "expiresAt", ServiceTime.format(ticket.expiresAt)));
    }

    @GetMapping("/requests/{id}/view")
    DeferredResult<ResponseEntity<?>> view(@AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest http, @PathVariable String id) {
        requireSameOrigin(http);
        var session = http.getSession(false);
        var ticket = relay.exactAdmin(id, actor, session);
        var owner = ticket.photo.owner();
        targets.requireAdmin(actor, session, owner.facilityId(), owner.studentId());
        var result = relay.waitForPhoto(ticket, session);
        events.photoRequested(owner);
        return result;
    }

    @DeleteMapping("/requests/{id}")
    ResponseEntity<?> cancel(@AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest http, @PathVariable String id) {
        var ticket = relay.exactAdmin(id, actor, http.getSession(false));
        relay.cancel(ticket);
        return response(204).build();
    }

    @GetMapping("/device/events")
    ResponseEntity<SseEmitter> deviceEvents(@AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest http,
                                           @RequestParam MultiValueMap<String, String> query) throws IOException {
        requireSameOrigin(http);
        if (!query.keySet().equals(OWNER_KEYS) || query.values().stream().anyMatch(values -> values.size() != 1))
            throw new Failure(400, "invalid_request");
        var fields = query.toSingleValueMap();
        var owner = new LocalPhotoRelayTargets.Owner(identifier(fields, "facilityId"),
                identifier(fields, "studentId"), identifier(fields, "deviceId"));
        var session = http.getSession(false);
        var proof = deviceProof(http);
        var connection = deviceConnection(actor, session, proof, owner);
        if (!"connected".equals(connection.get("status"))) throw new Failure(403, "forbidden");
        long remainingMs = Duration.between(Instant.parse((String) connection.get("checkedAt")),
                Instant.parse((String) connection.get("expiresAt"))).toMillis();
        var stream = events.subscribe(owner, remainingMs,
                () -> "connected".equals(deviceConnection(actor, session, proof, owner).get("status")));
        return response(200).contentType(MediaType.TEXT_EVENT_STREAM).body(stream);
    }

    @PostMapping("/device/poll")
    ResponseEntity<?> poll(@AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest http, @RequestBody Map<String, Object> body) {
        if (!body.keySet().equals(OWNER_KEYS)) throw new Failure(400, "invalid_request");
        var owner = new LocalPhotoRelayTargets.Owner(identifier(body, "facilityId"), identifier(body, "studentId"), identifier(body, "deviceId"));
        var ticket = relay.candidate(owner);
        if (ticket == null) return response(204).build();
        try {
            requireDevice(actor, http, owner);
        } catch (Failure | AuthenticationException | AccessDeniedException denied) {
            // An unmatched browser must not discover whether a request exists for another device.
            return response(204).build();
        }
        requireRequester(ticket);
        if (!relay.reserveOffer(ticket)) return response(204).build();
        var photo = ticket.photo;
        if (photo.window() != null) {
            var window = photo.window();
            return response(200).body(map("requestId", ticket.id, "expiresAt", ServiceTime.format(ticket.expiresAt),
                    "facilityId", owner.facilityId(), "studentId", owner.studentId(), "deviceId", owner.deviceId(),
                    "window", map("sessionId", window.sessionId(), "start", window.start(), "end", window.end(), "at", window.at())));
        }
        return response(200).body(map("requestId", ticket.id, "expiresAt", ServiceTime.format(ticket.expiresAt),
                "facilityId", owner.facilityId(), "studentId", owner.studentId(), "deviceId", owner.deviceId(),
                "captureId", photo.captureId(), "evidenceId", photo.evidenceId(), "capturedAt", photo.capturedAt(),
                "expectedHash", photo.expectedHash(), "byteSize", photo.byteSize()));
    }

    @PostMapping(path = "/device/{id}/image", consumes = MediaType.IMAGE_JPEG_VALUE)
    ResponseEntity<?> image(@AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest http, @PathVariable String id) {
        var ticket = deviceTicket(id, actor, http);
        String capturedAt = null;
        String digest = null;
        if (ticket.photo.window() != null) {
            capturedAt = http.getHeader("X-Photo-Captured-At");
            digest = http.getHeader("X-Photo-SHA256");
            if (!ticket.photo.window().contains(capturedAt) || !hash(digest))
                throw new Failure(422, "invalid_image");
            if (!relay.canDeliver(capturedAt)) {
                var expired = new Failure(410, "expired");
                relay.complete(ticket, error(expired));
                throw expired;
            }
        }
        int expected = ticket.photo.byteSize() == null ? MAX_IMAGE_BYTES : ticket.photo.byteSize();
        if (http.getContentLengthLong() > expected) throw new Failure(413, "image_too_large");
        if (!relay.startUpload(ticket)) throw new Failure(409, "offer_pending");
        boolean delivered = false;
        try {
            byte[] image = readImage(http, ticket, expected);
            if (image.length > expected) throw new Failure(413, "image_too_large");
            if (!matches(ticket.photo, image) || digest != null && !digest.equals(sha256(image))) throw new Failure(422, "invalid_image");
            requireDevice(actor, http, ticket.photo.owner());
            if (!targets.stillSelected(ticket.source, ticket.photo)) {
                relay.complete(ticket, error(new Failure(404, "not_found")));
                throw new Failure(404, "not_found");
            }
            requireRequester(ticket);
            delivered = relay.completeImage(ticket, image, capturedAt);
            if (!delivered) {
                throw new Failure(410, "expired");
            }
            return response(204).build();
        } catch (IOException e) {
            throw new Failure(400, "invalid_image");
        } finally {
            relay.endUpload(ticket, delivered);
        }
    }

    private byte[] readImage(HttpServletRequest http, Ticket ticket, int expected) throws IOException {
        var input = http.getInputStream();
        var bytes = new java.io.ByteArrayOutputStream((int) Math.min(expected, Math.max(1_024, http.getContentLengthLong())));
        var buffer = new byte[16_384];
        while (bytes.size() <= expected) {
            if (relay.waiting(ticket.id) != ticket) throw new Failure(410, "expired");
            int read = input.read(buffer, 0, Math.min(buffer.length, expected + 1 - bytes.size()));
            if (read < 0) break;
            bytes.write(buffer, 0, read);
        }
        return bytes.toByteArray();
    }

    @PostMapping("/device/{id}/unavailable")
    ResponseEntity<?> unavailable(@AuthenticationPrincipal AccountPrincipal actor, HttpServletRequest http,
                                 @PathVariable String id, @RequestBody Map<String, Object> body) {
        if (!body.keySet().equals(Set.of("reason")) || !(body.get("reason") instanceof String reason)
                || !LOCAL_FAILURES.contains(reason)) throw new Failure(400, "invalid_request");
        var ticket = deviceTicket(id, actor, http);
        int status = switch (reason) {
            case "permission_required" -> 409;
            case "expired" -> 410;
            default -> 404;
        };
        relay.complete(ticket, error(new Failure(status, reason)));
        return response(204).build();
    }

    private Ticket deviceTicket(String requestId, AccountPrincipal actor, HttpServletRequest http) {
        var ticket = relay.waiting(requestId);
        if (ticket == null) throw new Failure(404, "not_found");
        requireDevice(actor, http, ticket.photo.owner());
        requireRequester(ticket);
        return ticket;
    }

    private void requireRequester(Ticket ticket) {
        HttpSession session = relay.activeViewSession(ticket);
        try {
            targets.requireAdmin(ticket.admin, session, ticket.photo.owner().facilityId(), ticket.photo.owner().studentId());
        } catch (AuthenticationException | AccessDeniedException e) {
            relay.complete(ticket, error(new Failure(403, "forbidden")));
            throw new Failure(404, "not_found");
        }
    }

    private static void requireSameOrigin(HttpServletRequest http) {
        var sites = http.getHeaders("Sec-Fetch-Site");
        if (sites == null || !sites.hasMoreElements()) return;
        String site = sites.nextElement();
        if (sites.hasMoreElements()) throw new Failure(400, "invalid_request");
        if (!"same-origin".equals(site) && !"none".equals(site)) throw new Failure(403, "forbidden");
    }

    private String deviceProof(HttpServletRequest http) {
        String proof = null;
        if (http.getCookies() != null) for (var cookie : http.getCookies()) {
            if (!policy.cookieName().equals(cookie.getName())) continue;
            if (proof != null) throw new Failure(403, "forbidden");
            proof = cookie.getValue();
        }
        if (proof == null) throw new Failure(403, "forbidden");
        return proof;
    }

    private void requireDevice(AccountPrincipal actor, HttpServletRequest http, LocalPhotoRelayTargets.Owner owner) {
        deviceConnection(actor, http.getSession(false), deviceProof(http), owner);
    }

    private Map<String, Object> deviceConnection(AccountPrincipal actor, HttpSession session, String proof,
                                                  LocalPhotoRelayTargets.Owner owner) {
        try {
            return devices.connection(actor, session, proof, owner.facilityId(), owner.studentId(), owner.deviceId());
        } catch (DeviceFailure e) {
            throw new Failure(403, "forbidden");
        }
    }

    private static LocalPhotoRelayTargets.Request selection(Map<String, Object> body) {
        String facility = identifier(body, "facilityId"), student = identifier(body, "studentId");
        if ("live".equals(body.get("kind"))) {
            if (body.keySet().equals(LIVE_KEYS))
                return new LocalPhotoRelayTargets.Request(facility, student, "live", null, null, null, null, null);
            if (body.keySet().equals(LIVE_REFRESH_KEYS) && instant(body.get("after")))
                return new LocalPhotoRelayTargets.Request(facility, student, "live", null, null, null, null, null, null, (String)body.get("after"));
        }
        if ("timeline".equals(body.get("kind")) && body.keySet().equals(TIMELINE_KEYS)) {
            String date = reportDate(body);
            if (!count(body.get("segment"), 0) || !instant(body.get("at"))) throw new Failure(400, "invalid_request");
            return new LocalPhotoRelayTargets.Request(facility, student, "timeline", null, date,
                    identifier(body, "reportId"), countValue(body.get("revision")), null,
                    countValue(body.get("segment")), (String) body.get("at"));
        }
        if ("report".equals(body.get("kind")) && body.keySet().equals(REPORT_KEYS)) {
            return new LocalPhotoRelayTargets.Request(facility, student, "report", identifier(body, "evidenceId"), reportDate(body),
                    identifier(body, "reportId"), countValue(body.get("revision")), null);
        }
        if ("alert".equals(body.get("kind")) && body.keySet().equals(ALERT_KEYS)) {
            return new LocalPhotoRelayTargets.Request(facility, student, "alert", identifier(body, "evidenceId"), null, null, null, identifier(body, "alertId"));
        }
        throw new Failure(400, "invalid_request");
    }

    private static String reportDate(Map<String, Object> body) {
        if (!(body.get("serviceDate") instanceof String date) || !instant(date + "T00:00:00.000Z") || !count(body.get("revision"), 1))
            throw new Failure(400, "invalid_request");
        return date;
    }

    private static String identifier(Map<String, ?> body, String key) {
        if (!id(body.get(key))) throw new Failure(400, "invalid_request");
        return (String) body.get(key);
    }

    static boolean matches(LocalPhotoRelayTargets.Photo photo, byte[] image) {
        if (!EvidenceImages.matches(image, JPEG.toString())) return false;
        if (photo.expectedHash() == null) return true;
        return image.length == photo.byteSize() && photo.expectedHash().equals(sha256(image));
    }

    private static String sha256(byte[] image) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(image));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<?> failed(Failure e) { return error(e); }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<?> denied() { return error(new Failure(403, "forbidden")); }

    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<?> unauthenticated() { return error(new Failure(401, "unauthenticated")); }
}
