package dev.chiffon.launcher.runtime;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.chiffon.launcher.config.LauncherConfigStore;
import dev.chiffon.launcher.shared.SharedResourceCoordinator;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffon.launcher.source.SourceRecord;
import dev.chiffon.launcher.source.SourceStore;
import dev.chiffon.launcher.source.SourceValidators;
import dev.chiffon.launcher.sync.ProgressThrottler;
import dev.chiffonupdater.core.crypto.HashUtil;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Managed Java runtime detection, manual override persistence, and on-demand download/install service.
 *
 * <p>Lookup precedence:
 * <ol>
 *   <li>{@code config.json} manual override ({@code CUSTOM})</li>
 *   <li>{@code <data_dir>/shared/runtimes/java-<major>-<os>-<arch>/} with valid {@code .chiffon-runtime.json} ({@code MANAGED})</li>
 *   <li>Current sidecar JVM ({@code BUNDLED_OR_HOST}, strictly for {@code major == 21})</li>
 * </ol>
 */
public final class RuntimeService {
    public static final String MARKER_FILE_NAME = ".chiffon-runtime.json";
    public static final int MARKER_SCHEMA_VERSION = 1;
    public static final long DEFAULT_MAX_ARCHIVE_BYTES = 512L * 1024L * 1024L;
    public static final String SOURCE_CUSTOM = "CUSTOM";
    public static final String SOURCE_MANAGED = "MANAGED";
    public static final String SOURCE_BUNDLED_OR_HOST = "BUNDLED_OR_HOST";

