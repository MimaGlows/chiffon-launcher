package dev.chiffon.launcher.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Atomic, thread-safe JSON store for minimal launcher settings at {@code <data_dir>/config.json}.
 *
 * <p>Contracts:
 * <ul>
 *   <li>Only implements {@code schema_version: 1} and {@code java_overrides} ({@code Map<String, String>},
 *       keyed by Java major version string such as {@code "21"} or {@code "25"}).</li>
 *   <li>Protected by a {@link ReentrantReadWriteLock}.</li>
 *   <li>Missing {@code config.json} is treated as an empty configuration without writing to disk.</li>
 *   <li>Malformed JSON, unsupported {@code schema_version}, invalid field types, or symlink/directory
 *       raise {@code IO_ERROR} and NEVER silently overwrite the file.</li>
 *   <li>Writes use same-directory temp file {@code config.json.<uuid>.tmp} -&gt; {@code FileChannel.force(true)}
 *       -&gt; {@code ATOMIC_MOVE + REPLACE_EXISTING} (falling back to {@code REPLACE_EXISTING} only on
 *       {@link AtomicMoveNotSupportedException}).</li>
 * </ul>
 */
public final class LauncherConfigStore {
    public static final int SCHEMA_VERSION = 1;
    public static final String FILE_NAME = "config.json";

    private static final Gson PRETTY_GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .serializeNulls()
            .setPrettyPrinting()
            .create();

    public record LauncherConfig(int schemaVersion, Map<String, String> javaOverrides) {
        public LauncherConfig {
            Objects.requireNonNull(javaOverrides, "javaOverrides");
            javaOverrides = Collections.unmodifiableMap(new LinkedHashMap<>(javaOverrides));
        }

        public static LauncherConfig empty() {
            return new LauncherConfig(SCHEMA_VERSION, Map.of());
        }
    }

    private final Path dataDir;
    private final Path configFile;
    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();

    public LauncherConfigStore(Path dataDir) {
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir").toAbsolutePath().normalize();
        this.configFile = this.dataDir.resolve(FILE_NAME);
    }

    public Path dataDir() {
        return dataDir;
    }

    public Path configFile() {
        return configFile;
    }

    public LauncherConfig load() {
        rwLock.readLock().lock();
        try {
            return loadUnlocked();
        } finally {
            rwLock.readLock().unlock();
        }
    }

    public Optional<String> getJavaOverride(int major) {
        String key = Integer.toString(major);
        rwLock.readLock().lock();
        try {
            return Optional.ofNullable(loadUnlocked().javaOverrides().get(key));
        } finally {
            rwLock.readLock().unlock();
        }
    }

    public LauncherConfig setJavaOverride(int major, String normalizedPathOrNull) {
        String key = Integer.toString(major);
        rwLock.writeLock().lock();
        try {
            LauncherConfig current = loadUnlocked();
            Map<String, String> next = new LinkedHashMap<>(current.javaOverrides());
            if (normalizedPathOrNull == null) {
                next.remove(key);
            } else {
                if (normalizedPathOrNull.isBlank()) {
                    throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Java override path must not be blank");
                }
                next.put(key, normalizedPathOrNull);
            }
            LauncherConfig updated = new LauncherConfig(SCHEMA_VERSION, next);
            saveUnlocked(updated);
            return updated;
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    private LauncherConfig loadUnlocked() {
        if (!Files.exists(configFile)) {
            return LauncherConfig.empty();
        }
        if (Files.isDirectory(configFile) || Files.isSymbolicLink(configFile)) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "config.json is not a regular file: " + configFile
            );
        }

        String raw;
        try {
            raw = Files.readString(configFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Failed to read config.json: " + e.getMessage(),
                    e
            );
        }

        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(raw);
        } catch (JsonParseException e) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Corrupt config.json (invalid JSON): " + e.getMessage(),
                    e
            );
        }

        if (!parsed.isJsonObject()) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt config.json: root must be a JSON object");
        }

        JsonObject root = parsed.getAsJsonObject();
        int schemaVersion = requireIntField(root, "schema_version");
        if (schemaVersion != SCHEMA_VERSION) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Unsupported config.json schema_version: " + schemaVersion + " (expected " + SCHEMA_VERSION + ")"
            );
        }

        Map<String, String> overrides = new LinkedHashMap<>();
        JsonElement overridesEl = root.get("java_overrides");
        if (overridesEl != null && !overridesEl.isJsonNull()) {
            if (!overridesEl.isJsonObject()) {
                throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt config.json: 'java_overrides' must be a JSON object");
            }
            for (Map.Entry<String, JsonElement> entry : overridesEl.getAsJsonObject().entrySet()) {
                String k = entry.getKey();
                if (k == null || !k.matches("^[0-9]{1,3}$")) {
                    throw new RpcException(
                            RpcErrorCode.IO_ERROR,
                            "Corrupt config.json: invalid java_overrides key '" + k + "'"
                    );
                }
                JsonElement v = entry.getValue();
                if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString()) {
                    throw new RpcException(
                            RpcErrorCode.IO_ERROR,
                            "Corrupt config.json: java_overrides['" + k + "'] must be a string"
                    );
                }
                String pathStr = v.getAsString();
                if (pathStr.isBlank()) {
                    throw new RpcException(
                            RpcErrorCode.IO_ERROR,
                            "Corrupt config.json: java_overrides['" + k + "'] must not be blank"
                    );
                }
                overrides.put(k, pathStr);
            }
        }

        return new LauncherConfig(schemaVersion, overrides);
    }

    private void saveUnlocked(LauncherConfig config) {
        JsonObject root = new JsonObject();
        root.addProperty("schema_version", SCHEMA_VERSION);
        JsonObject overridesObj = new JsonObject();
        for (Map.Entry<String, String> entry : config.javaOverrides().entrySet()) {
            overridesObj.addProperty(entry.getKey(), entry.getValue());
        }
        root.add("java_overrides", overridesObj);

        byte[] bytes = (PRETTY_GSON.toJson(root) + "\n").getBytes(StandardCharsets.UTF_8);
        Path tmpFile = null;
        try {
            Files.createDirectories(dataDir);
            tmpFile = dataDir.resolve(FILE_NAME + "." + UUID.randomUUID() + ".tmp");
            try (FileChannel channel = FileChannel.open(
                    tmpFile,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE
            )) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(tmpFile, configFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpFile, configFile, StandardCopyOption.REPLACE_EXISTING);
            }
            tmpFile = null;
        } catch (IOException e) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Failed to persist config.json: " + e.getMessage(),
                    e
            );
        } finally {
            if (tmpFile != null) {
                try {
                    Files.deleteIfExists(tmpFile);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static int requireIntField(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt config.json: missing integer field '" + key + "'");
        }
        try {
            double d = el.getAsDouble();
            int i = el.getAsInt();
            if (Double.isNaN(d) || Double.isInfinite(d) || d != i) {
                throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt config.json: invalid integer field '" + key + "'");
            }
            return i;
        } catch (NumberFormatException e) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt config.json: invalid integer field '" + key + "'", e);
        }
    }
}
