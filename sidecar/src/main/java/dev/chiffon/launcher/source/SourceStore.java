package dev.chiffon.launcher.source;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffonupdater.core.crypto.Ed25519Keys;
import dev.chiffonupdater.core.crypto.HashUtil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * Atomic, thread-safe JSON store for subscribed sources at {@code <data_dir>/sources.json}.
 *
 * <p>Contracts:
 * <ul>
 *   <li>Protected by a {@link ReentrantReadWriteLock} for safe concurrent reads and atomic read-modify-write updates.</li>
 *   <li>Missing {@code sources.json} is treated as a valid empty list without writing to disk.</li>
 *   <li>Malformed JSON, unsupported {@code schema_version}, or corrupt records raise {@code IO_ERROR}
 *       and NEVER overwrite or clear the existing file.</li>
 *   <li>Writes use same-directory temp file {@code sources.json.<uuid>.tmp} -&gt; {@code FileChannel.force(true)}
 *       -&gt; {@code ATOMIC_MOVE + REPLACE_EXISTING} (falling back to {@code REPLACE_EXISTING} only on
 *       {@link AtomicMoveNotSupportedException}).</li>
 * </ul>
 */
public final class SourceStore {
    public static final int SCHEMA_VERSION = 1;
    public static final String FILE_NAME = "sources.json";

    private static final Gson PRETTY_GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .serializeNulls()
            .setPrettyPrinting()
            .create();

    private final Path dataDir;
    private final Path storeFile;
    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();

    public SourceStore(Path dataDir) {
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir").toAbsolutePath().normalize();
        this.storeFile = this.dataDir.resolve(FILE_NAME);
    }

    public Path dataDir() {
        return dataDir;
    }

    public Path storeFile() {
        return storeFile;
    }

    /**
     * Runs a read operation while holding the shared read lock, serialized against atomic
     * {@code source.trust} / {@code source.remove} write-lock operations.
     */
    public <T> T withReadLock(Supplier<T> action) {
        Objects.requireNonNull(action, "action");
        rwLock.readLock().lock();
        try {
            return action.get();
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /**
     * Runs a multi-step read-modify-write operation while holding the exclusive write lock.
     * Reentrant for nested {@link #loadAll()} and {@link #saveAll(List)} calls on the same thread.
     */
    public <T> T withWriteLock(Supplier<T> action) {
        Objects.requireNonNull(action, "action");
        rwLock.writeLock().lock();
        try {
            return action.get();
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    public List<SourceRecord> loadAll() {
        rwLock.readLock().lock();
        try {
            return loadAllUnlocked();
        } finally {
            rwLock.readLock().unlock();
        }
    }

    private List<SourceRecord> loadAllUnlocked() {
        if (!Files.exists(storeFile)) {
            return List.of();
        }
        if (Files.isDirectory(storeFile) || Files.isSymbolicLink(storeFile)) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "sources.json is not a regular file: " + storeFile
            );
        }

        String raw;
        try {
            raw = Files.readString(storeFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Failed to read sources.json: " + e.getMessage(),
                    e
            );
        }

        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(raw);
        } catch (JsonParseException e) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Corrupt sources.json (invalid JSON): " + e.getMessage(),
                    e
            );
        }

