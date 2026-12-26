package dev.chiffon.launcher.sidecar;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.chiffon.launcher.source.SourceRecord;
import dev.chiffon.launcher.source.SourceService;
import dev.chiffon.launcher.source.SourceStore;
import dev.chiffon.launcher.storage.DataDirectoryResolver;
import dev.chiffonupdater.core.ChiffonCore;
import org.jackhuang.hmcl.util.CacheRepository;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * NDJSON JSON-RPC 2.0 dispatcher for the headless Java sidecar.
 *
 * <p>Implements {@code system.ping}, {@code system.info}, {@code system.getState}, {@code system.shutdown},
 * {@code source.inspect}, {@code source.trust}, {@code source.list}, and {@code source.remove}.
 */
public final class JsonRpcServer {
    private static final String JSONRPC_VERSION = "2.0";
    private static final int STATE_SCHEMA_VERSION = 1;

    private final Gson gson = new GsonBuilder()
            .disableHtmlEscaping()
            .serializeNulls()
            .create();
    private final String sidecarVersion;
    private final Path dataDir;
    private final String dataDirMode;
    private final Path cacheDir;
    private final SourceService sourceService;

    public JsonRpcServer(String sidecarVersion, Path cacheDir) {
        this(
                sidecarVersion,
                cacheDir.toAbsolutePath().normalize(),
                DataDirectoryResolver.MODE_EXPLICIT,
                cacheDir.toAbsolutePath().normalize()
        );
    }

    public JsonRpcServer(String sidecarVersion, Path dataDir, String dataDirMode, Path cacheDir) {
        this(sidecarVersion, dataDir, dataDirMode, cacheDir, new SourceService(new SourceStore(dataDir)));
    }

    public JsonRpcServer(
            String sidecarVersion,
            Path dataDir,
            String dataDirMode,
            Path cacheDir,
            SourceService sourceService
    ) {
        this.sidecarVersion = Objects.requireNonNull(sidecarVersion, "sidecarVersion");
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir").toAbsolutePath().normalize();
        this.dataDirMode = Objects.requireNonNull(dataDirMode, "dataDirMode");
        this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir").toAbsolutePath().normalize();
        this.sourceService = Objects.requireNonNull(sourceService, "sourceService");
    }

    public record DispatchOutcome(String responseJson, boolean shouldShutdown) {
    }

    public DispatchOutcome handleLine(String line) {
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(line);
        } catch (JsonParseException e) {
            return new DispatchOutcome(
                    errorJson(JsonNull.INSTANCE, RpcErrorCode.PARSE_ERROR, "Parse error: " + e.getMessage(), null),
                    false);
        }

        if (!parsed.isJsonObject()) {
            return new DispatchOutcome(
                    errorJson(JsonNull.INSTANCE, RpcErrorCode.INVALID_REQUEST, "Request must be a JSON object", null),
                    false);
        }

        JsonObject request = parsed.getAsJsonObject();
        JsonElement id = request.has("id") ? request.get("id") : null;
        boolean isNotification = (id == null);

        JsonElement jsonrpcEl = request.get("jsonrpc");
        JsonElement methodEl = request.get("method");
        if (jsonrpcEl == null || !jsonrpcEl.isJsonPrimitive() || !JSONRPC_VERSION.equals(jsonrpcEl.getAsString())
                || methodEl == null || !methodEl.isJsonPrimitive() || methodEl.getAsString().isBlank()) {
            if (isNotification) {
                return new DispatchOutcome(null, false);
            }
            return new DispatchOutcome(
                    errorJson(id, RpcErrorCode.INVALID_REQUEST, "Invalid JSON-RPC 2.0 request envelope", null),
                    false);
        }

        JsonObject params;
        try {
            params = extractParamsObject(request.get("params"));
        } catch (RpcException e) {
            return new DispatchOutcome(
                    isNotification ? null : errorJson(id, e.errorCode(), e.getMessage(), e.details()),
                    false);
        }

