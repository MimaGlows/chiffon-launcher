package dev.chiffon.launcher.sync;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffon.launcher.source.SourceRecord;
import dev.chiffon.launcher.source.SourceService;
import dev.chiffon.launcher.source.SourceStore;
import dev.chiffon.launcher.source.SourceValidators;
import dev.chiffonupdater.core.config.BackgroundConfig;
import dev.chiffonupdater.core.config.BrandingConfig;
import dev.chiffonupdater.core.config.ThemeConfig;
import dev.chiffonupdater.core.config.UpdaterConfig;
import dev.chiffonupdater.core.config.UserPreferences;
import dev.chiffonupdater.core.config.UserPreferencesStore;
import dev.chiffonupdater.core.config.VerifyConfig;
import dev.chiffonupdater.core.crypto.Ed25519Keys;
import dev.chiffonupdater.core.crypto.Ed25519Verifier;
import dev.chiffonupdater.core.crypto.HashAlgorithm;
import dev.chiffonupdater.core.crypto.TrustedKey;
import dev.chiffonupdater.core.crypto.TrustedKeyRing;
import dev.chiffonupdater.core.download.AtomicFileOps;
import dev.chiffonupdater.core.download.DownloadConfig;
import dev.chiffonupdater.core.download.DownloadEngine;
import dev.chiffonupdater.core.download.DownloadException;
import dev.chiffonupdater.core.download.DownloadFailureReason;
import dev.chiffonupdater.core.download.UrlValidator;
import dev.chiffonupdater.core.env.EnvironmentSpec;
import dev.chiffonupdater.core.env.LoaderSpec;
import dev.chiffonupdater.core.ffmpeg.PlatformDetector;
import dev.chiffonupdater.core.ffmpeg.RuntimePlatform;
import dev.chiffonupdater.core.json.JsonParseException;
import dev.chiffonupdater.core.json.JsonValue;
import dev.chiffonupdater.core.json.StrictJsonParser;
import dev.chiffonupdater.core.manifest.AnnouncementContent;
import dev.chiffonupdater.core.manifest.FfmpegArtifact;
import dev.chiffonupdater.core.manifest.McefRuntimeArtifact;
import dev.chiffonupdater.core.manifest.OptionalGroupSpec;
import dev.chiffonupdater.core.manifest.ReleaseManifest;
import dev.chiffonupdater.core.manifest.SignatureChainException;
import dev.chiffonupdater.core.manifest.SignatureChainVerifier;
import dev.chiffonupdater.core.manifest.VerifiedIndexToml;
import dev.chiffonupdater.core.manifest.VerifiedPackToml;
import dev.chiffonupdater.core.manifest.VerifiedRelease;
import dev.chiffonupdater.core.manifest.VerifiedSignatureChain;
import dev.chiffonupdater.core.mcef.McefRuntimeInstaller;
import dev.chiffonupdater.core.options.OptionalGroupResolver;
import dev.chiffonupdater.core.options.OptionalGroupSelection;
import dev.chiffonupdater.core.options.OptionalGroupStore;
import dev.chiffonupdater.core.options.OptionalItemResolver;
import dev.chiffonupdater.core.packwiz.IndexToml;
import dev.chiffonupdater.core.packwiz.IndexTomlParser;
import dev.chiffonupdater.core.packwiz.PackFileSpec;
import dev.chiffonupdater.core.packwiz.PackUrlEncoder;
import dev.chiffonupdater.core.packwiz.PackwizMetaFetcher;
import dev.chiffonupdater.core.packwiz.PackwizResolver;
import dev.chiffonupdater.core.progress.ChangeSummary;
import dev.chiffonupdater.core.progress.ProgressSnapshot;
import dev.chiffonupdater.core.progress.ProgressTracker;
import dev.chiffonupdater.core.progress.SyncPhase;
import dev.chiffonupdater.core.security.HostPolicy;
import dev.chiffonupdater.core.security.PathSafetyPolicy;
import dev.chiffonupdater.core.security.SecurityPolicyException;
import dev.chiffonupdater.core.security.SignedHttpOrigin;
import dev.chiffonupdater.core.state.LocalIntegrityChecker;
import dev.chiffonupdater.core.state.StateLoadResult;
import dev.chiffonupdater.core.state.StateStore;
import dev.chiffonupdater.core.tx.BackupMove;
import dev.chiffonupdater.core.tx.JournalStore;
import dev.chiffonupdater.core.tx.OperationType;
import dev.chiffonupdater.core.tx.PlannedOperation;
import dev.chiffonupdater.core.tx.SyncEngine;
import dev.chiffonupdater.core.tx.SyncPlan;
import dev.chiffonupdater.core.tx.SyncResult;
import dev.chiffonupdater.core.tx.TransactionCommitter;
import dev.chiffonupdater.core.tx.TransactionJournal;
import dev.chiffonupdater.core.tx.TransactionStager;
import dev.chiffonupdater.core.bootstrap.SsrfGuard;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Multi-source synchronization orchestrator for M1.3 / M1.4 implementing {@code sync.plan},
 * {@code sync.setOptionalSelections}, {@code sync.apply}, {@code sync.cancel},
 * three-stage cancellation, {@link ProgressThrottler} integration, per-stage mutex,
 * bounded cross-source concurrency (default 2, clamped 1..4) with FIFO {@code QUEUED} queue (max 32),
 * per-task download concurrency budgeting, and graceful shutdown coordination.
 */
public final class SyncService {
    public static final int DEFAULT_TIMEOUT_MS = SourceService.DEFAULT_TIMEOUT_MS;
    public static final int MAX_TIMEOUT_MS = SourceService.MAX_TIMEOUT_MS;
    public static final int MIN_MAX_CONCURRENT_SYNCS = 1;
    public static final int DEFAULT_MAX_CONCURRENT_SYNCS = 2;
    public static final int MAX_MAX_CONCURRENT_SYNCS = 4;
    public static final int DEFAULT_MAX_QUEUED_SYNCS = 32;
    public static final int GLOBAL_DOWNLOAD_CONCURRENCY_BUDGET = 24;
    public static final int MIN_PER_TASK_DOWNLOAD_CONCURRENCY = 4;
    public static final long DEFAULT_SHUTDOWN_WAIT_MS = 3_000L;

    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_CANCELLING = "CANCELLING";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_CANCELLED = "CANCELLED";
    public static final String STATUS_FAILED = "FAILED";

    public static final String PHASE_QUEUED = "QUEUED";
    public static final String PHASE_PREPARING = "PREPARING";
    public static final String PHASE_DOWNLOADING = "DOWNLOADING";
    public static final String PHASE_VERIFYING = "VERIFYING";
    public static final String PHASE_COMMITTING = "COMMITTING";

    private static final int MAX_RELEASE_JSON_BYTES = 2 * 1024 * 1024;
    private static final int MAX_SIGNATURE_BYTES = 4 * 1024;
    private static final long MAX_META_BYTES = 4L * 1024 * 1024;
    private static final int MAX_REDIRECTS = 3;
    private static final String USER_AGENT = "ChiffonLauncher-Sidecar/0.1.0 (Java 21)";
    private static final URI ABORT_MIRROR_SENTINEL_URI = URI.create("https://cancel.chiffon.invalid/");

    private final SourceStore store;
    private final SignatureChainVerifier chainVerifier;
    private final Clock clock;
    private final BiConsumer<String, JsonObject> notificationEmitter;
    private final long progressThrottleMs;
    private final Supplier<TransactionCommitter.OperationHook> commitOperationHookSupplier;
    private final Runnable preDownloadTestHook;
    private final int maxConcurrentSyncs;
    private final int maxQueuedSyncs;
    private final int perTaskDownloadConcurrency;
    private final BiConsumer<String, ReleaseManifest> onReleaseVerified;

    private final ScheduledExecutorService throttlerScheduler;

    private final Object managerLock = new Object();
    private final Map<String, ActiveSyncTask> activeByStage = new LinkedHashMap<>();
    private final Map<String, ActiveSyncTask> activeByTaskId = new LinkedHashMap<>();
    private final Map<String, ActiveSyncTask> runningByTaskId = new LinkedHashMap<>();
    private final List<ActiveSyncTask> queuedTasks = new ArrayList<>();
    private final AtomicLong taskCreationOrder = new AtomicLong(0L);
    private final ConcurrentHashMap<String, StageRuntimeState> stageRuntimeStates = new ConcurrentHashMap<>();
    private volatile Predicate<String> externalStageBusyChecker = stageId -> false;
    private volatile boolean shuttingDown;

    public record PlanRequest(String stageId, int timeoutMs) {
    }

    public record SetOptionalSelectionsRequest(
            String stageId,
            Map<String, Boolean> selections,
            boolean replaceAll
    ) {
    }

    public record ApplyRequest(
            String stageId,
            String expectedVersion,
            boolean allowOptionalPrompt,
            int timeoutMs
    ) {
    }

    public record StageRuntimeState(String state, JsonObject lastError) {
        public static final StageRuntimeState IDLE = new StageRuntimeState(SourceRecord.STATE_IDLE, null);

        public static StageRuntimeState syncing() {
            return new StageRuntimeState(SourceRecord.STATE_SYNCING, null);
        }

        public static StageRuntimeState error(JsonObject lastError) {
            return new StageRuntimeState(SourceRecord.STATE_ERROR, lastError == null ? null : lastError.deepCopy());
        }

        public JsonObject lastErrorCopy() {
            return lastError == null ? null : lastError.deepCopy();
        }
    }

    public SyncService(SourceStore store, BiConsumer<String, JsonObject> notificationEmitter) {
        this(
                store,
                new SignatureChainVerifier(),
                Clock.systemUTC(),
                notificationEmitter,
                ProgressThrottler.DEFAULT_WINDOW_MS,
                () -> TransactionCommitter.OperationHook.NO_OP,
                null
        );
    }

