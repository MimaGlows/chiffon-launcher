package dev.chiffon.launcher.source;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.util.Objects;

/**
 * Persisted subscription source entry stored in {@code <data_dir>/sources.json}.
 */
public record SourceRecord(
        String stageId,
        String type,
        String displayName,
        String packId,
        String releaseUrl,
        String stageUrl,
        String publicKey,
        String publicKeyFingerprint,
        String mcVersion,
        String loader,
        String loaderVersion,
        String lastKnownVersion,
        String lastSyncedVersion,
        String addedAt,
        String updatedAt
) {
    public static final String TYPE_CHIFFON = "chiffon";
    public static final String STATE_IDLE = "IDLE";
    public static final String STATE_SYNCING = "SYNCING";
    public static final String STATE_LAUNCHING = "LAUNCHING";
    public static final String STATE_RUNNING = "RUNNING";
    public static final String STATE_ERROR = "ERROR";

    public SourceRecord {
        Objects.requireNonNull(stageId, "stageId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(packId, "packId");
        Objects.requireNonNull(releaseUrl, "releaseUrl");
        Objects.requireNonNull(publicKey, "publicKey");
        Objects.requireNonNull(publicKeyFingerprint, "publicKeyFingerprint");
        Objects.requireNonNull(lastKnownVersion, "lastKnownVersion");
        Objects.requireNonNull(addedAt, "addedAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
    }

    public JsonObject toJsonObject(boolean includeRuntimeState) {
        return toJsonObject(includeRuntimeState, STATE_IDLE, null, null, null);
    }

    public JsonObject toJsonObject(String runtimeState, JsonObject lastError) {
        return toJsonObject(true, runtimeState == null ? STATE_IDLE : runtimeState, lastError, null, null);
    }

    public JsonObject toJsonObject(
            String runtimeState,
            JsonObject lastError,
            Long stageRevision,
            String stageThemeColor
    ) {
        return toJsonObject(true, runtimeState == null ? STATE_IDLE : runtimeState, lastError, stageRevision, stageThemeColor);
    }

    private JsonObject toJsonObject(
            boolean includeRuntimeState,
            String runtimeState,
            JsonObject lastError,
            Long stageRevision,
            String stageThemeColor
    ) {
        JsonObject obj = new JsonObject();
        obj.addProperty("stage_id", stageId);
        obj.addProperty("type", type);
        if (includeRuntimeState) {
            obj.addProperty("state", runtimeState);
            obj.add("last_error", lastError == null ? JsonNull.INSTANCE : lastError.deepCopy());
            if (stageRevision == null) {
                obj.add("stage_revision", JsonNull.INSTANCE);
            } else {
                obj.addProperty("stage_revision", stageRevision);
            }
            addNullableString(obj, "stage_theme_color", stageThemeColor);
        }
        obj.addProperty("display_name", displayName);
        obj.addProperty("pack_id", packId);
        obj.addProperty("release_url", releaseUrl);
        addNullableString(obj, "stage_url", stageUrl);
        obj.addProperty("public_key", publicKey);
        obj.addProperty("public_key_fingerprint", publicKeyFingerprint);
        addNullableString(obj, "mc_version", mcVersion);
        addNullableString(obj, "loader", loader);
        addNullableString(obj, "loader_version", loaderVersion);
        obj.addProperty("last_known_version", lastKnownVersion);
        addNullableString(obj, "last_synced_version", lastSyncedVersion);
        obj.addProperty("added_at", addedAt);
        obj.addProperty("updated_at", updatedAt);
        return obj;
    }

    private static void addNullableString(JsonObject obj, String key, String value) {
        if (value == null) {
            obj.add(key, JsonNull.INSTANCE);
        } else {
            obj.addProperty(key, value);
        }
    }
}
