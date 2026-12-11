package com.runnershigh.service.evidence;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
final class LocalPhotoRelayEvents {
    private static final long MAX_STREAM_DURATION_MS = 45_000;
    private final ConcurrentHashMap<LocalPhotoRelayTargets.Owner, Subscription> subscriptions = new ConcurrentHashMap<>();
    private final Semaphore slots;
    private final ThreadPoolExecutor writers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), Thread.ofPlatform().daemon().name("photo-notify-", 0).factory());
    private volatile boolean stopping;

    LocalPhotoRelayEvents(@Value("${rhv.local-photos.max-event-streams:1024}") int maxStreams) {
        if (maxStreams < 1 || maxStreams > 10_000)
            throw new IllegalArgumentException("Invalid photo event stream limit");
        slots = new Semaphore(maxStreams);
    }

    private record Subscription(LocalPhotoRelayTargets.Owner owner, SseEmitter emitter, BooleanSupplier authorized,
                                AtomicBoolean pending, AtomicBoolean scheduled) {
        Subscription(LocalPhotoRelayTargets.Owner owner, long remainingMs, BooleanSupplier authorized) {
            this(owner, new SseEmitter(Math.min(MAX_STREAM_DURATION_MS, Math.max(1, remainingMs))), authorized,
                    new AtomicBoolean(), new AtomicBoolean());
        }
    }

    SseEmitter subscribe(LocalPhotoRelayTargets.Owner owner, long remainingMs, BooleanSupplier authorized) throws IOException {
        var stream = new Subscription(owner, remainingMs, authorized);
        var emitter = stream.emitter();
        emitter.onCompletion(() -> remove(stream));
        emitter.onError(ignored -> remove(stream));
        emitter.onTimeout(() -> close(stream));
        // Spring holds this one initial event until the response handler starts.
        emitter.send(ready().reconnectTime(1000));
        register(stream);
        return emitter;
    }

    private synchronized void register(Subscription stream) {
        if (stopping) throw new LocalPhotoRelay.Failure(503, "temporarily_unavailable");
        if (!slots.tryAcquire()) throw new LocalPhotoRelay.Failure(429, "busy");
        if (subscriptions.putIfAbsent(stream.owner(), stream) != null) {
            slots.release();
            throw new LocalPhotoRelay.Failure(429, "busy");
        }
    }

    // True means a subscription was present. Authorization and delivery run on the writer.
    boolean photoRequested(LocalPhotoRelayTargets.Owner owner) {
        var stream = subscriptions.get(owner);
        if (stream == null || stopping) return false;
        stream.pending().set(true);
        dispatch(stream);
        return true;
    }

    private void dispatch(Subscription stream) {
        if (!stream.scheduled().compareAndSet(false, true)) return;
        try {
            writers.execute(() -> notifyStudent(stream));
        } catch (RejectedExecutionException saturated) {
            stream.scheduled().set(false);
            // Existing client polling still claims requests when notification capacity is exhausted.
        }
    }

    private void notifyStudent(Subscription stream) {
        try {
            if (!current(stream) || !stream.pending().getAndSet(false)) return;
            if (!stream.authorized().getAsBoolean()) {
                close(stream);
                return;
            }
            if (current(stream)) stream.emitter().send(ready());
        } catch (IOException disconnected) {
            // Spring completes the async request after an I/O error.
            remove(stream);
        } catch (RuntimeException invalidated) {
            close(stream);
        } finally {
            stream.scheduled().set(false);
            if (current(stream) && stream.pending().get()) dispatch(stream);
        }
    }

    private static SseEmitter.SseEventBuilder ready() {
        return SseEmitter.event().name("photo-request").data("ready");
    }

    private boolean current(Subscription stream) {
        return !stopping && subscriptions.get(stream.owner()) == stream;
    }

    private boolean remove(Subscription stream) {
        if (!subscriptions.remove(stream.owner(), stream)) return false;
        slots.release();
        return true;
    }

    private void close(Subscription stream) {
        if (remove(stream)) stream.emitter().complete();
    }

    @EventListener(ContextClosedEvent.class)
    @PreDestroy
    void stop() {
        List<Subscription> remaining;
        synchronized (this) {
            if (stopping) return;
            stopping = true;
            remaining = List.copyOf(subscriptions.values());
        }
        writers.shutdownNow();
        for (var stream : remaining) {
            // Start closing before the web server waits for graceful shutdown. A slow client
            // holding the emitter's write lock cannot block closing the remaining clients.
            if (remove(stream)) Thread.startVirtualThread(stream.emitter()::complete);
        }
    }
}
