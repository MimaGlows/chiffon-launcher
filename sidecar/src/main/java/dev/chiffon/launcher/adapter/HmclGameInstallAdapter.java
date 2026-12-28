package dev.chiffon.launcher.adapter;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.chiffon.launcher.shared.SharedResourceCoordinator;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import org.jackhuang.hmcl.download.DefaultCacheRepository;
import org.jackhuang.hmcl.download.DefaultDependencyManager;
import org.jackhuang.hmcl.download.DefaultGameBuilder;
import org.jackhuang.hmcl.download.DownloadProvider;
import org.jackhuang.hmcl.download.InstallStage;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepository;
import org.jackhuang.hmcl.game.DefaultGameRepositoryLayout;
import org.jackhuang.hmcl.game.DefaultGameRepositorySnapshot;
import org.jackhuang.hmcl.game.GameComponentType;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jackhuang.hmcl.task.Task;
import org.jackhuang.hmcl.task.TaskListener;
import org.jackhuang.hmcl.task.TaskStage;
import org.jackhuang.hmcl.util.CacheRepository;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * {@code HMCLCore}-backed implementation of {@link GameInstallAdapter}.
 *
 * <p>All {@code org.jackhuang.hmcl.*} types are strictly confined to this class and package.
 * Uses {@code HMCLCore}'s default official {@link DownloadProvider}, targets {@code <data_dir>/shared/}
 * as the shared game repository root ({@code versions/}, {@code libraries/}, {@code assets/}), and preserves
 * {@link CacheRepository} pointing at {@code <data_dir>/cache/hmcl}.
 */
public final class HmclGameInstallAdapter implements GameInstallAdapter {
    public static final int MARKER_SCHEMA_VERSION = 1;
    private static final Gson PRETTY_GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .serializeNulls()
            .setPrettyPrinting()
            .create();

    private final Path sharedRoot;
    private final Path cacheDir;
    private final Clock clock;
    private final DownloadProvider downloadProvider;
    private final SharedGameRepository repository;
    private final Object repositoryLock = new Object();

    public HmclGameInstallAdapter(Path sharedRoot, Path cacheDir, Clock clock) {
        this(sharedRoot, cacheDir, clock, new DownloadProvider());
    }

    public HmclGameInstallAdapter(
            Path sharedRoot,
            Path cacheDir,
            Clock clock,
            DownloadProvider downloadProvider
    ) {
        this.sharedRoot = Objects.requireNonNull(sharedRoot, "sharedRoot").toAbsolutePath().normalize();
        this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir").toAbsolutePath().normalize();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.downloadProvider = Objects.requireNonNull(downloadProvider, "downloadProvider");
        this.repository = new SharedGameRepository(this.sharedRoot);
    }

