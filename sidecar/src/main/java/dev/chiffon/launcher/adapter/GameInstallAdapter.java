package dev.chiffon.launcher.adapter;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.chiffon.launcher.shared.SharedResourceCoordinator;

import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Narrow isolation boundary for resolving and installing official Minecraft versions and mod loaders
 * (Vanilla / Fabric / NeoForge) via {@code HMCLCore}.
 *
 * <p><strong>Hard Boundary (SPEC Section 5.2):</strong>
 * All {@code org.jackhuang.hmcl.*} types, task schedulers, and exceptions MUST remain strictly encapsulated
 * behind this interface inside {@code dev.chiffon.launcher.adapter}. Under multi-source concurrency,
 * implementations must never execute {@code DefaultGameRepository.refresh()} concurrently on the same
 * repository instance; repository mutations and shared pool installations are serialized via keyed
 * single-flight coordination and a cross-version install mutex.
 */
public interface GameInstallAdapter {
    String LOADER_VANILLA = "vanilla";
    String LOADER_FABRIC = "fabric";
    String LOADER_NEOFORGE = "neoforge";
    String INSTALLED_MARKER_FILE_NAME = ".chiffon-installed.json";

    record InstallRequest(
            String versionId,
            String mcVersion,
            String loader,
            String loaderVersion,
            boolean force
    ) {
        public InstallRequest {
            Objects.requireNonNull(versionId, "versionId");
            Objects.requireNonNull(mcVersion, "mcVersion");
            Objects.requireNonNull(loader, "loader");
        }
    }

    record InstallProgress(
            String phase,
            int completed,
            int total,
            String currentItem
    ) {
        public InstallProgress {
            Objects.requireNonNull(phase, "phase");
        }
    }

    record InstallResult(
            String versionId,
            String mcVersion,
            String loader,
            String loaderVersion,
            Path sharedRoot,
            Path versionDir,
            Path versionJson,
            boolean alreadyInstalled
    ) {
        public InstallResult {
            Objects.requireNonNull(versionId, "versionId");
            Objects.requireNonNull(mcVersion, "mcVersion");
            Objects.requireNonNull(loader, "loader");
            Objects.requireNonNull(sharedRoot, "sharedRoot");
            Objects.requireNonNull(versionDir, "versionDir");
            Objects.requireNonNull(versionJson, "versionJson");
        }

        public JsonObject toJsonObject() {
            JsonObject obj = new JsonObject();
            obj.addProperty("version_id", versionId);
            obj.addProperty("mc_version", mcVersion);
            obj.addProperty("loader", loader);
            if (loaderVersion == null) {
                obj.add("loader_version", JsonNull.INSTANCE);
            } else {
                obj.addProperty("loader_version", loaderVersion);
            }
            obj.addProperty("shared_root", sharedRoot.toString());
            obj.addProperty("version_dir", versionDir.toString());
            obj.addProperty("version_json", versionJson.toString());
            obj.addProperty("already_installed", alreadyInstalled);
            return obj;
        }
    }

    /**
     * Checks whether the requested {@code versionId} has a valid completion marker ({@code .chiffon-installed.json})
     * and readable {@code <version_id>.json} under {@code <data_dir>/shared/versions/<version_id>/}.
     */
    boolean isInstalled(InstallRequest request);

    /**
     * Returns the resolved {@link InstallResult} for an already-installed version.
     */
    InstallResult describeInstalled(InstallRequest request);

    /**
     * Installs or repairs the requested Minecraft version + loader into the shared game repository.
     */
    InstallResult install(
            InstallRequest request,
            SharedResourceCoordinator.CancellationToken cancellation,
            Consumer<InstallProgress> progressConsumer
    ) throws Exception;
}
