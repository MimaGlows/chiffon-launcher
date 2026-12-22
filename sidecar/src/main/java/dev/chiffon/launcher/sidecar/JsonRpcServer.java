package dev.chiffon.launcher.sidecar;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import dev.chiffonupdater.core.ChiffonCore;
import org.jackhuang.hmcl.util.CacheRepository;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;

/**
 * Minimal NDJSON JSON-RPC 2.0 dispatcher for the MVP scaffold.
 *
 * <p>Implements only {@code system.ping}, {@code system.info}, and {@code system.shutdown}.
 */
public final class JsonRpcServer {
    private static final String JSONRPC_VERSION = "2.0";

    private static final int ERR_PARSE = -32700;
    private static final int ERR_INVALID_REQUEST = -32600;
    private static final int ERR_METHOD_NOT_FOUND = -32601;
    private static final int ERR_INTERNAL = -32603;

    private final Gson gson = new GsonBuilder().disableHtmlEscaping().create();
    private final String sidecarVersion;
    private final Path cacheDir;

    public JsonRpcServer(String sidecarVersion, Path cacheDir) {
        this.sidecarVersion = Objects.requireNonNull(sidecarVersion, "sidecarVersion");
        this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir");
    }

    public record DispatchOutcome(String responseJson, boolean shouldShutdown) {
    }

    public DispatchOutcome handleLine(String line) {
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(line);
        } catch (JsonParseException e) {
            return new DispatchOutcome(
                    errorJson(JsonNull.INSTANCE, ERR_PARSE, "Parse error: " + e.getMessage(), "PARSE_ERROR", false),
                    false);
        }

        if (!parsed.isJsonObject()) {
            return new DispatchOutcome(
                    errorJson(JsonNull.INSTANCE, ERR_INVALID_REQUEST, "Request must be a JSON object", "INVALID_REQUEST", false),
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
                    errorJson(id, ERR_INVALID_REQUEST, "Invalid JSON-RPC 2.0 request envelope", "INVALID_REQUEST", false),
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
                case "system.shutdown" -> new DispatchOutcome(
                        isNotification ? null : resultJson(id, handleShutdown()),
                        true);
                default -> new DispatchOutcome(
                        isNotification ? null : errorJson(id, ERR_METHOD_NOT_FOUND, "Method not found: " + method, "METHOD_NOT_FOUND", false),
                        false);
            };
        } catch (Throwable t) {
            System.err.println("[chiffon-sidecar] Unhandled error in method " + method + ": " + t);
            return new DispatchOutcome(
                    isNotification ? null : errorJson(id, ERR_INTERNAL, "Internal error: " + t.getMessage(), "INTERNAL_ERROR", false),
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
        result.addProperty("cache_dir", cacheDir.toAbsolutePath().toString());
        result.addProperty("cache_repository_initialized", CacheRepository.getInstance() != null);
        result.addProperty("javafx_base_present", isClassPresent("javafx.beans.property.SimpleObjectProperty"));
        result.addProperty("javafx_graphics_present", isClassPresent("javafx.application.Platform"));
        result.addProperty("chiffon_core_present", isClassPresent("dev.chiffonupdater.core.ChiffonCore"));
        result.addProperty("chiffon_core_version", ChiffonCore.VERSION);
        result.addProperty("chiffon_core_mod_id", ChiffonCore.MOD_ID);
        result.addProperty("chiffon_core_display_name", ChiffonCore.DISPLAY_NAME);
        return result;
    }

    private JsonObject handleShutdown() {
        JsonObject result = new JsonObject();
        result.addProperty("shutting_down", true);
        return result;
    }

    private String resultJson(JsonElement id, JsonObject result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", JSONRPC_VERSION);
        response.add("id", id);
        response.add("result", result);
        return gson.toJson(response);
    }

    private String errorJson(JsonElement id, int rpcCode, String message, String appCode, boolean retryable) {
        JsonObject data = new JsonObject();
        data.addProperty("code", appCode);
        data.addProperty("retryable", retryable);

        JsonObject error = new JsonObject();
        error.addProperty("code", rpcCode);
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