    @Override
    public boolean isInstalled(InstallRequest request) {
        Objects.requireNonNull(request, "request");
        Path versionDir = resolveVersionDir(request.versionId());
        Path versionJson = versionDir.resolve(request.versionId() + ".json");
        Path markerFile = versionDir.resolve(INSTALLED_MARKER_FILE_NAME);

        if (!Files.isRegularFile(versionJson) || !Files.isRegularFile(markerFile)) {
            return false;
        }
        try {
            if (Files.size(versionJson) <= 2L) {
                return false;
            }
            JsonElement versionParsed = JsonParser.parseString(Files.readString(versionJson, StandardCharsets.UTF_8));
            if (!versionParsed.isJsonObject()) {
                return false;
            }
            JsonElement markerParsed = JsonParser.parseString(Files.readString(markerFile, StandardCharsets.UTF_8));
            if (!markerParsed.isJsonObject()) {
                return false;
            }
            JsonObject marker = markerParsed.getAsJsonObject();
            if (!marker.has("schema_version") || marker.get("schema_version").getAsInt() != MARKER_SCHEMA_VERSION) {
                return false;
            }
            if (!Objects.equals(getString(marker, "version_id"), request.versionId())) {
                return false;
            }
            if (!Objects.equals(getString(marker, "mc_version"), request.mcVersion())) {
                return false;
            }
            if (!Objects.equals(getString(marker, "loader"), request.loader())) {
                return false;
            }
            return Objects.equals(getString(marker, "loader_version"), request.loaderVersion());
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    public InstallResult describeInstalled(InstallRequest request) {
        Path versionDir = resolveVersionDir(request.versionId());
        Path versionJson = versionDir.resolve(request.versionId() + ".json");
        return new InstallResult(
                request.versionId(),
                request.mcVersion(),
                request.loader(),
                request.loaderVersion(),
                sharedRoot,
                versionDir,
                versionJson,
                true
        );
    }

    @Override
    public InstallResult install(
            InstallRequest request,
            SharedResourceCoordinator.CancellationToken cancellation,
            Consumer<InstallProgress> progressConsumer
    ) throws Exception {
        Objects.requireNonNull(request, "request");
        Consumer<InstallProgress> reporter = progressConsumer != null ? progressConsumer : p -> {};

        Path versionDir = resolveVersionDir(request.versionId());
        Path versionJson = versionDir.resolve(request.versionId() + ".json");
        Path markerFile = versionDir.resolve(INSTALLED_MARKER_FILE_NAME);

        synchronized (repositoryLock) {
            checkCancelled(cancellation);

            // Remove any stale completion marker before mutating this version
            deleteQuietly(markerFile);
            Files.createDirectories(sharedRoot);

            reporter.accept(new InstallProgress(
                    SharedResourceCoordinator.PHASE_PREPARING,
                    0,
                    1,
                    "Refreshing shared repository for " + request.versionId()
            ));

            repository.refresh();
            checkCancelled(cancellation);

            DefaultCacheRepository cacheRepo = resolveCacheRepository();
            DefaultDependencyManager dependencyManager = new DefaultDependencyManager(
                    repository,
                    downloadProvider,
                    cacheRepo
            );

            GameInstanceID instanceId = new GameInstanceID(request.versionId());
            DefaultGameInstance existing = repository.getSnapshot().findInstance(instanceId);

            DefaultGameBuilder builder = existing != null
                    ? dependencyManager.newGameBuilder(existing)
                    : dependencyManager.newGameBuilder(instanceId);

            Task<?> rootTask;
            try {
                builder.component(GameComponentType.GAME, request.mcVersion());
                switch (request.loader()) {
                    case LOADER_VANILLA -> {
                        // Base Minecraft only
                    }
                    case LOADER_FABRIC -> builder.component(GameComponentType.FABRIC, request.loaderVersion());
                    case LOADER_NEOFORGE -> builder.component(GameComponentType.NEO_FORGE, request.loaderVersion());
                    default -> throw new RpcException(
                            RpcErrorCode.UNSUPPORTED_LOADER,
                            "Unsupported mod loader: '" + request.loader() + "' (supported: vanilla, fabric, neoforge)"
                    );
                }

                // Compose build + strict game completion verification so missing assets/libraries fail cleanly
                rootTask = builder.buildAsync().thenComposeAsync(() -> {
                    DefaultGameInstance committed = repository.getSnapshot().getInstance(instanceId);
                    return dependencyManager.checkGameCompletionAsync(
                            committed,
                            committed.getResolvedManifest(),
                            true
                    );
                });
            } catch (Throwable t) {
                try {
                    builder.close();
                } catch (Throwable suppressed) {
                    t.addSuppressed(suppressed);
                }
                deleteQuietly(markerFile);
                if (t instanceof RpcException rpc) {
                    throw rpc;
                }
                throw new RpcException(
                        RpcErrorCode.INSTALL_FAILED,
                        "Failed to prepare game installation for '" + request.versionId() + "': " + t.getMessage(),
                        t
                );
            }

            if (cancellation != null) {
                cancellation.onCancel(rootTask::cancel);
            }

            AtomicInteger completedItems = new AtomicInteger(0);
            AtomicInteger totalItems = new AtomicInteger(0);
            rootTask.addTaskListener(new TaskListener() {
                @Override
                public void onTaskStarted(Task<?> task, TaskStage.@Nullable Scope scope) {
                    String phase = mapStageToPhase(scope);
                    String itemName = task.getName() != null ? task.getName().text() : request.versionId();
                    reporter.accept(new InstallProgress(
                            phase,
                            completedItems.get(),
                            Math.max(1, totalItems.get()),
                            itemName
                    ));
                }

                @Override
                public void onStageProgress(TaskStage.Scope scope, int completedDelta, int totalDelta) {
                    int done = completedItems.addAndGet(Math.max(0, completedDelta));
                    int total = totalItems.addAndGet(Math.max(0, totalDelta));
                    reporter.accept(new InstallProgress(
                            mapStageToPhase(scope),
                            done,
                            Math.max(done, total),
                            describeStage(scope.stage(), request.versionId())
                    ));
                }
            });

            try {
                rootTask.run();
                checkCancelled(cancellation);

                if (!Files.isRegularFile(versionJson)) {
                    throw new RpcException(
                            RpcErrorCode.INSTALL_FAILED,
                            "Installation completed without producing version manifest: " + versionJson
                    );
                }

                reporter.accept(new InstallProgress(
                        SharedResourceCoordinator.PHASE_COMMITTING,
                        Math.max(1, completedItems.get()),
                        Math.max(1, totalItems.get()),
                        "Writing completion marker for " + request.versionId()
                ));

                writeInstalledMarkerAtomic(versionDir, request);

                return new InstallResult(
                        request.versionId(),
                        request.mcVersion(),
                        request.loader(),
                        request.loaderVersion(),
                        sharedRoot,
                        versionDir,
                        versionJson,
                        false
                );
            } catch (CancellationException e) {
                deleteQuietly(markerFile);
                throw e;
            } catch (InterruptedException e) {
                rootTask.cancel();
                deleteQuietly(markerFile);
                Thread.currentThread().interrupt();
                throw new CancellationException("Game installation interrupted");
            } catch (RpcException e) {
                deleteQuietly(markerFile);
                throw e;
            } catch (Throwable t) {
                deleteQuietly(markerFile);
                if (rootTask.isCancelled() || (cancellation != null && cancellation.isCancelled())) {
                    throw new CancellationException("Game installation cancelled");
                }
                String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                throw new RpcException(
                        RpcErrorCode.INSTALL_FAILED,
                        "Game installation failed for '" + request.versionId() + "': " + msg,
                        t
                );
            }
        }
    }

    private Path resolveVersionDir(String versionId) {
        Path versionsRoot = sharedRoot.resolve("versions").toAbsolutePath().normalize();
        Path resolved = versionsRoot.resolve(versionId).toAbsolutePath().normalize();
        if (!resolved.startsWith(versionsRoot) || !versionsRoot.equals(resolved.getParent())) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "version_id escapes shared versions directory: '" + versionId + "'"
            );
        }
        return resolved;
    }

