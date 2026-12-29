package dev.chiffon.launcher.sidecar;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.chiffon.launcher.adapter.AuthProviderAdapter;
import dev.chiffon.launcher.adapter.GameInstallAdapter;
import dev.chiffon.launcher.adapter.GameLaunchAdapter;
import dev.chiffon.launcher.adapter.HmclGameInstallAdapter;
import dev.chiffon.launcher.adapter.HmclGameLaunchAdapter;
import dev.chiffon.launcher.adapter.MsaAuthProviderAdapter;
import dev.chiffon.launcher.auth.AuthService;
import dev.chiffon.launcher.config.LauncherConfigStore;
import dev.chiffon.launcher.install.GameInstallService;
import dev.chiffon.launcher.launch.LaunchLogRedactor;
import dev.chiffon.launcher.launch.LaunchService;
import dev.chiffon.launcher.runtime.DefaultRuntimeCatalogProvider;
import dev.chiffon.launcher.runtime.JavaRuntimeInspector;
import dev.chiffon.launcher.runtime.RuntimeArchiveExtractor;
import dev.chiffon.launcher.runtime.RuntimeCatalogProvider;
import dev.chiffon.launcher.runtime.RuntimePlatform;
import dev.chiffon.launcher.runtime.RuntimeService;
import dev.chiffon.launcher.shared.SharedResourceCoordinator;
import dev.chiffon.launcher.source.SourceRecord;
import dev.chiffon.launcher.source.SourceService;
import dev.chiffon.launcher.source.SourceStore;
import dev.chiffon.launcher.stage.StageService;
import dev.chiffon.launcher.status.ServerStatusService;
import dev.chiffon.launcher.storage.DataDirectoryResolver;
import dev.chiffon.launcher.sync.ProgressThrottler;
import dev.chiffon.launcher.sync.SyncService;
import dev.chiffonupdater.core.ChiffonCore;
import dev.chiffonupdater.core.manifest.SignatureChainVerifier;
import dev.chiffonupdater.core.tx.TransactionCommitter;
import org.jackhuang.hmcl.util.CacheRepository;