    public SyncService(
            SourceStore store,
            SignatureChainVerifier chainVerifier,
            Clock clock,
            BiConsumer<String, JsonObject> notificationEmitter,
            long progressThrottleMs,
            Supplier<TransactionCommitter.OperationHook> commitOperationHookSupplier,
            Runnable preDownloadTestHook
    ) {
        this(
                store,
                chainVerifier,
                clock,
                notificationEmitter,
                progressThrottleMs,
                commitOperationHookSupplier,
                preDownloadTestHook,
                DEFAULT_MAX_CONCURRENT_SYNCS,
                DEFAULT_MAX_QUEUED_SYNCS
        );
    }

    public SyncService(
            SourceStore store,
            SignatureChainVerifier chainVerifier,
            Clock clock,
            BiConsumer<String, JsonObject> notificationEmitter,
            long progressThrottleMs,
            Supplier<TransactionCommitter.OperationHook> commitOperationHookSupplier,
            Runnable preDownloadTestHook,
            int maxConcurrentSyncs,
            int maxQueuedSyncs
    ) {
        this(
                store,
                chainVerifier,
                clock,
                notificationEmitter,
                progressThrottleMs,
                commitOperationHookSupplier,
                preDownloadTestHook,
                maxConcurrentSyncs,
                maxQueuedSyncs,
                (stageId, manifest) -> {}
        );
    }