    private DefaultCacheRepository resolveCacheRepository() {
        CacheRepository global = CacheRepository.getInstance();
        if (global instanceof DefaultCacheRepository dcr && dcr.getCommonDirectory() != null) {
            return dcr;
        }
        DefaultCacheRepository created = new DefaultCacheRepository(cacheDir);
        CacheRepository.setInstance(created);
        return created;
    }

    private void writeInstalledMarkerAtomic(Path versionDir, InstallRequest request) throws IOException {
        Files.createDirectories(versionDir);
        JsonObject marker = new JsonObject();
        marker.addProperty("schema_version", MARKER_SCHEMA_VERSION);
        marker.addProperty("version_id", request.versionId());
        marker.addProperty("mc_version", request.mcVersion());
        marker.addProperty("loader", request.loader());
        if (request.loaderVersion() != null) {
            marker.addProperty("loader_version", request.loaderVersion());
        } else {
            marker.add("loader_version", com.google.gson.JsonNull.INSTANCE);
        }
        marker.addProperty("installed_at", Instant.now(clock).toString());

        byte[] bytes = (PRETTY_GSON.toJson(marker) + "\n").getBytes(StandardCharsets.UTF_8);
        Path target = versionDir.resolve(INSTALLED_MARKER_FILE_NAME);
        Path tmp = versionDir.resolve(INSTALLED_MARKER_FILE_NAME + "." + UUID.randomUUID() + ".tmp");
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

    private static String mapStageToPhase(TaskStage.@Nullable Scope scope) {
        if (scope == null) {
            return SharedResourceCoordinator.PHASE_DOWNLOADING;
        }
        TaskStage stage = scope.stage();
        if (stage == InstallStage.ASSETS || stage == InstallStage.LIBRARIES || stage instanceof InstallStage.Component) {
            return SharedResourceCoordinator.PHASE_DOWNLOADING;
        }
        return SharedResourceCoordinator.PHASE_VERIFYING;
    }

    private static String describeStage(TaskStage stage, String fallback) {
        if (stage == InstallStage.ASSETS) {
            return "assets";
        }
        if (stage == InstallStage.LIBRARIES) {
            return "libraries";
        }
        if (stage instanceof InstallStage.Component comp) {
            return comp.type().getPatchId() + ":" + comp.version();
        }
        return fallback;
    }

    private static String getString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            return null;
        }
        return el.getAsString();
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

    private static void checkCancelled(SharedResourceCoordinator.CancellationToken cancellation) {
        if (cancellation != null) {
            cancellation.throwIfCancelled();
        } else if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Game installation interrupted");
        }
    }

    @NotNullByDefault
    private static final class SharedGameRepository extends DefaultGameRepository {
        SharedGameRepository(Path baseDirectory) {
            super(baseDirectory);
        }

        @Override
        protected DefaultGameRepositoryLayout createLayout(Path baseDirectory) {
            return new DefaultGameRepositoryLayout(baseDirectory);
        }

        @Override
        protected DefaultGameInstance createInstance(
                DefaultGameRepositorySnapshot snapshot,
                GameInstanceID id,
                GameInstanceManifest manifest,
                @Nullable Path manifestFile) {
            return new SharedGameInstance(snapshot, id, manifest, manifestFile);
        }
    }

    @NotNullByDefault
    private static final class SharedGameInstance extends DefaultGameInstance {
        SharedGameInstance(
                DefaultGameRepositorySnapshot snapshot,
                GameInstanceID id,
                GameInstanceManifest manifest,
                @Nullable Path manifestFile) {
            super(snapshot, id, manifest, manifestFile);
        }

        private SharedGameInstance(
                DefaultGameRepositorySnapshot snapshot,
                GameInstanceID id,
                GameInstanceManifest manifest,
                SharedGameInstance shareSession) {
            super(snapshot, id, manifest, shareSession);
        }

        @Override
        protected DefaultGameInstance withNewSnapshot(DefaultGameRepositorySnapshot newSnapshot) {
            return new SharedGameInstance(newSnapshot, id, manifest, this);
        }

        @Override
        protected DefaultGameInstance withManifest(DefaultGameRepositorySnapshot newSnapshot, GameInstanceManifest manifest) {
            return new SharedGameInstance(newSnapshot, id, manifest, this);
        }
    }
}
