package dev.chiffon.launcher.launch;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.chiffon.launcher.adapter.GameInstallAdapter;
import dev.chiffon.launcher.adapter.GameLaunchAdapter;
import dev.chiffon.launcher.install.GameInstallService;
import dev.chiffon.launcher.runtime.JavaRuntimeInspector;
import dev.chiffon.launcher.runtime.RuntimePlatform;
import dev.chiffon.launcher.runtime.RuntimeService;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffon.launcher.source.SourceRecord;
import dev.chiffon.launcher.source.SourceStore;
import dev.chiffon.launcher.source.SourceValidators;
import dev.chiffon.launcher.stage.StageService;
import dev.chiffon.launcher.status.ServerAddressParser;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Coordinates game launch preparation ({@code launch.prepare}), running process state tracking
 * ({@code launch.reportState}, {@code launch.syncRunning}), {@code event.gameStateChanged} emission,
 * and cross-service mutex checks against sync and source mutations.
 *
 * <p>The Java sidecar NEVER spawns Minecraft processes directly; Rust's {@code GameProcessManager}
 * consumes {@link GameLaunchAdapter.LaunchSpec} from {@code launch.prepare}, spawns the detached process,
 * and reports lifecycle transitions back via {@code launch.reportState} / {@code launch.syncRunning}.
 */
public final class LaunchService {
    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[A-Za-z0-9_]{1,16}$");
    private static final Pattern COMPACT_UUID_PATTERN = Pattern.compile("^[0-9a-fA-F]{32}$");
    private static final String DEFAULT_OFFLINE_TOKEN = "0";
    private static final int MAX_MEMORY_MB = 262_144;
    private static final int MAX_RESOLUTION_PX = 16_384;

    public record AuthInput(
            String mode,
            String username,
            String uuid,
            String accessToken
    ) {
        @Override
        public String toString() {
            return "AuthInput[mode=" + mode
                    + ", username=" + username
                    + ", uuid=" + uuid
                    + ", accessToken=" + LaunchLogRedactor.REDACTED + "]";
        }
    }

    public record PrepareRequest(
            String stageId,
            AuthInput auth,
            boolean joinServer,
            String quickPlayAddress,
            Integer minMemoryMb,
            Integer maxMemoryMb,
            Integer width,
            Integer height,
            boolean fullscreen,
            List<String> extraJvmArgs,
            List<String> extraGameArgs
    ) {
    }

    public record ReportStateRequest(
            String stageId,
            String versionId,
            String state,
            Long pid,
            Integer exitCode,
            boolean crashed,
            String startedAt,
            String logFile
    ) {
    }

    public record SyncRunningEntryInput(
            String stageId,
            String versionId,
            Long pid,
            String state,
            String startedAt,
            String logFile
    ) {
    }

    private final Path dataDir;
    private final SourceStore sourceStore;
    private final StageService stageService;
    private final RuntimeService runtimeService;
    private final GameInstallAdapter gameInstallAdapter;
    private final GameLaunchAdapter gameLaunchAdapter;
    private final Predicate<String> syncBusyChecker;
    private final Clock clock;
    private final BiConsumer<String, JsonObject> notificationEmitter;
    private final RunningGameRegistry registry = new RunningGameRegistry();
    private final Set<String> preparingStages = ConcurrentHashMap.newKeySet();
    private volatile boolean shuttingDown;

    public LaunchService(
            Path dataDir,
            SourceStore sourceStore,
            StageService stageService,
            RuntimeService runtimeService,
            GameInstallAdapter gameInstallAdapter,
            GameLaunchAdapter gameLaunchAdapter,
            Predicate<String> syncBusyChecker,
            Clock clock,
            BiConsumer<String, JsonObject> notificationEmitter
    ) {
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir").toAbsolutePath().normalize();
        this.sourceStore = Objects.requireNonNull(sourceStore, "sourceStore");
        this.stageService = Objects.requireNonNull(stageService, "stageService");
        this.runtimeService = Objects.requireNonNull(runtimeService, "runtimeService");
        this.gameInstallAdapter = Objects.requireNonNull(gameInstallAdapter, "gameInstallAdapter");
        this.gameLaunchAdapter = Objects.requireNonNull(gameLaunchAdapter, "gameLaunchAdapter");
        this.syncBusyChecker = syncBusyChecker != null ? syncBusyChecker : stageId -> false;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.notificationEmitter = notificationEmitter != null ? notificationEmitter : (m, p) -> {};
    }

