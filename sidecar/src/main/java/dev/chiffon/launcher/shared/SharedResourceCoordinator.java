package dev.chiffon.launcher.shared;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Single-flight shared resource coordinator with reference-counted cancellation.
 *
 * <p>Contracts:
 * <ul>
 *   <li>Concurrent callers requesting the same canonical resource key (e.g.
 *       {@code runtime:java:25:windows:x64} or {@code game:1.21.1:neoforge:21.1.268}) coalesce onto
 *       a single in-flight execution.</li>
 *   <li>Subsequent waiters immediately receive a {@code WAITING_SHARED_RESOURCE} progress signal
 *       (with the latest underlying snapshot) and continue receiving underlying progress snapshots.</li>
 *   <li>Cancelling one waiter immediately transitions ONLY that waiter to {@code CANCELLED} without
 *       interrupting the underlying execution while other waiters remain attached.</li>
 *   <li>Only when the LAST waiter cancels ({@code refCount == 0}) is the underlying execution
 *       cancelled, its worker thread interrupted, and the key evicted from the in-flight table.</li>
 *   <li>On underlying failure, the key is evicted immediately and the error is broadcast to all
 *       remaining waiters so subsequent calls can retry cleanly.</li>
 * </ul>
 */
public final class SharedResourceCoordinator {
    public static final String PHASE_PREPARING = "PREPARING";
    public static final String PHASE_WAITING_SHARED_RESOURCE = "WAITING_SHARED_RESOURCE";
    public static final String PHASE_DOWNLOADING = "DOWNLOADING";
    public static final String PHASE_VERIFYING = "VERIFYING";
    public static final String PHASE_COMMITTING = "COMMITTING";

    public record ProgressSnapshot(
            String phase,
            int completed,
            int total,
            long bytesDone,
            Long bytesTotal,
            long speedBps,
            Long etaSeconds,
            String currentItem
    ) {
        public ProgressSnapshot {
            Objects.requireNonNull(phase, "phase");
        }

        public static ProgressSnapshot initial(String phase) {
            return new ProgressSnapshot(phase, 0, 0, 0L, null, 0L, null, null);
        }
    }

    public interface CancellationToken {
        boolean isCancelled();

        void onCancel(Runnable hook);

        default void throwIfCancelled() {
            if (isCancelled() || Thread.currentThread().isInterrupted()) {
                throw new CancellationException("Shared resource task cancelled");
            }
        }
    }

    @FunctionalInterface
    public interface FlightWork<T> {
        T run(CancellationToken cancellation, Consumer<ProgressSnapshot> progressReporter) throws Exception;
    }

    public interface WaiterCallbacks<T> {
        void onProgress(ProgressSnapshot snapshot, boolean waitingSharedResource);

        void onCompleted(T result);

        void onFailed(Throwable error);

        void onCancelled();
    }

    public record JoinResult(
            String key,
            String waiterId,
            boolean joinedExisting,
            int activeWaiterCount
    ) {
    }

    private final Object lock = new Object();
    private final Map<String, Flight<?>> inFlightByKey = new LinkedHashMap<>();
    private final Map<String, Flight<?>> flightByWaiterId = new LinkedHashMap<>();
    private final ExecutorService executor;
    private final boolean ownsExecutor;

    public SharedResourceCoordinator() {
        AtomicInteger counter = new AtomicInteger(0);
        this.executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "chiffon-shared-flight-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        this.ownsExecutor = true;
    }