        if (!parsed.isJsonObject()) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt sources.json: root must be a JSON object");
        }

        JsonObject root = parsed.getAsJsonObject();
        int schemaVersion = requireIntField(root, "schema_version");
        if (schemaVersion != SCHEMA_VERSION) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Unsupported sources.json schema_version: " + schemaVersion + " (expected " + SCHEMA_VERSION + ")"
            );
        }

        JsonElement stagesEl = root.get("stages");
        if (stagesEl == null || !stagesEl.isJsonArray()) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt sources.json: 'stages' must be an array");
        }

        JsonArray stagesArr = stagesEl.getAsJsonArray();
        List<SourceRecord> records = new ArrayList<>(stagesArr.size());
        Set<String> seenStageIds = new LinkedHashSet<>();
        Set<String> seenPackIds = new LinkedHashSet<>();

        for (int i = 0; i < stagesArr.size(); i++) {
            JsonElement item = stagesArr.get(i);
            if (!item.isJsonObject()) {
                throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt sources.json: stages[" + i + "] must be an object");
            }
            SourceRecord record = parseRecord(item.getAsJsonObject(), i);
            if (!seenStageIds.add(record.stageId())) {
                throw new RpcException(
                        RpcErrorCode.IO_ERROR,
                        "Corrupt sources.json: duplicate stage_id '" + record.stageId() + "'"
                );
            }
            if (!seenPackIds.add(record.packId())) {
                throw new RpcException(
                        RpcErrorCode.IO_ERROR,
                        "Corrupt sources.json: duplicate pack_id '" + record.packId() + "'"
                );
            }
            records.add(record);
        }
        return List.copyOf(records);
    }

    public Optional<SourceRecord> findByPackId(String packId) {
        if (packId == null) {
            return Optional.empty();
        }
        rwLock.readLock().lock();
        try {
            for (SourceRecord record : loadAllUnlocked()) {
                if (packId.equals(record.packId())) {
                    return Optional.of(record);
                }
            }
            return Optional.empty();
        } finally {
            rwLock.readLock().unlock();
        }
    }

    public Optional<SourceRecord> findByStageId(String stageId) {
        if (stageId == null) {
            return Optional.empty();
        }
        rwLock.readLock().lock();
        try {
            for (SourceRecord record : loadAllUnlocked()) {
                if (stageId.equals(record.stageId())) {
                    return Optional.of(record);
                }
            }
            return Optional.empty();
        } finally {
            rwLock.readLock().unlock();
        }
    }

    /**
     * Atomically updates a single stage's sync metadata inside the write lock.
     * Must ONLY be called when a sync task finishes with {@code COMPLETED}.
     */
    public Optional<SourceRecord> updateSyncMetadata(
            String stageId,
            String lastKnownVersion,
            String lastSyncedVersion,
            String mcVersion,
            String loader,
            String loaderVersion,
            String updatedAt
    ) {
        Objects.requireNonNull(stageId, "stageId");
        Objects.requireNonNull(lastKnownVersion, "lastKnownVersion");
        Objects.requireNonNull(updatedAt, "updatedAt");
        rwLock.writeLock().lock();
        try {
            List<SourceRecord> existing = loadAllUnlocked();
            List<SourceRecord> updated = new ArrayList<>(existing.size());
            SourceRecord matched = null;
            for (SourceRecord rec : existing) {
                if (stageId.equals(rec.stageId())) {
                    matched = new SourceRecord(
                            rec.stageId(),
                            rec.type(),
                            rec.displayName(),
                            rec.packId(),
                            rec.releaseUrl(),
                            rec.stageUrl(),
                            rec.publicKey(),
                            rec.publicKeyFingerprint(),
                            mcVersion != null ? mcVersion : rec.mcVersion(),
                            loader != null ? loader : rec.loader(),
                            loaderVersion != null ? loaderVersion : rec.loaderVersion(),
                            lastKnownVersion,
                            lastSyncedVersion,
                            rec.addedAt(),
                            updatedAt
                    );
                    updated.add(matched);
                } else {
                    updated.add(rec);
                }
            }
            if (matched == null) {
                return Optional.empty();
            }
            saveAllUnlocked(updated);
            return Optional.of(matched);
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    public void saveAll(List<SourceRecord> records) {
        Objects.requireNonNull(records, "records");
        rwLock.writeLock().lock();
        try {
            saveAllUnlocked(records);
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    private void saveAllUnlocked(List<SourceRecord> records) {
        JsonObject root = new JsonObject();
        root.addProperty("schema_version", SCHEMA_VERSION);
        JsonArray stagesArr = new JsonArray();
        for (SourceRecord record : records) {
            stagesArr.add(record.toJsonObject(false));
        }
        root.add("stages", stagesArr);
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
                Files.move(tmpFile, storeFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpFile, storeFile, StandardCopyOption.REPLACE_EXISTING);
            }
            tmpFile = null;
        } catch (IOException e) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Failed to persist sources.json: " + e.getMessage(),
                    e
            );
        } finally {
            if (tmpFile != null) {
                try {
                    Files.deleteIfExists(tmpFile);
                } catch (IOException ignored) {
                    // Best-effort temp cleanup
                }
            }
        }
    }

    private static SourceRecord parseRecord(JsonObject obj, int index) {
        String prefix = "stages[" + index + "]";
        String stageId = requireStringField(obj, "stage_id", prefix);
        try {
            SourceValidators.validateStageId(stageId);
        } catch (RpcException e) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt sources.json: invalid " + prefix + ".stage_id: " + e.getMessage(), e);
        }

        String type = requireStringField(obj, "type", prefix);
        if (!SourceRecord.TYPE_CHIFFON.equals(type)) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt sources.json: unsupported " + prefix + ".type '" + type + "'");
        }

        String displayName = requireStringField(obj, "display_name", prefix);
        String packId = requireStringField(obj, "pack_id", prefix);
        String releaseUrl = requireStringField(obj, "release_url", prefix);
        String stageUrl = optionalNullableStringField(obj, "stage_url", prefix);
        String publicKey = requireStringField(obj, "public_key", prefix);
        String publicKeyFingerprint = requireStringField(obj, "public_key_fingerprint", prefix);

        try {
            Ed25519Keys.decodePublicKeyAnyFormat(publicKey);
        } catch (IllegalArgumentException e) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt sources.json: invalid " + prefix + ".public_key", e);
        }
        if (!HashUtil.isValidSha256Hex(publicKeyFingerprint)) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt sources.json: invalid " + prefix + ".public_key_fingerprint");
        }

        String mcVersion = optionalNullableStringField(obj, "mc_version", prefix);
        String loader = optionalNullableStringField(obj, "loader", prefix);
        String loaderVersion = optionalNullableStringField(obj, "loader_version", prefix);
        String lastKnownVersion = requireStringField(obj, "last_known_version", prefix);
        String lastSyncedVersion = optionalNullableStringField(obj, "last_synced_version", prefix);
        String addedAt = requireStringField(obj, "added_at", prefix);
        String updatedAt = requireStringField(obj, "updated_at", prefix);

        return new SourceRecord(
                stageId,
                type,
                displayName,
                packId,
                releaseUrl,
                stageUrl,
                publicKey,
                HashUtil.normalizeSha256Hex(publicKeyFingerprint),
                mcVersion,
                loader,
                loaderVersion,
                lastKnownVersion,
                lastSyncedVersion,
                addedAt,
                updatedAt
        );
    }

    private static int requireIntField(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt sources.json: missing integer field '" + key + "'");
        }
        try {
            return el.getAsInt();
        } catch (NumberFormatException e) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt sources.json: invalid integer field '" + key + "'", e);
        }
    }

    private static String requireStringField(JsonObject obj, String key, String prefix) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt sources.json: missing string field '" + prefix + "." + key + "'");
        }
        String value = el.getAsString();
        if (value.isBlank()) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt sources.json: blank field '" + prefix + "." + key + "'");
        }
        return value;
    }

    private static String optionalNullableStringField(JsonObject obj, String key, String prefix) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) {
            return null;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Corrupt sources.json: field '" + prefix + "." + key + "' must be string or null");
        }
        return el.getAsString();
    }
}