    public RunningGameRegistry registry() {
        return registry;
    }

    /**
     * Returns {@code true} when {@code stageId} is actively preparing, launching, or running a game.
     * Used by {@code SyncService} and {@code SourceService} to enforce {@code STAGE_BUSY} mutex.
     */
    public boolean isStageActive(String stageId) {
        if (stageId == null) {
            return false;
        }
        return preparingStages.contains(stageId) || registry.isActive(stageId);
    }

    /**
     * Returns {@code "LAUNCHING"} or {@code "RUNNING"} if {@code stageId} has an active game entry.
     */
    public Optional<String> getStageGameState(String stageId) {
        return registry.getActiveState(stageId);
    }

    public JsonArray snapshotRunningGames() {
        return registry.toJsonArray();
    }

    public void initiateShutdown() {
        shuttingDown = true;
    }

    /**
     * Implements {@code launch.prepare}: validates stage, mutexes, game installation, Java runtime,
     * auth input, and quick-play address, then delegates command/env assembly to {@link GameLaunchAdapter}.
     */
    public JsonObject prepare(PrepareRequest request) {
        Objects.requireNonNull(request, "request");
        ensureNotShuttingDown();

        String stageId = SourceValidators.validateStageId(request.stageId());
        GameLaunchAdapter.LaunchAuth validatedAuth = validateAuth(request.auth());
        validateMemoryAndWindow(request.minMemoryMb(), request.maxMemoryMb(), request.width(), request.height());
        List<String> extraJvmArgs = validateExtraArgs(request.extraJvmArgs(), "extra_jvm_args");
        List<String> extraGameArgs = validateExtraArgs(request.extraGameArgs(), "extra_game_args");

        SourceRecord stage = sourceStore.findByStageId(stageId)
                .orElseThrow(() -> {
                    JsonObject details = new JsonObject();
                    details.addProperty("stage_id", stageId);
                    return new RpcException(RpcErrorCode.STAGE_NOT_FOUND, "Stage not found: '" + stageId + "'", details);
                });

        if (syncBusyChecker.test(stageId)) {
            JsonObject details = new JsonObject();
            details.addProperty("stage_id", stageId);
            details.addProperty("reason", "SYNC_IN_PROGRESS");
            throw new RpcException(
                    RpcErrorCode.STAGE_BUSY,
                    "Stage '" + stageId + "' is currently syncing and cannot be launched",
                    details
            );
        }

        if (registry.isActive(stageId) || !preparingStages.add(stageId)) {
            JsonObject details = new JsonObject();
            details.addProperty("stage_id", stageId);
            throw new RpcException(
                    RpcErrorCode.GAME_ALREADY_RUNNING,
                    "Game is already launching or running for stage '" + stageId + "'",
                    details
            );
        }

        try {
            // Re-check after acquiring preparing guard against concurrent sync/reportState races
            if (syncBusyChecker.test(stageId)) {
                JsonObject details = new JsonObject();
                details.addProperty("stage_id", stageId);
                details.addProperty("reason", "SYNC_IN_PROGRESS");
                throw new RpcException(
                        RpcErrorCode.STAGE_BUSY,
                        "Stage '" + stageId + "' is currently syncing and cannot be launched",
                        details
                );
            }
            if (registry.isActive(stageId)) {
                JsonObject details = new JsonObject();
                details.addProperty("stage_id", stageId);
                throw new RpcException(
                        RpcErrorCode.GAME_ALREADY_RUNNING,
                        "Game is already launching or running for stage '" + stageId + "'",
                        details
                );
            }

            // Verify game installation (.chiffon-installed.json + <version_id>.json)
            String mcVersion = trimToNull(stage.mcVersion());
            if (mcVersion == null) {
                JsonObject details = new JsonObject();
                details.addProperty("stage_id", stageId);
                throw new RpcException(
                        RpcErrorCode.GAME_NOT_INSTALLED,
                        "Stage '" + stageId + "' has no mc_version metadata; sync and install the game first",
                        details
                );
            }
            String normalizedLoader = GameInstallService.normalizeAndValidateLoader(stage.loader());
            String loaderVersion = GameInstallAdapter.LOADER_VANILLA.equals(normalizedLoader)
                    ? null
                    : trimToNull(stage.loaderVersion());
            if (!GameInstallAdapter.LOADER_VANILLA.equals(normalizedLoader) && loaderVersion == null) {
                JsonObject details = new JsonObject();
                details.addProperty("stage_id", stageId);
                details.addProperty("loader", normalizedLoader);
                throw new RpcException(
                        RpcErrorCode.GAME_NOT_INSTALLED,
                        "Stage '" + stageId + "' is missing loader_version for loader '" + normalizedLoader + "'",
                        details
                );
            }
            String versionId = GameInstallService.computeVersionId(mcVersion, normalizedLoader, loaderVersion);
            GameInstallAdapter.InstallRequest installReq = new GameInstallAdapter.InstallRequest(
                    versionId,
                    mcVersion,
                    normalizedLoader,
                    loaderVersion,
                    false
            );
            if (!gameInstallAdapter.isInstalled(installReq)) {
                JsonObject details = new JsonObject();
                details.addProperty("stage_id", stageId);
                details.addProperty("version_id", versionId);
                details.addProperty("mc_version", mcVersion);
                details.addProperty("loader", normalizedLoader);
                if (loaderVersion == null) {
                    details.add("loader_version", JsonNull.INSTANCE);
                } else {
                    details.addProperty("loader_version", loaderVersion);
                }
                throw new RpcException(
                        RpcErrorCode.GAME_NOT_INSTALLED,
                        "Minecraft version '" + versionId + "' is not installed for stage '" + stageId + "'",
                        details
                );
            }

            // Verify required Java runtime is ready via RuntimeService
            int requiredMajor = RuntimePlatform.mapMcVersionToMajor(mcVersion);
            JavaRuntimeInspector.JavaRuntimeInfo javaRuntime = runtimeService.detectSelectedJava(requiredMajor)
                    .orElseThrow(() -> {
                        JsonObject details = new JsonObject();
                        details.addProperty("stage_id", stageId);
                        details.addProperty("mc_version", mcVersion);
                        details.addProperty("required_major", requiredMajor);
                        return new RpcException(
                                RpcErrorCode.RUNTIME_NOT_READY,
                                "Required Java " + requiredMajor + " runtime for Minecraft " + mcVersion + " is not ready",
                                details
                        );
                    });

            // Resolve quick-play address when join_server is enabled:
            // explicit param -> cached verified stage.json (quick_play_address -> server_address)
            String normalizedQuickPlay = resolveQuickPlayAddress(stageId, request.joinServer(), request.quickPlayAddress());

            Path instancesRoot = dataDir.resolve("instances").toAbsolutePath().normalize();
            Path instanceDir = SourceValidators.resolveContainedChildDir(instancesRoot, stageId);

            GameLaunchAdapter.LaunchRequest adapterReq = new GameLaunchAdapter.LaunchRequest(
                    stageId,
                    versionId,
                    mcVersion,
                    instanceDir,
                    javaRuntime,
                    validatedAuth,
                    normalizedQuickPlay,
                    request.minMemoryMb(),
                    request.maxMemoryMb(),
                    request.width(),
                    request.height(),
                    request.fullscreen(),
                    extraJvmArgs,
                    extraGameArgs
            );

            GameLaunchAdapter.LaunchSpec spec;
            try {
                spec = gameLaunchAdapter.prepare(adapterReq);
            } catch (RpcException e) {
                throw new RpcException(
                        e.errorCode(),
                        LaunchLogRedactor.redactText(e.getMessage(), validatedAuth.accessToken()),
                        e.details(),
                        e.getCause()
                );
            } catch (Throwable t) {
                throw new RpcException(
                        RpcErrorCode.LAUNCH_PREPARE_FAILED,
                        "Failed to prepare launch spec for stage '" + stageId + "': "
                                + LaunchLogRedactor.redactThrowableMessage(t, validatedAuth.accessToken())
                );
            }

            if (spec == null) {
                throw new RpcException(
                        RpcErrorCode.LAUNCH_PREPARE_FAILED,
                        "GameLaunchAdapter returned null LaunchSpec for stage '" + stageId + "'"
                );
            }

            // Enforce LaunchSpec invariants even if an alternative/mock adapter omitted them
            GameLaunchAdapter.LaunchSpec finalized = enforceLaunchSpecInvariants(spec, normalizedQuickPlay);
            return finalized.toJsonObject();
        } finally {
            preparingStages.remove(stageId);
        }
    }