    public SharedResourceCoordinator(ExecutorService executor) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.ownsExecutor = false;
    }

    /**
     * Joins an active in-flight execution for {@code key} or starts a new one.
     */
    @SuppressWarnings("unchecked")
    public <T> JoinResult joinOrStart(
            String rawKey,
            String waiterId,
            FlightWork<T> work,
            WaiterCallbacks<T> callbacks
    ) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new IllegalArgumentException("Shared resource key must not be blank");
        }
        if (waiterId == null || waiterId.isBlank()) {
            throw new IllegalArgumentException("waiterId must not be blank");
        }
        Objects.requireNonNull(work, "work");
        Objects.requireNonNull(callbacks, "callbacks");

        String key = rawKey.trim();
        Flight<T> flightToStart = null;
        ProgressSnapshot snapshotForJoiningWaiter = null;
        boolean joinedExisting;
        int refCount;

        synchronized (lock) {
            if (flightByWaiterId.containsKey(waiterId)) {
                throw new IllegalArgumentException("Duplicate waiterId: " + waiterId);
            }
            Flight<?> existing = inFlightByKey.get(key);
            if (existing != null && !existing.terminated) {
                Flight<T> typed = (Flight<T>) existing;
                typed.waiters.put(waiterId, new WaiterEntry<>(waiterId, callbacks, true));
                flightByWaiterId.put(waiterId, typed);
                joinedExisting = true;
                refCount = typed.waiters.size();
                snapshotForJoiningWaiter = typed.latestProgress;
            } else {
                Flight<T> created = new Flight<>(key, work);
                created.waiters.put(waiterId, new WaiterEntry<>(waiterId, callbacks, false));
                inFlightByKey.put(key, created);
                flightByWaiterId.put(waiterId, created);
                joinedExisting = false;
                refCount = 1;
                flightToStart = created;
            }
        }

        if (joinedExisting) {
            ProgressSnapshot initialSnap = snapshotForJoiningWaiter != null
                    ? snapshotForJoiningWaiter
                    : ProgressSnapshot.initial(PHASE_WAITING_SHARED_RESOURCE);
            try {
                callbacks.onProgress(initialSnap, true);
            } catch (Throwable t) {
                System.err.println("[chiffon-sidecar] Error notifying joined waiter progress for " + waiterId + ": " + t);
            }
        } else {
            final Flight<T> started = flightToStart;
            executor.execute(() -> runFlight(started));
        }

        return new JoinResult(key, waiterId, joinedExisting, refCount);
    }

    /**
     * Cancels a single waiter. Underlying work is cancelled ONLY when this was the last active waiter.
     *
     * @return {@code true} if the waiter was active and cancelled; {@code false} if unknown or already finished.
     */
    public boolean cancelWaiter(String waiterId) {
        if (waiterId == null || waiterId.isBlank()) {
            return false;
        }
        WaiterEntry<?> removed;
        Flight<?> flightToCancel = null;

        synchronized (lock) {
            Flight<?> flight = flightByWaiterId.remove(waiterId);
            if (flight == null) {
                return false;
            }
            removed = flight.waiters.remove(waiterId);
            if (removed == null) {
                return false;
            }
            if (flight.waiters.isEmpty() && !flight.terminated) {
                flight.terminated = true;
                if (inFlightByKey.get(flight.key) == flight) {
                    inFlightByKey.remove(flight.key);
                }
                flightToCancel = flight;
            }
        }

        if (flightToCancel != null) {
            flightToCancel.triggerUnderlyingCancel();
        }
        try {
            removed.callbacks.onCancelled();
        } catch (Throwable t) {
            System.err.println("[chiffon-sidecar] Error notifying cancelled waiter " + waiterId + ": " + t);
        }
        return true;
    }

    /**
     * Cancels all active waiters across all flights (typically during sidecar shutdown),
     * triggering underlying cancellation on every in-flight execution.
     */
    public void cancelAll() {
        List<WaiterEntry<?>> allWaiters = new ArrayList<>();
        List<Flight<?>> flightsToCancel = new ArrayList<>();

        synchronized (lock) {
            for (Flight<?> flight : new ArrayList<>(inFlightByKey.values())) {
                if (!flight.terminated) {
                    flight.terminated = true;
                    flightsToCancel.add(flight);
                }
                allWaiters.addAll(flight.waiters.values());
                flight.waiters.clear();
            }
            inFlightByKey.clear();
            flightByWaiterId.clear();
        }

        for (Flight<?> flight : flightsToCancel) {
            flight.triggerUnderlyingCancel();
        }
        for (WaiterEntry<?> waiter : allWaiters) {
            try {
                waiter.callbacks.onCancelled();
            } catch (Throwable t) {
                System.err.println("[chiffon-sidecar] Error notifying shutdown-cancelled waiter " + waiter.waiterId + ": " + t);
            }
        }
    }

    public boolean hasActiveFlight(String key) {
        synchronized (lock) {
            Flight<?> f = inFlightByKey.get(key);
            return f != null && !f.terminated;
        }
    }

    public int activeWaiterCount(String key) {
        synchronized (lock) {
            Flight<?> f = inFlightByKey.get(key);
            return (f != null && !f.terminated) ? f.waiters.size() : 0;
        }
    }

    public int totalActiveFlights() {
        synchronized (lock) {
            return inFlightByKey.size();
        }
    }

    public boolean shutdownAndAwait(long timeoutMs) {
        cancelAll();
        if (!ownsExecutor) {
            return true;
        }
        executor.shutdown();
        try {
            boolean done = executor.awaitTermination(Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS);
            if (!done) {
                executor.shutdownNow();
            }
            return done;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
            return false;
        }
    }

    private <T> void runFlight(Flight<T> flight) {
        flight.bindWorkerThread(Thread.currentThread());
        if (flight.cancellationToken.isCancelled()) {
            return;
        }

        Consumer<ProgressSnapshot> reporter = snapshot -> {
            if (snapshot == null) {
                return;
            }
            List<WaiterEntry<T>> snapshotWaiters;
            synchronized (lock) {
                if (flight.terminated) {
                    return;
                }
                flight.latestProgress = snapshot;
                snapshotWaiters = new ArrayList<>(flight.waiters.values());
            }
            for (WaiterEntry<T> entry : snapshotWaiters) {
                try {
                    entry.callbacks.onProgress(snapshot, entry.waitingSharedResource);
                } catch (Throwable t) {
                    System.err.println("[chiffon-sidecar] Error delivering shared progress to " + entry.waiterId + ": " + t);
                }
            }
        };

        T result = null;
        Throwable failure = null;
        try {
            result = flight.work.run(flight.cancellationToken, reporter);
            if (flight.cancellationToken.isCancelled()) {
                failure = new CancellationException("Shared resource flight cancelled");
            }
        } catch (Throwable t) {
            failure = t;
        } finally {
            // Clear interrupt status before returning thread to pool
            Thread.interrupted();
        }

        List<WaiterEntry<T>> remainingWaiters;
        synchronized (lock) {
            if (flight.terminated) {
                // Already cancelled via last waiter detaching
                return;
            }
            flight.terminated = true;
            if (inFlightByKey.get(flight.key) == flight) {
                inFlightByKey.remove(flight.key);
            }
            remainingWaiters = new ArrayList<>(flight.waiters.values());
            for (WaiterEntry<T> entry : remainingWaiters) {
                flightByWaiterId.remove(entry.waiterId);
            }
            flight.waiters.clear();
        }

        if (failure == null) {
            for (WaiterEntry<T> entry : remainingWaiters) {
                try {
                    entry.callbacks.onCompleted(result);
                } catch (Throwable t) {
                    System.err.println("[chiffon-sidecar] Error delivering shared completion to " + entry.waiterId + ": " + t);
                }
            }
        } else if (failure instanceof CancellationException && flight.cancellationToken.isCancelled()) {
            for (WaiterEntry<T> entry : remainingWaiters) {
                try {
                    entry.callbacks.onCancelled();
                } catch (Throwable t) {
                    System.err.println("[chiffon-sidecar] Error delivering shared cancel to " + entry.waiterId + ": " + t);
                }
            }
        } else {
            for (WaiterEntry<T> entry : remainingWaiters) {
                try {
                    entry.callbacks.onFailed(failure);
                } catch (Throwable t) {
                    System.err.println("[chiffon-sidecar] Error delivering shared failure to " + entry.waiterId + ": " + t);
                }
            }
        }
    }

    private record WaiterEntry<T>(
            String waiterId,
            WaiterCallbacks<T> callbacks,
            boolean waitingSharedResource
    ) {
    }

    private static final class Flight<T> {
        final String key;
        final FlightWork<T> work;
        final Map<String, WaiterEntry<T>> waiters = new LinkedHashMap<>();
        final FlightCancellationToken cancellationToken = new FlightCancellationToken();
        ProgressSnapshot latestProgress = ProgressSnapshot.initial(PHASE_PREPARING);
        boolean terminated;
        private volatile Thread workerThread;

        Flight(String key, FlightWork<T> work) {
            this.key = key;
            this.work = work;
        }

        void bindWorkerThread(Thread thread) {
            this.workerThread = thread;
            if (cancellationToken.isCancelled()) {
                thread.interrupt();
            }
        }

        void triggerUnderlyingCancel() {
            cancellationToken.cancel();
            Thread t = workerThread;
            if (t != null) {
                t.interrupt();
            }
        }
    }

    private static final class FlightCancellationToken implements CancellationToken {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final CopyOnWriteArrayList<Runnable> hooks = new CopyOnWriteArrayList<>();

        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }

        @Override
        public void onCancel(Runnable hook) {
            Objects.requireNonNull(hook, "hook");
            hooks.add(hook);
            if (cancelled.get()) {
                runHookQuietly(hook);
            }
        }

        void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                for (Runnable hook : hooks) {
                    runHookQuietly(hook);
                }
            }
        }

        private static void runHookQuietly(Runnable hook) {
            try {
                hook.run();
            } catch (Throwable t) {
                System.err.println("[chiffon-sidecar] Shared resource cancel hook error: " + t);
            }
        }
    }
}
