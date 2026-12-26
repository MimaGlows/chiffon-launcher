package dev.chiffon.launcher.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Resolves the launcher's mutable {@code <data_dir>} and its {@code data_dir_mode}
 * according to SPEC Section 3.2 and M1.2 precedence rules:
 * <ol>
 *   <li>CLI {@code --data-dir <path>} ({@code "explicit"})</li>
 *   <li>Environment variable {@code CHIFFON_DATA_DIR} ({@code "explicit"})</li>
 *   <li>Windows default: probe {@code <appRoot>/data} by creating &amp; deleting a temporary probe file
 *       -&gt; writable: {@code "portable"}, otherwise fallback to {@code %LOCALAPPDATA%\ChiffonLauncher}
 *       ({@code "appdata"})</li>
 *   <li>macOS default: {@code ~/Library/Application Support/ChiffonLauncher} ({@code "app_support"})</li>
 * </ol>
 */
public final class DataDirectoryResolver {
    public static final String MODE_EXPLICIT = "explicit";
    public static final String MODE_PORTABLE = "portable";
    public static final String MODE_APPDATA = "appdata";
    public static final String MODE_APP_SUPPORT = "app_support";
    public static final String APP_DIR_NAME = "ChiffonLauncher";

    public record Resolution(Path dataDir, String mode) {
        public Resolution {
            Objects.requireNonNull(dataDir, "dataDir");
            dataDir = dataDir.toAbsolutePath().normalize();
            Objects.requireNonNull(mode, "mode");
        }
    }

    @FunctionalInterface
    public interface WriteProbe {
        boolean isPortableDataDirWritable(Path portableDataDir);
    }

    private DataDirectoryResolver() {
    }

    public static Resolution resolve(String[] args) {
        Path appRoot = resolveDefaultAppRoot();
        Path userHome = Path.of(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
        return resolve(
                args,
                System.getenv(),
                System.getProperty("os.name", ""),
                appRoot,
                userHome,
                DataDirectoryResolver::probeDirectoryWritable
        );
    }

    public static Resolution resolve(
            String[] args,
            Map<String, String> env,
            String osName,
            Path appRoot,
            Path userHome
    ) {
        return resolve(args, env, osName, appRoot, userHome, DataDirectoryResolver::probeDirectoryWritable);
    }

    public static Resolution resolve(
            String[] args,
            Map<String, String> env,
            String osName,
            Path appRoot,
            Path userHome,
            WriteProbe writeProbe
    ) {
        Objects.requireNonNull(env, "env");
        Objects.requireNonNull(appRoot, "appRoot");
        Objects.requireNonNull(userHome, "userHome");
        Objects.requireNonNull(writeProbe, "writeProbe");

        String cliDataDir = extractCliOption(args, "--data-dir");
        if (cliDataDir != null && !cliDataDir.isBlank()) {
            return new Resolution(Path.of(cliDataDir.trim()).toAbsolutePath().normalize(), MODE_EXPLICIT);
        }

        String envDataDir = env.get("CHIFFON_DATA_DIR");
        if (envDataDir != null && !envDataDir.isBlank()) {
            return new Resolution(Path.of(envDataDir.trim()).toAbsolutePath().normalize(), MODE_EXPLICIT);
        }

        String lowerOs = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (lowerOs.contains("win")) {
            Path portableDataDir = appRoot.toAbsolutePath().normalize().resolve("data").normalize();
            if (writeProbe.isPortableDataDirWritable(portableDataDir)) {
                return new Resolution(portableDataDir, MODE_PORTABLE);
            }
            String localAppData = env.get("LOCALAPPDATA");
            Path base = (localAppData != null && !localAppData.isBlank())
                    ? Path.of(localAppData.trim())
                    : userHome.resolve("AppData").resolve("Local");
            return new Resolution(base.resolve(APP_DIR_NAME).toAbsolutePath().normalize(), MODE_APPDATA);
        }

        if (lowerOs.contains("mac")) {
            Path macDir = userHome.resolve("Library").resolve("Application Support").resolve(APP_DIR_NAME);
            return new Resolution(macDir.toAbsolutePath().normalize(), MODE_APP_SUPPORT);
        }

        // Non-MVP fallback (e.g., Linux development hosts)
        String xdgDataHome = env.get("XDG_DATA_HOME");
        Path base = (xdgDataHome != null && !xdgDataHome.isBlank())
                ? Path.of(xdgDataHome.trim())
                : userHome.resolve(".local").resolve("share");
        return new Resolution(base.resolve(APP_DIR_NAME).toAbsolutePath().normalize(), MODE_APP_SUPPORT);
    }

    /**
     * Verifies actual filesystem writability by creating and immediately deleting a temporary probe file
     * rather than relying on {@link Files#isWritable(Path)} alone.
     *
     * <p>If {@code portableDataDir} already exists as a directory, probes directly inside it.
     * If it does not exist yet, probes its parent directory ({@code appRoot}) so no empty
     * {@code ./data} directory is left behind if the check fails.
     */
    public static boolean probeDirectoryWritable(Path portableDataDir) {
        Objects.requireNonNull(portableDataDir, "portableDataDir");
        Path normalized = portableDataDir.toAbsolutePath().normalize();
        Path probeParent;
        if (Files.exists(normalized)) {
            if (!Files.isDirectory(normalized) || Files.isSymbolicLink(normalized)) {
                return false;
            }
            probeParent = normalized;
        } else {
            Path parent = normalized.getParent();
            if (parent == null || !Files.isDirectory(parent)) {
                return false;
            }
            probeParent = parent;
        }

        Path probeFile = probeParent.resolve(".chiffon-write-probe-" + UUID.randomUUID() + ".tmp");
        try {
            Files.createFile(probeFile);
            return true;
        } catch (IOException | SecurityException e) {
            return false;
        } finally {
            try {
                Files.deleteIfExists(probeFile);
            } catch (IOException | SecurityException ignored) {
                // Best-effort probe cleanup
            }
        }
    }

    public static String extractCliOption(String[] args, String optionName) {
        if (args == null || args.length == 0) {
            return null;
        }
        String prefix = optionName + "=";
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg == null) {
                continue;
            }
            if (optionName.equals(arg) && i + 1 < args.length) {
                return args[i + 1];
            }
            if (arg.startsWith(prefix)) {
                return arg.substring(prefix.length());
            }
        }
        return null;
    }

    private static Path resolveDefaultAppRoot() {
        String configuredRoot = System.getProperty("chiffon.app.root");
        if (configuredRoot != null && !configuredRoot.isBlank()) {
            return Path.of(configuredRoot.trim()).toAbsolutePath().normalize();
        }
        return Path.of("").toAbsolutePath().normalize();
    }
}