    /**
     * Implements {@code launch.reportState}: updates {@link RunningGameRegistry} and emits
     * {@code event.gameStateChanged}.
     */
    public JsonObject reportState(ReportStateRequest request) {
        Objects.requireNonNull(request, "request");
        String stageId = SourceValidators.validateStageId(request.stageId());
        String state = validateReportedState(request.state());

        if (request.pid() != null && request.pid() <= 0L) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'pid' must be a positive integer");
        }

        Instant now = Instant.now(clock);
        String nowIso = now.toString();

        String resolvedVersionId;
        Long resolvedPid;
        String resolvedLogFile;
        Integer resolvedExitCode = request.exitCode();
        boolean resolvedCrashed = request.crashed();

        if (RunningGameRegistry.STATE_LAUNCHING.equals(state) || RunningGameRegistry.STATE_RUNNING.equals(state)) {
            Optional<RunningGameRegistry.RunningGameEntry> existing = registry.get(stageId);
            resolvedVersionId = firstNonBlank(request.versionId(), existing.map(RunningGameRegistry.RunningGameEntry::versionId).orElse(null));
            resolvedPid = request.pid() != null ? request.pid() : existing.map(RunningGameRegistry.RunningGameEntry::pid).orElse(null);
            resolvedLogFile = firstNonBlank(request.logFile(), existing.map(RunningGameRegistry.RunningGameEntry::logFile).orElse(null));
            String startedAt = firstNonBlank(request.startedAt(), existing.map(RunningGameRegistry.RunningGameEntry::startedAt).orElse(nowIso));

            if (RunningGameRegistry.STATE_RUNNING.equals(state) && resolvedPid == null) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Parameter 'pid' is required when reporting state 'RUNNING'"
                );
            }

            registry.put(new RunningGameRegistry.RunningGameEntry(
                    stageId,
                    resolvedVersionId,
                    resolvedPid,
                    startedAt,
                    state,
                    resolvedLogFile
            ));
            resolvedExitCode = null;
            resolvedCrashed = false;
        } else {
            // EXITED or FAILED: remove from active registry
            Optional<RunningGameRegistry.RunningGameEntry> previous = registry.remove(stageId);
            resolvedVersionId = firstNonBlank(request.versionId(), previous.map(RunningGameRegistry.RunningGameEntry::versionId).orElse(null));
            resolvedPid = request.pid() != null ? request.pid() : previous.map(RunningGameRegistry.RunningGameEntry::pid).orElse(null);
            resolvedLogFile = firstNonBlank(request.logFile(), previous.map(RunningGameRegistry.RunningGameEntry::logFile).orElse(null));
        }

        JsonObject eventPayload = new JsonObject();
        eventPayload.addProperty("stage_id", stageId);
        addNullableString(eventPayload, "version_id", resolvedVersionId);
        eventPayload.addProperty("state", state);
        if (resolvedPid == null) {
            eventPayload.add("pid", JsonNull.INSTANCE);
        } else {
            eventPayload.addProperty("pid", resolvedPid);
        }
        if (resolvedExitCode == null) {
            eventPayload.add("exit_code", JsonNull.INSTANCE);
        } else {
            eventPayload.addProperty("exit_code", resolvedExitCode);
        }
        eventPayload.addProperty("crashed", resolvedCrashed);
        addNullableString(eventPayload, "log_file", resolvedLogFile);
        eventPayload.addProperty("timestamp", nowIso);

        notificationEmitter.accept("event.gameStateChanged", eventPayload.deepCopy());
        return eventPayload;
    }

    /**
     * Implements {@code launch.syncRunning}: atomically replaces {@link RunningGameRegistry} with the
     * authoritative snapshot supplied by Rust after a sidecar restart.
     */
    public JsonObject syncRunning(List<SyncRunningEntryInput> inputs) {
        Objects.requireNonNull(inputs, "inputs");
        String nowIso = Instant.now(clock).toString();
        List<RunningGameRegistry.RunningGameEntry> validated = new ArrayList<>(inputs.size());
        for (SyncRunningEntryInput item : inputs) {
            if (item == null) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Entry in 'games' must not be null");
            }
            String stageId = SourceValidators.validateStageId(item.stageId());
            String versionId = trimToNull(item.versionId());
            if (versionId == null) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Entry in 'games' is missing required 'version_id'");
            }
            String state = item.state() == null || item.state().isBlank()
                    ? RunningGameRegistry.STATE_RUNNING
                    : item.state().trim();
            if (!RunningGameRegistry.STATE_LAUNCHING.equals(state) && !RunningGameRegistry.STATE_RUNNING.equals(state)) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Entry 'state' in launch.syncRunning must be 'LAUNCHING' or 'RUNNING', got '" + state + "'"
                );
            }
            Long pid = item.pid();
            if (pid != null && pid <= 0L) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Entry 'pid' must be positive");
            }
            if (RunningGameRegistry.STATE_RUNNING.equals(state) && pid == null) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Entry 'pid' is required when state is 'RUNNING'");
            }
            String startedAt = firstNonBlank(item.startedAt(), nowIso);
            String logFile = trimToNull(item.logFile());
            validated.add(new RunningGameRegistry.RunningGameEntry(
                    stageId,
                    versionId,
                    pid,
                    startedAt,
                    state,
                    logFile
            ));
        }

        List<RunningGameRegistry.RunningGameEntry> replaced = registry.replaceAll(validated);
        JsonObject result = new JsonObject();
        result.addProperty("synced_count", replaced.size());
        result.add("running_games", registry.toJsonArray());
        return result;
    }

    private String resolveQuickPlayAddress(String stageId, boolean joinServer, String explicitAddress) {
        if (!joinServer) {
            return null;
        }
        String raw = trimToNull(explicitAddress);
        if (raw == null) {
            raw = stageService.readVerifiedQuickPlayAddress(stageId).orElse(null);
        }
        if (raw == null) {
            return null;
        }
        return ServerAddressParser.parse(raw).normalized();
    }

    private static GameLaunchAdapter.LaunchSpec enforceLaunchSpecInvariants(
            GameLaunchAdapter.LaunchSpec spec,
            String normalizedQuickPlay
    ) {
        List<String> args = new ArrayList<>(spec.args());
        if (normalizedQuickPlay != null) {
            boolean alreadyAppended = args.size() >= 2
                    && GameLaunchAdapter.QUICK_PLAY_MULTIPLAYER_FLAG.equals(args.get(args.size() - 2))
                    && normalizedQuickPlay.equals(args.get(args.size() - 1));
            if (!alreadyAppended) {
                args.add(GameLaunchAdapter.QUICK_PLAY_MULTIPLAYER_FLAG);
                args.add(normalizedQuickPlay);
            }
        }
        Map<String, String> env = new LinkedHashMap<>(spec.env());
        env.put(GameLaunchAdapter.CHIFFON_LAUNCHER_MANAGED_ENV, GameLaunchAdapter.CHIFFON_LAUNCHER_MANAGED_VALUE);

        return new GameLaunchAdapter.LaunchSpec(
                spec.stageId(),
                spec.versionId(),
                spec.mcVersion(),
                spec.executable(),
                args,
                env,
                spec.workingDir(),
                spec.logFile(),
                normalizedQuickPlay
        );
    }

    static GameLaunchAdapter.LaunchAuth validateAuth(AuthInput auth) {
        if (auth == null) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required object parameter 'auth'");
        }
        String mode = trimToNull(auth.mode());
        if (!GameLaunchAdapter.AUTH_MODE_OFFLINE_DEV.equals(mode)
                && !GameLaunchAdapter.AUTH_MODE_MSA.equals(mode)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'auth.mode' must be 'offline_dev' or 'msa'"
            );
        }

        String username = trimToNull(auth.username());
        if (username == null || !USERNAME_PATTERN.matcher(username).matches()) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'auth.username' must match ^[A-Za-z0-9_]{1,16}$"
            );
        }

        UUID uuid = parseUuid(auth.uuid());

        String rawToken = auth.accessToken();
        String accessToken;
        if (GameLaunchAdapter.AUTH_MODE_MSA.equals(mode)) {
            if (rawToken == null || rawToken.isBlank()) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Parameter 'auth.access_token' is required when auth.mode is 'msa'"
                );
            }
            validateTokenChars(rawToken);
            accessToken = rawToken.trim();
        } else {
            if (rawToken == null || rawToken.isBlank()) {
                accessToken = DEFAULT_OFFLINE_TOKEN;
            } else {
                validateTokenChars(rawToken);
                accessToken = rawToken.trim();
            }
        }

        String userType = GameLaunchAdapter.AUTH_MODE_MSA.equals(mode) ? "msa" : "legacy";
        return new GameLaunchAdapter.LaunchAuth(mode, username, uuid, accessToken, userType);
    }

    private static UUID parseUuid(String rawUuid) {
        String trimmed = trimToNull(rawUuid);
        if (trimmed == null) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required string parameter 'auth.uuid'");
        }
        String candidate = trimmed;
        if (COMPACT_UUID_PATTERN.matcher(candidate).matches()) {
            candidate = candidate.substring(0, 8) + "-"
                    + candidate.substring(8, 12) + "-"
                    + candidate.substring(12, 16) + "-"
                    + candidate.substring(16, 20) + "-"
                    + candidate.substring(20, 32);
        }
        if (candidate.length() != 36) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'auth.uuid' must be a valid UUID");
        }
        try {
            return UUID.fromString(candidate);
        } catch (IllegalArgumentException e) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'auth.uuid' must be a valid UUID", e);
        }
    }

    private static void validateTokenChars(String token) {
        String trimmed = token.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c) || c < 0x20 || c == 0x7F || Character.isISOControl(c)) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Parameter 'auth.access_token' must not contain whitespace or control characters"
                );
            }
        }
    }

    private static void validateMemoryAndWindow(Integer minMb, Integer maxMb, Integer width, Integer height) {
        if (minMb != null && (minMb <= 0 || minMb > MAX_MEMORY_MB)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'min_memory_mb' must be between 1 and " + MAX_MEMORY_MB);
        }
        if (maxMb != null && (maxMb <= 0 || maxMb > MAX_MEMORY_MB)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'max_memory_mb' must be between 1 and " + MAX_MEMORY_MB);
        }
        if (minMb != null && maxMb != null && minMb > maxMb) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'min_memory_mb' must not exceed 'max_memory_mb'");
        }
        if (width != null && (width <= 0 || width > MAX_RESOLUTION_PX)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'width' must be between 1 and " + MAX_RESOLUTION_PX);
        }
        if (height != null && (height <= 0 || height > MAX_RESOLUTION_PX)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'height' must be between 1 and " + MAX_RESOLUTION_PX);
        }
    }

    private static List<String> validateExtraArgs(List<String> args, String paramName) {
        if (args == null || args.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(args.size());
        for (String arg : args) {
            if (arg == null || arg.isBlank()) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + paramName + "' must not contain blank items");
            }
            for (int i = 0; i < arg.length(); i++) {
                char c = arg.charAt(i);
                if (c < 0x20 || c == 0x7F || Character.isISOControl(c)) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + paramName + "' contains disallowed control characters");
                }
            }
            out.add(arg);
        }
        return List.copyOf(out);
    }

    private static String validateReportedState(String rawState) {
        String state = trimToNull(rawState);
        if (RunningGameRegistry.STATE_LAUNCHING.equals(state)
                || RunningGameRegistry.STATE_RUNNING.equals(state)
                || RunningGameRegistry.STATE_EXITED.equals(state)
                || RunningGameRegistry.STATE_FAILED.equals(state)) {
            return state;
        }
        throw new RpcException(
                RpcErrorCode.INVALID_PARAMS,
                "Parameter 'state' must be one of LAUNCHING, RUNNING, EXITED, FAILED"
        );
    }

    private void ensureNotShuttingDown() {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
    }

    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static String firstNonBlank(String primary, String fallback) {
        String p = trimToNull(primary);
        return p != null ? p : trimToNull(fallback);
    }

    private static void addNullableString(JsonObject obj, String key, String value) {
        if (value == null) {
            obj.add(key, JsonNull.INSTANCE);
        } else {
            obj.addProperty(key, value);
        }
    }
}