import java.io.IOException;
import java.io.Writer;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * NDJSON JSON-RPC 2.0 dispatcher for the headless Java sidecar.
 *
 * <p>Implements {@code system.ping}, {@code system.info}, {@code system.getState}, {@code system.shutdown},
 * {@code source.inspect}, {@code source.trust}, {@code source.list}, {@code source.remove},
 * {@code sync.plan}, {@code sync.setOptionalSelections}, {@code sync.apply}, and {@code sync.cancel}.
 *
 * <p>All writes to the raw NDJSON output stream (RPC responses and asynchronous {@code event.*} notifications)
 * are serialized under a single {@link #outputLock} mutex and flushed atomically per line.
 */
public final class JsonRpcServer {
    private static final String JSONRPC_VERSION = "2.0";
    private static final int STATE_SCHEMA_VERSION = 1;
    private static final int STAGE_REFRESH_POOL_SIZE = 4;
    private static final int STATUS_QUERY_POOL_SIZE = 4;
    private static final int RUNTIME_INSPECT_POOL_SIZE = 2;
    private static final int AUTH_POOL_SIZE = 4;

    private final Gson gson = new GsonBuilder()
            .disableHtmlEscaping()
            .serializeNulls()
            .create();
    private final String sidecarVersion;
    private final Path dataDir;
    private final String dataDirMode;
    private final Path cacheDir;
    private final SourceService sourceService;
    private final StageService stageService;
    private final ServerStatusService serverStatusService;
    private final SyncService syncService;
    private final LauncherConfigStore configStore;
    private final SharedResourceCoordinator sharedResourceCoordinator;
    private final RuntimeService runtimeService;
    private final GameInstallService gameInstallService;
    private final LaunchService launchService;
    private final AuthService authService;
    private final ExecutorService stageRefreshExecutor;
    private final ExecutorService statusQueryExecutor;
    private final ExecutorService runtimeInspectExecutor;
    private final ExecutorService authExecutor;
    private volatile boolean shuttingDown;

    private final Object outputLock = new Object();
    private final Writer outputWriter;
    private final Consumer<String> notificationSink;

    public JsonRpcServer(String sidecarVersion, Path cacheDir) {
        this(
                sidecarVersion,
                cacheDir.toAbsolutePath().normalize(),
                DataDirectoryResolver.MODE_EXPLICIT,
                cacheDir.toAbsolutePath().normalize()
        );
    }

    public JsonRpcServer(String sidecarVersion, Path dataDir, String dataDirMode, Path cacheDir) {
        this(sidecarVersion, dataDir, dataDirMode, cacheDir, null, null, ProgressThrottler.DEFAULT_WINDOW_MS, null, null);
    }

    public JsonRpcServer(
            String sidecarVersion,
            Path dataDir,
            String dataDirMode,
            Path cacheDir,
            Writer outputWriter
    ) {
        this(
                sidecarVersion,
                dataDir,
                dataDirMode,
                cacheDir,
                outputWriter,
                null,
                ProgressThrottler.DEFAULT_WINDOW_MS,
                null,
                null,
                SyncService.DEFAULT_MAX_CONCURRENT_SYNCS,
                SyncService.DEFAULT_MAX_QUEUED_SYNCS
        );
    }

    public JsonRpcServer(
            String sidecarVersion,
            Path dataDir,
            String dataDirMode,
            Path cacheDir,
            Writer outputWriter,
            int maxConcurrentSyncs
    ) {
        this(
                sidecarVersion,
                dataDir,
                dataDirMode,
                cacheDir,
                outputWriter,
                null,
                ProgressThrottler.DEFAULT_WINDOW_MS,
                null,
                null,
                maxConcurrentSyncs,
                SyncService.DEFAULT_MAX_QUEUED_SYNCS
        );
    }

    public JsonRpcServer(
            String sidecarVersion,
            Path dataDir,
            String dataDirMode,
            Path cacheDir,
            SourceService sourceService
    ) {
        this.sidecarVersion = Objects.requireNonNull(sidecarVersion, "sidecarVersion");
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir").toAbsolutePath().normalize();
        this.dataDirMode = Objects.requireNonNull(dataDirMode, "dataDirMode");
        this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir").toAbsolutePath().normalize();
        this.sourceService = Objects.requireNonNull(sourceService, "sourceService");
        this.stageService = new StageService(sourceService.store());
        this.serverStatusService = new ServerStatusService(this.stageService);
        this.outputWriter = null;
        this.notificationSink = null;
        this.syncService = new SyncService(sourceService.store(), this::emitNotification);
        Clock clock = Clock.systemUTC();
        this.configStore = new LauncherConfigStore(this.dataDir);
        this.sharedResourceCoordinator = new SharedResourceCoordinator();
        this.runtimeService = new RuntimeService(
                this.dataDir,
                sourceService.store(),
                this.configStore,
                this.sharedResourceCoordinator,
                clock,
                this::emitNotification,
                ProgressThrottler.DEFAULT_WINDOW_MS
        );
        GameInstallAdapter installAdapter = new HmclGameInstallAdapter(
                this.dataDir.resolve("shared"),
                this.cacheDir,
                clock
        );
        this.gameInstallService = new GameInstallService(
                sourceService.store(),
                installAdapter,
                this.sharedResourceCoordinator,
                clock,
                this::emitNotification,
                ProgressThrottler.DEFAULT_WINDOW_MS
        );
        GameLaunchAdapter launchAdapter = new HmclGameLaunchAdapter(
                this.dataDir.resolve("shared"),
                this.sidecarVersion,
                clock
        );
        this.launchService = new LaunchService(
                this.dataDir,
                sourceService.store(),
                this.stageService,
                this.runtimeService,
                installAdapter,
                launchAdapter,
                this.syncService::isStageBusy,
                clock,
                this::emitNotification
        );
        this.syncService.setExternalStageBusyChecker(this.launchService::isStageActive);
        this.authService = new AuthService(new MsaAuthProviderAdapter());
        this.stageRefreshExecutor = createStageRefreshExecutor();
        this.statusQueryExecutor = createStatusQueryExecutor();
        this.runtimeInspectExecutor = createRuntimeInspectExecutor();
        this.authExecutor = createAuthExecutor();
    }

    public JsonRpcServer(
            String sidecarVersion,
            Path dataDir,
            String dataDirMode,
            Path cacheDir,
            Writer outputWriter,
            Consumer<String> notificationSink,
            long progressThrottleMs,
            Supplier<TransactionCommitter.OperationHook> commitOperationHookSupplier,
            Runnable preDownloadTestHook
    ) {
        this(
                sidecarVersion,
                dataDir,
                dataDirMode,
                cacheDir,
                outputWriter,
                notificationSink,
                progressThrottleMs,
                commitOperationHookSupplier,
                preDownloadTestHook,
                SyncService.DEFAULT_MAX_CONCURRENT_SYNCS,
                SyncService.DEFAULT_MAX_QUEUED_SYNCS
        );
    }

    public JsonRpcServer(
            String sidecarVersion,
            Path dataDir,
            String dataDirMode,
            Path cacheDir,
            Writer outputWriter,
            Consumer<String> notificationSink,
            long progressThrottleMs,
            Supplier<TransactionCommitter.OperationHook> commitOperationHookSupplier,
            Runnable preDownloadTestHook,
            int maxConcurrentSyncs,
            int maxQueuedSyncs
    ) {
        this(
                sidecarVersion,
                dataDir,
                dataDirMode,
                cacheDir,
                outputWriter,
                notificationSink,
                progressThrottleMs,
                commitOperationHookSupplier,
                preDownloadTestHook,
                maxConcurrentSyncs,
                maxQueuedSyncs,
                null,
                null,
                null,
                null,
                RuntimeService.DEFAULT_MAX_ARCHIVE_BYTES,
                null
        );
    }

    public JsonRpcServer(
            String sidecarVersion,
            Path dataDir,
            String dataDirMode,
            Path cacheDir,
            Writer outputWriter,
            Consumer<String> notificationSink,
            long progressThrottleMs,
            Supplier<TransactionCommitter.OperationHook> commitOperationHookSupplier,
            Runnable preDownloadTestHook,
            int maxConcurrentSyncs,
            int maxQueuedSyncs,
            RuntimePlatform runtimePlatform,
            JavaRuntimeInspector runtimeInspector,
            RuntimeCatalogProvider runtimeCatalogProvider,
            GameInstallAdapter gameInstallAdapter,
            long maxRuntimeArchiveBytes,
            Path hostJavaHomeOverride
    ) {
        this(
                sidecarVersion,
                dataDir,
                dataDirMode,
                cacheDir,
                outputWriter,
                notificationSink,
                progressThrottleMs,
                commitOperationHookSupplier,
                preDownloadTestHook,
                maxConcurrentSyncs,
                maxQueuedSyncs,
                runtimePlatform,
                runtimeInspector,
                runtimeCatalogProvider,
                gameInstallAdapter,
                null,
                maxRuntimeArchiveBytes,
                hostJavaHomeOverride
        );
    }

    public JsonRpcServer(
            String sidecarVersion,
            Path dataDir,
            String dataDirMode,
            Path cacheDir,
            Writer outputWriter,
            Consumer<String> notificationSink,
            long progressThrottleMs,
            Supplier<TransactionCommitter.OperationHook> commitOperationHookSupplier,
            Runnable preDownloadTestHook,
            int maxConcurrentSyncs,
            int maxQueuedSyncs,
            RuntimePlatform runtimePlatform,
            JavaRuntimeInspector runtimeInspector,
            RuntimeCatalogProvider runtimeCatalogProvider,
            GameInstallAdapter gameInstallAdapter,
            GameLaunchAdapter gameLaunchAdapter,
            long maxRuntimeArchiveBytes,
            Path hostJavaHomeOverride
    ) {
        this(
                sidecarVersion,
                dataDir,
                dataDirMode,
                cacheDir,
                outputWriter,
                notificationSink,
                progressThrottleMs,
                commitOperationHookSupplier,
                preDownloadTestHook,
                maxConcurrentSyncs,
                maxQueuedSyncs,
                runtimePlatform,
                runtimeInspector,
                runtimeCatalogProvider,
                gameInstallAdapter,
                gameLaunchAdapter,
                null,
                maxRuntimeArchiveBytes,
                hostJavaHomeOverride
        );
    }

    public JsonRpcServer(
            String sidecarVersion,
            Path dataDir,
            String dataDirMode,
            Path cacheDir,
            Writer outputWriter,
            Consumer<String> notificationSink,
            long progressThrottleMs,
            Supplier<TransactionCommitter.OperationHook> commitOperationHookSupplier,
            Runnable preDownloadTestHook,
            int maxConcurrentSyncs,
            int maxQueuedSyncs,
            RuntimePlatform runtimePlatform,
            JavaRuntimeInspector runtimeInspector,
            RuntimeCatalogProvider runtimeCatalogProvider,
            GameInstallAdapter gameInstallAdapter,
            GameLaunchAdapter gameLaunchAdapter,
            AuthProviderAdapter authProviderAdapter,
            long maxRuntimeArchiveBytes,
            Path hostJavaHomeOverride
    ) {
        this.sidecarVersion = Objects.requireNonNull(sidecarVersion, "sidecarVersion");
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir").toAbsolutePath().normalize();
        this.dataDirMode = Objects.requireNonNull(dataDirMode, "dataDirMode");
        this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir").toAbsolutePath().normalize();
        this.outputWriter = outputWriter;
        this.notificationSink = notificationSink;

        SourceStore store = new SourceStore(this.dataDir);
        SignatureChainVerifier verifier = new SignatureChainVerifier();
        Clock clock = Clock.systemUTC();

        this.stageService = new StageService(store, clock);
        this.serverStatusService = new ServerStatusService(this.stageService);
        this.syncService = new SyncService(
                store,
                verifier,
                clock,
                this::emitNotification,
                progressThrottleMs,
                commitOperationHookSupplier,
                preDownloadTestHook,
                maxConcurrentSyncs,
                maxQueuedSyncs,
                this.stageService::recordFallbackChangelog
        );
        this.configStore = new LauncherConfigStore(this.dataDir);
        this.sharedResourceCoordinator = new SharedResourceCoordinator();

        RuntimePlatform effectivePlatform = runtimePlatform != null ? runtimePlatform : RuntimePlatform.detectCurrent();
        JavaRuntimeInspector effectiveInspector = runtimeInspector != null
                ? runtimeInspector
                : new JavaRuntimeInspector(effectivePlatform);
        RuntimeCatalogProvider effectiveCatalog = runtimeCatalogProvider != null
                ? runtimeCatalogProvider
                : new DefaultRuntimeCatalogProvider();

        this.runtimeService = new RuntimeService(
                this.dataDir,
                store,
                this.configStore,
                this.sharedResourceCoordinator,
                effectivePlatform,
                effectiveInspector,
                effectiveCatalog,
                new RuntimeArchiveExtractor(),
                java.net.http.HttpClient.newBuilder()
                        .connectTimeout(java.time.Duration.ofSeconds(15))
                        .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
                        .build(),
                clock,
                this::emitNotification,
                progressThrottleMs,
                maxRuntimeArchiveBytes,
                hostJavaHomeOverride
        );

        GameInstallAdapter effectiveInstallAdapter = gameInstallAdapter != null
                ? gameInstallAdapter
                : new HmclGameInstallAdapter(this.dataDir.resolve("shared"), this.cacheDir, clock);

        this.gameInstallService = new GameInstallService(
                store,
                effectiveInstallAdapter,
                this.sharedResourceCoordinator,
                clock,
                this::emitNotification,
                progressThrottleMs
        );

        GameLaunchAdapter effectiveLaunchAdapter = gameLaunchAdapter != null
                ? gameLaunchAdapter
                : new HmclGameLaunchAdapter(this.dataDir.resolve("shared"), this.sidecarVersion, clock);

        this.launchService = new LaunchService(
                this.dataDir,
                store,
                this.stageService,
                this.runtimeService,
                effectiveInstallAdapter,
                effectiveLaunchAdapter,
                this.syncService::isStageBusy,
                clock,
                this::emitNotification
        );
        this.syncService.setExternalStageBusyChecker(this.launchService::isStageActive);

        AuthProviderAdapter effectiveAuthAdapter = authProviderAdapter != null
                ? authProviderAdapter
                : new MsaAuthProviderAdapter();
        this.authService = new AuthService(effectiveAuthAdapter);

        this.sourceService = new SourceService(
                store,
                verifier,
                clock,
                stageId -> this.syncService.isStageBusy(stageId) || this.launchService.isStageActive(stageId),
                this.syncService::clearStageError,
                stageId -> {
                    this.syncService.removeStageRuntimeState(stageId);
                    this.stageService.onStageRemoved(stageId);
                    this.serverStatusService.onStageRemoved(stageId);
                },
                stageId -> {
                    this.stageService.invalidateStageCache(stageId);
                    this.serverStatusService.onStageRemoved(stageId);
                },
                this.stageService::recordFallbackChangelog
        );
        this.stageRefreshExecutor = createStageRefreshExecutor();
        this.statusQueryExecutor = createStatusQueryExecutor();
        this.runtimeInspectExecutor = createRuntimeInspectExecutor();
        this.authExecutor = createAuthExecutor();
    }

    private static ExecutorService createStageRefreshExecutor() {
        AtomicInteger counter = new AtomicInteger(0);
        return Executors.newFixedThreadPool(STAGE_REFRESH_POOL_SIZE, r -> {
            Thread t = new Thread(r, "chiffon-stage-refresh-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    private static ExecutorService createStatusQueryExecutor() {
        AtomicInteger counter = new AtomicInteger(0);
        return Executors.newFixedThreadPool(STATUS_QUERY_POOL_SIZE, r -> {
            Thread t = new Thread(r, "chiffon-status-query-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    private static ExecutorService createRuntimeInspectExecutor() {
        AtomicInteger counter = new AtomicInteger(0);
        return Executors.newFixedThreadPool(RUNTIME_INSPECT_POOL_SIZE, r -> {
            Thread t = new Thread(r, "chiffon-runtime-inspect-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    private static ExecutorService createAuthExecutor() {
        AtomicInteger counter = new AtomicInteger(0);
        return Executors.newFixedThreadPool(AUTH_POOL_SIZE, r -> {
            Thread t = new Thread(r, "chiffon-auth-worker-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    public SyncService syncService() {
        return syncService;
    }

    public StageService stageService() {
        return stageService;
    }

    public ServerStatusService serverStatusService() {
        return serverStatusService;
    }

    public RuntimeService runtimeService() {
        return runtimeService;
    }

    public GameInstallService gameInstallService() {
        return gameInstallService;
    }

    public LaunchService launchService() {
        return launchService;
    }

    public AuthService authService() {
        return authService;
    }

    public SharedResourceCoordinator sharedResourceCoordinator() {
        return sharedResourceCoordinator;
    }

    public record DispatchOutcome(String responseJson, boolean shouldShutdown) {
    }

    /**
     * Atomically writes a single NDJSON line to the bound output stream and flushes under {@link #outputLock}.
     */
    public void writeRawLine(String jsonLine) {
        if (jsonLine == null) {
            return;
        }
        synchronized (outputLock) {
            if (outputWriter != null) {
                try {
                    outputWriter.write(jsonLine);
                    outputWriter.write('\n');
                    outputWriter.flush();
                } catch (IOException e) {
                    System.err.println("[chiffon-sidecar] Failed to write NDJSON line: " + e.getMessage());
                }
            }
        }
    }

    /**
     * Formats and atomically writes a JSON-RPC 2.0 notification ({@code event.*}) under {@link #outputLock}.
     */
    public void emitNotification(String method, JsonObject params) {
        Objects.requireNonNull(method, "method");
        JsonObject notification = new JsonObject();
        notification.addProperty("jsonrpc", JSONRPC_VERSION);
        notification.addProperty("method", method);
        notification.add("params", params == null ? new JsonObject() : params);
        String line = gson.toJson(notification);
        synchronized (outputLock) {
            if (outputWriter != null) {
                try {
                    outputWriter.write(line);
                    outputWriter.write('\n');
                    outputWriter.flush();
                } catch (IOException e) {
                    System.err.println("[chiffon-sidecar] Failed to write notification " + method + ": " + e.getMessage());
                }
            }
            if (notificationSink != null) {
                notificationSink.accept(line);
            }
        }
    }

    /**
     * Dispatches an incoming NDJSON line and atomically writes its response (if any) to the output stream.
     *
     * <p>{@code source.refreshStage} is dispatched asynchronously onto the dedicated daemon worker pool
     * so slow image downloads never block the {@code stdin} read loop (preserving millisecond latency for
     * {@code system.ping} and {@code sync.cancel}). Responses are written atomically under {@link #outputLock}.
     *
     * @return {@code true} if {@code system.shutdown} was requested
     */
    public boolean processLine(String line) {
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(line);
        } catch (JsonParseException e) {
            writeRawLine(errorJson(JsonNull.INSTANCE, RpcErrorCode.PARSE_ERROR, "Parse error: " + e.getMessage(), null));
            return false;
        }

        if (!parsed.isJsonObject()) {
            writeRawLine(errorJson(JsonNull.INSTANCE, RpcErrorCode.INVALID_REQUEST, "Request must be a JSON object", null));
            return false;
        }

        JsonObject request = parsed.getAsJsonObject();
        JsonElement id = request.has("id") ? request.get("id") : null;
        boolean isNotification = (id == null);

        JsonElement jsonrpcEl = request.get("jsonrpc");
        JsonElement methodEl = request.get("method");
        if (jsonrpcEl == null || !jsonrpcEl.isJsonPrimitive() || !JSONRPC_VERSION.equals(jsonrpcEl.getAsString())
                || methodEl == null || !methodEl.isJsonPrimitive() || methodEl.getAsString().isBlank()) {
            if (!isNotification) {
                writeRawLine(errorJson(id, RpcErrorCode.INVALID_REQUEST, "Invalid JSON-RPC 2.0 request envelope", null));
            }
            return false;
        }

        String method = methodEl.getAsString();
        if ("source.refreshStage".equals(method)) {
            dispatchAsyncMethod(
                    stageRefreshExecutor,
                    method,
                    id,
                    isNotification,
                    request.get("params"),
                    this::handleSourceRefreshStage
            );
            return false;
        }
        if ("status.queryServer".equals(method)) {
            dispatchAsyncMethod(
                    statusQueryExecutor,
                    method,
                    id,
                    isNotification,
                    request.get("params"),
                    this::handleStatusQueryServer
            );
            return false;
        }
        if ("runtime.detectJava".equals(method)) {
            dispatchAsyncMethod(
                    runtimeInspectExecutor,
                    method,
                    id,
                    isNotification,
                    request.get("params"),
                    this::handleRuntimeDetectJava
            );
            return false;
        }
        if ("runtime.setCustomJava".equals(method)) {
            dispatchAsyncMethod(
                    runtimeInspectExecutor,
                    method,
                    id,
                    isNotification,
                    request.get("params"),
                    this::handleRuntimeSetCustomJava
            );
            return false;
        }
        if ("auth.exchangeCode".equals(method)) {
            dispatchAsyncMethod(
                    authExecutor,
                    method,
                    id,
                    isNotification,
                    request.get("params"),
                    this::handleAuthExchangeCode
            );
            return false;
        }
        if ("auth.deviceCode.start".equals(method)) {
            dispatchAsyncMethod(
                    authExecutor,
                    method,
                    id,
                    isNotification,
                    request.get("params"),
                    this::handleAuthDeviceCodeStart
            );
            return false;
        }
        if ("auth.deviceCode.poll".equals(method)) {
            dispatchAsyncMethod(
                    authExecutor,
                    method,
                    id,
                    isNotification,
                    request.get("params"),
                    this::handleAuthDeviceCodePoll
            );
            return false;
        }
        if ("auth.refresh".equals(method)) {
            dispatchAsyncMethod(
                    authExecutor,
                    method,
                    id,
                    isNotification,
                    request.get("params"),
                    this::handleAuthRefresh
            );
            return false;
        }

        DispatchOutcome outcome = handleLine(line);
        if (outcome.responseJson() != null) {
            writeRawLine(outcome.responseJson());
        }
        return outcome.shouldShutdown();
    }

    private void dispatchAsyncMethod(
            ExecutorService executor,
            String method,
            JsonElement id,
            boolean isNotification,
            JsonElement rawParams,
            java.util.function.Function<JsonObject, JsonObject> handler
    ) {
        JsonObject params;
        try {
            params = extractParamsObject(rawParams);
        } catch (RpcException e) {
            if (!isNotification) {
                writeRawLine(errorJson(id, e.errorCode(), e.getMessage(), e.details()));
            }
            return;
        }
        if (shuttingDown) {
            if (!isNotification) {
                writeRawLine(errorJson(id, RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down", null));
            }
            return;
        }
        try {
            executor.execute(() -> {
                String responseJson;
                try {
                    JsonObject result = handler.apply(params);
                    responseJson = isNotification ? null : resultJson(id, result);
                } catch (RpcException e) {
                    responseJson = isNotification ? null : errorJson(
                            id,
                            e.errorCode(),
                            LaunchLogRedactor.redactText(e.getMessage()),
                            e.details()
                    );
                } catch (Throwable t) {
                    String sanitized = LaunchLogRedactor.redactThrowableMessage(t);
                    System.err.println("[chiffon-sidecar] Unhandled error in method " + method + ": " + t.getClass().getName() + ": " + sanitized);
                    responseJson = isNotification ? null : errorJson(
                            id,
                            RpcErrorCode.INTERNAL_ERROR,
                            "Internal error: " + sanitized,
                            null
                    );
                }
                if (responseJson != null) {
                    writeRawLine(responseJson);
                }
            });
        } catch (RejectedExecutionException e) {
            if (!isNotification) {
                writeRawLine(errorJson(id, RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down", null));
            }
        }
    }

    /**
     * Marks shutdown, stops accepting new async {@code source.refreshStage} / {@code status.queryServer} jobs,
     * immediately interrupts any in-flight SLP probes via {@link ExecutorService#shutdownNow()}, and requests
     * cancellation on all active sync tasks (respecting {@code COMMITTING}).
     */
    public void initiateShutdown() {
        shuttingDown = true;
        stageRefreshExecutor.shutdown();
        statusQueryExecutor.shutdownNow();
        runtimeInspectExecutor.shutdownNow();
        authExecutor.shutdownNow();
        syncService.initiateShutdown();
        runtimeService.initiateShutdown();
        gameInstallService.initiateShutdown();
        launchService.initiateShutdown();
        authService.initiateShutdown();
        sharedResourceCoordinator.cancelAll();
    }

    /**
     * Waits up to {@code timeoutMs} milliseconds for in-flight sync, runtime, install, and async stage
     * refresh tasks to finish rollback, commit, or cleanup.
     */
    public boolean awaitShutdown(long timeoutMs) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
        boolean syncDrained = syncService.awaitShutdown(timeoutMs);
        long remainingForShared = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
        boolean sharedDrained = sharedResourceCoordinator.shutdownAndAwait(remainingForShared);
        runtimeService.closeScheduler();
        gameInstallService.closeScheduler();
        long remainingMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
        boolean stageDrained;
        try {
            stageDrained = stageRefreshExecutor.awaitTermination(remainingMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stageDrained = stageRefreshExecutor.isTerminated();
        }
        if (!stageDrained) {
            stageRefreshExecutor.shutdownNow();
        }
        return syncDrained && sharedDrained && stageDrained;
    }

    public DispatchOutcome handleLine(String line) {
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(line);
        } catch (JsonParseException e) {
            return new DispatchOutcome(
                    errorJson(JsonNull.INSTANCE, RpcErrorCode.PARSE_ERROR, "Parse error: " + e.getMessage(), null),
                    false);
        }

        if (!parsed.isJsonObject()) {
            return new DispatchOutcome(
                    errorJson(JsonNull.INSTANCE, RpcErrorCode.INVALID_REQUEST, "Request must be a JSON object", null),
                    false);
        }

        JsonObject request = parsed.getAsJsonObject();
        JsonElement id = request.has("id") ? request.get("id") : null;
        boolean isNotification = (id == null);

        JsonElement jsonrpcEl = request.get("jsonrpc");
        JsonElement methodEl = request.get("method");
        if (jsonrpcEl == null || !jsonrpcEl.isJsonPrimitive() || !JSONRPC_VERSION.equals(jsonrpcEl.getAsString())
                || methodEl == null || !methodEl.isJsonPrimitive() || methodEl.getAsString().isBlank()) {
            if (isNotification) {
                return new DispatchOutcome(null, false);
            }
            return new DispatchOutcome(
                    errorJson(id, RpcErrorCode.INVALID_REQUEST, "Invalid JSON-RPC 2.0 request envelope", null),
                    false);
        }

        JsonObject params;
        try {
            params = extractParamsObject(request.get("params"));
        } catch (RpcException e) {
            return new DispatchOutcome(
                    isNotification ? null : errorJson(id, e.errorCode(), e.getMessage(), e.details()),
                    false);
        }

        String method = methodEl.getAsString();
        try {
            return switch (method) {
                case "system.ping" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handlePing()),
                        false);
                case "system.info" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleInfo()),
                        false);
                case "system.getState" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleGetState()),
                        false);
                case "system.shutdown" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleShutdown()),
                        true);
                case "source.inspect" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSourceInspect(params)),
                        false);
                case "source.trust" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSourceTrust(params)),
                        false);
                case "source.refreshStage" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSourceRefreshStage(params)),
                        false);
                case "source.list" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSourceList()),
                        false);
                case "source.remove" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSourceRemove(params)),
                        false);
                case "sync.plan" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSyncPlan(params)),
                        false);
                case "sync.setOptionalSelections" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSyncSetOptionalSelections(params)),
                        false);
                case "sync.apply" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSyncApply(params)),
                        false);
                case "sync.cancel" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSyncCancel(params)),
                        false);
                case "task.cancel" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleTaskCancel(params)),
                        false);
                case "runtime.detectJava" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleRuntimeDetectJava(params)),
                        false);
                case "runtime.setCustomJava" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleRuntimeSetCustomJava(params)),
                        false);
                case "runtime.ensureJava" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleRuntimeEnsureJava(params)),
                        false);
                case "install.ensure" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleInstallEnsure(params)),
                        false);
                case "status.queryServer" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleStatusQueryServer(params)),
                        false);
                case "launch.prepare" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleLaunchPrepare(params)),
                        false);
                case "launch.reportState" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleLaunchReportState(params)),
                        false);
                case "launch.syncRunning" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleLaunchSyncRunning(params)),
                        false);
                case "auth.exchangeCode" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleAuthExchangeCode(params)),
                        false);
                case "auth.deviceCode.start" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleAuthDeviceCodeStart(params)),
                        false);
                case "auth.deviceCode.poll" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleAuthDeviceCodePoll(params)),
                        false);
                case "auth.refresh" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleAuthRefresh(params)),
                        false);
                default -> new DispatchOutcome(
                        isNotification ? null : errorJson(id, RpcErrorCode.METHOD_NOT_FOUND, "Method not found: " + method, null),
                        false);
            };
        } catch (RpcException e) {
            return new DispatchOutcome(
                    isNotification ? null : errorJson(id, e.errorCode(), LaunchLogRedactor.redactText(e.getMessage()), e.details()),
                    false);
        } catch (Throwable t) {
            String sanitized = LaunchLogRedactor.redactThrowableMessage(t);
            System.err.println("[chiffon-sidecar] Unhandled error in method " + method + ": " + t.getClass().getName() + ": " + sanitized);
            return new DispatchOutcome(
                    isNotification ? null : errorJson(id, RpcErrorCode.INTERNAL_ERROR, "Internal error: " + sanitized, null),
                    false);
        }
    }

    private JsonObject handlePing() {
        JsonObject result = new JsonObject();
        result.addProperty("pong", true);
        result.addProperty("timestamp", Instant.now().toString());
        return result;
    }

    private JsonObject handleInfo() {
        JsonObject result = new JsonObject();
        result.addProperty("name", "chiffon-sidecar");
        result.addProperty("version", sidecarVersion);
        result.addProperty("protocol", "jsonrpc-2.0");
        result.addProperty("java_version", System.getProperty("java.version"));
        result.addProperty("java_vendor", System.getProperty("java.vendor"));
        result.addProperty("os_name", System.getProperty("os.name"));
        result.addProperty("os_arch", System.getProperty("os.arch"));
        result.addProperty("hmcl_headless", Boolean.getBoolean("hmcl.headless"));
        result.addProperty("data_dir", dataDir.toString());
        result.addProperty("data_dir_mode", dataDirMode);
        result.addProperty("cache_dir", cacheDir.toString());
        result.addProperty("cache_repository_initialized", CacheRepository.getInstance() != null);
        result.addProperty("javafx_base_present", isClassPresent("javafx.beans.property.SimpleObjectProperty"));
        result.addProperty("javafx_graphics_present", isClassPresent("javafx.application.Platform"));
        result.addProperty("chiffon_core_present", isClassPresent("dev.chiffonupdater.core.ChiffonCore"));
        result.addProperty("chiffon_core_version", ChiffonCore.VERSION);
        result.addProperty("chiffon_core_mod_id", ChiffonCore.MOD_ID);
        result.addProperty("chiffon_core_display_name", ChiffonCore.DISPLAY_NAME);
        result.addProperty("max_concurrent_syncs", syncService.maxConcurrentSyncs());
        result.addProperty("max_queued_syncs", syncService.maxQueuedSyncs());
        result.addProperty("per_task_download_concurrency", syncService.perTaskDownloadConcurrency());
        return result;
    }

    private JsonObject handleGetState() {
        List<SourceRecord> stages = sourceService.listStages();
        JsonObject result = new JsonObject();
        result.addProperty("schema_version", STATE_SCHEMA_VERSION);
        result.addProperty("data_dir", dataDir.toString());
        result.addProperty("data_dir_mode", dataDirMode);
        result.add("stages", toStagesJsonArray(stages));
        JsonArray activeTasks = new JsonArray();
        for (JsonElement el : syncService.snapshotActiveTasks()) {
            activeTasks.add(el);
        }
        for (JsonElement el : runtimeService.snapshotActiveTasks()) {
            activeTasks.add(el);
        }
        for (JsonElement el : gameInstallService.snapshotActiveTasks()) {
            activeTasks.add(el);
        }
        result.add("active_tasks", activeTasks);
        result.add("running_games", launchService.snapshotRunningGames());
        return result;
    }

    private JsonObject handleShutdown() {
        initiateShutdown();
        JsonObject result = new JsonObject();
        result.addProperty("shutting_down", true);
        return result;
    }

    private JsonObject handleSourceInspect(JsonObject params) {
        String releaseUrl = requireStringParam(params, "release_url");
        String publicKey = requireStringParam(params, "public_key");
        String stageUrl = optionalStringParam(params, "stage_url");
        int timeoutMs = optionalIntParam(params, "timeout_ms", SourceService.DEFAULT_TIMEOUT_MS);

        return sourceService.inspect(new SourceService.InspectRequest(
                releaseUrl,
                publicKey,
                stageUrl,
                timeoutMs
        ));
    }

    private JsonObject handleSourceTrust(JsonObject params) {
        String releaseUrl = requireStringParam(params, "release_url");
        String publicKey = requireStringParam(params, "public_key");
        String expectedFp = requireStringParam(params, "expected_public_key_fingerprint");
        boolean stageUrlProvided = params.has("stage_url");
        String stageUrl = optionalStringParam(params, "stage_url");
        String stageId = optionalStringParam(params, "stage_id");
        String displayName = optionalStringParam(params, "display_name");
        boolean allowKeyRotation = optionalBooleanParam(params, "allow_key_rotation", false);
        int timeoutMs = optionalIntParam(params, "timeout_ms", SourceService.DEFAULT_TIMEOUT_MS);

        JsonObject trustResult = sourceService.trust(new SourceService.TrustRequest(
                releaseUrl,
                publicKey,
                expectedFp,
                stageUrlProvided,
                stageUrl,
                stageId,
                displayName,
                allowKeyRotation,
                timeoutMs
        ));
        if (trustResult.has("stage") && trustResult.get("stage").isJsonObject()) {
            JsonObject stageObj = trustResult.getAsJsonObject("stage");
            String trustedStageId = stageObj.get("stage_id").getAsString();
            String trustedFp = stageObj.get("public_key_fingerprint").getAsString();
            StageService.StageSummary summary = stageService.readStageSummary(trustedStageId, trustedFp);
            if (summary.stageRevision() != null) {
                stageObj.addProperty("stage_revision", summary.stageRevision());
            }
            if (summary.stageThemeColor() != null) {
                stageObj.addProperty("stage_theme_color", summary.stageThemeColor());
            }
        }
        return trustResult;
    }

    private JsonObject handleSourceRefreshStage(JsonObject params) {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
        String stageId = requireStringParam(params, "stage_id");
        String policy = optionalStringParam(params, "policy");
        int timeoutMs = optionalIntParam(params, "timeout_ms", StageService.DEFAULT_TIMEOUT_MS);
        return stageService.refreshStage(new StageService.RefreshRequest(stageId, policy, timeoutMs));
    }

    private JsonObject handleSourceList() {
        List<SourceRecord> stages = sourceService.listStages();
        JsonObject result = new JsonObject();
        result.add("stages", toStagesJsonArray(stages));
        return result;
    }

    private JsonObject handleSourceRemove(JsonObject params) {
        String stageId = requireStringParam(params, "stage_id");
        boolean deleteInstanceFiles = optionalBooleanParam(params, "delete_instance_files", false);
        boolean deleteStageCache = optionalBooleanParam(params, "delete_stage_cache", true);

        return sourceService.remove(new SourceService.RemoveRequest(
                stageId,
                deleteInstanceFiles,
                deleteStageCache
        ));
    }

    private JsonObject handleSyncPlan(JsonObject params) {
        String stageId = requireStringParam(params, "stage_id");
        int timeoutMs = optionalIntParam(params, "timeout_ms", SyncService.DEFAULT_TIMEOUT_MS);
        return syncService.plan(new SyncService.PlanRequest(stageId, timeoutMs));
    }

    private JsonObject handleSyncSetOptionalSelections(JsonObject params) {
        String stageId = requireStringParam(params, "stage_id");
        Map<String, Boolean> selections = requireBooleanMapParam(params, "selections");
        boolean replaceAll = optionalBooleanParam(params, "replace_all", false);
        return syncService.setOptionalSelections(new SyncService.SetOptionalSelectionsRequest(
                stageId,
                selections,
                replaceAll
        ));
    }

    private JsonObject handleSyncApply(JsonObject params) {
        String stageId = requireStringParam(params, "stage_id");
        String expectedVersion = optionalStringParam(params, "expected_version");
        boolean allowOptionalPrompt = optionalBooleanParam(params, "allow_optional_prompt", false);
        int timeoutMs = optionalIntParam(params, "timeout_ms", SyncService.DEFAULT_TIMEOUT_MS);
        return syncService.apply(new SyncService.ApplyRequest(
                stageId,
                expectedVersion,
                allowOptionalPrompt,
                timeoutMs
        ));
    }

    private JsonObject handleSyncCancel(JsonObject params) {
        String taskId = requireStringParam(params, "task_id");
        return syncService.cancel(taskId);
    }

    private JsonObject handleTaskCancel(JsonObject params) {
        String rawTaskId = requireStringParam(params, "task_id");
        String taskId = rawTaskId.trim();
        if (taskId.isEmpty()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required string parameter 'task_id'");
        }
        if (syncService.ownsTask(taskId)) {
            return syncService.cancel(taskId);
        }
        if (runtimeService.ownsTask(taskId)) {
            return runtimeService.cancel(taskId);
        }
        if (gameInstallService.ownsTask(taskId)) {
            return gameInstallService.cancel(taskId);
        }
        JsonObject details = new JsonObject();
        details.addProperty("task_id", taskId);
        throw new RpcException(RpcErrorCode.TASK_NOT_FOUND, "Task not found: '" + taskId + "'", details);
    }

    private JsonObject handleRuntimeDetectJava(JsonObject params) {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
        Integer major = optionalNullableIntParam(params, "major");
        String mcVersion = optionalStringParam(params, "mc_version");
        String stageId = optionalStringParam(params, "stage_id");
        return runtimeService.detectJava(new RuntimeService.DetectRequest(major, mcVersion, stageId));
    }

    private JsonObject handleRuntimeSetCustomJava(JsonObject params) {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
        int major = requireIntParam(params, "major");
        if (!params.has("path")) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required parameter 'path' (string or null)");
        }
        String path = optionalStringParam(params, "path");
        return runtimeService.setCustomJava(new RuntimeService.SetCustomRequest(major, path));
    }

    private JsonObject handleRuntimeEnsureJava(JsonObject params) {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
        Integer major = optionalNullableIntParam(params, "major");
        String mcVersion = optionalStringParam(params, "mc_version");
        String stageId = optionalStringParam(params, "stage_id");
        boolean force = optionalBooleanParam(params, "force", false);
        return runtimeService.ensureJava(new RuntimeService.EnsureRequest(major, mcVersion, stageId, force));
    }

    private JsonObject handleInstallEnsure(JsonObject params) {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
        String stageId = optionalStringParam(params, "stage_id");
        String mcVersion = optionalStringParam(params, "mc_version");
        String loader = optionalStringParam(params, "loader");
        String loaderVersion = optionalStringParam(params, "loader_version");
        boolean force = optionalBooleanParam(params, "force", false);
        return gameInstallService.ensure(new GameInstallService.EnsureRequest(
                stageId,
                mcVersion,
                loader,
                loaderVersion,
                force
        ));
    }

    private JsonObject handleStatusQueryServer(JsonObject params) {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
        String stageId = requireStringParam(params, "stage_id");
        boolean force = optionalBooleanParam(params, "force", false);
        int timeoutMs = optionalIntParam(params, "timeout_ms", ServerStatusService.DEFAULT_TIMEOUT_MS);
        return serverStatusService.queryServer(new ServerStatusService.QueryRequest(stageId, force, timeoutMs));
    }

    private JsonObject handleLaunchPrepare(JsonObject params) {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
        String stageId = requireStringParam(params, "stage_id");
        JsonObject authObj = requireObjectParam(params, "auth");
        LaunchService.AuthInput auth = new LaunchService.AuthInput(
                optionalStringParam(authObj, "mode"),
                optionalStringParam(authObj, "username"),
                optionalStringParam(authObj, "uuid"),
                optionalStringParam(authObj, "access_token")
        );
        String quickPlayAddress = optionalStringParam(params, "quick_play_address");
        boolean joinServer = optionalBooleanParam(params, "join_server", quickPlayAddress != null && !quickPlayAddress.isBlank());
        Integer minMemoryMb = optionalNullableIntParam(params, "min_memory_mb");
        Integer maxMemoryMb = optionalNullableIntParam(params, "max_memory_mb");
        Integer width = optionalNullableIntParam(params, "width");
        Integer height = optionalNullableIntParam(params, "height");
        boolean fullscreen = optionalBooleanParam(params, "fullscreen", false);
        List<String> extraJvmArgs = optionalStringListParam(params, "extra_jvm_args");
        List<String> extraGameArgs = optionalStringListParam(params, "extra_game_args");

        return launchService.prepare(new LaunchService.PrepareRequest(
                stageId,
                auth,
                joinServer,
                quickPlayAddress,
                minMemoryMb,
                maxMemoryMb,
                width,
                height,
                fullscreen,
                extraJvmArgs,
                extraGameArgs
        ));
    }

    private JsonObject handleLaunchReportState(JsonObject params) {
        String stageId = requireStringParam(params, "stage_id");
        String state = requireStringParam(params, "state");
        String versionId = optionalStringParam(params, "version_id");
        Long pid = optionalNullableLongParam(params, "pid");
        Integer exitCode = optionalNullableIntParam(params, "exit_code");
        boolean crashed = optionalBooleanParam(params, "crashed", false);
        String startedAt = optionalStringParam(params, "started_at");
        String logFile = optionalStringParam(params, "log_file");

        return launchService.reportState(new LaunchService.ReportStateRequest(
                stageId,
                versionId,
                state,
                pid,
                exitCode,
                crashed,
                startedAt,
                logFile
        ));
    }

    private JsonObject handleLaunchSyncRunning(JsonObject params) {
        JsonElement gamesEl = params.get("games");
        if (gamesEl == null || gamesEl.isJsonNull() || !gamesEl.isJsonArray()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required array parameter 'games'");
        }
        JsonArray gamesArr = gamesEl.getAsJsonArray();
        List<LaunchService.SyncRunningEntryInput> entries = new ArrayList<>(gamesArr.size());
        for (int i = 0; i < gamesArr.size(); i++) {
            JsonElement item = gamesArr.get(i);
            if (item == null || !item.isJsonObject()) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Element games[" + i + "] must be an object");
            }
            JsonObject obj = item.getAsJsonObject();
            entries.add(new LaunchService.SyncRunningEntryInput(
                    requireStringParam(obj, "stage_id"),
                    optionalStringParam(obj, "version_id"),
                    optionalNullableLongParam(obj, "pid"),
                    optionalStringParam(obj, "state"),
                    optionalStringParam(obj, "started_at"),
                    optionalStringParam(obj, "log_file")
            ));
        }
        return launchService.syncRunning(entries);
    }

    private JsonObject handleAuthExchangeCode(JsonObject params) {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
        String clientId = requireStringParam(params, "client_id");
        String code = requireStringParam(params, "code");
        String redirectUri = requireStringParam(params, "redirect_uri");
        String codeVerifier = requireStringParam(params, "code_verifier");
        int timeoutMs = optionalIntParam(params, "timeout_ms", AuthService.DEFAULT_TIMEOUT_MS);
        return authService.exchangeCode(new AuthService.ExchangeCodeRequest(
                clientId,
                code,
                redirectUri,
                codeVerifier,
                timeoutMs
        ));
    }

    private JsonObject handleAuthDeviceCodeStart(JsonObject params) {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
        String clientId = requireStringParam(params, "client_id");
        int timeoutMs = optionalIntParam(params, "timeout_ms", AuthService.DEFAULT_TIMEOUT_MS);
        return authService.deviceCodeStart(new AuthService.DeviceCodeStartRequest(clientId, timeoutMs));
    }

    private JsonObject handleAuthDeviceCodePoll(JsonObject params) {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
        String clientId = requireStringParam(params, "client_id");
        String deviceCode = requireStringParam(params, "device_code");
        int timeoutMs = optionalIntParam(params, "timeout_ms", AuthService.DEFAULT_TIMEOUT_MS);
        return authService.deviceCodePoll(new AuthService.DeviceCodePollRequest(clientId, deviceCode, timeoutMs));
    }

    private JsonObject handleAuthRefresh(JsonObject params) {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
        String clientId = requireStringParam(params, "client_id");
        String refreshToken = requireStringParam(params, "refresh_token");
        int timeoutMs = optionalIntParam(params, "timeout_ms", AuthService.DEFAULT_TIMEOUT_MS);
        return authService.refresh(new AuthService.RefreshRequest(clientId, refreshToken, timeoutMs));
    }

    private JsonArray toStagesJsonArray(List<SourceRecord> stages) {
        JsonArray arr = new JsonArray();
        for (SourceRecord stage : stages) {
            SyncService.StageRuntimeState runtime = syncService.getStageRuntimeState(stage.stageId());
            String effectiveState = launchService.getStageGameState(stage.stageId()).orElse(runtime.state());
            StageService.StageSummary summary = stageService.readStageSummary(stage.stageId(), stage.publicKeyFingerprint());
            arr.add(stage.toJsonObject(
                    effectiveState,
                    runtime.lastErrorCopy(),
                    summary.stageRevision(),
                    summary.stageThemeColor()
            ));
        }
        return arr;
    }

    private static JsonObject extractParamsObject(JsonElement paramsEl) {
        if (paramsEl == null || paramsEl.isJsonNull()) {
            return new JsonObject();
        }
        if (!paramsEl.isJsonObject()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "JSON-RPC 'params' must be an object");
        }
        return paramsEl.getAsJsonObject();
    }

    private static String requireStringParam(JsonObject params, String key) {
        JsonElement el = params.get(key);
        if (el == null || el.isJsonNull()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required string parameter '" + key + "'");
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a string");
        }
        return el.getAsString();
    }

    private static String optionalStringParam(JsonObject params, String key) {
        JsonElement el = params.get(key);
        if (el == null || el.isJsonNull()) {
            return null;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a string or null");
        }
        return el.getAsString();
    }

    private static boolean optionalBooleanParam(JsonObject params, String key, boolean defaultValue) {
        JsonElement el = params.get(key);
        if (el == null || el.isJsonNull()) {
            return defaultValue;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a boolean");
        }
        return el.getAsBoolean();
    }

    private static int optionalIntParam(JsonObject params, String key, int defaultValue) {
        Integer value = optionalNullableIntParam(params, key);
        return value == null ? defaultValue : value;
    }

    private static int requireIntParam(JsonObject params, String key) {
        Integer value = optionalNullableIntParam(params, key);
        if (value == null) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required integer parameter '" + key + "'");
        }
        return value;
    }

    private static JsonObject requireObjectParam(JsonObject params, String key) {
        JsonElement el = params.get(key);
        if (el == null || el.isJsonNull()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required object parameter '" + key + "'");
        }
        if (!el.isJsonObject()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a JSON object");
        }
        return el.getAsJsonObject();
    }

    private static List<String> optionalStringListParam(JsonObject params, String key) {
        JsonElement el = params.get(key);
        if (el == null || el.isJsonNull()) {
            return List.of();
        }
        if (!el.isJsonArray()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a JSON array of strings");
        }
        JsonArray arr = el.getAsJsonArray();
        List<String> out = new ArrayList<>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            JsonElement item = arr.get(i);
            if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "[" + i + "]' must be a string");
            }
            out.add(item.getAsString());
        }
        return out;
    }

    private static Long optionalNullableLongParam(JsonObject params, String key) {
        JsonElement el = params.get(key);
        if (el == null || el.isJsonNull()) {
            return null;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an integer");
        }
        JsonPrimitive prim = el.getAsJsonPrimitive();
        try {
            double asDouble = prim.getAsDouble();
            long asLong = prim.getAsLong();
            if (Double.isNaN(asDouble) || Double.isInfinite(asDouble) || asDouble != (double) asLong) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an integer");
            }
            return asLong;
        } catch (NumberFormatException e) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an integer", e);
        }
    }

    private static Integer optionalNullableIntParam(JsonObject params, String key) {
        JsonElement el = params.get(key);
        if (el == null || el.isJsonNull()) {
            return null;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an integer");
        }
        JsonPrimitive prim = el.getAsJsonPrimitive();
        try {
            double asDouble = prim.getAsDouble();
            int asInt = prim.getAsInt();
            if (Double.isNaN(asDouble) || Double.isInfinite(asDouble) || asDouble != asInt) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an integer");
            }
            return asInt;
        } catch (NumberFormatException e) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an integer", e);
        }
    }

    private static Map<String, Boolean> requireBooleanMapParam(JsonObject params, String key) {
        JsonElement el = params.get(key);
        if (el == null || el.isJsonNull()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required object parameter '" + key + "'");
        }
        if (!el.isJsonObject()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a JSON object mapping group IDs to booleans");
        }
        JsonObject obj = el.getAsJsonObject();
        Map<String, Boolean> result = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
            JsonElement val = entry.getValue();
            if (val == null || !val.isJsonPrimitive() || !val.getAsJsonPrimitive().isBoolean()) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Parameter '" + key + "." + entry.getKey() + "' must be a boolean"
                );
            }
            result.put(entry.getKey(), val.getAsBoolean());
        }
        return result;
    }

    private String resultJson(JsonElement id, JsonObject result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", JSONRPC_VERSION);
        response.add("id", id);
        response.add("result", result);
        return gson.toJson(response);
    }

    private String errorJson(JsonElement id, RpcErrorCode errorCode, String message, JsonObject details) {
        JsonObject data = new JsonObject();
        data.addProperty("code", errorCode.appCode());
        data.addProperty("retryable", errorCode.retryable());
        if (details != null) {
            data.add("details", details);
        }

        JsonObject error = new JsonObject();
        error.addProperty("code", errorCode.rpcCode());
        error.addProperty("message", message);
        error.add("data", data);

        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", JSONRPC_VERSION);
        response.add("id", id == null ? JsonNull.INSTANCE : id);
        response.add("error", error);
        return gson.toJson(response);
    }

    private static boolean isClassPresent(String className) {
        try {
            Class.forName(className, false, JsonRpcServer.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
