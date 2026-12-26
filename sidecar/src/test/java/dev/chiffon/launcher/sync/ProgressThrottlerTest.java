package dev.chiffon.launcher.sync;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProgressThrottlerTest {
    private ScheduledExecutorService scheduler;

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    @Test
    void coalescesHighFrequencyBurstAndFlushesTrailingSnapshot() throws Exception {
        scheduler = Executors.newSingleThreadScheduledExecutor();
        List<ProgressThrottler.ProgressPayload> emitted = new CopyOnWriteArrayList<>();
        CountDownLatch trailingLatch = new CountDownLatch(2);
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);

        try (ProgressThrottler throttler = new ProgressThrottler(
                60L,
                scheduler,
                fakeNanos::get,
                payload -> {
                    emitted.add(payload);
                    trailingLatch.countDown();
                }
        )) {
            // Event 1: first event passes immediately
            throttler.submit(payload("RUNNING", "DOWNLOADING", true, 0, 10, 100L));
            assertEquals(1, emitted.size());
            assertEquals(100L, emitted.get(0).bytesDone());

            // Burst of 50 updates within the 60ms window -> all coalesced, only latest kept for trailing flush
            for (int i = 1; i <= 50; i++) {
                fakeNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(1));
                throttler.submit(payload("RUNNING", "DOWNLOADING", true, i / 5, 10, 100L + i * 100L));
            }
            assertEquals(1, emitted.size(), "Burst inside window must not emit immediately");

            // Wait for trailing flush to fire
            assertTrue(trailingLatch.await(2, TimeUnit.SECONDS), "Trailing flush must emit latest burst snapshot");
            assertEquals(2, emitted.size());
            assertEquals(5100L, emitted.get(1).bytesDone(), "Trailing flush must deliver the latest coalesced payload");
        }
    }

    @Test
    void passesImmediatelyOnPhaseStatusOrCancellableChangeAndCancelsPendingTrailing() throws Exception {
        scheduler = Executors.newSingleThreadScheduledExecutor();
        List<ProgressThrottler.ProgressPayload> emitted = new CopyOnWriteArrayList<>();
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);

        try (ProgressThrottler throttler = new ProgressThrottler(
                150L,
                scheduler,
                fakeNanos::get,
                emitted::add
        )) {
            throttler.submit(payload("RUNNING", "PREPARING", true, 0, 4, 0L));
            assertEquals(1, emitted.size());

            // Schedule a pending trailing update in PREPARING
            fakeNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(10));
            throttler.submit(payload("RUNNING", "PREPARING", true, 1, 4, 50L));
            assertEquals(1, emitted.size());

            // Phase change -> immediate pass-through, cancelling pending PREPARING trailing update
            fakeNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(5));
            throttler.submit(payload("RUNNING", "DOWNLOADING", true, 1, 4, 100L));
            assertEquals(2, emitted.size());
            assertEquals("DOWNLOADING", emitted.get(1).phase());

            // Status + cancellable change -> immediate pass-through
            fakeNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(5));
            throttler.submit(payload("CANCELLING", "DOWNLOADING", false, 1, 4, 120L));
            assertEquals(3, emitted.size());
            assertEquals("CANCELLING", emitted.get(2).status());
            assertEquals(false, emitted.get(2).cancellable());

            // Wait past the original 150ms window -> no stale PREPARING trailing flush should appear
            Thread.sleep(220L);
            assertEquals(3, emitted.size(), "Cancelled trailing flush must not fire after urgent transition");
        }
    }

    @Test
    void emitsZeroEventsAfterCloseEvenWithPendingTrailingTimer() throws Exception {
        scheduler = Executors.newSingleThreadScheduledExecutor();
        List<ProgressThrottler.ProgressPayload> emitted = new CopyOnWriteArrayList<>();
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);

        ProgressThrottler throttler = new ProgressThrottler(
                50L,
                scheduler,
                fakeNanos::get,
                emitted::add
        );

        throttler.submit(payload("RUNNING", "DOWNLOADING", true, 0, 5, 10L));
        assertEquals(1, emitted.size());

        // Arm pending trailing flush
        fakeNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(5));
        throttler.submit(payload("RUNNING", "DOWNLOADING", true, 1, 5, 200L));
        assertEquals(1, emitted.size());

        // Close before trailing timer fires
        throttler.close();

        // Further submits after close must be ignored
        fakeNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
        throttler.submit(payload("RUNNING", "COMMITTING", false, 5, 5, 500L));

        // Sleep past window to confirm zero delayed emissions
        Thread.sleep(150L);
        assertEquals(1, emitted.size(), "No event may ever be emitted after ProgressThrottler.close()");
    }

    private static ProgressThrottler.ProgressPayload payload(
            String status,
            String phase,
            boolean cancellable,
            int completed,
            int total,
            long bytesDone
    ) {
        return new ProgressThrottler.ProgressPayload(
                status,
                phase,
                cancellable,
                completed,
                total,
                bytesDone,
                10_000L,
                1000L,
                5L,
                "mods/sample.jar"
        );
    }
}
