package dev.chiffon.launcher.install;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.chiffon.launcher.adapter.GameInstallAdapter;
import dev.chiffon.launcher.shared.SharedResourceCoordinator;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffon.launcher.source.SourceRecord;
import dev.chiffon.launcher.source.SourceStore;
import dev.chiffon.launcher.source.SourceValidators;
import dev.chiffon.launcher.sync.ProgressThrottler;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/**
 * Orchestrates {@code install.ensure} and {@code task.cancel} for shared Minecraft version/loader installations.
 *
 * <p>Concurrency model:
 * <ul>
 *   <li>Same {@code (mc_version, loader, loader_version)} requests coalesce via {@link SharedResourceCoordinator}
 *       with reference-counted cancellation (followers enter {@code WAITING_SHARED_RESOURCE}).</li>
 *   <li>Different {@code version_id} installations are serialized through a dedicated {@code Semaphore(1)}
 *       so {@code HMCLCore} never mutates shared {@code libraries/} and {@code assets/} concurrently,
 *       while never blocking {@code sync.apply}.</li>
 * </ul>
 */
public final class GameInstallService {
    private static final Pattern VERSION_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");

    public record EnsureRequest(
            String stageId,
            String mcVersion,
            String loader,
            String loaderVersion,
            boolean force
    ) {
    }

    private final SourceStore sourceStore;
    private final GameInstallAdapter adapter;
    private final SharedResourceCoordinator coordinator;
    private final Clock clock;
    private final BiConsumer<String, JsonObject> notificationEmitter;
    private final long progressThrottleMs;

    /**
     * Cross-version install serialization guard protecting shared {@code libraries/} and {@code assets/}.
     * Independent of {@code SyncService} so {@code sync.apply} is never blocked.
     */
    private final Semaphore crossVersionInstallSemaphore = new Semaphore(1, true);

    private final ScheduledExecutorService throttlerScheduler;
    private final Object tasksLock = new Object();
    private final Map<String, ActiveInstallTask> activeTasks = new LinkedHashMap<>();
    private final AtomicLong taskOrderCounter = new AtomicLong(0L);
    private volatile boolean shuttingDown;