    private static final String USER_AGENT = "ChiffonLauncher-Sidecar/0.1.0 (Java 21)";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);
    private static final int DOWNLOAD_BUFFER_SIZE = 32 * 1024;
    private static final Gson PRETTY_GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .serializeNulls()
            .setPrettyPrinting()
            .create();

    public record DetectRequest(Integer major, String mcVersion, String stageId) {
    }

    public record SetCustomRequest(int major, String path) {
    }

    public record EnsureRequest(Integer major, String mcVersion, String stageId, boolean force) {
    }

    private final Path dataDir;
    private final SourceStore sourceStore;
    private final LauncherConfigStore configStore;
    private final SharedResourceCoordinator coordinator;
    private final RuntimePlatform platform;
    private final JavaRuntimeInspector inspector;
    private final RuntimeCatalogProvider catalogProvider;
    private final RuntimeArchiveExtractor extractor;
    private final HttpClient httpClient;
    private final Clock clock;
    private final BiConsumer<String, JsonObject> notificationEmitter;
    private final long progressThrottleMs;
    private final long maxArchiveBytes;
    private final Path hostJavaHomeOverride;

    private final ScheduledExecutorService throttlerScheduler;
    private final Object tasksLock = new Object();
    private final Map<String, ActiveRuntimeTask> activeTasks = new LinkedHashMap<>();
    private final AtomicLong taskOrderCounter = new AtomicLong(0L);
    private volatile boolean shuttingDown;

    public RuntimeService(
            Path dataDir,
            SourceStore sourceStore,
            LauncherConfigStore configStore,
            SharedResourceCoordinator coordinator,
            Clock clock,
            BiConsumer<String, JsonObject> notificationEmitter,
            long progressThrottleMs
    ) {
        this(
                dataDir,
                sourceStore,
                configStore,
                coordinator,
                RuntimePlatform.detectCurrent(),
                new JavaRuntimeInspector(),
                new DefaultRuntimeCatalogProvider(),
                new RuntimeArchiveExtractor(),
                HttpClient.newBuilder()
                        .connectTimeout(CONNECT_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build(),
                clock,
                notificationEmitter,
                progressThrottleMs,
                DEFAULT_MAX_ARCHIVE_BYTES,
                null
        );
    }

    public RuntimeService(
            Path dataDir,
            SourceStore sourceStore,
            LauncherConfigStore configStore,
            SharedResourceCoordinator coordinator,
            RuntimePlatform platform,
            JavaRuntimeInspector inspector,
            RuntimeCatalogProvider catalogProvider,
            RuntimeArchiveExtractor extractor,
            HttpClient httpClient,
            Clock clock,
            BiConsumer<String, JsonObject> notificationEmitter,
            long progressThrottleMs,
            long maxArchiveBytes,
            Path hostJavaHomeOverride
    ) {
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir").toAbsolutePath().normalize();
        this.sourceStore = Objects.requireNonNull(sourceStore, "sourceStore");
        this.configStore = Objects.requireNonNull(configStore, "configStore");
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.platform = Objects.requireNonNull(platform, "platform");
        this.inspector = Objects.requireNonNull(inspector, "inspector");
        this.catalogProvider = Objects.requireNonNull(catalogProvider, "catalogProvider");
        this.extractor = Objects.requireNonNull(extractor, "extractor");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.notificationEmitter = notificationEmitter != null ? notificationEmitter : (m, p) -> {};
        this.progressThrottleMs = progressThrottleMs > 0L ? progressThrottleMs : ProgressThrottler.DEFAULT_WINDOW_MS;
        this.maxArchiveBytes = maxArchiveBytes > 0L ? maxArchiveBytes : DEFAULT_MAX_ARCHIVE_BYTES;
        this.hostJavaHomeOverride = hostJavaHomeOverride;
        this.throttlerScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "chiffon-runtime-progress-throttler");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Detects and returns the highest-precedence ready Java runtime for {@code major}
     * ({@code CUSTOM} &rarr; {@code MANAGED} &rarr; {@code BUNDLED_OR_HOST} for Java 21).
     */
    public Optional<JavaRuntimeInspector.JavaRuntimeInfo> detectSelectedJava(int major) {
        ensureNotShuttingDown();
        int validatedMajor = RuntimePlatform.validateSupportedMajor(major);
        LauncherConfigStore.LauncherConfig config = configStore.load();
        DetectionOutcome outcome = detectForMajor(validatedMajor, config);
        return Optional.ofNullable(outcome.selected());
    }

    /**
     * Implements {@code runtime.detectJava}.
     */
    public JsonObject detectJava(DetectRequest request) {
        Objects.requireNonNull(request, "request");
        ensureNotShuttingDown();

        LauncherConfigStore.LauncherConfig config = configStore.load();
        JsonObject overridesJson = new JsonObject();
        for (Map.Entry<String, String> e : config.javaOverrides().entrySet()) {
            overridesJson.addProperty(e.getKey(), e.getValue());
        }

        JsonArray managedArr = new JsonArray();
        for (int supportedMajor : List.of(RuntimePlatform.JAVA_21, RuntimePlatform.JAVA_25)) {
            Optional<JavaRuntimeInspector.JavaRuntimeInfo> managed = tryDetectManaged(supportedMajor);
            managed.ifPresent(info -> managedArr.add(info.toJsonObject()));
        }

        boolean specificRequested = request.major() != null
                || (request.mcVersion() != null && !request.mcVersion().isBlank())
                || (request.stageId() != null && !request.stageId().isBlank());

        JsonObject result = new JsonObject();
        result.addProperty("os", platform.os());
        result.addProperty("arch", platform.arch());

        if (specificRequested) {
            TargetSpec target = resolveTargetSpec(request.major(), request.mcVersion(), request.stageId());
            DetectionOutcome outcome = detectForMajor(target.major(), config);
            result.addProperty("target_major", target.major());
            addNullableString(result, "mc_version", target.mcVersion());
            result.addProperty("found", outcome.selected() != null);
            result.add("selected", outcome.selected() == null ? JsonNull.INSTANCE : outcome.selected().toJsonObject());
            addNullableString(result, "custom_override_path", outcome.customOverridePath());
            addNullableString(result, "custom_override_error", outcome.customOverrideError());
            JsonArray candidatesArr = new JsonArray();
            for (JavaRuntimeInspector.JavaRuntimeInfo info : outcome.candidates()) {
                candidatesArr.add(info.toJsonObject());
            }
            result.add("candidates", candidatesArr);
        } else {
            result.add("target_major", JsonNull.INSTANCE);
            result.add("mc_version", JsonNull.INSTANCE);
            JsonObject byMajor = new JsonObject();
            boolean anyFound = false;
            for (int supportedMajor : List.of(RuntimePlatform.JAVA_21, RuntimePlatform.JAVA_25)) {
                DetectionOutcome outcome = detectForMajor(supportedMajor, config);
                if (outcome.selected() != null) {
                    anyFound = true;
                }
                byMajor.add(
                        Integer.toString(supportedMajor),
                        outcome.selected() == null ? JsonNull.INSTANCE : outcome.selected().toJsonObject()
                );
            }
            result.addProperty("found", anyFound);
            result.add("selected", JsonNull.INSTANCE);
            result.add("runtimes", byMajor);
        }

        result.add("managed_runtimes", managedArr);
        result.add("java_overrides", overridesJson);
        return result;
    }

    /**
     * Implements {@code runtime.setCustomJava}. Supports {@code path == null} to clear an override.
     */
    public JsonObject setCustomJava(SetCustomRequest request) {
        Objects.requireNonNull(request, "request");
        ensureNotShuttingDown();
        int major = RuntimePlatform.validateSupportedMajor(request.major());

        if (request.path() == null) {
            configStore.setJavaOverride(major, null);
            JsonObject result = new JsonObject();
            result.addProperty("major", major);
            result.addProperty("cleared", true);
            result.add("path", JsonNull.INSTANCE);
            result.add("runtime", JsonNull.INSTANCE);
            return result;
        }

        if (request.path().isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'path' must be a non-blank string or null");
        }

        Path candidatePath = Path.of(request.path().trim()).toAbsolutePath().normalize();
        JavaRuntimeInspector.JavaRuntimeInfo verified = inspector.inspect(candidatePath, major, SOURCE_CUSTOM);
        String canonicalHome = verified.homeDir().toString();
        configStore.setJavaOverride(major, canonicalHome);

        JsonObject result = new JsonObject();
        result.addProperty("major", major);
        result.addProperty("cleared", false);
        result.addProperty("path", canonicalHome);
        result.add("runtime", verified.toJsonObject());
        return result;
    }

    /**
     * Implements {@code runtime.ensureJava}. Returns immediately with {@code already_ready: true} if a valid
     * runtime is already available (and {@code force == false}); otherwise joins or starts a Single-Flight
     * download/extract task.
     */
    public JsonObject ensureJava(EnsureRequest request) {
        Objects.requireNonNull(request, "request");
        ensureNotShuttingDown();

        TargetSpec target = resolveTargetSpec(request.major(), request.mcVersion(), request.stageId());
        int major = target.major();
        String sharedKey = platform.resourceKey(major);
        String stageId = target.stageId();

        if (!request.force()) {
            LauncherConfigStore.LauncherConfig config = configStore.load();
            DetectionOutcome outcome = detectForMajor(major, config);
            if (outcome.selected() != null) {
                JsonObject result = new JsonObject();
                result.addProperty("already_ready", true);
                result.add("task_id", JsonNull.INSTANCE);
                result.addProperty("type", "runtime");
                addNullableString(result, "stage_id", stageId);
                result.addProperty("major", major);
                result.addProperty("shared_key", sharedKey);
                result.add("runtime", outcome.selected().toJsonObject());
                return result;
            }
        }

        String taskId = "runtime-" + UUID.randomUUID();
        Instant startedAt = Instant.now(clock);
        long order = taskOrderCounter.incrementAndGet();

        ActiveRuntimeTask activeTask = new ActiveRuntimeTask(
                taskId,
                stageId,
                major,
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

        SharedResourceCoordinator.WaiterCallbacks<JavaRuntimeInspector.JavaRuntimeInfo> callbacks =
                new SharedResourceCoordinator.WaiterCallbacks<>() {
                    @Override
                    public void onProgress(SharedResourceCoordinator.ProgressSnapshot snapshot, boolean waitingSharedResource) {
                        activeTask.submitProgress(snapshot, waitingSharedResource);
                    }

                    @Override
                    public void onCompleted(JavaRuntimeInspector.JavaRuntimeInfo info) {
                        finishTask(activeTask, "COMPLETED", info.toJsonObject(), null);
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
                (cancellation, progressReporter) -> downloadAndInstallManagedRuntime(major, cancellation, progressReporter),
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
        result.addProperty("already_ready", false);
        result.addProperty("task_id", taskId);
        result.addProperty("type", "runtime");
        addNullableString(result, "stage_id", stageId);
        result.addProperty("major", major);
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
        ActiveRuntimeTask task;
        synchronized (tasksLock) {
            task = activeTasks.get(trimmed);
        }
        if (task == null) {
            JsonObject details = new JsonObject();
            details.addProperty("task_id", trimmed);
            throw new RpcException(RpcErrorCode.TASK_NOT_FOUND, "Runtime task not found: '" + trimmed + "'", details);
        }

        String phaseBefore = task.currentPhase();
        boolean cancelled = coordinator.cancelWaiter(trimmed);
        if (!cancelled) {
            JsonObject details = new JsonObject();
            details.addProperty("task_id", trimmed);
            throw new RpcException(RpcErrorCode.TASK_NOT_FOUND, "Runtime task already finished: '" + trimmed + "'", details);
        }

        JsonObject result = new JsonObject();
        result.addProperty("task_id", trimmed);
        result.addProperty("type", "runtime");
        result.addProperty("accepted", true);
        result.addProperty("already_cancelling", false);
        result.addProperty("status", "CANCELLED");
        result.addProperty("phase", phaseBefore);
        return result;
    }

    public JsonArray snapshotActiveTasks() {
        List<ActiveRuntimeTask> snapshot;
        synchronized (tasksLock) {
            snapshot = new ArrayList<>(activeTasks.values());
        }
        snapshot.sort(Comparator
                .comparing((ActiveRuntimeTask t) -> t.startedAt)
                .thenComparingLong(t -> t.createdOrder));
        JsonArray arr = new JsonArray();
        for (ActiveRuntimeTask task : snapshot) {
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

    private JavaRuntimeInspector.JavaRuntimeInfo downloadAndInstallManagedRuntime(
            int major,
            SharedResourceCoordinator.CancellationToken cancellation,
            Consumer<SharedResourceCoordinator.ProgressSnapshot> progressReporter
    ) throws Exception {
        cancellation.throwIfCancelled();
        progressReporter.accept(new SharedResourceCoordinator.ProgressSnapshot(
                SharedResourceCoordinator.PHASE_PREPARING,
                0,
                1,
                0L,
                null,
                0L,
                null,
                "Resolving Java " + major + " download metadata"
        ));

        List<RuntimeCatalogProvider.RuntimeDownloadCandidate> candidates =
                catalogProvider.resolveCandidates(major, platform);
        if (candidates == null || candidates.isEmpty()) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_DOWNLOAD_FAILED,
                    "No Java " + major + " download candidates available for " + platform
            );
        }

        Path runtimesRoot = RuntimePlatform.runtimesRootDir(dataDir);
        Files.createDirectories(runtimesRoot);

        Path tempArchive = null;
        RuntimeCatalogProvider.RuntimeDownloadCandidate selectedCandidate = null;
        String verifiedSha256 = null;
        RpcException lastDownloadError = null;

        try {
            for (int i = 0; i < candidates.size(); i++) {
                cancellation.throwIfCancelled();
                RuntimeCatalogProvider.RuntimeDownloadCandidate candidate = candidates.get(i);
                Path attemptFile = runtimesRoot.resolve(".tmp-download-" + UUID.randomUUID() + "." + candidate.archiveType());
                try {
                    String actualSha256 = streamDownloadAndHash(candidate, attemptFile, cancellation, progressReporter);
                    cancellation.throwIfCancelled();

                    progressReporter.accept(new SharedResourceCoordinator.ProgressSnapshot(
                            SharedResourceCoordinator.PHASE_VERIFYING,
                            1,
                            1,
                            Files.size(attemptFile),
                            Files.size(attemptFile),
                            0L,
                            0L,
                            "Verifying SHA-256 (" + candidate.providerName() + ")"
                    ));

                    if (!HashUtil.constantTimeEqualsHex(actualSha256, candidate.sha256())) {
                        deleteQuietly(attemptFile);
                        JsonObject details = new JsonObject();
                        details.addProperty("provider", candidate.providerName());
                        details.addProperty("expected_sha256", candidate.sha256());
                        details.addProperty("actual_sha256", actualSha256);
                        throw new RpcException(
                                RpcErrorCode.RUNTIME_HASH_MISMATCH,
                                "SHA-256 mismatch for Java " + major + " runtime archive from " + candidate.providerName(),
                                details
                        );
                    }

                    tempArchive = attemptFile;
                    selectedCandidate = candidate;
                    verifiedSha256 = actualSha256;
                    break;
                } catch (RpcException e) {
                    deleteQuietly(attemptFile);
                    if (e.errorCode() == RpcErrorCode.RUNTIME_DOWNLOAD_FAILED) {
                        lastDownloadError = e;
                        // Retry next backup candidate on network/download failure
                        continue;
                    }
                    throw e;
                } catch (CancellationException e) {
                    deleteQuietly(attemptFile);
                    throw e;
                } catch (Exception e) {
                    deleteQuietly(attemptFile);
                    lastDownloadError = new RpcException(
                            RpcErrorCode.RUNTIME_DOWNLOAD_FAILED,
                            "Failed downloading Java " + major + " from " + candidate.providerName() + ": " + e.getMessage(),
                            e
                    );
                }
            }

            if (tempArchive == null || selectedCandidate == null) {
                throw lastDownloadError != null
                        ? lastDownloadError
                        : new RpcException(RpcErrorCode.RUNTIME_DOWNLOAD_FAILED, "All Java " + major + " download sources failed");
            }

            cancellation.throwIfCancelled();
            Path tempExtractDir = runtimesRoot.resolve(".tmp-extract-" + UUID.randomUUID());
            Path targetDir = platform.managedRuntimeDir(dataDir, major);
            Path backupOldDir = null;
            try {
                progressReporter.accept(new SharedResourceCoordinator.ProgressSnapshot(
                        SharedResourceCoordinator.PHASE_COMMITTING,
                        0,
                        1,
                        0L,
                        null,
                        0L,
                        null,
                        "Extracting Java " + major + " runtime"
                ));

                Path extractedRuntimeRoot = extractor.extract(
                        tempArchive,
                        selectedCandidate.archiveType(),
                        tempExtractDir,
                        cancellation
                );
                cancellation.throwIfCancelled();

                // Re-verify extracted runtime before publishing
                JavaRuntimeInspector.JavaRuntimeInfo inspected = inspector.inspect(
                        extractedRuntimeRoot,
                        major,
                        SOURCE_MANAGED
                );
                cancellation.throwIfCancelled();

                // Write .chiffon-runtime.json marker inside the extracted runtime root
                writeRuntimeMarkerAtomic(
                        extractedRuntimeRoot,
                        major,
                        inspected.version(),
                        selectedCandidate.providerName(),
                        verifiedSha256
                );

                // Atomically publish to <data_dir>/shared/runtimes/java-<major>-<os>-<arch>
                if (Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS)) {
                    backupOldDir = runtimesRoot.resolve(".tmp-old-" + UUID.randomUUID());
                    moveDirectoryAtomicOrFallback(targetDir, backupOldDir);
                }

                try {
                    moveDirectoryAtomicOrFallback(extractedRuntimeRoot, targetDir);
                } catch (IOException moveErr) {
                    if (backupOldDir != null && Files.exists(backupOldDir) && !Files.exists(targetDir)) {
                        try {
                            moveDirectoryAtomicOrFallback(backupOldDir, targetDir);
                            backupOldDir = null;
                        } catch (IOException ignored) {
                        }
                    }
                    throw new RpcException(
                            RpcErrorCode.IO_ERROR,
                            "Failed to atomically install Java " + major + " runtime to " + targetDir + ": " + moveErr.getMessage(),
                            moveErr
                    );
                }

                // Final info pointing at the published target directory
                return inspector.inspect(targetDir, major, SOURCE_MANAGED);
            } finally {
                deleteTreeQuietly(tempExtractDir);
                if (backupOldDir != null) {
                    deleteTreeQuietly(backupOldDir);
                }
            }
        } finally {
            deleteQuietly(tempArchive);
        }
    }

    private String streamDownloadAndHash(
            RuntimeCatalogProvider.RuntimeDownloadCandidate candidate,
            Path destinationFile,
            SharedResourceCoordinator.CancellationToken cancellation,
            Consumer<SharedResourceCoordinator.ProgressSnapshot> progressReporter
    ) throws IOException, InterruptedException {
        URI uri = SourceValidators.validateSourceUrl(candidate.downloadUrl().toString(), "runtime.download_url");
        HttpRequest req = HttpRequest.newBuilder(uri)
                .GET()
                .timeout(Duration.ofMinutes(10))
                .header("User-Agent", USER_AGENT)
                .build();

        HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            try (InputStream ignored = resp.body()) {
                // drain/close
            }
            throw new RpcException(
                    RpcErrorCode.RUNTIME_DOWNLOAD_FAILED,
                    "Java runtime download from " + candidate.providerName() + " failed with HTTP " + resp.statusCode()
            );
        }

        long contentLength = resp.headers().firstValueAsLong("Content-Length").orElse(-1L);
        if (contentLength > maxArchiveBytes) {
            try (InputStream ignored = resp.body()) {
                // close immediately
            }
            JsonObject details = new JsonObject();
            details.addProperty("reason", "ARCHIVE_TOO_LARGE");
            details.addProperty("max_bytes", maxArchiveBytes);
            details.addProperty("content_length", contentLength);
            throw new RpcException(
                    RpcErrorCode.RUNTIME_DOWNLOAD_FAILED,
                    "Runtime archive exceeds maximum allowed size (" + maxArchiveBytes + " bytes)",
                    details
            );
        }
        Long bytesTotal = contentLength > 0L ? contentLength : candidate.sizeBytes();

        MessageDigest sha256;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }

        long startNanos = System.nanoTime();
        long bytesDone = 0L;
        byte[] buffer = new byte[DOWNLOAD_BUFFER_SIZE];

        progressReporter.accept(new SharedResourceCoordinator.ProgressSnapshot(
                SharedResourceCoordinator.PHASE_DOWNLOADING,
                0,
                1,
                0L,
                bytesTotal,
                0L,
                null,
                candidate.providerName() + " Java " + candidate.major()
        ));

        try (InputStream in = resp.body();
             OutputStream out = Files.newOutputStream(
                     destinationFile,
                     StandardOpenOption.CREATE_NEW,
                     StandardOpenOption.WRITE
             )) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                cancellation.throwIfCancelled();
                bytesDone += read;
                if (bytesDone > maxArchiveBytes) {
                    JsonObject details = new JsonObject();
                    details.addProperty("reason", "ARCHIVE_TOO_LARGE");
                    details.addProperty("max_bytes", maxArchiveBytes);
                    details.addProperty("bytes_read", bytesDone);
                    throw new RpcException(
                            RpcErrorCode.RUNTIME_DOWNLOAD_FAILED,
                            "Runtime archive stream exceeded maximum allowed size (" + maxArchiveBytes + " bytes)",
                            details
                    );
                }
                sha256.update(buffer, 0, read);
                out.write(buffer, 0, read);

                long elapsedNanos = Math.max(1L, System.nanoTime() - startNanos);
                long speedBps = (bytesDone * 1_000_000_000L) / elapsedNanos;
                Long etaSec = (bytesTotal != null && bytesTotal > bytesDone && speedBps > 0L)
                        ? Math.max(1L, (bytesTotal - bytesDone) / speedBps)
                        : null;
                progressReporter.accept(new SharedResourceCoordinator.ProgressSnapshot(
                        SharedResourceCoordinator.PHASE_DOWNLOADING,
                        0,
                        1,
                        bytesDone,
                        bytesTotal,
                        speedBps,
                        etaSec,
                        candidate.providerName() + " Java " + candidate.major()
                ));
            }
        }
        return toLowerHex(sha256.digest());
    }

    private void writeRuntimeMarkerAtomic(
            Path runtimeRoot,
            int major,
            String version,
            String providerName,
            String sha256
    ) throws IOException {
        JsonObject marker = new JsonObject();
        marker.addProperty("schema_version", MARKER_SCHEMA_VERSION);
        marker.addProperty("major", major);
        marker.addProperty("version", version);
        marker.addProperty("os", platform.os());
        marker.addProperty("arch", platform.arch());
        marker.addProperty("provider", providerName);
        marker.addProperty("sha256", sha256);
        marker.addProperty("installed_at", Instant.now(clock).toString());

        byte[] bytes = (PRETTY_GSON.toJson(marker) + "\n").getBytes(StandardCharsets.UTF_8);
        Path target = runtimeRoot.resolve(MARKER_FILE_NAME);
        Path tmp = runtimeRoot.resolve(MARKER_FILE_NAME + "." + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    channel.write(buf);
                }
                channel.force(true);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            tmp = null;
        } finally {
            deleteQuietly(tmp);
        }
    }

    private record DetectionOutcome(
            JavaRuntimeInspector.JavaRuntimeInfo selected,
            List<JavaRuntimeInspector.JavaRuntimeInfo> candidates,
            String customOverridePath,
            String customOverrideError
    ) {
    }

    private DetectionOutcome detectForMajor(int major, LauncherConfigStore.LauncherConfig config) {
        List<JavaRuntimeInspector.JavaRuntimeInfo> candidates = new ArrayList<>();
        JavaRuntimeInspector.JavaRuntimeInfo selected = null;

        // 1. config.json manual override (CUSTOM)
        String customPath = config.javaOverrides().get(Integer.toString(major));
        String customError = null;
        if (customPath != null && !customPath.isBlank()) {
            try {
                JavaRuntimeInspector.JavaRuntimeInfo custom = inspector.inspect(Path.of(customPath), major, SOURCE_CUSTOM);
                candidates.add(custom);
                selected = custom;
            } catch (RpcException e) {
                customError = e.getMessage();
            }
        }

        // 2. Managed shared runtime (MANAGED, requires .chiffon-runtime.json)
        Optional<JavaRuntimeInspector.JavaRuntimeInfo> managed = tryDetectManaged(major);
        if (managed.isPresent()) {
            candidates.add(managed.get());
            if (selected == null) {
                selected = managed.get();
            }
        }

        // 3. Current sidecar JVM (BUNDLED_OR_HOST, strictly major == 21)
        if (major == RuntimePlatform.JAVA_21) {
            Path hostHome = hostJavaHomeOverride != null
                    ? hostJavaHomeOverride
                    : Path.of(System.getProperty("java.home", ""));
            if (!hostHome.toString().isBlank()) {
                try {
                    JavaRuntimeInspector.JavaRuntimeInfo host = inspector.inspect(hostHome, RuntimePlatform.JAVA_21, SOURCE_BUNDLED_OR_HOST);
                    candidates.add(host);
                    if (selected == null) {
                        selected = host;
                    }
                } catch (RpcException ignored) {
                    // Host JVM is not Java 21 or does not match arch
                }
            }
        }

        return new DetectionOutcome(selected, List.copyOf(candidates), customPath, customError);
    }

    private Optional<JavaRuntimeInspector.JavaRuntimeInfo> tryDetectManaged(int major) {
        Path managedDir = platform.managedRuntimeDir(dataDir, major);
        Path markerFile = managedDir.resolve(MARKER_FILE_NAME);
        if (!Files.isDirectory(managedDir) || !Files.isRegularFile(markerFile)) {
            return Optional.empty();
        }
        try {
            String raw = Files.readString(markerFile, StandardCharsets.UTF_8);
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) {
                return Optional.empty();
            }
            JsonObject obj = parsed.getAsJsonObject();
            if (!obj.has("schema_version") || obj.get("schema_version").getAsInt() != MARKER_SCHEMA_VERSION) {
                return Optional.empty();
            }
            if (!obj.has("major") || obj.get("major").getAsInt() != major) {
                return Optional.empty();
            }
            if (!obj.has("os") || !platform.os().equals(obj.get("os").getAsString())) {
                return Optional.empty();
            }
            if (!obj.has("arch") || !platform.arch().equals(obj.get("arch").getAsString())) {
                return Optional.empty();
            }
            return Optional.of(inspector.inspect(managedDir, major, SOURCE_MANAGED));
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    private record TargetSpec(int major, String mcVersion, String stageId) {
    }

    private TargetSpec resolveTargetSpec(Integer requestedMajor, String rawMcVersion, String rawStageId) {
        String stageId = null;
        String mcVersion = (rawMcVersion != null && !rawMcVersion.isBlank()) ? rawMcVersion.trim() : null;

        if (rawStageId != null && !rawStageId.isBlank()) {
            final String validatedStageId = SourceValidators.validateStageId(rawStageId);
            stageId = validatedStageId;
            if (mcVersion == null && requestedMajor == null) {
                SourceRecord rec = sourceStore.findByStageId(validatedStageId)
                        .orElseThrow(() -> new RpcException(
                                RpcErrorCode.STAGE_NOT_FOUND,
                                "Stage not found: '" + validatedStageId + "'"
                        ));
                mcVersion = rec.mcVersion();
                if (mcVersion == null || mcVersion.isBlank()) {
                    throw new RpcException(
                            RpcErrorCode.INVALID_PARAMS,
                            "Stage '" + validatedStageId + "' has no mc_version metadata"
                    );
                }
            }
        }

        if (requestedMajor == null && mcVersion == null) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "At least one of 'major', 'mc_version', or 'stage_id' must be provided"
            );
        }

        Integer fromMc = mcVersion != null ? RuntimePlatform.mapMcVersionToMajor(mcVersion) : null;
        int resolvedMajor;
        if (requestedMajor != null) {
            resolvedMajor = RuntimePlatform.validateSupportedMajor(requestedMajor);
            if (fromMc != null && fromMc != resolvedMajor) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Conflicting 'major' (" + resolvedMajor + ") and 'mc_version' (" + mcVersion + " -> Java " + fromMc + ")"
                );
            }
        } else {
            resolvedMajor = fromMc;
        }
        return new TargetSpec(resolvedMajor, mcVersion, stageId);
    }

    private void finishTask(ActiveRuntimeTask task, String status, JsonObject resultObj, JsonObject errorObj) {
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
        params.addProperty("type", "runtime");
        params.addProperty("shared_key", task.sharedKey);
        params.addProperty("status", status);
        params.addProperty("finished_at", finishedAt.toString());
        params.addProperty("duration_ms", durationMs);
        params.add("result", resultObj == null ? JsonNull.INSTANCE : resultObj);
        params.add("error", errorObj == null ? JsonNull.INSTANCE : errorObj);
        notificationEmitter.accept("event.taskFinished", params);
    }

    private void emitProgress(ActiveRuntimeTask task, ProgressThrottler.ProgressPayload payload) {
        long seq = task.nextSequence();
        JsonObject params = new JsonObject();
        params.addProperty("task_id", task.taskId);
        addNullableString(params, "stage_id", task.stageId);
        params.addProperty("type", "runtime");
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
        if (error instanceof IOException) {
            return new RpcException(RpcErrorCode.RUNTIME_DOWNLOAD_FAILED, error.getMessage(), error);
        }
        String msg = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
        return new RpcException(RpcErrorCode.RUNTIME_DOWNLOAD_FAILED, msg, error);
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

    private static void moveDirectoryAtomicOrFallback(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target);
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    private static void deleteTreeQuietly(Path dir) {
        if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(RuntimeService::deleteQuietly);
        } catch (IOException ignored) {
        }
    }

    private static String toLowerHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static void addNullableString(JsonObject obj, String key, String value) {
        if (value == null) {
            obj.add(key, JsonNull.INSTANCE);
        } else {
            obj.addProperty(key, value);
        }
    }

    private static final class ActiveRuntimeTask {
        final String taskId;
        final String stageId;
        final int major;
        final String sharedKey;
        final long createdOrder;
        final Instant startedAt;
        final ProgressThrottler throttler;
        private final AtomicLong sequence = new AtomicLong(0L);
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private volatile String phase = SharedResourceCoordinator.PHASE_PREPARING;

        ActiveRuntimeTask(
                String taskId,
                String stageId,
                int major,
                String sharedKey,
                long createdOrder,
                Instant startedAt,
                ScheduledExecutorService scheduler,
                long throttleMs,
                BiConsumer<ActiveRuntimeTask, ProgressThrottler.ProgressPayload> emitter
        ) {
            this.taskId = taskId;
            this.stageId = stageId;
            this.major = major;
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
            obj.addProperty("type", "runtime");
            addNullableString(obj, "stage_id", stageId);
            obj.addProperty("major", major);
            obj.addProperty("shared_key", sharedKey);
            obj.addProperty("status", "RUNNING");
            obj.addProperty("phase", phase);
            obj.addProperty("cancellable", true);
            obj.addProperty("started_at", startedAt.toString());
            return obj;
        }
    }
}