        String method = methodEl.getAsString();
        try {
            return switch (method) {
                case "system.ping" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handlePing()),
                        false);
                case "system.info" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleInfo()),
                        false);
                case "system.getState" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleGetState()),
                        false);
                case "system.shutdown" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleShutdown()),
                        true);
                case "source.inspect" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSourceInspect(params)),
                        false);
                case "source.trust" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSourceTrust(params)),
                        false);
                case "source.list" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSourceList()),
                        false);
                case "source.remove" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleSourceRemove(params)),
                        false);
                default -> new DispatchOutcome(
                        isNotification ? null : errorJson(id, RpcErrorCode.METHOD_NOT_FOUND, "Method not found: " + method, null),
                        false);
            };
        } catch (RpcException e) {
            return new DispatchOutcome(
                    isNotification ? null : errorJson(id, e.errorCode(), e.getMessage(), e.details()),
                    false);
        } catch (Throwable t) {
            System.err.println("[chiffon-sidecar] Unhandled error in method " + method + ": " + t);
            return new DispatchOutcome(
                    isNotification ? null : errorJson(id, RpcErrorCode.INTERNAL_ERROR, "Internal error: " + t.getMessage(), null),
                    false);
        }
    }

    private JsonObject handlePing() {
        JsonObject result = new JsonObject();
        result.addProperty("pong", true);
        result.addProperty("timestamp", Instant.now().toString());
        return result;
    }

    private JsonObject handleInfo() {
        JsonObject result = new JsonObject();
        result.addProperty("name", "chiffon-sidecar");
        result.addProperty("version", sidecarVersion);
        result.addProperty("protocol", "jsonrpc-2.0");
        result.addProperty("java_version", System.getProperty("java.version"));
        result.addProperty("java_vendor", System.getProperty("java.vendor"));
        result.addProperty("os_name", System.getProperty("os.name"));
        result.addProperty("os_arch", System.getProperty("os.arch"));
        result.addProperty("hmcl_headless", Boolean.getBoolean("hmcl.headless"));
        result.addProperty("data_dir", dataDir.toString());
        result.addProperty("data_dir_mode", dataDirMode);
        result.addProperty("cache_dir", cacheDir.toString());
        result.addProperty("cache_repository_initialized", CacheRepository.getInstance() != null);
        result.addProperty("javafx_base_present", isClassPresent("javafx.beans.property.SimpleObjectProperty"));
        result.addProperty("javafx_graphics_present", isClassPresent("javafx.application.Platform"));
        result.addProperty("chiffon_core_present", isClassPresent("dev.chiffonupdater.core.ChiffonCore"));
        result.addProperty("chiffon_core_version", ChiffonCore.VERSION);
        result.addProperty("chiffon_core_mod_id", ChiffonCore.MOD_ID);
        result.addProperty("chiffon_core_display_name", ChiffonCore.DISPLAY_NAME);
        return result;
    }

    private JsonObject handleGetState() {
        List<SourceRecord> stages = sourceService.listStages();
        JsonObject result = new JsonObject();
        result.addProperty("schema_version", STATE_SCHEMA_VERSION);
        result.addProperty("data_dir", dataDir.toString());
        result.addProperty("data_dir_mode", dataDirMode);
        result.add("stages", toStagesJsonArray(stages));
        result.add("active_tasks", new JsonArray());
        return result;
    }

    private JsonObject handleShutdown() {
        JsonObject result = new JsonObject();
        result.addProperty("shutting_down", true);
        return result;
    }

    private JsonObject handleSourceInspect(JsonObject params) {
        String releaseUrl = requireStringParam(params, "release_url");
        String publicKey = requireStringParam(params, "public_key");
        String stageUrl = optionalStringParam(params, "stage_url");
        int timeoutMs = optionalIntParam(params, "timeout_ms", SourceService.DEFAULT_TIMEOUT_MS);

        return sourceService.inspect(new SourceService.InspectRequest(
                releaseUrl,
                publicKey,
                stageUrl,
                timeoutMs
        ));
    }

    private JsonObject handleSourceTrust(JsonObject params) {
        String releaseUrl = requireStringParam(params, "release_url");
        String publicKey = requireStringParam(params, "public_key");
        String expectedFp = requireStringParam(params, "expected_public_key_fingerprint");
        boolean stageUrlProvided = params.has("stage_url");
        String stageUrl = optionalStringParam(params, "stage_url");
        String stageId = optionalStringParam(params, "stage_id");
        String displayName = optionalStringParam(params, "display_name");
        boolean allowKeyRotation = optionalBooleanParam(params, "allow_key_rotation", false);
        int timeoutMs = optionalIntParam(params, "timeout_ms", SourceService.DEFAULT_TIMEOUT_MS);

        return sourceService.trust(new SourceService.TrustRequest(
                releaseUrl,
                publicKey,
                expectedFp,
                stageUrlProvided,
                stageUrl,
                stageId,
                displayName,
                allowKeyRotation,
                timeoutMs
        ));
    }

    private JsonObject handleSourceList() {
        List<SourceRecord> stages = sourceService.listStages();
        JsonObject result = new JsonObject();
        result.add("stages", toStagesJsonArray(stages));
        return result;
    }

    private JsonObject handleSourceRemove(JsonObject params) {
        String stageId = requireStringParam(params, "stage_id");
        boolean deleteInstanceFiles = optionalBooleanParam(params, "delete_instance_files", false);
        boolean deleteStageCache = optionalBooleanParam(params, "delete_stage_cache", true);

        return sourceService.remove(new SourceService.RemoveRequest(
                stageId,
                deleteInstanceFiles,
                deleteStageCache
        ));
    }

    private static JsonArray toStagesJsonArray(List<SourceRecord> stages) {
        JsonArray arr = new JsonArray();
        for (SourceRecord stage : stages) {
            arr.add(stage.toJsonObject(true));
        }
        return arr;
    }

    private static JsonObject extractParamsObject(JsonElement paramsEl) {
        if (paramsEl == null || paramsEl.isJsonNull()) {
            return new JsonObject();
        }
        if (!paramsEl.isJsonObject()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "JSON-RPC 'params' must be an object");
        }
        return paramsEl.getAsJsonObject();
    }

    private static String requireStringParam(JsonObject params, String key) {
        JsonElement el = params.get(key);
        if (el == null || el.isJsonNull()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required string parameter '" + key + "'");
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a string");
        }
        return el.getAsString();
    }

    private static String optionalStringParam(JsonObject params, String key) {
        JsonElement el = params.get(key);
        if (el == null || el.isJsonNull()) {
            return null;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a string or null");
        }
        return el.getAsString();
    }

    private static boolean optionalBooleanParam(JsonObject params, String key, boolean defaultValue) {
        JsonElement el = params.get(key);
        if (el == null || el.isJsonNull()) {
            return defaultValue;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be a boolean");
        }
        return el.getAsBoolean();
    }

    private static int optionalIntParam(JsonObject params, String key, int defaultValue) {
        JsonElement el = params.get(key);
        if (el == null || el.isJsonNull()) {
            return defaultValue;
        }
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an integer");
        }
        JsonPrimitive prim = el.getAsJsonPrimitive();
        try {
            double asDouble = prim.getAsDouble();
            int asInt = prim.getAsInt();
            if (Double.isNaN(asDouble) || Double.isInfinite(asDouble) || asDouble != asInt) {
                throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an integer");
            }
            return asInt;
        } catch (NumberFormatException e) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter '" + key + "' must be an integer", e);
        }
    }

    private String resultJson(JsonElement id, JsonObject result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", JSONRPC_VERSION);
        response.add("id", id);
        response.add("result", result);
        return gson.toJson(response);
    }

    private String errorJson(JsonElement id, RpcErrorCode errorCode, String message, JsonObject details) {
        JsonObject data = new JsonObject();
        data.addProperty("code", errorCode.appCode());
        data.addProperty("retryable", errorCode.retryable());
        if (details != null) {
            data.add("details", details);
        }

        JsonObject error = new JsonObject();
        error.addProperty("code", errorCode.rpcCode());
        error.addProperty("message", message);
        error.add("data", data);

        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", JSONRPC_VERSION);
        response.add("id", id == null ? JsonNull.INSTANCE : id);
        response.add("error", error);
        return gson.toJson(response);
    }

    private static boolean isClassPresent(String className) {
        try {
            Class.forName(className, false, JsonRpcServer.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