    public GameInstallService(
            SourceStore sourceStore,
            GameInstallAdapter adapter,
            SharedResourceCoordinator coordinator,
            Clock clock,
            BiConsumer<String, JsonObject> notificationEmitter,
            long progressThrottleMs
    ) {
        this.sourceStore = Objects.requireNonNull(sourceStore, "sourceStore");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.notificationEmitter = notificationEmitter != null ? notificationEmitter : (m, p) -> {};
        this.progressThrottleMs = progressThrottleMs > 0L ? progressThrottleMs : ProgressThrottler.DEFAULT_WINDOW_MS;
        this.throttlerScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "chiffon-install-progress-throttler");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Computes and validates the deterministic {@code version_id}:
     * <ul>
     *   <li>{@code vanilla}: {@code <mc_version>}</li>
     *   <li>{@code fabric} / {@code neoforge}: {@code <mc_version>-<loader>-<loader_version>}</li>
     * </ul>
     */
    public static String computeVersionId(String mcVersion, String normalizedLoader, String loaderVersion) {
        String candidate = GameInstallAdapter.LOADER_VANILLA.equals(normalizedLoader)
                ? mcVersion
                : mcVersion + "-" + normalizedLoader + "-" + loaderVersion;
        if (!VERSION_ID_PATTERN.matcher(candidate).matches()
                || ".".equals(candidate)
                || "..".equals(candidate)
                || candidate.contains("..")) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Derived version_id contains disallowed characters (allowed [A-Za-z0-9._-]): '" + candidate + "'"
            );
        }
        return candidate;
    }

    public static String normalizeAndValidateLoader(String rawLoader) {
        String loader = (rawLoader == null || rawLoader.isBlank())
                ? GameInstallAdapter.LOADER_VANILLA
                : rawLoader.trim().toLowerCase(Locale.ROOT);
        if (!GameInstallAdapter.LOADER_VANILLA.equals(loader)
                && !GameInstallAdapter.LOADER_FABRIC.equals(loader)
                && !GameInstallAdapter.LOADER_NEOFORGE.equals(loader)) {
            throw new RpcException(
                    RpcErrorCode.UNSUPPORTED_LOADER,
                    "Unsupported mod loader: '" + rawLoader + "' (allowed: vanilla, fabric, neoforge)"
            );
        }
        return loader;
    }

    public static String sharedResourceKey(String mcVersion, String normalizedLoader, String loaderVersion) {
        if (GameInstallAdapter.LOADER_VANILLA.equals(normalizedLoader)) {
            return "game:" + mcVersion + ":vanilla";
        }
        return "game:" + mcVersion + ":" + normalizedLoader + ":" + loaderVersion;
    }

    /**
     * Implements {@code install.ensure}.
     */
    public JsonObject ensure(EnsureRequest request) {
        Objects.requireNonNull(request, "request");
        ensureNotShuttingDown();

        ResolvedInstallSpec spec = resolveSpec(request);
        GameInstallAdapter.InstallRequest adapterReq = new GameInstallAdapter.InstallRequest(
                spec.versionId(),
                spec.mcVersion(),
                spec.loader(),
                spec.loaderVersion(),
                request.force()
        );
        String sharedKey = sharedResourceKey(spec.mcVersion(), spec.loader(), spec.loaderVersion());

        if (!request.force() && !coordinator.hasActiveFlight(sharedKey) && adapter.isInstalled(adapterReq)) {
            GameInstallAdapter.InstallResult existing = adapter.describeInstalled(adapterReq);
            JsonObject result = existing.toJsonObject();
            result.addProperty("already_installed", true);
            result.add("task_id", JsonNull.INSTANCE);
            result.addProperty("type", "install");
            addNullableString(result, "stage_id", spec.stageId());
            result.addProperty("shared_key", sharedKey);
            return result;
        }

        String taskId = "install-" + UUID.randomUUID();
        Instant startedAt = Instant.now(clock);
        long order = taskOrderCounter.incrementAndGet();

        ActiveInstallTask activeTask = new ActiveInstallTask(
                taskId,
                spec.stageId(),
                spec.versionId(),
                sharedKey,
                order,
                startedAt,
                throttlerScheduler,
                progressThrottleMs,
                this::emitProgress
        );

        synchronized (tasksLock) {
            ensureNotShuttingDown();
            activeTasks.put(taskId, activeTask);
        }

        SharedResourceCoordinator.WaiterCallbacks<GameInstallAdapter.InstallResult> callbacks =
                new SharedResourceCoordinator.WaiterCallbacks<>() {
                    @Override
                    public void onProgress(SharedResourceCoordinator.ProgressSnapshot snapshot, boolean waitingSharedResource) {
                        activeTask.submitProgress(snapshot, waitingSharedResource);
                    }

                    @Override
                    public void onCompleted(GameInstallAdapter.InstallResult installResult) {
                        finishTask(activeTask, "COMPLETED", installResult.toJsonObject(), null);
                    }

                    @Override
                    public void onFailed(Throwable error) {
                        RpcException mapped = mapError(error);
                        finishTask(activeTask, "FAILED", null, toErrorJson(mapped));
                    }

                    @Override
                    public void onCancelled() {
                        finishTask(activeTask, "CANCELLED", null, null);
                    }
                };

        SharedResourceCoordinator.JoinResult joinResult = coordinator.joinOrStart(
                sharedKey,
                taskId,
                (cancellation, progressReporter) -> runSerializedInstall(adapterReq, cancellation, progressReporter),
                callbacks
        );

        if (joinResult.joinedExisting()) {
            activeTask.markJoinedExisting();
        } else {
            activeTask.submitProgress(
                    SharedResourceCoordinator.ProgressSnapshot.initial(SharedResourceCoordinator.PHASE_PREPARING),
                    false
            );
        }

        JsonObject result = new JsonObject();
        result.addProperty("already_installed", false);
        result.addProperty("task_id", taskId);
        result.addProperty("type", "install");
        addNullableString(result, "stage_id", spec.stageId());
        result.addProperty("version_id", spec.versionId());
        result.addProperty("mc_version", spec.mcVersion());
        result.addProperty("loader", spec.loader());
        addNullableString(result, "loader_version", spec.loaderVersion());
        result.addProperty("shared_key", sharedKey);
        result.addProperty("status", "RUNNING");
        result.addProperty(
                "phase",
                joinResult.joinedExisting()
                        ? SharedResourceCoordinator.PHASE_WAITING_SHARED_RESOURCE
                        : SharedResourceCoordinator.PHASE_PREPARING
        );
        result.addProperty("cancellable", true);
        result.addProperty("started_at", startedAt.toString());
        return result;
    }

    public boolean ownsTask(String taskId) {
        if (taskId == null) {
            return false;
        }
        synchronized (tasksLock) {
            return activeTasks.containsKey(taskId);
        }
    }

    public JsonObject cancel(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required string parameter 'task_id'");
        }
        String trimmed = taskId.trim();
        ActiveInstallTask task;
        synchronized (tasksLock) {
            task = activeTasks.get(trimmed);
        }
        if (task == null) {
            JsonObject details = new JsonObject();
            details.addProperty("task_id", trimmed);
            throw new RpcException(RpcErrorCode.TASK_NOT_FOUND, "Install task not found: '" + trimmed + "'", details);
        }

        String phaseBefore = task.currentPhase();
        boolean cancelled = coordinator.cancelWaiter(trimmed);
        if (!cancelled) {
            JsonObject details = new JsonObject();
            details.addProperty("task_id", trimmed);
            throw new RpcException(RpcErrorCode.TASK_NOT_FOUND, "Install task already finished: '" + trimmed + "'", details);
        }

        JsonObject result = new JsonObject();
        result.addProperty("task_id", trimmed);
        result.addProperty("type", "install");
        result.addProperty("accepted", true);
        result.addProperty("already_cancelling", false);
        result.addProperty("status", "CANCELLED");
        result.addProperty("phase", phaseBefore);
        return result;
    }

    public JsonArray snapshotActiveTasks() {
        List<ActiveInstallTask> snapshot;
        synchronized (tasksLock) {
            snapshot = new ArrayList<>(activeTasks.values());
        }
        snapshot.sort(Comparator
                .comparing((ActiveInstallTask t) -> t.startedAt)
                .thenComparingLong(t -> t.createdOrder));
        JsonArray arr = new JsonArray();
        for (ActiveInstallTask task : snapshot) {
            arr.add(task.toActiveTaskJson());
        }
        return arr;
    }

    public void initiateShutdown() {
        shuttingDown = true;
    }

    public void closeScheduler() {
        throttlerScheduler.shutdownNow();
    }

    private GameInstallAdapter.InstallResult runSerializedInstall(
            GameInstallAdapter.InstallRequest request,
            SharedResourceCoordinator.CancellationToken cancellation,
            java.util.function.Consumer<SharedResourceCoordinator.ProgressSnapshot> progressReporter
    ) throws Exception {
        cancellation.throwIfCancelled();

        boolean acquired = false;
        try {
            if (!crossVersionInstallSemaphore.tryAcquire()) {
                progressReporter.accept(new SharedResourceCoordinator.ProgressSnapshot(
                        SharedResourceCoordinator.PHASE_WAITING_SHARED_RESOURCE,
                        0,
                        1,
                        0L,
                        null,
                        0L,
                        null,
                        "Waiting for shared game repository lock (" + request.versionId() + ")"
                ));
                crossVersionInstallSemaphore.acquire();
            }
            acquired = true;
            cancellation.throwIfCancelled();

            if (!request.force() && adapter.isInstalled(request)) {
                return adapter.describeInstalled(request);
            }

            return adapter.install(request, cancellation, progress -> progressReporter.accept(
                    new SharedResourceCoordinator.ProgressSnapshot(
                            progress.phase(),
                            progress.completed(),
                            progress.total(),
                            0L,
                            null,
                            0L,
                            null,
                            progress.currentItem()
                    )
            ));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Install interrupted while waiting for repository lock");
        } finally {
            if (acquired) {
                crossVersionInstallSemaphore.release();
            }
        }
    }

    private record ResolvedInstallSpec(
            String stageId,
            String mcVersion,
            String loader,
            String loaderVersion,
            String versionId
    ) {
    }

    private ResolvedInstallSpec resolveSpec(EnsureRequest request) {
        String stageId = null;
        String mcVersion = trimToNull(request.mcVersion());
        String rawLoader = trimToNull(request.loader());
        String loaderVersion = trimToNull(request.loaderVersion());

        if (request.stageId() != null && !request.stageId().isBlank()) {
            final String validatedStageId = SourceValidators.validateStageId(request.stageId());
            stageId = validatedStageId;
            SourceRecord rec = sourceStore.findByStageId(validatedStageId)
                    .orElseThrow(() -> new RpcException(
                            RpcErrorCode.STAGE_NOT_FOUND,
                            "Stage not found: '" + validatedStageId + "'"
                    ));
            if (mcVersion == null) {
                mcVersion = trimToNull(rec.mcVersion());
            }
            if (rawLoader == null) {
                rawLoader = trimToNull(rec.loader());
            }
            if (loaderVersion == null) {
                loaderVersion = trimToNull(rec.loaderVersion());
            }
        }

        if (mcVersion == null) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Missing 'mc_version' (supply explicit 'mc_version' or a 'stage_id' with mc_version metadata)"
            );
        }

        String normalizedLoader = normalizeAndValidateLoader(rawLoader);
        if (GameInstallAdapter.LOADER_VANILLA.equals(normalizedLoader)) {
            loaderVersion = null;
        } else if (loaderVersion == null) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'loader_version' is required when loader is '" + normalizedLoader + "'"
            );
        }

        String versionId = computeVersionId(mcVersion, normalizedLoader, loaderVersion);
        return new ResolvedInstallSpec(stageId, mcVersion, normalizedLoader, loaderVersion, versionId);
    }

    private void finishTask(ActiveInstallTask task, String status, JsonObject resultObj, JsonObject errorObj) {
        if (!task.markFinished()) {
            return;
        }
        task.throttler.close();
        synchronized (tasksLock) {
            activeTasks.remove(task.taskId);
        }
        Instant finishedAt = Instant.now(clock);
        long durationMs = Math.max(0L, Duration.between(task.startedAt, finishedAt).toMillis());

        JsonObject params = new JsonObject();
        params.addProperty("task_id", task.taskId);
        addNullableString(params, "stage_id", task.stageId);
        params.addProperty("type", "install");
        params.addProperty("shared_key", task.sharedKey);
        params.addProperty("status", status);
        params.addProperty("finished_at", finishedAt.toString());
        params.addProperty("duration_ms", durationMs);
        params.add("result", resultObj == null ? JsonNull.INSTANCE : resultObj);
        params.add("error", errorObj == null ? JsonNull.INSTANCE : errorObj);
        notificationEmitter.accept("event.taskFinished", params);
    }

    private void emitProgress(ActiveInstallTask task, ProgressThrottler.ProgressPayload payload) {
        long seq = task.nextSequence();
        JsonObject params = new JsonObject();
        params.addProperty("task_id", task.taskId);
        addNullableString(params, "stage_id", task.stageId);
        params.addProperty("type", "install");
        params.addProperty("shared_key", task.sharedKey);
        params.addProperty("sequence", seq);
        params.addProperty("status", payload.status());
        params.addProperty("phase", payload.phase());
        params.addProperty("cancellable", payload.cancellable());
        params.addProperty("completed", payload.completed());
        params.addProperty("total", payload.total());
        params.addProperty("bytes_done", payload.bytesDone());
        if (payload.bytesTotal() == null) {
            params.add("bytes_total", JsonNull.INSTANCE);
        } else {
            params.addProperty("bytes_total", payload.bytesTotal());
        }
        params.addProperty("speed_bps", payload.speedBps());
        if (payload.etaSeconds() == null) {
            params.add("eta_seconds", JsonNull.INSTANCE);
        } else {
            params.addProperty("eta_seconds", payload.etaSeconds());
        }
        addNullableString(params, "current_item", payload.currentItem());
        notificationEmitter.accept("event.progress", params);
    }

    private void ensureNotShuttingDown() {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
    }

    private static RpcException mapError(Throwable error) {
        if (error instanceof RpcException rpc) {
            return rpc;
        }
        String msg = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
        return new RpcException(RpcErrorCode.INSTALL_FAILED, msg, error);
    }

    private static JsonObject toErrorJson(RpcException e) {
        JsonObject err = new JsonObject();
        err.addProperty("code", e.errorCode().appCode());
        err.addProperty("message", e.getMessage());
        err.addProperty("retryable", e.errorCode().retryable());
        if (e.details() != null) {
            err.add("details", e.details());
        } else {
            err.add("details", new JsonObject());
        }
        return err;
    }

    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static void addNullableString(JsonObject obj, String key, String value) {
        if (value == null) {
            obj.add(key, JsonNull.INSTANCE);
        } else {
            obj.addProperty(key, value);
        }
    }

    private static final class ActiveInstallTask {
        final String taskId;
        final String stageId;
        final String versionId;
        final String sharedKey;
        final long createdOrder;
        final Instant startedAt;
        final ProgressThrottler throttler;
        private final AtomicLong sequence = new AtomicLong(0L);
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private volatile String phase = SharedResourceCoordinator.PHASE_PREPARING;

        ActiveInstallTask(
                String taskId,
                String stageId,
                String versionId,
                String sharedKey,
                long createdOrder,
                Instant startedAt,
                ScheduledExecutorService scheduler,
                long throttleMs,
                BiConsumer<ActiveInstallTask, ProgressThrottler.ProgressPayload> emitter
        ) {
            this.taskId = taskId;
            this.stageId = stageId;
            this.versionId = versionId;
            this.sharedKey = sharedKey;
            this.createdOrder = createdOrder;
            this.startedAt = startedAt;
            this.throttler = new ProgressThrottler(
                    throttleMs,
                    scheduler,
                    System::nanoTime,
                    payload -> emitter.accept(this, payload)
            );
        }

        void markJoinedExisting() {
            this.phase = SharedResourceCoordinator.PHASE_WAITING_SHARED_RESOURCE;
        }

        void submitProgress(SharedResourceCoordinator.ProgressSnapshot snapshot, boolean waitingSharedResource) {
            if (finished.get()) {
                return;
            }
            String effectivePhase = waitingSharedResource
                    ? SharedResourceCoordinator.PHASE_WAITING_SHARED_RESOURCE
                    : snapshot.phase();
            this.phase = effectivePhase;
            throttler.submit(new ProgressThrottler.ProgressPayload(
                    "RUNNING",
                    effectivePhase,
                    true,
                    snapshot.completed(),
                    snapshot.total(),
                    snapshot.bytesDone(),
                    snapshot.bytesTotal(),
                    snapshot.speedBps(),
                    snapshot.etaSeconds(),
                    snapshot.currentItem()
            ));
        }

        long nextSequence() {
            return sequence.incrementAndGet();
        }

        boolean markFinished() {
            return finished.compareAndSet(false, true);
        }

        String currentPhase() {
            return phase;
        }

        JsonObject toActiveTaskJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("task_id", taskId);
            obj.addProperty("type", "install");
            addNullableString(obj, "stage_id", stageId);
            obj.addProperty("version_id", versionId);
            obj.addProperty("shared_key", sharedKey);
            obj.addProperty("status", "RUNNING");
            obj.addProperty("phase", phase);
            obj.addProperty("cancellable", true);
            obj.addProperty("started_at", startedAt.toString());
            return obj;
        }
    }
}
