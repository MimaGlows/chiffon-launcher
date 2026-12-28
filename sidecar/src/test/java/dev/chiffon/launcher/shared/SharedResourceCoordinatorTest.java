package dev.chiffon.launcher.shared;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SharedResourceCoordinatorTest {
    private SharedResourceCoordinator coordinator;

    @AfterEach
    void tearDown() {
        if (coordinator != null) {
            coordinator.shutdownAndAwait(2_000L);
        }
    }

    @Test
    void coalescesSameKeyAndMarksFollowerAsWaitingSharedResource() throws Exception {
        coordinator = new SharedResourceCoordinator();
        AtomicInteger executions = new AtomicInteger(0);
        CountDownLatch workStarted = new CountDownLatch(1);
        CountDownLatch releaseWork = new CountDownLatch(1);

        List<Boolean> waiterAWaitingFlags = new CopyOnWriteArrayList<>();
        List<Boolean> waiterBWaitingFlags = new CopyOnWriteArrayList<>();
        List<Long> waiterBBytesSeen = new CopyOnWriteArrayList<>();
        CompletableFuture<String> resA = new CompletableFuture<>();
        CompletableFuture<String> resB = new CompletableFuture<>();

        SharedResourceCoordinator.FlightWork<String> work = (cancel, progress) -> {
            executions.incrementAndGet();
            progress.accept(new SharedResourceCoordinator.ProgressSnapshot(
                    SharedResourceCoordinator.PHASE_DOWNLOADING, 0, 2, 1024L, 4096L, 512L, 6L, "item-1"));
            workStarted.countDown();
            assertTrue(releaseWork.await(10, TimeUnit.SECONDS));
            progress.accept(new SharedResourceCoordinator.ProgressSnapshot(
                    SharedResourceCoordinator.PHASE_DOWNLOADING, 2, 2, 4096L, 4096L, 1024L, 0L, "item-2"));
            return "installed-ok";
        };

        SharedResourceCoordinator.JoinResult joinA = coordinator.joinOrStart(
                "runtime:java:25:windows:x64",
                "w-a",
                work,
                new SharedResourceCoordinator.WaiterCallbacks<>() {
                    @Override
                    public void onProgress(SharedResourceCoordinator.ProgressSnapshot snapshot, boolean waiting) {
                        waiterAWaitingFlags.add(waiting);
                    }

                    @Override
                    public void onCompleted(String result) {
                        resA.complete(result);
                    }

                    @Override
                    public void onFailed(Throwable error) {
                        resA.completeExceptionally(error);
                    }

                    @Override
                    public void onCancelled() {
                        resA.cancel(false);
                    }
                }
        );
        assertFalse(joinA.joinedExisting());
        assertTrue(workStarted.await(10, TimeUnit.SECONDS));

        SharedResourceCoordinator.JoinResult joinB = coordinator.joinOrStart(
                "runtime:java:25:windows:x64",
                "w-b",
                work,
                new SharedResourceCoordinator.WaiterCallbacks<>() {
                    @Override
                    public void onProgress(SharedResourceCoordinator.ProgressSnapshot snapshot, boolean waiting) {
                        waiterBWaitingFlags.add(waiting);
                        waiterBBytesSeen.add(snapshot.bytesDone());
                    }

                    @Override
                    public void onCompleted(String result) {
                        resB.complete(result);
                    }

                    @Override
                    public void onFailed(Throwable error) {
                        resB.completeExceptionally(error);
                    }

                    @Override
                    public void onCancelled() {
                        resB.cancel(false);
                    }
                }
        );
        assertTrue(joinB.joinedExisting());
        assertEquals(2, joinB.activeWaiterCount());

        releaseWork.countDown();
        assertEquals("installed-ok", resA.get(10, TimeUnit.SECONDS));
        assertEquals("installed-ok", resB.get(10, TimeUnit.SECONDS));
        assertEquals(1, executions.get(), "Underlying work must execute exactly once for coalesced same-key requests");
        assertTrue(waiterAWaitingFlags.stream().noneMatch(Boolean::booleanValue));
        assertFalse(waiterBWaitingFlags.isEmpty());
        assertTrue(waiterBWaitingFlags.stream().allMatch(Boolean::booleanValue));
        assertTrue(waiterBBytesSeen.contains(1024L));
        assertTrue(waiterBBytesSeen.contains(4096L));
        assertFalse(coordinator.hasActiveFlight("runtime:java:25:windows:x64"));
    }

    @Test
    void cancellingOneWaiterKeepsUnderlyingRunningUntilLastWaiterCancels() throws Exception {
        coordinator = new SharedResourceCoordinator();
        CountDownLatch workStarted = new CountDownLatch(1);
        CountDownLatch releaseWork = new CountDownLatch(1);
        AtomicBoolean underlyingCancelled = new AtomicBoolean(false);

        CountDownLatch aCancelled = new CountDownLatch(1);
        CompletableFuture<String> bCompleted = new CompletableFuture<>();

        SharedResourceCoordinator.FlightWork<String> work = (cancel, progress) -> {
            cancel.onCancel(() -> underlyingCancelled.set(true));
            workStarted.countDown();
            assertTrue(releaseWork.await(10, TimeUnit.SECONDS));
            cancel.throwIfCancelled();
            return "shared-value";
        };

        coordinator.joinOrStart("game:1.21.1:neoforge:21.1.268", "waiter-a", work, new SharedResourceCoordinator.WaiterCallbacks<>() {
            @Override
            public void onProgress(SharedResourceCoordinator.ProgressSnapshot snapshot, boolean waiting) {
            }

            @Override
            public void onCompleted(String result) {
            }

            @Override
            public void onFailed(Throwable error) {
            }

            @Override
            public void onCancelled() {
                aCancelled.countDown();
            }
        });
        assertTrue(workStarted.await(10, TimeUnit.SECONDS));

        coordinator.joinOrStart("game:1.21.1:neoforge:21.1.268", "waiter-b", work, new SharedResourceCoordinator.WaiterCallbacks<>() {
            @Override
            public void onProgress(SharedResourceCoordinator.ProgressSnapshot snapshot, boolean waiting) {
            }

            @Override
            public void onCompleted(String result) {
                bCompleted.complete(result);
            }

            @Override
            public void onFailed(Throwable error) {
                bCompleted.completeExceptionally(error);
            }

            @Override
            public void onCancelled() {
                bCompleted.cancel(false);
            }
        });

        // Cancel only waiter A -> A cancels immediately, underlying MUST stay alive, B succeeds
        assertTrue(coordinator.cancelWaiter("waiter-a"));
        assertTrue(aCancelled.await(5, TimeUnit.SECONDS));
        assertFalse(underlyingCancelled.get(), "Underlying work must not cancel while waiter B is still attached");
        assertEquals(1, coordinator.activeWaiterCount("game:1.21.1:neoforge:21.1.268"));

        releaseWork.countDown();
        assertEquals("shared-value", bCompleted.get(10, TimeUnit.SECONDS));
        assertFalse(underlyingCancelled.get());
    }

    @Test
    void cancellingAllWaitersCancelsUnderlyingAndEvictsKey() throws Exception {
        coordinator = new SharedResourceCoordinator();
        CountDownLatch workStarted = new CountDownLatch(1);
        CountDownLatch underlyingCancelHook = new CountDownLatch(1);
        CountDownLatch workerInterrupted = new CountDownLatch(1);
        CountDownLatch aCancelled = new CountDownLatch(1);
        CountDownLatch bCancelled = new CountDownLatch(1);

        SharedResourceCoordinator.FlightWork<String> work = (cancel, progress) -> {
            cancel.onCancel(underlyingCancelHook::countDown);
            workStarted.countDown();
            try {
                Thread.sleep(30_000L);
            } catch (InterruptedException e) {
                workerInterrupted.countDown();
                throw new java.util.concurrent.CancellationException("interrupted");
            }
            return "unreachable";
        };

        coordinator.joinOrStart("runtime:java:25:macos:arm64", "w1", work, new SharedResourceCoordinator.WaiterCallbacks<>() {
            @Override public void onProgress(SharedResourceCoordinator.ProgressSnapshot s, boolean w) {}
            @Override public void onCompleted(String r) {}
            @Override public void onFailed(Throwable e) {}
            @Override public void onCancelled() { aCancelled.countDown(); }
        });
        assertTrue(workStarted.await(10, TimeUnit.SECONDS));

        coordinator.joinOrStart("runtime:java:25:macos:arm64", "w2", work, new SharedResourceCoordinator.WaiterCallbacks<>() {
            @Override public void onProgress(SharedResourceCoordinator.ProgressSnapshot s, boolean w) {}
            @Override public void onCompleted(String r) {}
            @Override public void onFailed(Throwable e) {}
            @Override public void onCancelled() { bCancelled.countDown(); }
        });

        assertTrue(coordinator.cancelWaiter("w1"));
        assertTrue(aCancelled.await(5, TimeUnit.SECONDS));
        assertEquals(1, underlyingCancelHook.getCount(), "Underlying must remain active after first cancel");

        assertTrue(coordinator.cancelWaiter("w2"));
        assertTrue(bCancelled.await(5, TimeUnit.SECONDS));
        assertTrue(underlyingCancelHook.await(5, TimeUnit.SECONDS), "Underlying cancel hook must fire at refCount==0");
        assertTrue(workerInterrupted.await(5, TimeUnit.SECONDS), "Worker thread must be interrupted at refCount==0");
        assertFalse(coordinator.hasActiveFlight("runtime:java:25:macos:arm64"));
    }

    @Test
    void failureBroadcastsToAllWaitersAndAllowsImmediateRetry() throws Exception {
        coordinator = new SharedResourceCoordinator();
        CountDownLatch workStarted = new CountDownLatch(1);
        CountDownLatch failNow = new CountDownLatch(1);
        CompletableFuture<Throwable> errA = new CompletableFuture<>();
        CompletableFuture<Throwable> errB = new CompletableFuture<>();

        SharedResourceCoordinator.FlightWork<String> failingWork = (cancel, progress) -> {
            workStarted.countDown();
            assertTrue(failNow.await(10, TimeUnit.SECONDS));
            throw new IllegalStateException("upstream-boom");
        };

        coordinator.joinOrStart("runtime:java:25:windows:x64", "fa", failingWork, new SharedResourceCoordinator.WaiterCallbacks<>() {
            @Override public void onProgress(SharedResourceCoordinator.ProgressSnapshot s, boolean w) {}
            @Override public void onCompleted(String r) { errA.completeExceptionally(new AssertionError("expected failure")); }
            @Override public void onFailed(Throwable e) { errA.complete(e); }
            @Override public void onCancelled() { errA.cancel(false); }
        });
        assertTrue(workStarted.await(10, TimeUnit.SECONDS));

        coordinator.joinOrStart("runtime:java:25:windows:x64", "fb", failingWork, new SharedResourceCoordinator.WaiterCallbacks<>() {
            @Override public void onProgress(SharedResourceCoordinator.ProgressSnapshot s, boolean w) {}
            @Override public void onCompleted(String r) { errB.completeExceptionally(new AssertionError("expected failure")); }
            @Override public void onFailed(Throwable e) { errB.complete(e); }
            @Override public void onCancelled() { errB.cancel(false); }
        });

        failNow.countDown();
        assertEquals("upstream-boom", errA.get(10, TimeUnit.SECONDS).getMessage());
        assertEquals("upstream-boom", errB.get(10, TimeUnit.SECONDS).getMessage());
        assertFalse(coordinator.hasActiveFlight("runtime:java:25:windows:x64"));

        // Immediate retry must succeed cleanly
        CompletableFuture<String> retryRes = new CompletableFuture<>();
        SharedResourceCoordinator.JoinResult retryJoin = coordinator.joinOrStart(
                "runtime:java:25:windows:x64",
                "retry-1",
                (cancel, progress) -> "recovered-ok",
                new SharedResourceCoordinator.WaiterCallbacks<>() {
                    @Override public void onProgress(SharedResourceCoordinator.ProgressSnapshot s, boolean w) {}
                    @Override public void onCompleted(String r) { retryRes.complete(r); }
                    @Override public void onFailed(Throwable e) { retryRes.completeExceptionally(e); }
                    @Override public void onCancelled() { retryRes.cancel(false); }
                }
        );
        assertFalse(retryJoin.joinedExisting());
        assertEquals("recovered-ok", retryRes.get(10, TimeUnit.SECONDS));
    }
}
