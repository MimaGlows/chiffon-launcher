package dev.chiffon.launcher.adapter;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.chiffon.launcher.launch.LaunchLogRedactor;
import dev.chiffon.launcher.runtime.JavaRuntimeInspector;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Narrow isolation boundary for extracting native libraries and assembling Minecraft launch
 * command lines and environment variables via {@code HMCLCore}.
 *
 * <p><strong>Hard Boundaries (SPEC Section 5.2 &amp; M3.2):</strong>
 * <ul>
 *   <li>All {@code org.jackhuang.hmcl.*} types and exceptions MUST stay strictly inside
 *       {@code dev.chiffon.launcher.adapter}.</li>
 *   <li>The Java sidecar ONLY prepares a {@link LaunchSpec} and MUST NEVER call
 *       {@code ProcessBuilder.start()} to spawn the game process (detached spawning belongs to Rust).</li>
 *   <li>Implementations are strictly prohibited from using HMCL's {@code QuickPlayOption};
 *       QuickPlay multiplayer arguments must be validated via {@code ServerAddressParser} and
 *       appended directly as two separate list elements: {@code ["--quickPlayMultiplayer", address]}.</li>
 *   <li>{@code CHIFFON_LAUNCHER_MANAGED=1} MUST always be injected into {@link LaunchSpec#env()}.</li>
 * </ul>
 */
public interface GameLaunchAdapter {
    String CHIFFON_LAUNCHER_MANAGED_ENV = "CHIFFON_LAUNCHER_MANAGED";
    String CHIFFON_LAUNCHER_MANAGED_VALUE = "1";
    String QUICK_PLAY_MULTIPLAYER_FLAG = "--quickPlayMultiplayer";

    String AUTH_MODE_OFFLINE_DEV = "offline_dev";
    String AUTH_MODE_MSA = "msa";

    record LaunchAuth(
            String mode,
            String username,
            UUID uuid,
            String accessToken,
            String userType
    ) {
        public LaunchAuth {
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(username, "username");
            Objects.requireNonNull(uuid, "uuid");
            Objects.requireNonNull(accessToken, "accessToken");
            Objects.requireNonNull(userType, "userType");
        }

        @Override
        public String toString() {
            return "LaunchAuth[mode=" + mode
                    + ", username=" + username
                    + ", uuid=" + uuid
                    + ", accessToken=" + LaunchLogRedactor.REDACTED
                    + ", userType=" + userType + "]";
        }
    }

    record LaunchRequest(
            String stageId,
            String versionId,
            String mcVersion,
            Path instanceDir,
            JavaRuntimeInspector.JavaRuntimeInfo javaRuntime,
            LaunchAuth auth,
            String quickPlayAddress,
            Integer minMemoryMb,
            Integer maxMemoryMb,
            Integer width,
            Integer height,
            boolean fullscreen,
            List<String> extraJvmArgs,
            List<String> extraGameArgs
    ) {
        public LaunchRequest {
            Objects.requireNonNull(stageId, "stageId");
            Objects.requireNonNull(versionId, "versionId");
            Objects.requireNonNull(mcVersion, "mcVersion");
            Objects.requireNonNull(instanceDir, "instanceDir");
            Objects.requireNonNull(javaRuntime, "javaRuntime");
            Objects.requireNonNull(auth, "auth");
            extraJvmArgs = extraJvmArgs == null ? List.of() : List.copyOf(extraJvmArgs);
            extraGameArgs = extraGameArgs == null ? List.of() : List.copyOf(extraGameArgs);
        }
    }

    record LaunchSpec(
            String stageId,
            String versionId,
            String mcVersion,
            String executable,
            List<String> args,
            Map<String, String> env,
            Path workingDir,
            Path logFile,
            String quickPlayAddress
    ) {
        public LaunchSpec {
            Objects.requireNonNull(stageId, "stageId");
            Objects.requireNonNull(versionId, "versionId");
            Objects.requireNonNull(mcVersion, "mcVersion");
            Objects.requireNonNull(executable, "executable");
            args = List.copyOf(Objects.requireNonNull(args, "args"));
            env = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(env, "env")));
            Objects.requireNonNull(workingDir, "workingDir");
            Objects.requireNonNull(logFile, "logFile");
        }

        public JsonObject toJsonObject() {
            JsonObject obj = new JsonObject();
            obj.addProperty("stage_id", stageId);
            obj.addProperty("version_id", versionId);
            obj.addProperty("mc_version", mcVersion);
            obj.addProperty("executable", executable);

            JsonArray argsArr = new JsonArray();
            for (String arg : args) {
                argsArr.add(arg);
            }
            obj.add("args", argsArr);

            JsonObject envObj = new JsonObject();
            for (Map.Entry<String, String> entry : env.entrySet()) {
                envObj.addProperty(entry.getKey(), entry.getValue());
            }
            obj.add("env", envObj);

            obj.addProperty("working_dir", workingDir.toString());
            obj.addProperty("log_file", logFile.toString());
            if (quickPlayAddress == null) {
                obj.add("quick_play_address", JsonNull.INSTANCE);
            } else {
                obj.addProperty("quick_play_address", quickPlayAddress);
            }
            return obj;
        }

        @Override
        public String toString() {
            return "LaunchSpec[stageId=" + stageId
                    + ", versionId=" + versionId
                    + ", mcVersion=" + mcVersion
                    + ", executable=" + executable
                    + ", args=" + LaunchLogRedactor.redactArgs(args, null)
                    + ", workingDir=" + workingDir
                    + ", logFile=" + logFile
                    + ", quickPlayAddress=" + quickPlayAddress + "]";
        }
    }

    /**
     * Prepares natives and constructs the complete {@link LaunchSpec} without starting any child process.
     */
    LaunchSpec prepare(LaunchRequest request) throws Exception;
}