    public SyncService(
            SourceStore store,
            SignatureChainVerifier chainVerifier,
            Clock clock,
            BiConsumer<String, JsonObject> notificationEmitter,
            long progressThrottleMs,
            Supplier<TransactionCommitter.OperationHook> commitOperationHookSupplier,
            Runnable preDownloadTestHook,
            int maxConcurrentSyncs,
            int maxQueuedSyncs,
            BiConsumer<String, ReleaseManifest> onReleaseVerified
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.chainVerifier = Objects.requireNonNull(chainVerifier, "chainVerifier");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.notificationEmitter = notificationEmitter != null ? notificationEmitter : (m, p) -> {};
        this.progressThrottleMs = progressThrottleMs > 0L ? progressThrottleMs : ProgressThrottler.DEFAULT_WINDOW_MS;
        this.commitOperationHookSupplier = commitOperationHookSupplier != null
                ? commitOperationHookSupplier
                : () -> TransactionCommitter.OperationHook.NO_OP;
        this.preDownloadTestHook = preDownloadTestHook;
        this.maxConcurrentSyncs = clampMaxConcurrentSyncs(maxConcurrentSyncs);
        this.maxQueuedSyncs = maxQueuedSyncs > 0 ? maxQueuedSyncs : DEFAULT_MAX_QUEUED_SYNCS;
        this.perTaskDownloadConcurrency = computePerTaskDownloadConcurrency(this.maxConcurrentSyncs);
        this.onReleaseVerified = onReleaseVerified != null ? onReleaseVerified : (stageId, manifest) -> {};
        this.throttlerScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "chiffon-progress-throttler");
            t.setDaemon(true);
            return t;
        });
    }

    public static int clampMaxConcurrentSyncs(int requested) {
        return Math.max(MIN_MAX_CONCURRENT_SYNCS, Math.min(MAX_MAX_CONCURRENT_SYNCS, requested));
    }

    /**
     * Computes per-task {@link DownloadConfig#concurrency()} from the cross-source concurrency limit:
     * {@code floor(24 / maxConcurrentSyncs)}, floor-clamped to {@value #MIN_PER_TASK_DOWNLOAD_CONCURRENCY}
     * and ceiling-clamped to {@link UpdaterConfig#MAX_CONCURRENCY} (8), keeping total download concurrency
     * in {@code 16..24} for {@code maxConcurrentSyncs} in {@code 2..4}.
     */
    public static int computePerTaskDownloadConcurrency(int maxConcurrentSyncs) {
        int clampedSyncs = clampMaxConcurrentSyncs(maxConcurrentSyncs);
        int budget = Math.max(MIN_PER_TASK_DOWNLOAD_CONCURRENCY, GLOBAL_DOWNLOAD_CONCURRENCY_BUDGET / clampedSyncs);
        return Math.min(UpdaterConfig.MAX_CONCURRENCY, budget);
    }

    public int maxConcurrentSyncs() {
        return maxConcurrentSyncs;
    }

    public int maxQueuedSyncs() {
        return maxQueuedSyncs;
    }

    public int perTaskDownloadConcurrency() {
        return perTaskDownloadConcurrency;
    }

    public boolean isShuttingDown() {
        return shuttingDown;
    }

    public void setExternalStageBusyChecker(Predicate<String> externalStageBusyChecker) {
        this.externalStageBusyChecker = externalStageBusyChecker != null ? externalStageBusyChecker : stageId -> false;
    }

    public boolean isStageBusy(String stageId) {
        if (stageId == null) {
            return false;
        }
        synchronized (managerLock) {
            return activeByStage.containsKey(stageId);
        }
    }

    public boolean ownsTask(String taskId) {
        if (taskId == null) {
            return false;
        }
        synchronized (managerLock) {
            return activeByTaskId.containsKey(taskId);
        }
    }

    public StageRuntimeState getStageRuntimeState(String stageId) {
        if (stageId == null) {
            return StageRuntimeState.IDLE;
        }
        return stageRuntimeStates.getOrDefault(stageId, StageRuntimeState.IDLE);
    }

    public void clearStageError(String stageId) {
        if (stageId == null) {
            return;
        }
        stageRuntimeStates.compute(stageId, (k, existing) -> {
            if (existing != null && SourceRecord.STATE_SYNCING.equals(existing.state())) {
                return existing;
            }
            return StageRuntimeState.IDLE;
        });
    }

    public void removeStageRuntimeState(String stageId) {
        if (stageId != null) {
            stageRuntimeStates.remove(stageId);
        }
    }

    public JsonArray snapshotActiveTasks() {
        List<ActiveSyncTask> runningSnapshot;
        List<ActiveSyncTask> queuedSnapshot;
        synchronized (managerLock) {
            runningSnapshot = new ArrayList<>(runningByTaskId.values());
            queuedSnapshot = new ArrayList<>(queuedTasks);
        }
        runningSnapshot.sort(Comparator
                .comparing((ActiveSyncTask t) -> t.startedAtSnapshot(), Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingLong(t -> t.createdOrder));

        JsonArray arr = new JsonArray();
        for (ActiveSyncTask task : runningSnapshot) {
            arr.add(task.toActiveTaskJson(null));
        }
        for (int i = 0; i < queuedSnapshot.size(); i++) {
            arr.add(queuedSnapshot.get(i).toActiveTaskJson(i + 1));
        }
        return arr;
    }

    /**
     * Marks the service as shutting down, rejecting new {@code sync.plan} and {@code sync.apply} calls
     * with {@code SHUTTING_DOWN}, immediately draining and cancelling all {@code QUEUED} tasks first,
     * and then triggering cancellation for all running in-flight tasks (respecting {@code COMMITTING}).
     */
    public void initiateShutdown() {
        List<ActiveSyncTask> cancelledQueued;
        List<ActiveSyncTask> runningToCancel;
        Instant cancelledAt = Instant.now(clock);
        synchronized (managerLock) {
            shuttingDown = true;
            cancelledQueued = new ArrayList<>(queuedTasks);
            queuedTasks.clear();
            for (ActiveSyncTask qTask : cancelledQueued) {
                activeByTaskId.remove(qTask.taskId);
                if (activeByStage.get(qTask.stageId) == qTask) {
                    activeByStage.remove(qTask.stageId);
                }
                stageRuntimeStates.put(qTask.stageId, StageRuntimeState.IDLE);
                synchronized (qTask.stateLock) {
                    qTask.status = STATUS_CANCELLED;
                    qTask.cancellable = false;
                }
                qTask.throttler.close();
            }
            runningToCancel = new ArrayList<>(runningByTaskId.values());
            managerLock.notifyAll();
        }
        for (ActiveSyncTask qTask : cancelledQueued) {
            emitQueuedTaskCancelled(qTask, cancelledAt);
        }
        for (ActiveSyncTask task : runningToCancel) {
            cancelTaskInternal(task);
        }
    }

    /**
     * Waits up to {@code timeoutMs} milliseconds for in-flight tasks to finish rollback or commit,
     * then shuts down the internal throttler scheduler.
     */
    public boolean awaitShutdown(long timeoutMs) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        try {
            synchronized (managerLock) {
                while (!activeByTaskId.isEmpty()) {
                    long remainingNanos = deadlineNanos - System.nanoTime();
                    if (remainingNanos <= 0L) {
                        return false;
                    }
                    long waitMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                    try {
                        managerLock.wait(waitMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return activeByTaskId.isEmpty();
                    }
                }
                return true;
            }
        } finally {
            throttlerScheduler.shutdownNow();
        }
    }

    /**
     * Synchronous read-only dry run: fetches and verifies the signed chain, computes incremental diff,
     * and inspects optional groups without writing ANY file under {@code <data_dir>}.
     */
    public JsonObject plan(PlanRequest request) {
        Objects.requireNonNull(request, "request");
        ensureNotShuttingDown();
        String stageId = SourceValidators.validateStageId(request.stageId());
        validateTimeout(request.timeoutMs());

        SourceRecord record = requireSourceRecord(stageId);
        Path instanceDir = resolveInstanceDir(stageId);
        URI releaseUri = SourceValidators.validateSourceUrl(record.releaseUrl(), "release_url");
        PublicKey pinnedKey = decodePinnedPublicKey(record.publicKey());

        DownloadConfig downloadConfig = createDownloadConfig(request.timeoutMs(), true, perTaskDownloadConcurrency);
        UrlValidator urlValidator = buildSyncUrlValidator(releaseUri);
        try (DownloadEngine downloadEngine = new DownloadEngine(downloadConfig, urlValidator)) {
            VerifiedRelease verifiedRelease = fetchAndVerifyRelease(
                    releaseUri,
                    pinnedKey,
                    record.packId(),
                    request.timeoutMs(),
                    urlValidator
            );
            onReleaseVerified.accept(stageId, verifiedRelease.manifest());
            VerifiedSignatureChain chain = fetchAndVerifyPackAndIndex(verifiedRelease, downloadEngine);
            ReleaseManifest manifest = chain.release().manifest();

            PathSafetyPolicy pathPolicy = new PathSafetyPolicy();
            LocalIntegrityChecker integrityChecker = new LocalIntegrityChecker();
            PackwizResolver packwizResolver = new PackwizResolver(pathPolicy);
            SyncEngine syncEngine = new SyncEngine(
                    downloadEngine,
                    pathPolicy,
                    integrityChecker,
                    new TransactionCommitter(pathPolicy),
                    PlatformDetector.detectCurrent()
            );

            IndexToml indexToml = IndexTomlParser.parse(chain.indexToml().rawBytes(), pathPolicy);
            long maxFileBytes = downloadEngine.config().resolveEffectiveMaxFileBytes(manifest.maxFileBytes());
            PackwizMetaFetcher metaFetcher = (primaryUrl, mirrorUrls, algo, expectedHash) ->
                    downloadEngine.fetchVerifiedBytes(
                            primaryUrl.getPath(),
                            primaryUrl,
                            mirrorUrls,
                            algo,
                            expectedHash,
                            Math.min(MAX_META_BYTES, maxFileBytes)
                    );

            List<PackFileSpec> allResolvedFiles = packwizResolver.resolve(
                    instanceDir,
                    manifest.pack().url(),
                    List.of(),
                    indexToml,
                    metaFetcher
            );

            OptionalResolution optRes = resolveOptionalContentReadOnly(instanceDir, manifest, allResolvedFiles);
            StateLoadResult stateLoad = StateStore.load(instanceDir);
            RuntimePlatform platform = PlatformDetector.detectCurrent();
            Optional<FfmpegArtifact> platformFfmpeg = Optional.ofNullable(manifest.ffmpeg().get(platform.manifestKey()));
            Optional<McefRuntimeArtifact> desiredMcef = resolveDesiredMcefRuntime(
                    manifest,
                    platform,
                    optRes.enabledGroups(),
                    optRes.enabledItems()
            );

            SyncPlan plan = syncEngine.planner().plan(
                    instanceDir,
                    manifest.version(),
                    platform,
                    chain.indexToml().indexSha256(),
                    manifest.keyId(),
                    optRes.desiredFiles(),
                    platformFfmpeg,
                    stateLoad,
                    false,
                    desiredMcef
            );

            String currentVersion = stateLoad.state().installedVersionOptional()
                    .orElse(record.lastSyncedVersion());

            int downloadCount = 0;
            for (PlannedOperation op : plan.operations()) {
                if (op.type() == OperationType.ADD
                        || op.type() == OperationType.UPDATE
                        || op.type() == OperationType.EXTRACT_ZIP
                        || op.type() == OperationType.INSTALL_FFMPEG
                        || op.type() == OperationType.INSTALL_MCEF_RUNTIME) {
                    downloadCount++;
                }
            }
            long downloadBytes = Math.max(0L, plan.summary().totalBytes());

            JsonObject summaryObj = new JsonObject();
            summaryObj.addProperty("add_count", plan.summary().addedCount());
            summaryObj.addProperty("update_count", plan.summary().updatedCount());
            summaryObj.addProperty("remove_count", plan.summary().removedCount());
            summaryObj.addProperty("download_count", downloadCount);
            summaryObj.addProperty("download_bytes", downloadBytes);

            List<OptionalGroupResolver.GroupSummary> groupSummaries =
                    OptionalGroupResolver.summarizeGroups(allResolvedFiles, manifest.optionalGroups());
            Set<String> unansweredSet = new LinkedHashSet<>(optRes.unansweredGroupIds());
            JsonArray optionalGroupsArr = new JsonArray();
            for (OptionalGroupResolver.GroupSummary gs : groupSummaries) {
                OptionalGroupSpec spec = gs.spec();
                JsonObject go = new JsonObject();
                go.addProperty("id", spec.id());
                go.addProperty("name", spec.nameFor("zh_cn"));
                go.addProperty("description", spec.descriptionFor("zh_cn"));
                go.addProperty("default_enabled", spec.defaultEnabled());
                go.addProperty("enabled", optRes.enabledGroups().contains(spec.id()));
                go.addProperty("answered", !unansweredSet.contains(spec.id()));
                go.addProperty("file_count", gs.fileCount());
                go.addProperty("total_bytes", Math.max(0L, gs.knownTotalBytes()));
                go.add("requires", toJsonStringArray(spec.requires()));
                go.add("conflicts", toJsonStringArray(spec.conflicts()));
                optionalGroupsArr.add(go);
            }

            JsonObject result = new JsonObject();
            result.addProperty("stage_id", stageId);
            addNullableString(result, "current_version", currentVersion);
            result.addProperty("target_version", manifest.version());
            result.addProperty("up_to_date", plan.isNoOp());
            addNullableString(result, "changelog", extractChangelog(manifest));
            result.add("summary", summaryObj);
            result.add("optional_groups", optionalGroupsArr);
            result.add("unanswered_optional_group_ids", toJsonStringArray(optRes.unansweredGroupIds()));
            result.addProperty("planned_at", Instant.now(clock).toString());
            return result;
        } catch (RpcException e) {
            throw e;
        } catch (Throwable t) {
            throw mapThrowableToRpcException(t);
        }
    }

    /**
     * Synchronous write of optional group selections to {@code instances/<stage_id>/.chiffon-options.json}
     * using {@code :chiffon-core}'s {@link OptionalGroupStore}.
     */
    public JsonObject setOptionalSelections(SetOptionalSelectionsRequest request) {
        Objects.requireNonNull(request, "request");
        String stageId = SourceValidators.validateStageId(request.stageId());
        Map<String, Boolean> validatedSelections = validateOptionalSelections(request.selections());

        requireSourceRecord(stageId);

        synchronized (managerLock) {
            if (activeByStage.containsKey(stageId)) {
                throw stageBusyException(stageId);
            }
            if (externalStageBusyChecker.test(stageId)) {
                throw gameRunningBusyException(stageId);
            }

            Path instanceDir = resolveInstanceDir(stageId);
            Set<String> nextEnabled = new LinkedHashSet<>();
            if (!request.replaceAll() && Files.exists(OptionalGroupStore.optionsFilePath(instanceDir))) {
                nextEnabled.addAll(OptionalGroupStore.load(instanceDir).enabledGroups());
            }
            for (Map.Entry<String, Boolean> entry : validatedSelections.entrySet()) {
                if (Boolean.TRUE.equals(entry.getValue())) {
                    nextEnabled.add(entry.getKey());
                } else {
                    nextEnabled.remove(entry.getKey());
                }
            }

            try {
                Files.createDirectories(instanceDir);
                OptionalGroupStore.save(instanceDir, OptionalGroupSelection.of(nextEnabled));

                // Keep config/chiffon-updater-user.json aligned ONLY if it already exists on disk
                if (Files.exists(UserPreferencesStore.userConfigPath(instanceDir))) {
                    UserPreferences currentPrefs = UserPreferencesStore.load(instanceDir).preferences();
                    Map<String, Boolean> nextMap = request.replaceAll()
                            ? new LinkedHashMap<>()
                            : new LinkedHashMap<>(currentPrefs.optionalGroupSelections());
                    nextMap.putAll(validatedSelections);
                    UserPreferencesStore.save(instanceDir, currentPrefs.withOptionalGroupSelections(nextMap));
                }
            } catch (IOException e) {
                throw new RpcException(
                        RpcErrorCode.IO_ERROR,
                        "Failed to persist optional group selections for stage '" + stageId + "': " + e.getMessage(),
                        e
                );
            }

            JsonObject result = new JsonObject();
            result.addProperty("stage_id", stageId);
            result.add("enabled_groups", toJsonStringArray(new ArrayList<>(nextEnabled)));
            result.addProperty("replace_all", request.replaceAll());
            result.addProperty("updated_at", Instant.now(clock).toString());
            return result;
        }
    }

    /**
     * Starts an asynchronous sync task (or enqueues it in FIFO order when all concurrent slots are busy)
     * and immediately returns the task descriptor.
     */
    public JsonObject apply(ApplyRequest request) {
        Objects.requireNonNull(request, "request");
        ensureNotShuttingDown();
        String stageId = SourceValidators.validateStageId(request.stageId());
        validateTimeout(request.timeoutMs());
        String expectedVersion = (request.expectedVersion() != null && !request.expectedVersion().isBlank())
                ? request.expectedVersion().trim()
                : null;

        SourceRecord record = requireSourceRecord(stageId);
        PendingApplySpec applySpec = new PendingApplySpec(record, expectedVersion, request.allowOptionalPrompt(), request.timeoutMs());

        ActiveSyncTask task;
        boolean startedImmediately;
        Integer queuePosition;
        Instant queuedAt;
        Instant startedAt;
        Thread workerToStart = null;

        synchronized (managerLock) {
            ensureNotShuttingDown();
            if (activeByStage.containsKey(stageId)) {
                throw stageBusyException(stageId);
            }
            if (externalStageBusyChecker.test(stageId)) {
                throw gameRunningBusyException(stageId);
            }

            queuedAt = Instant.now(clock);
            String taskId = "sync-" + UUID.randomUUID();
            long order = taskCreationOrder.incrementAndGet();

            if (runningByTaskId.size() < maxConcurrentSyncs) {
                startedImmediately = true;
                startedAt = queuedAt;
                queuePosition = null;
                task = new ActiveSyncTask(
                        taskId,
                        stageId,
                        order,
                        queuedAt,
                        startedAt,
                        STATUS_RUNNING,
                        PHASE_PREPARING,
                        applySpec,
                        this::emitProgressNotification,
                        throttlerScheduler,
                        progressThrottleMs
                );
                activeByStage.put(stageId, task);
                activeByTaskId.put(taskId, task);
                runningByTaskId.put(taskId, task);
                stageRuntimeStates.put(stageId, StageRuntimeState.syncing());

                workerToStart = createWorkerThread(task, true);
                task.bindWorkerThread(workerToStart);
            } else {
                if (queuedTasks.size() >= maxQueuedSyncs) {
                    JsonObject details = new JsonObject();
                    details.addProperty("max_concurrent", maxConcurrentSyncs);
                    details.addProperty("max_queued", maxQueuedSyncs);
                    details.addProperty("running_count", runningByTaskId.size());
                    details.addProperty("queued_count", queuedTasks.size());
                    JsonArray activeIds = new JsonArray();
                    for (String activeTaskId : activeByTaskId.keySet()) {
                        activeIds.add(activeTaskId);
                    }
                    details.add("active_task_ids", activeIds);
                    throw new RpcException(
                            RpcErrorCode.SYNC_CONCURRENCY_LIMIT,
                            "Global sync queue limit (" + maxQueuedSyncs + ") reached with "
                                    + maxConcurrentSyncs + " concurrent sync(s) active",
                            details
                    );
                }

                startedImmediately = false;
                startedAt = null;
                task = new ActiveSyncTask(
                        taskId,
                        stageId,
                        order,
                        queuedAt,
                        null,
                        STATUS_QUEUED,
                        PHASE_QUEUED,
                        applySpec,
                        this::emitProgressNotification,
                        throttlerScheduler,
                        progressThrottleMs
                );
                activeByStage.put(stageId, task);
                activeByTaskId.put(taskId, task);
                queuedTasks.add(task);
                queuePosition = queuedTasks.size();
                stageRuntimeStates.put(stageId, StageRuntimeState.syncing());
            }
        }

        if (workerToStart != null) {
            workerToStart.start();
        }

        JsonObject result = new JsonObject();
        result.addProperty("task_id", task.taskId);
        result.addProperty("type", "sync");
        result.addProperty("stage_id", stageId);
        result.addProperty("status", startedImmediately ? STATUS_RUNNING : STATUS_QUEUED);
        result.addProperty("phase", startedImmediately ? PHASE_PREPARING : PHASE_QUEUED);
        result.addProperty("cancellable", true);
        if (queuePosition == null) {
            result.add("queue_position", JsonNull.INSTANCE);
        } else {
            result.addProperty("queue_position", queuePosition);
        }
        result.addProperty("queued_at", queuedAt.toString());
        if (startedAt == null) {
            result.add("started_at", JsonNull.INSTANCE);
        } else {
            result.addProperty("started_at", startedAt.toString());
        }
        return result;
    }

    /**
     * Three-stage cancellation entry point keyed by {@code task_id}, with immediate cancellation
     * and {@code event.taskFinished(CANCELLED)} emission when targeting a {@code QUEUED} task.
     */
    public JsonObject cancel(String rawTaskId) {
        if (rawTaskId == null || rawTaskId.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required string parameter 'task_id'");
        }
        String taskId = rawTaskId.trim();
        ActiveSyncTask task;
        boolean cancelledFromQueue = false;
        Instant cancelledAt = null;

        synchronized (managerLock) {
            task = activeByTaskId.get(taskId);
            if (task == null) {
                JsonObject details = new JsonObject();
                details.addProperty("task_id", taskId);
                throw new RpcException(
                        RpcErrorCode.TASK_NOT_FOUND,
                        "No active sync task found with task_id '" + taskId + "'",
                        details
                );
            }
            int queueIdx = queuedTasks.indexOf(task);
            if (queueIdx >= 0) {
                queuedTasks.remove(queueIdx);
                activeByTaskId.remove(task.taskId);
                if (activeByStage.get(task.stageId) == task) {
                    activeByStage.remove(task.stageId);
                }
                stageRuntimeStates.put(task.stageId, StageRuntimeState.IDLE);
                synchronized (task.stateLock) {
                    task.status = STATUS_CANCELLED;
                    task.cancellable = false;
                }
                task.throttler.close();
                cancelledFromQueue = true;
                cancelledAt = Instant.now(clock);
                managerLock.notifyAll();
            }
        }

        if (cancelledFromQueue) {
            emitQueuedTaskCancelled(task, cancelledAt);
            JsonObject out = new JsonObject();
            out.addProperty("task_id", task.taskId);
            out.addProperty("accepted", true);
            out.addProperty("already_cancelling", false);
            out.addProperty("status", STATUS_CANCELLED);
            out.addProperty("phase", PHASE_QUEUED);
            return out;
        }
        return cancelTaskInternal(task);
    }

    private void emitQueuedTaskCancelled(ActiveSyncTask task, Instant finishedAt) {
        JsonObject finishedParams = new JsonObject();
        finishedParams.addProperty("task_id", task.taskId);
        finishedParams.addProperty("stage_id", task.stageId);
        finishedParams.addProperty("type", "sync");
        finishedParams.addProperty("status", STATUS_CANCELLED);
        finishedParams.addProperty("stage_state", SourceRecord.STATE_IDLE);
        finishedParams.addProperty("finished_at", finishedAt.toString());
        finishedParams.addProperty("duration_ms", 0L);
        finishedParams.add("result", JsonNull.INSTANCE);
        finishedParams.add("error", JsonNull.INSTANCE);
        notificationEmitter.accept("event.taskFinished", finishedParams);
    }

    private Thread createWorkerThread(ActiveSyncTask task, boolean emitInitialProgressInWorker) {
        Thread worker = new Thread(
                () -> runSyncTask(task, task.pendingApply, emitInitialProgressInWorker),
                "chiffon-sync-" + task.taskId
        );
        worker.setDaemon(true);
        return worker;
    }

    private JsonObject cancelTaskInternal(ActiveSyncTask task) {
        Thread threadToInterrupt;
        DownloadEngine engineToClose;
        ProgressThrottler.ProgressPayload cancellingPayload;
        String currentPhase;

        synchronized (task.stateLock) {
            currentPhase = task.phase;
            if (PHASE_COMMITTING.equals(currentPhase)) {
                JsonObject out = new JsonObject();
                out.addProperty("task_id", task.taskId);
                out.addProperty("accepted", false);
                out.addProperty("already_cancelling", false);
                out.addProperty("reason", "COMMITTING_IN_PROGRESS");
                out.addProperty("phase", PHASE_COMMITTING);
                return out;
            }
            if (STATUS_CANCELLING.equals(task.status)) {
                JsonObject out = new JsonObject();
                out.addProperty("task_id", task.taskId);
                out.addProperty("accepted", true);
                out.addProperty("already_cancelling", true);
                out.addProperty("phase", currentPhase);
                return out;
            }
            task.status = STATUS_CANCELLING;
            task.cancellable = false;
            threadToInterrupt = task.workerThread;
            engineToClose = task.downloadEngine;
            cancellingPayload = task.snapshotPayloadLocked();
        }

        // Perform notification, interrupt, and close strictly OUTSIDE task.stateLock to avoid deadlocks.
        task.throttler.submit(cancellingPayload);
        if (threadToInterrupt != null) {
            threadToInterrupt.interrupt();
        }
        if (engineToClose != null) {
            abortAndCloseDownloadEngine(engineToClose, task.engineClosed);
        }

        JsonObject out = new JsonObject();
        out.addProperty("task_id", task.taskId);
        out.addProperty("accepted", true);
        out.addProperty("already_cancelling", false);
        out.addProperty("phase", currentPhase);
        return out;
    }

    private void runSyncTask(
            ActiveSyncTask task,
            PendingApplySpec spec,
            boolean emitInitialProgress
    ) {
        SourceRecord record = spec.record();
        String expectedVersion = spec.expectedVersion();
        boolean allowOptionalPrompt = spec.allowOptionalPrompt();
        int timeoutMs = spec.timeoutMs();

        long startNanos = System.nanoTime();
        Path instanceDir = resolveInstanceDir(task.stageId);
        ProgressTracker progressTracker = new ProgressTracker();
        AutoCloseable progressSubscription = null;
        DownloadEngine downloadEngine = null;
        PathSafetyPolicy pathPolicy = new PathSafetyPolicy();
        TransactionCommitter committer = null;

        String finalStatus = STATUS_FAILED;
        JsonObject finalResultObj = null;
        RpcException finalError = null;

        ReleaseManifest completedManifest = null;
        boolean shouldPersistSourceMetadata = false;

        try {
            // Emit initial PREPARING progress immediately if not already emitted upon dequeue
            if (emitInitialProgress) {
                task.throttler.submit(task.snapshotPayload());
            }

            progressSubscription = progressTracker.subscribe(snapshot -> onCoreProgress(task, snapshot));

            if (task.isCancelling() || Thread.currentThread().isInterrupted()) {
                throw new SyncCancelledException();
            }

            URI releaseUri = SourceValidators.validateSourceUrl(record.releaseUrl(), "release_url");
            PublicKey pinnedKey = decodePinnedPublicKey(record.publicKey());
            UrlValidator urlValidator = buildSyncUrlValidator(releaseUri);
            DownloadConfig downloadConfig = createDownloadConfig(timeoutMs, false, perTaskDownloadConcurrency);

            downloadEngine = new DownloadEngine(downloadConfig, urlValidator);
            boolean alreadyCancelling;
            synchronized (task.stateLock) {
                task.downloadEngine = downloadEngine;
                alreadyCancelling = STATUS_CANCELLING.equals(task.status);
            }
            if (alreadyCancelling || Thread.currentThread().isInterrupted()) {
                throw new SyncCancelledException();
            }

            VerifiedRelease verifiedRelease = fetchAndVerifyRelease(
                    releaseUri,
                    pinnedKey,
                    record.packId(),
                    timeoutMs,
                    urlValidator
            );
            ReleaseManifest manifest = verifiedRelease.manifest();
            onReleaseVerified.accept(task.stageId, manifest);

            if (task.isCancelling() || Thread.currentThread().isInterrupted()) {
                throw new SyncCancelledException();
            }

            if (expectedVersion != null && !expectedVersion.equals(manifest.version())) {
                JsonObject details = new JsonObject();
                details.addProperty("expected_version", expectedVersion);
                details.addProperty("actual_version", manifest.version());
                throw new RpcException(
                        RpcErrorCode.PLAN_STALE,
                        "Remote pack version '" + manifest.version()
                                + "' does not match expected_version '" + expectedVersion + "'",
                        details
                );
            }

            VerifiedSignatureChain verifiedChain = fetchAndVerifyPackAndIndex(verifiedRelease, downloadEngine);

            if (task.isCancelling() || Thread.currentThread().isInterrupted()) {
                throw new SyncCancelledException();
            }

            Files.createDirectories(instanceDir);

            TransactionCommitter.OperationHook delegateHook = commitOperationHookSupplier.get();
            TransactionCommitter.OperationHook guardedHook = (index, op) -> {
                if (index == 0 && task.isCancelling()) {
                    throw new InterruptedIOException("Sync task cancelled before commit mutation");
                }
                if (delegateHook != null) {
                    delegateHook.beforeOperation(index, op);
                }
            };
            committer = new TransactionCommitter(pathPolicy, guardedHook);
            SyncEngine syncEngine = new SyncEngine(
                    downloadEngine,
                    pathPolicy,
                    new LocalIntegrityChecker(),
                    committer,
                    PlatformDetector.detectCurrent()
            );

            UpdaterConfig updaterConfig = buildUpdaterConfig(record, releaseUri, verifiedRelease, perTaskDownloadConcurrency);
            AtomicReference<List<String>> requiredOptionalGroupsRef = new AtomicReference<>(null);

            SyncEngine.PreDownloadHook preDownloadHook = (allResolvedFiles, desiredFiles) -> {
                if (preDownloadTestHook != null) {
                    preDownloadTestHook.run();
                }
                if (task.isCancelling() || Thread.currentThread().isInterrupted()) {
                    return Optional.empty();
                }
                if (allowOptionalPrompt && !manifest.optionalGroups().isEmpty()) {
                    List<String> unanswered = findUnansweredOptionalGroupIds(instanceDir, manifest.optionalGroups());
                    if (!unanswered.isEmpty()) {
                        requiredOptionalGroupsRef.set(unanswered);
                        return Optional.empty();
                    }
                }
                return Optional.of(List.of());
            };

            SyncEngine.SyncOptions syncOptions = new SyncEngine.SyncOptions(
                    false,
                    true,
                    true, // Always commit in-process inside the desktop launcher sidecar
                    task.stageId,
                    false,
                    List.of(),
                    preDownloadHook
            );

            SyncResult syncResult = syncEngine.sync(
                    instanceDir,
                    updaterConfig,
                    verifiedChain,
                    syncOptions,
                    progressTracker
            );

            List<String> requiredGroups = requiredOptionalGroupsRef.get();
            if (requiredGroups != null) {
                JsonObject details = new JsonObject();
                details.add("group_ids", toJsonStringArray(requiredGroups));
                throw new RpcException(
                        RpcErrorCode.OPTIONAL_SELECTION_REQUIRED,
                        "Optional group selection is required before downloading",
                        details
                );
            }

            if (task.isCancelling()) {
                finalStatus = STATUS_CANCELLED;
            } else {
                switch (syncResult.status()) {
                    case UP_TO_DATE, COMMITTED_IN_PROCESS -> {
                        finalStatus = STATUS_COMPLETED;
                        completedManifest = manifest;
                        shouldPersistSourceMetadata = true;
                        ChangeSummary cs = syncResult.changeSummary();
                        JsonObject resObj = new JsonObject();
                        resObj.addProperty("version", manifest.version());
                        resObj.addProperty("up_to_date", syncResult.status() == SyncResult.Status.UP_TO_DATE);
                        resObj.addProperty("files_added", cs != null ? cs.addedCount() : 0);
                        resObj.addProperty("files_updated", cs != null ? cs.updatedCount() : 0);
                        resObj.addProperty("files_removed", cs != null ? cs.removedCount() : 0);
                        finalResultObj = resObj;
                    }
                    case CANCELLED -> finalStatus = STATUS_CANCELLED;
                    case COMMIT_FAILED_RETRYABLE, CIRCUIT_BROKEN, PENDING_HELPER_COMMIT -> {
                        finalStatus = STATUS_FAILED;
                        JsonObject details = new JsonObject();
                        details.addProperty("sync_status", syncResult.status().name());
                        String msg = "Sync failed with status " + syncResult.status().name();
                        if (syncResult.commitFailure() != null) {
                            details.addProperty("failure_category", syncResult.commitFailure().category().name());
                            if (syncResult.commitFailure().offendingPath() != null) {
                                details.addProperty("offending_path", syncResult.commitFailure().offendingPath());
                            }
                            msg = syncResult.commitFailure().messageEnUs();
                        }
                        finalError = new RpcException(RpcErrorCode.SYNC_FAILED, msg, details);
                    }
                }
            }
        } catch (SyncCancelledException cancelled) {
            finalStatus = STATUS_CANCELLED;
        } catch (Throwable t) {
            if (task.isCancelling()) {
                finalStatus = STATUS_CANCELLED;
            } else {
                finalStatus = STATUS_FAILED;
                finalError = mapThrowableToRpcException(t);
            }
        } finally {
            // Strict anti-reordering terminal sequence (Prompt §4):
            // 1. Unsubscribe ProgressTracker
            if (progressSubscription != null) {
                try {
                    progressSubscription.close();
                } catch (Exception ignored) {
                }
            }

            // 2. Close ProgressThrottler (guarantees zero late event.progress after this point)
            task.throttler.close();

            // 3. Close DownloadEngine / clean uncommitted staging / write back version on COMPLETED
            if (downloadEngine != null) {
                abortAndCloseDownloadEngine(downloadEngine, task.engineClosed);
            }

            Instant finishedAt = Instant.now(clock);
            if (STATUS_CANCELLED.equals(finalStatus)) {
                cleanupUncommittedStagingAfterCancel(instanceDir, committer);
            } else if (STATUS_COMPLETED.equals(finalStatus)) {
                cleanupEmptyStagingRootQuietly(instanceDir);
                if (shouldPersistSourceMetadata && completedManifest != null) {
                    try {
                        Optional<EnvironmentSpec> env = completedManifest.environment();
                        String mcVersion = env.flatMap(EnvironmentSpec::minecraftVersion).orElse(null);
                        String loader = env.flatMap(EnvironmentSpec::loader)
                                .map(l -> l.type().jsonValue())
                                .orElse(null);
                        String loaderVersion = env.flatMap(EnvironmentSpec::loader)
                                .map(LoaderSpec::version)
                                .filter(v -> !v.isBlank())
                                .orElse(null);
                        store.updateSyncMetadata(
                                task.stageId,
                                completedManifest.version(),
                                completedManifest.version(),
                                mcVersion,
                                loader,
                                loaderVersion,
                                finishedAt.toString()
                        );
                    } catch (Throwable persistErr) {
                        finalStatus = STATUS_FAILED;
                        finalResultObj = null;
                        finalError = mapThrowableToRpcException(persistErr);
                    }
                }
            }

            String finalStageState;
            JsonObject errorObj = null;
            if (STATUS_FAILED.equals(finalStatus)) {
                finalStageState = SourceRecord.STATE_ERROR;
                RpcException effectiveErr = finalError != null
                        ? finalError
                        : new RpcException(RpcErrorCode.SYNC_FAILED, "Sync failed unexpectedly");
                errorObj = buildErrorObject(effectiveErr);
            } else {
                finalStageState = SourceRecord.STATE_IDLE;
            }

            // 4. Remove from active_tasks / runningByTaskId, update stage runtime state, release locks,
            //    and dequeue next FIFO queued task (if any and not shutting down).
            ActiveSyncTask nextTask = null;
            Thread nextWorker = null;
            synchronized (managerLock) {
                runningByTaskId.remove(task.taskId);
                activeByTaskId.remove(task.taskId);
                ActiveSyncTask currentForStage = activeByStage.get(task.stageId);
                if (currentForStage == task) {
                    activeByStage.remove(task.stageId);
                }
                if (SourceRecord.STATE_ERROR.equals(finalStageState)) {
                    stageRuntimeStates.put(task.stageId, StageRuntimeState.error(errorObj));
                } else {
                    stageRuntimeStates.put(task.stageId, StageRuntimeState.IDLE);
                }

                if (!shuttingDown && !queuedTasks.isEmpty() && runningByTaskId.size() < maxConcurrentSyncs) {
                    nextTask = queuedTasks.remove(0);
                    Instant nextStartedAt = Instant.now(clock);
                    synchronized (nextTask.stateLock) {
                        nextTask.status = STATUS_RUNNING;
                        nextTask.phase = PHASE_PREPARING;
                        nextTask.cancellable = true;
                        nextTask.startedAt = nextStartedAt;
                    }
                    runningByTaskId.put(nextTask.taskId, nextTask);
                    nextWorker = createWorkerThread(nextTask, false);
                    nextTask.bindWorkerThread(nextWorker);
                }
                managerLock.notifyAll();
            }

            // 5. Emit event.taskFinished for the completed task (strictly last for this task!)
            long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            JsonObject finishedParams = new JsonObject();
            finishedParams.addProperty("task_id", task.taskId);
            finishedParams.addProperty("stage_id", task.stageId);
            finishedParams.addProperty("type", "sync");
            finishedParams.addProperty("status", finalStatus);
            finishedParams.addProperty("stage_state", finalStageState);
            finishedParams.addProperty("finished_at", finishedAt.toString());
            finishedParams.addProperty("duration_ms", durationMs);
            finishedParams.add("result", finalResultObj == null ? JsonNull.INSTANCE : finalResultObj);
            finishedParams.add("error", errorObj == null ? JsonNull.INSTANCE : errorObj);
            notificationEmitter.accept("event.taskFinished", finishedParams);

            // 6. Immediately announce and start the dequeued FIFO task
            if (nextTask != null && nextWorker != null) {
                ProgressThrottler.ProgressPayload dequeuedPayload = nextTask.snapshotRunningPreparingPayloadOrNull();
                if (dequeuedPayload != null) {
                    nextTask.throttler.submit(dequeuedPayload);
                }
                nextWorker.start();
            }
        }
    }

    private void onCoreProgress(ActiveSyncTask task, ProgressSnapshot snapshot) {
        String mappedPhase = mapCorePhase(snapshot.phase());
        if (mappedPhase == null) {
            return;
        }
        ProgressThrottler.ProgressPayload payload;
        synchronized (task.stateLock) {
            if (PHASE_COMMITTING.equals(mappedPhase)) {
                if (STATUS_CANCELLING.equals(task.status)) {
                    // Cancel was already accepted before COMMITTING began; do not mark COMMITTING.
                    return;
                }
                task.phase = PHASE_COMMITTING;
                task.cancellable = false;
            } else {
                if (!PHASE_COMMITTING.equals(task.phase)) {
                    task.phase = mappedPhase;
                }
                task.cancellable = STATUS_RUNNING.equals(task.status) && !PHASE_COMMITTING.equals(task.phase);
            }
            task.completed = snapshot.completedItems();
            task.total = snapshot.totalItems();
            task.bytesDone = snapshot.downloadedBytes();
            task.bytesTotal = snapshot.totalBytes() >= 0L ? snapshot.totalBytes() : null;
            task.speedBps = Math.round(snapshot.bytesPerSecond());
            task.etaSeconds = snapshot.estimatedRemainingSeconds() >= 0L ? snapshot.estimatedRemainingSeconds() : null;
            task.currentItem = snapshot.currentItemPath();
            payload = task.snapshotPayloadLocked();
        }
        task.throttler.submit(payload);
    }

    private void emitProgressNotification(ActiveSyncTask task, ProgressThrottler.ProgressPayload payload) {
        long seq = task.sequence.incrementAndGet();
        JsonObject params = new JsonObject();
        params.addProperty("task_id", task.taskId);
        params.addProperty("stage_id", task.stageId);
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

    static String mapCorePhase(SyncPhase corePhase) {
        if (corePhase == null) {
            return null;
        }
        return switch (corePhase) {
            case CHECKING_RECOVERY, VERIFYING_SIGNATURES, RESOLVING_MANIFEST, PLANNING -> PHASE_PREPARING;
            case STAGING_DOWNLOADS, PREPARING_FFMPEG, PREPARING_MCEF -> PHASE_DOWNLOADING;
            case EXTRACTING_ARCHIVES, WRITING_JOURNAL -> PHASE_VERIFYING;
            case COMMITTING, PENDING_HELPER_COMMIT -> PHASE_COMMITTING;
            case IDLE, COMPLETED, FAILED, CIRCUIT_BROKEN -> null;
        };
    }

    private void cleanupUncommittedStagingAfterCancel(Path instanceDir, TransactionCommitter committer) {
        try {
            Optional<TransactionJournal> pending = JournalStore.load(instanceDir);
            if (pending.isPresent()) {
                TransactionCommitter checker = committer != null ? committer : new TransactionCommitter();
                if (checker.hasCommittedOrRollbackState(instanceDir, pending.get())) {
                    // Never delete staging/journal once commit or rollback state exists on disk!
                    return;
                }
                JournalStore.delete(instanceDir);
            }
        } catch (IOException ignored) {
        }

        Path stagingRoot = instanceDir.resolve(TransactionStager.STAGING_ROOT_DIR);
        if (!Files.exists(stagingRoot)) {
            return;
        }
        // Retry briefly on Windows in case a cancelled DownloadEngine worker thread is still closing a .part stream.
        for (int attempt = 0; attempt < 15; attempt++) {
            AtomicFileOps.deleteRecursivelyQuietly(stagingRoot);
            if (!Files.exists(stagingRoot)) {
                return;
            }
            try {
                Thread.sleep(40L);
            } catch (InterruptedException e) {
                // Keep cleanup going even if the worker thread still has its interrupt flag set
                Thread.interrupted();
                try {
                    Thread.sleep(40L);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
        }
        AtomicFileOps.deleteRecursivelyQuietly(stagingRoot);
    }

    private static void cleanupEmptyStagingRootQuietly(Path instanceDir) {
        Path stagingRoot = instanceDir.resolve(TransactionStager.STAGING_ROOT_DIR);
        if (!Files.isDirectory(stagingRoot)) {
            return;
        }
        try (var stream = Files.list(stagingRoot)) {
            if (stream.findAny().isEmpty()) {
                Files.deleteIfExists(stagingRoot);
            }
        } catch (IOException ignored) {
        }
    }

    private static void abortAndCloseDownloadEngine(DownloadEngine engine, AtomicBoolean closedFlag) {
        if (engine == null || !closedFlag.compareAndSet(false, true)) {
            return;
        }
        try {
            // Abort any active HTTP response streams immediately so blocked reads unwind without waiting for readTimeout
            engine.runtimeControl().switchPreferredMirror(ABORT_MIRROR_SENTINEL_URI);
        } catch (RuntimeException ignored) {
        }
        try {
            engine.close();
        } catch (RuntimeException ignored) {
        }
    }

    private VerifiedRelease fetchAndVerifyRelease(
            URI releaseUri,
            PublicKey pinnedKey,
            String expectedPackId,
            int timeoutMs,
            UrlValidator urlValidator
    ) {
        URI sigUri = deriveSignatureUri(releaseUri);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        byte[] rawReleaseBytes = fetchBoundedBytes(client, releaseUri, MAX_RELEASE_JSON_BYTES, "release.json", timeoutMs, false);
        byte[] rawSigBytes = fetchBoundedBytes(client, sigUri, MAX_SIGNATURE_BYTES, "release.json.sig", timeoutMs, true);
        String sigText = new String(rawSigBytes, StandardCharsets.UTF_8).trim();

        JsonValue.JsonObject parsedRoot;
        try {
            parsedRoot = StrictJsonParser.parseObject(rawReleaseBytes);
        } catch (JsonParseException e) {
            throw new RpcException(
                    RpcErrorCode.MANIFEST_INVALID,
                    "release.json is not valid JSON: " + e.getMessage(),
                    e
            );
        }

        String keyId = null;
        JsonValue keyIdVal = parsedRoot.get("key_id");
        if (keyIdVal instanceof JsonValue.JsonString s && !s.value().isBlank()) {
            keyId = s.value();
        }
        if (keyId == null) {
            if (!Ed25519Verifier.verifyBase64(rawReleaseBytes, sigText, pinnedKey)) {
                throw new RpcException(
                        RpcErrorCode.SIGNATURE_INVALID,
                        "Ed25519 signature verification failed for release.json"
                );
            }
            throw new RpcException(
                    RpcErrorCode.MANIFEST_INVALID,
                    "release.json is missing required string field 'key_id'"
            );
        }

        TrustedKey trustedKey = TrustedKey.of(keyId, pinnedKey);
        TrustedKeyRing keyRing = new TrustedKeyRing(List.of(trustedKey));
        try {
            return chainVerifier.verifyRelease(rawReleaseBytes, sigText, keyRing, urlValidator, null, expectedPackId);
        } catch (SignatureChainException e) {
            throw mapSignatureChainException(e);
        }
    }

    private VerifiedSignatureChain fetchAndVerifyPackAndIndex(
            VerifiedRelease verifiedRelease,
            DownloadEngine downloadEngine
    ) throws IOException {
        ReleaseManifest manifest = verifiedRelease.manifest();
        byte[] rawPackBytes = downloadEngine.fetchVerifiedBytes(
                "pack.toml",
                manifest.pack().url(),
                List.of(),
                HashAlgorithm.SHA256,
                manifest.pack().sha256(),
                MAX_META_BYTES
        );
        VerifiedPackToml verifiedPack;
        try {
            verifiedPack = chainVerifier.verifyPackToml(verifiedRelease, rawPackBytes);
        } catch (SignatureChainException e) {
            throw mapSignatureChainException(e);
        }

        URI packBaseUri = PackUrlEncoder.parentDirectoryUri(manifest.pack().url());
        URI indexUri = PackUrlEncoder.resolveRelative(packBaseUri, verifiedPack.indexInfo().file());
        byte[] rawIndexBytes = downloadEngine.fetchVerifiedBytes(
                verifiedPack.indexInfo().file(),
                indexUri,
                List.of(),
                HashAlgorithm.SHA256,
                verifiedPack.indexInfo().hash(),
                MAX_META_BYTES
        );
        VerifiedIndexToml verifiedIndex;
        try {
            verifiedIndex = chainVerifier.verifyIndexToml(verifiedPack, rawIndexBytes);
        } catch (SignatureChainException e) {
            throw mapSignatureChainException(e);
        }
        return new VerifiedSignatureChain(verifiedRelease, verifiedPack, verifiedIndex);
    }

    private record OptionalResolution(
            Set<String> enabledGroups,
            Set<String> enabledItems,
            List<PackFileSpec> desiredFiles,
            List<String> unansweredGroupIds
    ) {
    }

    private static OptionalResolution resolveOptionalContentReadOnly(
            Path instanceDir,
            ReleaseManifest manifest,
            List<PackFileSpec> allResolvedFiles
    ) {
        if (!manifest.hasOptionalContent()) {
            return new OptionalResolution(Set.of(), Set.of(), allResolvedFiles, List.of());
        }
        UserPreferences userPrefs = UserPreferencesStore.load(instanceDir).preferences();
        Optional<OptionalGroupSelection> legacyOptions = Files.exists(OptionalGroupStore.optionsFilePath(instanceDir))
                ? Optional.of(OptionalGroupStore.load(instanceDir))
                : Optional.empty();

        Set<String> enabledGroups = Set.of();
        Set<String> enabledItems = Set.of();
        List<PackFileSpec> desiredFiles = allResolvedFiles;
        List<String> unanswered = List.of();

        if (!manifest.optionalGroups().isEmpty()) {
            enabledGroups = OptionalGroupResolver.resolveEnabledGroupIds(
                    manifest.optionalGroups(),
                    userPrefs.optionalGroupSelections(),
                    legacyOptions
            );
            unanswered = findUnansweredOptionalGroupIds(
                    manifest.optionalGroups(),
                    userPrefs.optionalGroupSelections(),
                    legacyOptions.isPresent()
            );
        }
        if (!manifest.optionalItems().isEmpty()) {
            enabledItems = OptionalItemResolver.resolveEnabledItemIds(
                    manifest.optionalItems(),
                    manifest.optionalGroups(),
                    userPrefs.optionalItemSelections(),
                    userPrefs.optionalGroupSelections(),
                    legacyOptions
            );
            desiredFiles = OptionalItemResolver.filterDesiredFiles(
                    allResolvedFiles,
                    manifest.optionalItems(),
                    manifest.optionalGroups(),
                    enabledItems,
                    enabledGroups
            );
        } else if (!manifest.optionalGroups().isEmpty()) {
            desiredFiles = OptionalGroupResolver.filterDesiredFiles(
                    allResolvedFiles,
                    manifest.optionalGroups(),
                    enabledGroups
            );
        }
        return new OptionalResolution(enabledGroups, enabledItems, desiredFiles, unanswered);
    }

    private static List<String> findUnansweredOptionalGroupIds(
            Path instanceDir,
            List<OptionalGroupSpec> specs
    ) {
        UserPreferences userPrefs = UserPreferencesStore.load(instanceDir).preferences();
        boolean legacyExists = Files.exists(OptionalGroupStore.optionsFilePath(instanceDir));
        return findUnansweredOptionalGroupIds(specs, userPrefs.optionalGroupSelections(), legacyExists);
    }

    private static List<String> findUnansweredOptionalGroupIds(
            List<OptionalGroupSpec> specs,
            Map<String, Boolean> userSelections,
            boolean legacyOptionsFileExists
    ) {
        if (specs == null || specs.isEmpty() || legacyOptionsFileExists) {
            return List.of();
        }
        List<String> unanswered = new ArrayList<>();
        Map<String, Boolean> map = userSelections != null ? userSelections : Map.of();
        for (OptionalGroupSpec spec : specs) {
            if (!map.containsKey(spec.id())) {
                unanswered.add(spec.id());
            }
        }
        return List.copyOf(unanswered);
    }

    private static Optional<McefRuntimeArtifact> resolveDesiredMcefRuntime(
            ReleaseManifest manifest,
            RuntimePlatform platform,
            Set<String> enabledGroups,
            Set<String> enabledItems
    ) {
        Optional<McefRuntimeArtifact> candidate = McefRuntimeInstaller.selectArtifact(manifest.mcefRuntime(), platform);
        if (candidate.isEmpty()) {
            return Optional.empty();
        }
        McefRuntimeArtifact artifact = candidate.get();
        if (artifact.group().isPresent()
                && !OptionalItemResolver.isMcefBindingEnabled(
                artifact.group().get(),
                manifest.optionalItems(),
                enabledItems,
                enabledGroups
        )) {
            return Optional.empty();
        }
        return Optional.of(artifact);
    }

    private static UpdaterConfig buildUpdaterConfig(
            SourceRecord record,
            URI releaseUri,
            VerifiedRelease verifiedRelease,
            int downloadConcurrency
    ) {
        boolean isLoopbackHttp = "http".equalsIgnoreCase(releaseUri.getScheme());
        ReleaseManifest manifest = verifiedRelease.manifest();
        return new UpdaterConfig(
                UpdaterConfig.CURRENT_CONFIG_VERSION,
                record.displayName(),
                releaseUri,
                List.of(verifiedRelease.signingKey()),
                List.of(releaseUri.getHost()),
                List.of(),
                downloadConcurrency,
                !manifest.optionalGroups().isEmpty(),
                ThemeConfig.DEFAULT,
                false,
                manifest.channel(),
                VerifyConfig.DISABLED,
                List.of(),
                BackgroundConfig.EMPTY,
                BrandingConfig.EMPTY,
                Optional.of(record.packId()),
                isLoopbackHttp,
                false
        );
    }

    private static DownloadConfig createDownloadConfig(int timeoutMs, boolean isPlanOnly, int downloadConcurrency) {
        Duration connectTimeout = Duration.ofMillis(timeoutMs);
        Duration readTimeout = Duration.ofMillis(timeoutMs);
        Duration requestTimeout = isPlanOnly
                ? Duration.ofMillis(timeoutMs)
                : Duration.ofMillis(Math.max((long) timeoutMs, 300_000L));
        return new DownloadConfig(
                downloadConcurrency,
                DownloadConfig.DEFAULT_MAX_FILE_BYTES,
                DownloadConfig.DEFAULT_MAX_RETRIES,
                connectTimeout,
                requestTimeout,
                Duration.ofMillis(200),
                DownloadConfig.DEFAULT_MAX_REDIRECTS,
                DownloadConfig.DEFAULT_RESUME_THRESHOLD_BYTES,
                readTimeout
        );
    }

    private static UrlValidator buildSyncUrlValidator(URI releaseUri) {
        if ("http".equalsIgnoreCase(releaseUri.getScheme())) {
            SignedHttpOrigin loopbackOrigin = SignedHttpOrigin.fromHttpUri(releaseUri);
            return new UrlValidator() {
                @Override
                public URI validate(String rawUrl) throws SecurityPolicyException {
                    URI uri = HostPolicy.validateHttpOrHttpsUrl(rawUrl, loopbackOrigin);
                    SsrfGuard.validateHostAndDnsAsSecurityPolicy(uri, loopbackOrigin, SsrfGuard.SYSTEM_DNS);
                    return uri;
                }

                @Override
                public boolean forbidsPlaintextCredentials() {
                    return true;
                }
            };
        }
        return UrlValidator.httpsWithSsrfGuard();
    }

    private static URI deriveSignatureUri(URI releaseUri) {
        String raw = releaseUri.toASCIIString();
        int q = raw.indexOf('?');
        String sigRaw = q >= 0 ? raw.substring(0, q) + ".sig" + raw.substring(q) : raw + ".sig";
        return SourceValidators.validateSourceUrl(sigRaw, "release_signature_url");
    }

    private static byte[] fetchBoundedBytes(
            HttpClient client,
            URI initialUri,
            int maxBytes,
            String label,
            int timeoutMs,
            boolean treatNotFoundAsSignatureInvalid
    ) {
        URI currentUri = initialUri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpRequest request = HttpRequest.newBuilder(currentUri)
                    .GET()
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("User-Agent", USER_AGENT)
                    .header("Cache-Control", "no-cache")
                    .build();

            HttpResponse<InputStream> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RpcException(
                        RpcErrorCode.NETWORK_ERROR,
                        "Interrupted while fetching " + label + " from " + currentUri,
                        e
                );
            } catch (IOException e) {
                throw new RpcException(
                        RpcErrorCode.NETWORK_ERROR,
                        "Network error fetching " + label + " from " + currentUri + ": " + e.getMessage(),
                        e
                );
            }

            int status = response.statusCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                String location = response.headers().firstValue("Location").orElse(null);
                closeQuietly(response.body());
                if (location == null || location.isBlank()) {
                    throw new RpcException(
                            RpcErrorCode.NETWORK_ERROR,
                            "HTTP " + status + " redirect missing Location header while fetching " + label
                    );
                }
                if (hop == MAX_REDIRECTS) {
                    throw new RpcException(
                            RpcErrorCode.NETWORK_ERROR,
                            "Too many redirects (>" + MAX_REDIRECTS + ") while fetching " + label
                    );
                }
                URI nextUri;
                try {
                    nextUri = PackUrlEncoder.resolveRedirectLocation(currentUri, location);
                    UrlValidator.rejectHttpsToHttpDowngrade(currentUri, nextUri);
                } catch (IllegalArgumentException | SecurityPolicyException e) {
                    throw new RpcException(
                            RpcErrorCode.INVALID_URL,
                            "Redirect target rejected for " + label + ": " + e.getMessage(),
                            e
                    );
                }
                currentUri = SourceValidators.validateSourceUrl(nextUri.toASCIIString(), label);
                continue;
            }

            if (treatNotFoundAsSignatureInvalid && (status == 404 || status == 410)) {
                closeQuietly(response.body());
                throw new RpcException(
                        RpcErrorCode.SIGNATURE_INVALID,
                        "Missing signature file " + label + " (HTTP " + status + ") at " + currentUri
                );
            }

            if (status < 200 || status >= 300) {
                closeQuietly(response.body());
                JsonObject details = new JsonObject();
                details.addProperty("http_status", status);
                details.addProperty("url", currentUri.toASCIIString());
                throw new RpcException(
                        RpcErrorCode.NETWORK_ERROR,
                        "HTTP " + status + " while fetching " + label + " from " + currentUri,
                        details
                );
            }

            try (InputStream in = response.body()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int total = 0;
                int read;
                while ((read = in.read(buf)) != -1) {
                    total += read;
                    if (total > maxBytes) {
                        throw new RpcException(
                                treatNotFoundAsSignatureInvalid ? RpcErrorCode.SIGNATURE_INVALID : RpcErrorCode.MANIFEST_INVALID,
                                label + " exceeds maximum allowed size of " + maxBytes + " bytes"
                        );
                    }
                    out.write(buf, 0, read);
                }
                return out.toByteArray();
            } catch (IOException e) {
                throw new RpcException(
                        RpcErrorCode.NETWORK_ERROR,
                        "Error reading " + label + " from " + currentUri + ": " + e.getMessage(),
                        e
                );
            }
        }
        throw new RpcException(RpcErrorCode.NETWORK_ERROR, "Redirect loop aborted while fetching " + label);
    }

    private SourceRecord requireSourceRecord(String stageId) {
        return store.findByStageId(stageId).orElseThrow(() -> {
            JsonObject details = new JsonObject();
            details.addProperty("stage_id", stageId);
            return new RpcException(
                    RpcErrorCode.STAGE_NOT_FOUND,
                    "Stage not found: '" + stageId + "'",
                    details
            );
        });
    }

    private Path resolveInstanceDir(String stageId) {
        Path instancesRoot = store.dataDir().resolve("instances").toAbsolutePath().normalize();
        return SourceValidators.resolveContainedChildDir(instancesRoot, stageId);
    }

    private void ensureNotShuttingDown() {
        if (shuttingDown) {
            throw new RpcException(
                    RpcErrorCode.SHUTTING_DOWN,
                    "Sidecar is shutting down; new sync operations are rejected"
            );
        }
    }

    private static PublicKey decodePinnedPublicKey(String rawPublicKey) {
        try {
            return Ed25519Keys.decodePublicKeyAnyFormat(rawPublicKey);
        } catch (IllegalArgumentException e) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Stored public_key in sources.json is invalid: " + e.getMessage(),
                    e
            );
        }
    }

    private static Map<String, Boolean> validateOptionalSelections(Map<String, Boolean> raw) {
        if (raw == null) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Required parameter 'selections' must be an object");
        }
        Map<String, Boolean> validated = new LinkedHashMap<>();
        for (Map.Entry<String, Boolean> entry : raw.entrySet()) {
            String rawKey = entry.getKey();
            Boolean val = entry.getValue();
            if (rawKey == null || rawKey.isBlank()) {
                throw new RpcException(
                        RpcErrorCode.INVALID_OPTIONAL_SELECTION,
                        "Optional group id must not be blank"
                );
            }
            String trimmed = rawKey.trim();
            for (int i = 0; i < trimmed.length(); i++) {
                char ch = trimmed.charAt(i);
                if (ch <= 0x20 || ch == 0x7F || ch == '/' || ch == '\\') {
                    throw new RpcException(
                            RpcErrorCode.INVALID_OPTIONAL_SELECTION,
                            "Optional group id contains illegal character: '" + rawKey + "'"
                    );
                }
            }
            if (val == null) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Selection value for group '" + trimmed + "' must be a boolean"
                );
            }
            validated.put(trimmed, val);
        }
        return validated;
    }

    private static void validateTimeout(int timeoutMs) {
        if (timeoutMs <= 0 || timeoutMs > MAX_TIMEOUT_MS) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'timeout_ms' must be between 1 and " + MAX_TIMEOUT_MS + ", got " + timeoutMs
            );
        }
    }

    private static String extractChangelog(ReleaseManifest manifest) {
        Optional<AnnouncementContent> annOpt = manifest.announcement();
        if (annOpt.isEmpty()) {
            return null;
        }
        AnnouncementContent ann = annOpt.get();
        Optional<String> body = ann.bodyFor("zh_cn");
        if (body.isPresent() && !body.get().isBlank()) {
            return body.get();
        }
        Optional<String> title = ann.titleFor("zh_cn");
        return title.filter(s -> !s.isBlank()).orElse(null);
    }

    private static RpcException mapSignatureChainException(SignatureChainException e) {
        return switch (e.getErrorCode()) {
            case SIGNATURE_VERIFICATION_FAILED -> new RpcException(RpcErrorCode.SIGNATURE_INVALID, e.getMessage(), e);
            case PACK_ID_MISMATCH -> new RpcException(RpcErrorCode.PACK_ID_MISMATCH, e.getMessage(), e);
            default -> new RpcException(RpcErrorCode.MANIFEST_INVALID, e.getMessage(), e);
        };
    }

    private static RpcException mapThrowableToRpcException(Throwable t) {
        if (t instanceof RpcException re) {
            return re;
        }
        if (t instanceof SignatureChainException sce) {
            return mapSignatureChainException(sce);
        }
        if (t instanceof DownloadException de) {
            JsonObject details = new JsonObject();
            details.addProperty("reason", de.reason().name());
            if (de.lastHttpStatus() > 0) {
                details.addProperty("http_status", de.lastHttpStatus());
            }
            RpcErrorCode code = switch (de.reason()) {
                case HOST_NOT_ALLOWED -> RpcErrorCode.INVALID_URL;
                case NETWORK_ERROR, HTTP_ERROR -> RpcErrorCode.NETWORK_ERROR;
                case IO_ERROR -> RpcErrorCode.IO_ERROR;
                case HASH_MISMATCH_POSSIBLE_STALE_CDN, SIZE_LIMIT_EXCEEDED, INSUFFICIENT_DISK_SPACE ->
                        RpcErrorCode.SYNC_FAILED;
            };
            return new RpcException(code, de.getMessage(), details, de);
        }
        if (t instanceof SecurityPolicyException spe) {
            return new RpcException(RpcErrorCode.SYNC_FAILED, spe.getMessage(), spe);
        }
        String message = t.getMessage() != null && !t.getMessage().isBlank()
                ? t.getMessage()
                : t.getClass().getSimpleName();
        return new RpcException(RpcErrorCode.SYNC_FAILED, message, t);
    }

    private static JsonObject buildErrorObject(RpcException ex) {
        JsonObject err = new JsonObject();
        err.addProperty("code", ex.errorCode().appCode());
        err.addProperty("message", ex.getMessage());
        err.addProperty("retryable", ex.errorCode().retryable());
        JsonObject details = ex.details();
        err.add("details", details == null ? JsonNull.INSTANCE : details);
        return err;
    }

    private static RpcException stageBusyException(String stageId) {
        JsonObject details = new JsonObject();
        details.addProperty("stage_id", stageId);
        return new RpcException(
                RpcErrorCode.STAGE_BUSY,
                "Stage '" + stageId + "' is currently syncing",
                details
        );
    }

    private static RpcException gameRunningBusyException(String stageId) {
        JsonObject details = new JsonObject();
        details.addProperty("stage_id", stageId);
        details.addProperty("reason", "GAME_RUNNING");
        return new RpcException(
                RpcErrorCode.STAGE_BUSY,
                "Stage '" + stageId + "' currently has a launching or running game",
                details
        );
    }

    private static JsonArray toJsonStringArray(List<String> values) {
        JsonArray arr = new JsonArray();
        if (values != null) {
            for (String v : values) {
                arr.add(v);
            }
        }
        return arr;
    }

    private static void addNullableString(JsonObject obj, String key, String value) {
        if (value == null) {
            obj.add(key, JsonNull.INSTANCE);
        } else {
            obj.addProperty(key, value);
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class SyncCancelledException extends RuntimeException {
    }

    private record PendingApplySpec(
            SourceRecord record,
            String expectedVersion,
            boolean allowOptionalPrompt,
            int timeoutMs
    ) {
    }

    private static final class ActiveSyncTask {
        final String taskId;
        final String stageId;
        final long createdOrder;
        final Instant queuedAt;
        final PendingApplySpec pendingApply;
        final Object stateLock = new Object();
        final AtomicLong sequence = new AtomicLong(0L);
        final AtomicBoolean engineClosed = new AtomicBoolean(false);
        final ProgressThrottler throttler;

        Thread workerThread;
        DownloadEngine downloadEngine;

        Instant startedAt;
        String status;
        String phase;
        boolean cancellable = true;
        int completed = 0;
        int total = 0;
        long bytesDone = 0L;
        Long bytesTotal = null;
        long speedBps = 0L;
        Long etaSeconds = null;
        String currentItem = null;

        ActiveSyncTask(
                String taskId,
                String stageId,
                long createdOrder,
                Instant queuedAt,
                Instant startedAt,
                String initialStatus,
                String initialPhase,
                PendingApplySpec pendingApply,
                BiConsumer<ActiveSyncTask, ProgressThrottler.ProgressPayload> emitter,
                ScheduledExecutorService scheduler,
                long throttleWindowMs
        ) {
            this.taskId = taskId;
            this.stageId = stageId;
            this.createdOrder = createdOrder;
            this.queuedAt = queuedAt;
            this.startedAt = startedAt;
            this.status = initialStatus;
            this.phase = initialPhase;
            this.pendingApply = pendingApply;
            this.throttler = new ProgressThrottler(
                    throttleWindowMs,
                    scheduler,
                    System::nanoTime,
                    payload -> emitter.accept(this, payload)
            );
        }

        void bindWorkerThread(Thread worker) {
            synchronized (stateLock) {
                this.workerThread = worker;
            }
        }

        boolean isCancelling() {
            synchronized (stateLock) {
                return STATUS_CANCELLING.equals(status);
            }
        }

        Instant startedAtSnapshot() {
            synchronized (stateLock) {
                return startedAt;
            }
        }

        ProgressThrottler.ProgressPayload snapshotPayload() {
            synchronized (stateLock) {
                return snapshotPayloadLocked();
            }
        }

        ProgressThrottler.ProgressPayload snapshotRunningPreparingPayloadOrNull() {
            synchronized (stateLock) {
                if (!STATUS_RUNNING.equals(status)) {
                    return null;
                }
                return snapshotPayloadLocked();
            }
        }

        ProgressThrottler.ProgressPayload snapshotPayloadLocked() {
            return new ProgressThrottler.ProgressPayload(
                    status,
                    phase,
                    cancellable,
                    completed,
                    total,
                    bytesDone,
                    bytesTotal,
                    speedBps,
                    etaSeconds,
                    currentItem
            );
        }

        JsonObject toActiveTaskJson(Integer queuePosition) {
            synchronized (stateLock) {
                JsonObject obj = new JsonObject();
                obj.addProperty("task_id", taskId);
                obj.addProperty("type", "sync");
                obj.addProperty("stage_id", stageId);
                obj.addProperty("status", status);
                obj.addProperty("phase", phase);
                obj.addProperty("cancellable", cancellable);
                if (queuePosition == null) {
                    obj.add("queue_position", JsonNull.INSTANCE);
                } else {
                    obj.addProperty("queue_position", queuePosition);
                }
                obj.addProperty("queued_at", queuedAt.toString());
                if (startedAt == null) {
                    obj.add("started_at", JsonNull.INSTANCE);
                } else {
                    obj.addProperty("started_at", startedAt.toString());
                }
                obj.addProperty("completed", completed);
                obj.addProperty("total", total);
                obj.addProperty("bytes_done", bytesDone);
                if (bytesTotal == null) {
                    obj.add("bytes_total", JsonNull.INSTANCE);
                } else {
                    obj.addProperty("bytes_total", bytesTotal);
                }
                return obj;
            }
        }
    }
}
