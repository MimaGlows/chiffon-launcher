package dev.chiffon.launcher.sync;

import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Per-task {@code event.progress} throttler implementing:
 * <ul>
 *   <li>Configurable fixed window (default {@value #DEFAULT_WINDOW_MS} ms) with trailing coalescing flush so the
 *       latest progress snapshot in a burst is never dropped.</li>
 *   <li>Immediate pass-through on the very first event or whenever {@code phase}, {@code status}, or
 *       {@code cancellable} changes, cancelling any pending trailing flush.</li>
 *   <li>Strict zero-late-emission guarantee after {@link #close()} returns: emissions run under the internal
 *       lock so no timer callback or concurrent {@link #submit(ProgressPayload)} can emit after close.</li>
 * </ul>
 */
public final class ProgressThrottler implements AutoCloseable {
    public static final long DEFAULT_WINDOW_MS = 150L;

    public record ProgressPayload(
            String status,
            String phase,
            boolean cancellable,
            int completed,
            int total,
            long bytesDone,
            Long bytesTotal,
            long speedBps,
            Long etaSeconds,
            String currentItem
    ) {
        public ProgressPayload {
            Objects.requireNonNull(status, "status");
            Objects.requireNonNull(phase, "phase");
        }
    }

    private final long windowNanos;
    private final ScheduledExecutorService scheduler;
    private final LongSupplier nanoTimeSource;
    private final Consumer<ProgressPayload> emitter;

    private final Object lock = new Object();
    private boolean closed;
    private boolean emittedAny;
    private long lastEmitNanos;
    private String lastPhase;
    private String lastStatus;
    private Boolean lastCancellable;
    private ProgressPayload pendingTrailing;
    private ScheduledFuture<?> scheduledFlush;

    public ProgressThrottler(
            ScheduledExecutorService scheduler,
            Consumer<ProgressPayload> emitter
    ) {
        this(DEFAULT_WINDOW_MS, scheduler, System::nanoTime, emitter);
    }

    public ProgressThrottler(
            long windowMs,
            ScheduledExecutorService scheduler,
            LongSupplier nanoTimeSource,
            Consumer<ProgressPayload> emitter
    ) {
        if (windowMs <= 0L) {
            throw new IllegalArgumentException("windowMs must be positive: " + windowMs);
        }
        this.windowNanos = TimeUnit.MILLISECONDS.toNanos(windowMs);
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.nanoTimeSource = Objects.requireNonNull(nanoTimeSource, "nanoTimeSource");
        this.emitter = Objects.requireNonNull(emitter, "emitter");
    }

    public void submit(ProgressPayload payload) {
        Objects.requireNonNull(payload, "payload");
        synchronized (lock) {
            if (closed) {
                return;
            }
            long now = nanoTimeSource.getAsLong();
            boolean urgent = !emittedAny
                    || !Objects.equals(payload.phase(), lastPhase)
                    || !Objects.equals(payload.status(), lastStatus)
                    || !Objects.equals(payload.cancellable(), lastCancellable);
            long elapsedNanos = now - lastEmitNanos;
            if (urgent || elapsedNanos >= windowNanos) {
                cancelScheduledLocked();
                pendingTrailing = null;
                emitLocked(payload, now);
            } else {
                pendingTrailing = payload;
                if (scheduledFlush == null) {
                    long delayNanos = Math.max(1L, windowNanos - elapsedNanos);
                    scheduledFlush = scheduler.schedule(this::flushTrailing, delayNanos, TimeUnit.NANOSECONDS);
                }
            }
        }
    }

    private void flushTrailing() {
        synchronized (lock) {
            scheduledFlush = null;
            if (closed || pendingTrailing == null) {
                pendingTrailing = null;
                return;
            }
            ProgressPayload toEmit = pendingTrailing;
            pendingTrailing = null;
            emitLocked(toEmit, nanoTimeSource.getAsLong());
        }
    }

    private void emitLocked(ProgressPayload payload, long nowNanos) {
        emittedAny = true;
        lastEmitNanos = nowNanos;
        lastPhase = payload.phase();
        lastStatus = payload.status();
        lastCancellable = payload.cancellable();
        emitter.accept(payload);
    }

    private void cancelScheduledLocked() {
        if (scheduledFlush != null) {
            scheduledFlush.cancel(false);
            scheduledFlush = null;
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            cancelScheduledLocked();
            pendingTrailing = null;
        }
    }
}
