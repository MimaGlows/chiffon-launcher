package dev.chiffon.launcher.sidecar;

import dev.chiffon.launcher.storage.DataDirectoryResolver;
import dev.chiffon.launcher.sync.SyncService;
import org.jackhuang.hmcl.download.DefaultCacheRepository;
import org.jackhuang.hmcl.util.CacheRepository;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

/**
 * Entry point for the Chiffon Launcher headless Java sidecar.
 *
 * <p>Initialization invariants (SPEC Section 5.2 &amp; Section 8.4):
 * <ol>
 *   <li>Capture raw {@link FileDescriptor#out} on the very first line for the dedicated NDJSON JSON-RPC writer,
 *       and immediately redirect {@link System#out} to {@link System#err}.</li>
 *   <li>Require {@code -Dhmcl.headless=true}.</li>
 *   <li>Resolve {@code <data_dir>} and {@code data_dir_mode} via {@link DataDirectoryResolver}.</li>
 *   <li>Initialize {@link CacheRepository#setInstance} with a managed {@link DefaultCacheRepository}
 *       (defaulting to {@code <data_dir>/cache/hmcl}, preserving explicit {@code --cache-dir} override)
 *       before invoking any other {@code HMCLCore} API.</li>
 *   <li>Exit cleanly on {@code stdin} EOF or {@code system.shutdown}, cancelling in-flight tasks
 *       (respecting {@code COMMITTING}) and waiting up to 3 seconds before terminating.</li>
 * </ol>
 */
public final class SidecarMain {
    public static final String SIDECAR_VERSION = "0.1.0-SNAPSHOT";

    private SidecarMain() {
    }

    public static void main(String[] args) {
        // Invariant 1: Take over System.out on the very first line before any library can print to stdout.
        final Writer rpcOut = new BufferedWriter(
                new OutputStreamWriter(
                        new BufferedOutputStream(new FileOutputStream(FileDescriptor.out)),
                        StandardCharsets.UTF_8
                )
        );
        System.setOut(System.err);

        if (!Boolean.getBoolean("hmcl.headless")) {
            System.err.println("[chiffon-sidecar] FATAL: sidecar must be launched with -Dhmcl.headless=true");
            System.exit(2);
            return;
        }

        DataDirectoryResolver.Resolution dataDirResolution = DataDirectoryResolver.resolve(args);
        Path dataDir = dataDirResolution.dataDir();
        String dataDirMode = dataDirResolution.mode();
        Path cacheDir = resolveCacheDirectory(args, dataDir);
        int maxConcurrentSyncs = resolveMaxConcurrentSyncs(args);

        // Invariant 2: Bind HMCLCore's global CacheRepository to our managed cache directory before any HMCLCore call.
        CacheRepository.setInstance(new DefaultCacheRepository(cacheDir));

        System.err.println("[chiffon-sidecar] Ready (version=" + SIDECAR_VERSION
                + ", java=" + System.getProperty("java.version")
                + ", dataDir=" + dataDir
                + ", dataDirMode=" + dataDirMode
                + ", cacheDir=" + cacheDir
                + ", maxConcurrentSyncs=" + maxConcurrentSyncs + ")");

        JsonRpcServer server = new JsonRpcServer(
                SIDECAR_VERSION,
                dataDir,
                dataDirMode,
                cacheDir,
                rpcOut,
                maxConcurrentSyncs
        );
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                boolean shouldShutdown = server.processLine(line);
                if (shouldShutdown) {
                    System.err.println("[chiffon-sidecar] Shutdown requested via JSON-RPC; waiting for active tasks.");
                    break;
                }
            }
            if (line == null) {
                System.err.println("[chiffon-sidecar] stdin EOF reached; initiating graceful shutdown.");
                server.initiateShutdown();
            }
            boolean drained = server.awaitShutdown(SyncService.DEFAULT_SHUTDOWN_WAIT_MS);
            if (!drained) {
                System.err.println("[chiffon-sidecar] Active tasks did not finish within "
                        + SyncService.DEFAULT_SHUTDOWN_WAIT_MS + "ms; exiting.");
            }
        } catch (IOException e) {
            System.err.println("[chiffon-sidecar] IO error while reading stdin: " + e.getMessage());
            server.initiateShutdown();
            server.awaitShutdown(SyncService.DEFAULT_SHUTDOWN_WAIT_MS);
            System.exit(1);
        } finally {
            try {
                rpcOut.flush();
            } catch (IOException ignored) {
            }
        }
    }

    public static Path resolveCacheDirectory(String[] args, Path dataDir) {
        String cliCacheDir = DataDirectoryResolver.extractCliOption(args, "--cache-dir");
        if (cliCacheDir != null && !cliCacheDir.isBlank()) {
            return Path.of(cliCacheDir.trim()).toAbsolutePath().normalize();
        }
        String sysProp = System.getProperty("chiffon.cache.dir");
        if (sysProp != null && !sysProp.isBlank()) {
            return Path.of(sysProp.trim()).toAbsolutePath().normalize();
        }
        String env = System.getenv("CHIFFON_CACHE_DIR");
        if (env != null && !env.isBlank()) {
            return Path.of(env.trim()).toAbsolutePath().normalize();
        }
        return dataDir.resolve("cache").resolve("hmcl").toAbsolutePath().normalize();
    }

    public static int resolveMaxConcurrentSyncs(String[] args) {
        return resolveMaxConcurrentSyncs(args, System.getenv());
    }

    public static int resolveMaxConcurrentSyncs(String[] args, Map<String, String> env) {
        String cliVal = DataDirectoryResolver.extractCliOption(args, "--max-concurrent-syncs");
        if (cliVal != null && !cliVal.isBlank()) {
            try {
                return SyncService.clampMaxConcurrentSyncs(Integer.parseInt(cliVal.trim()));
            } catch (NumberFormatException e) {
                System.err.println("[chiffon-sidecar] Ignoring invalid --max-concurrent-syncs value '" + cliVal + "'");
            }
        }
        if (env != null) {
            String envVal = env.get("CHIFFON_MAX_CONCURRENT_SYNCS");
            if (envVal != null && !envVal.isBlank()) {
                try {
                    return SyncService.clampMaxConcurrentSyncs(Integer.parseInt(envVal.trim()));
                } catch (NumberFormatException e) {
                    System.err.println("[chiffon-sidecar] Ignoring invalid CHIFFON_MAX_CONCURRENT_SYNCS value '" + envVal + "'");
                }
            }
        }
        return SyncService.DEFAULT_MAX_CONCURRENT_SYNCS;
    }
}
