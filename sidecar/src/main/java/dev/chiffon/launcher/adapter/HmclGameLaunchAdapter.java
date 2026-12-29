package dev.chiffon.launcher.adapter;

import dev.chiffon.launcher.launch.LaunchLogRedactor;
import dev.chiffon.launcher.runtime.RuntimeService;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffon.launcher.status.ServerAddressParser;
import org.jackhuang.hmcl.auth.AuthInfo;
import org.jackhuang.hmcl.game.DefaultGameInstance;
import org.jackhuang.hmcl.game.DefaultGameRepository;
import org.jackhuang.hmcl.game.DefaultGameRepositoryLayout;
import org.jackhuang.hmcl.game.DefaultGameRepositorySnapshot;
import org.jackhuang.hmcl.game.GameInstance;
import org.jackhuang.hmcl.game.GameInstanceID;
import org.jackhuang.hmcl.game.GameInstanceManifest;
import org.jackhuang.hmcl.game.LaunchManifestNormalizer;
import org.jackhuang.hmcl.game.LaunchOptions;
import org.jackhuang.hmcl.java.JavaInfo;
import org.jackhuang.hmcl.java.JavaRuntime;
import org.jackhuang.hmcl.launch.DefaultLauncher;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.platform.Architecture;
import org.jackhuang.hmcl.util.platform.CommandBuilder;
import org.jackhuang.hmcl.util.platform.ManagedProcess;
import org.jackhuang.hmcl.util.platform.NativePlatform;
import org.jackhuang.hmcl.util.platform.OperatingSystem;
import org.jackhuang.hmcl.util.platform.SystemInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@code HMCLCore}-backed implementation of {@link GameLaunchAdapter}.
 *
 * <p>Uses {@link DefaultLauncher} to decompress native libraries, extract {@code log4j2.xml},
 * and assemble the full JVM/game command line and environment variables WITHOUT calling
 * {@link ProcessBuilder#start()} or {@link DefaultLauncher#launch()}.
 *
 * <p><strong>Hard Boundaries:</strong>
 * <ul>
 *   <li>Explicitly disables HMCL's {@code QuickPlayOption} ({@code setQuickPlayOption(null)}).</li>
 *   <li>Validates any {@code quickPlayAddress} via {@link ServerAddressParser} and appends
 *       {@code ["--quickPlayMultiplayer", normalizedAddress]} as two independent list elements.</li>
 *   <li>Forces {@code CHIFFON_LAUNCHER_MANAGED=1} into the resulting environment map.</li>
 *   <li>Serializes repository refreshes and native extraction under {@link #repositoryLock}.</li>
 *   <li>Redacts {@code access_token} from every log line and exception message.</li>
 * </ul>
 */
public final class HmclGameLaunchAdapter implements GameLaunchAdapter {
    private static final String LAUNCHER_BRAND = "ChiffonLauncher";
    private static final DateTimeFormatter LOG_FILE_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private static final Method GENERATE_COMMAND_LINE_METHOD;
    private static final Method GENERATE_ENV_VARS_METHOD;

    static {
        try {
            GENERATE_COMMAND_LINE_METHOD = DefaultLauncher.class.getDeclaredMethod("generateCommandLine");
            GENERATE_COMMAND_LINE_METHOD.setAccessible(true);
            GENERATE_ENV_VARS_METHOD = DefaultLauncher.class.getDeclaredMethod("generateEnvVars");
            GENERATE_ENV_VARS_METHOD.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final Path sharedRoot;
    private final String sidecarVersion;
    private final Clock clock;
    private final LaunchGameRepository repository;
    private final Object repositoryLock = new Object();

    public HmclGameLaunchAdapter(Path sharedRoot, String sidecarVersion, Clock clock) {
        this.sharedRoot = Objects.requireNonNull(sharedRoot, "sharedRoot").toAbsolutePath().normalize();
        this.sidecarVersion = Objects.requireNonNull(sidecarVersion, "sidecarVersion");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.repository = new LaunchGameRepository(this.sharedRoot);
    }

    @Override
    public LaunchSpec prepare(LaunchRequest request) throws Exception {
        Objects.requireNonNull(request, "request");
        final String secretToken = request.auth().accessToken();

        String normalizedQuickPlay = null;
        if (request.quickPlayAddress() != null && !request.quickPlayAddress().isBlank()) {
            normalizedQuickPlay = ServerAddressParser.parse(request.quickPlayAddress()).normalized();
        }

        Path instanceDir = request.instanceDir().toAbsolutePath().normalize();
        try {
            Files.createDirectories(instanceDir);
        } catch (IOException e) {
            throw new RpcException(
                    RpcErrorCode.LAUNCH_PREPARE_FAILED,
                    "Failed to create instance directory '" + instanceDir + "': "
                            + LaunchLogRedactor.redactThrowableMessage(e, secretToken),
                    e
            );
        }

        synchronized (repositoryLock) {
            repository.setActiveRunDirectory(instanceDir);
            try {
                repository.refresh();

                GameInstanceID instanceId = new GameInstanceID(request.versionId());
                DefaultGameInstance instance = repository.getSnapshot().findInstance(instanceId);
                if (instance == null) {
                    throw new RpcException(
                            RpcErrorCode.GAME_NOT_INSTALLED,
                            "Game version '" + request.versionId() + "' not found in shared repository"
                    );
                }

                GameInstanceManifest launchManifest = LaunchManifestNormalizer.repairForLaunch(
                        instance.getResolvedManifest()
                );

                JavaRuntime hmclJava = buildHmclJavaRuntime(request);
                AuthInfo authInfo = new AuthInfo(
                        request.auth().username(),
                        request.auth().uuid(),
                        request.auth().accessToken(),
                        request.auth().userType(),
                        "{}"
                );

                LaunchOptions.Builder optionsBuilder = new LaunchOptions.Builder()
                        .setInstanceId(instanceId)
                        .setGameDir(instanceDir)
                        .setJava(hmclJava)
                        .setJavaExecutable(request.javaRuntime().executable())
                        .setVersionName(request.versionId())
                        .setProfileName(LAUNCHER_BRAND)
                        // DefaultLauncher#getConfigurations invokes options.getWidth().toString() / getHeight().toString()
                        .setWidth(request.width() != null ? request.width() : 0)
                        .setHeight(request.height() != null ? request.height() : 0)
                        .setFullscreen(request.fullscreen())
                        // Hard Boundary (SPEC §5.2): HMCL QuickPlayOption is explicitly disabled.
                        .setQuickPlayOption(null)
                        .setDaemon(false)
                        .setDisableAutoGameOptions(true)
                        .setNoGeneratedJVMArgs(false)
                        .setNoGeneratedOptimizingJVMArgs(false);

                if (request.minMemoryMb() != null) {
                    optionsBuilder.setMinMemory(request.minMemoryMb());
                }
                if (request.maxMemoryMb() != null) {
                    optionsBuilder.setMaxMemory(request.maxMemoryMb());
                }
                if (!request.extraJvmArgs().isEmpty()) {
                    optionsBuilder.setJavaArguments(request.extraJvmArgs());
                }
                if (!request.extraGameArgs().isEmpty()) {
                    optionsBuilder.setGameArguments(request.extraGameArgs());
                }

                Map<String, String> customEnv = new LinkedHashMap<>();
                customEnv.put(CHIFFON_LAUNCHER_MANAGED_ENV, CHIFFON_LAUNCHER_MANAGED_VALUE);
                optionsBuilder.setEnvironmentVariables(customEnv);

                LaunchOptions launchOptions = optionsBuilder.create();
                SpecOnlyDefaultLauncher launcher = new SpecOnlyDefaultLauncher(
                        instance,
                        launchManifest,
                        authInfo,
                        launchOptions,
                        sidecarVersion
                );

                PreparedCommand prepared = launcher.prepareSpec(secretToken);

                List<String> rawCommandLine = prepared.commandLine();
                if (rawCommandLine.isEmpty()) {
                    throw new RpcException(
                            RpcErrorCode.LAUNCH_PREPARE_FAILED,
                            "HMCLCore generated an empty launch command line for version '" + request.versionId() + "'"
                    );
                }
                for (String token : rawCommandLine) {
                    if (StringUtils.isBlank(token)) {
                        throw new RpcException(
                                RpcErrorCode.LAUNCH_PREPARE_FAILED,
                                "HMCLCore generated a blank argument in launch command line for version '"
                                        + request.versionId() + "'"
                        );
                    }
                }

                String executable = rawCommandLine.get(0);
                List<String> args = new ArrayList<>(rawCommandLine.size() + 2);
                args.addAll(rawCommandLine.subList(1, rawCommandLine.size()));

                if (normalizedQuickPlay != null) {
                    args.add(QUICK_PLAY_MULTIPLAYER_FLAG);
                    args.add(normalizedQuickPlay);
                }

                Map<String, String> env = new LinkedHashMap<>(prepared.envVars());
                // Force managed hook last so nothing can override it
                env.put(CHIFFON_LAUNCHER_MANAGED_ENV, CHIFFON_LAUNCHER_MANAGED_VALUE);

                Path logFile = instanceDir
                        .resolve("logs")
                        .resolve("chiffon-launch-" + LOG_FILE_TIMESTAMP.format(Instant.now(clock)) + ".log")
                        .toAbsolutePath()
                        .normalize();

                return new LaunchSpec(
                        request.stageId(),
                        request.versionId(),
                        request.mcVersion(),
                        executable,
                        args,
                        env,
                        instanceDir,
                        logFile,
                        normalizedQuickPlay
                );
            } catch (RpcException e) {
                throw new RpcException(
                        e.errorCode(),
                        LaunchLogRedactor.redactText(e.getMessage(), secretToken),
                        e.details(),
                        e.getCause()
                );
            } catch (Throwable t) {
                String sanitized = LaunchLogRedactor.redactThrowableMessage(t, secretToken);
                throw new RpcException(
                        RpcErrorCode.LAUNCH_PREPARE_FAILED,
                        "Failed to prepare game launch for version '" + request.versionId() + "': " + sanitized
                );
            } finally {
                repository.setActiveRunDirectory(null);
            }
        }
    }

    private static JavaRuntime buildHmclJavaRuntime(LaunchRequest request) {
        OperatingSystem os = SystemInfo.CURRENT_OS;
        Architecture arch = Architecture.parseArchName(request.javaRuntime().arch());
        if (arch == Architecture.UNKNOWN) {
            arch = SystemInfo.SYSTEM_ARCH;
        }
        NativePlatform platform = NativePlatform.of(os, arch);
        JavaInfo javaInfo = new JavaInfo(
                platform,
                request.javaRuntime().version(),
                request.javaRuntime().vendor()
        );
        boolean managed = RuntimeService.SOURCE_MANAGED.equals(request.javaRuntime().source());
        return JavaRuntime.of(request.javaRuntime().executable(), javaInfo, managed);
    }

    private record PreparedCommand(List<String> commandLine, Map<String, String> envVars) {
    }

    private static final class SpecOnlyDefaultLauncher extends DefaultLauncher {
        private final String launcherVersion;

        SpecOnlyDefaultLauncher(
                GameInstance instance,
                GameInstanceManifest manifest,
                AuthInfo authInfo,
                LaunchOptions options,
                String launcherVersion
        ) {
            super(instance, manifest, authInfo, options, null, false);
            this.launcherVersion = launcherVersion;
        }

        @Override
        protected Map<String, String> getConfigurations() {
            Map<String, String> res = new LinkedHashMap<>(super.getConfigurations());
            res.put("${launcher_name}", LAUNCHER_BRAND);
            res.put("${launcher_version}", launcherVersion);
            return res;
        }

        @Override
        public ManagedProcess launch() {
            throw new UnsupportedOperationException(
                    "Java sidecar must never spawn Minecraft processes directly; Rust GameProcessManager owns process creation."
            );
        }

        @SuppressWarnings("unchecked")
        PreparedCommand prepareSpec(String secretToken) throws IOException {
            Object commandRecord = invokeDeclared(GENERATE_COMMAND_LINE_METHOD, this, secretToken);
            Map<String, String> envVars = (Map<String, String>) invokeDeclared(GENERATE_ENV_VARS_METHOD, this, secretToken);

            CommandBuilder commandBuilder = (CommandBuilder) readRecordComponent(commandRecord, "commandLine", secretToken);
            Path tempNativeFolder = (Path) readRecordComponent(commandRecord, "tempNativeFolder", secretToken);
            Path javaNativeFolder = (Path) readRecordComponent(commandRecord, "javaNativeFolder", secretToken);

            List<String> rawCommandLine = commandBuilder.asList();

            if (tempNativeFolder != null) {
                Path nativeFolder = StringUtils.isBlank(options.getNativesDir())
                        ? instance.getNativeDirectory(options.getJava().getPlatform())
                        : Path.of(options.getNativesDir());
                Files.deleteIfExists(tempNativeFolder);
                Files.createSymbolicLink(tempNativeFolder, nativeFolder.toAbsolutePath());
            }

            if (!options.isUseCustomNatives()) {
                decompressNatives(javaNativeFolder);
            }

            boolean needsLog4jConfig = rawCommandLine.stream()
                    .anyMatch(arg -> arg != null && arg.startsWith("-Dlog4j.configurationFile="));
            if (needsLog4jConfig) {
                extractLog4jConfigurationFile();
            }

            return new PreparedCommand(rawCommandLine, envVars);
        }

        private static Object invokeDeclared(Method method, Object target, String secretToken) throws IOException {
            try {
                return method.invoke(target);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException io) {
                    throw new IOException(LaunchLogRedactor.redactThrowableMessage(io, secretToken));
                }
                if (cause instanceof RuntimeException re) {
                    throw new IllegalStateException(LaunchLogRedactor.redactThrowableMessage(re, secretToken));
                }
                throw new IOException("HMCLCore invocation failed: "
                        + LaunchLogRedactor.redactThrowableMessage(cause != null ? cause : e, secretToken));
            } catch (ReflectiveOperationException e) {
                throw new IOException("Failed to invoke HMCLCore DefaultLauncher method " + method.getName()
                        + ": " + LaunchLogRedactor.redactThrowableMessage(e, secretToken));
            }
        }

        private static Object readRecordComponent(Object recordInstance, String componentName, String secretToken) throws IOException {
            try {
                Method accessor = recordInstance.getClass().getDeclaredMethod(componentName);
                accessor.setAccessible(true);
                return accessor.invoke(recordInstance);
            } catch (ReflectiveOperationException e) {
                throw new IOException("Failed to read HMCLCore Command." + componentName
                        + ": " + LaunchLogRedactor.redactThrowableMessage(e, secretToken));
            }
        }
    }

    @NotNullByDefault
    private static final class LaunchGameRepository extends DefaultGameRepository {
        private volatile @Nullable Path activeRunDirectory;

        LaunchGameRepository(Path baseDirectory) {
            super(baseDirectory);
        }

        void setActiveRunDirectory(@Nullable Path runDirectory) {
            this.activeRunDirectory = runDirectory;
        }

        Path resolveRunDirectory() {
            Path current = this.activeRunDirectory;
            return current != null ? current : getBaseDirectory();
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
            return new LaunchGameInstance(snapshot, id, manifest, manifestFile, this);
        }
    }

    @NotNullByDefault
    private static final class LaunchGameInstance extends DefaultGameInstance {
        private final LaunchGameRepository launchRepository;

        LaunchGameInstance(
                DefaultGameRepositorySnapshot snapshot,
                GameInstanceID id,
                GameInstanceManifest manifest,
                @Nullable Path manifestFile,
                LaunchGameRepository launchRepository) {
            super(snapshot, id, manifest, manifestFile);
            this.launchRepository = launchRepository;
        }

        private LaunchGameInstance(
                DefaultGameRepositorySnapshot snapshot,
                GameInstanceID id,
                GameInstanceManifest manifest,
                LaunchGameInstance shareSession) {
            super(snapshot, id, manifest, shareSession);
            this.launchRepository = shareSession.launchRepository;
        }

        @Override
        public Path getRunDirectory() {
            return launchRepository.resolveRunDirectory();
        }

        @Override
        protected DefaultGameInstance withNewSnapshot(DefaultGameRepositorySnapshot newSnapshot) {
            return new LaunchGameInstance(newSnapshot, id, manifest, this);
        }

        @Override
        protected DefaultGameInstance withManifest(DefaultGameRepositorySnapshot newSnapshot, GameInstanceManifest manifest) {
            return new LaunchGameInstance(newSnapshot, id, manifest, this);
        }
    }
}
