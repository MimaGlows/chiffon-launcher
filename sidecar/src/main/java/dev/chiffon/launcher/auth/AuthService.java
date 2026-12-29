package dev.chiffon.launcher.auth;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.chiffon.launcher.adapter.AuthProviderAdapter;
import dev.chiffon.launcher.adapter.MsaAuthProviderAdapter;
import dev.chiffon.launcher.launch.LaunchLogRedactor;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;

import java.net.URI;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Stateless service implementing internal {@code auth.*} JSON-RPC methods.
 *
 * <p>Never persists or caches tokens in Java memory or on disk. All long-term credential
 * storage and account metadata live exclusively in the Rust shell ({@code vault.rs} / {@code auth.rs}).
 */
public final class AuthService {
    public static final int DEFAULT_TIMEOUT_MS = MsaAuthProviderAdapter.DEFAULT_TIMEOUT_MS;

    private static final Pattern GUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    );

    public record ExchangeCodeRequest(
            String clientId,
            String code,
            String redirectUri,
            String codeVerifier,
            int timeoutMs
    ) {
        @Override
        public String toString() {
            return "ExchangeCodeRequest[clientId=" + clientId
                    + ", code=" + LaunchLogRedactor.REDACTED
                    + ", redirectUri=" + redirectUri
                    + ", codeVerifier=" + LaunchLogRedactor.REDACTED
                    + ", timeoutMs=" + timeoutMs + "]";
        }
    }

    public record DeviceCodeStartRequest(
            String clientId,
            int timeoutMs
    ) {
    }

    public record DeviceCodePollRequest(
            String clientId,
            String deviceCode,
            int timeoutMs
    ) {
        @Override
        public String toString() {
            return "DeviceCodePollRequest[clientId=" + clientId
                    + ", deviceCode=" + LaunchLogRedactor.REDACTED
                    + ", timeoutMs=" + timeoutMs + "]";
        }
    }

    public record RefreshRequest(
            String clientId,
            String refreshToken,
            int timeoutMs
    ) {
        @Override
        public String toString() {
            return "RefreshRequest[clientId=" + clientId
                    + ", refreshToken=" + LaunchLogRedactor.REDACTED
                    + ", timeoutMs=" + timeoutMs + "]";
        }
    }

    private final AuthProviderAdapter adapter;
    private volatile boolean shuttingDown;

    public AuthService(AuthProviderAdapter adapter) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
    }

    public void initiateShutdown() {
        shuttingDown = true;
    }

    public JsonObject exchangeCode(ExchangeCodeRequest request) {
        Objects.requireNonNull(request, "request");
        ensureNotShuttingDown();

        String clientId = validateClientId(request.clientId());
        String code = requireNonBlankSecret(request.code(), "code");
        String redirectUri = validateLoopbackRedirectUri(request.redirectUri());
        String codeVerifier = requireNonBlankSecret(request.codeVerifier(), "code_verifier");
        int timeoutMs = validateTimeoutMs(request.timeoutMs());

        AuthProviderAdapter.AuthSession session =
                adapter.exchangeCode(clientId, code, redirectUri, codeVerifier, timeoutMs);
        return sessionToJson(session);
    }

    public JsonObject deviceCodeStart(DeviceCodeStartRequest request) {
        Objects.requireNonNull(request, "request");
        ensureNotShuttingDown();

        String clientId = validateClientId(request.clientId());
        int timeoutMs = validateTimeoutMs(request.timeoutMs());

        AuthProviderAdapter.DeviceCodeStartResult started =
                adapter.startDeviceCode(clientId, timeoutMs);

        JsonObject result = new JsonObject();
        result.addProperty("device_code", started.deviceCode());
        result.addProperty("user_code", started.userCode());
        result.addProperty("verification_uri", started.verificationUri());
        result.addProperty("expires_in", started.expiresIn());
        result.addProperty("interval", started.interval());
        if (started.message() == null) {
            result.add("message", JsonNull.INSTANCE);
        } else {
            result.addProperty("message", started.message());
        }
        return result;
    }

    public JsonObject deviceCodePoll(DeviceCodePollRequest request) {
        Objects.requireNonNull(request, "request");
        ensureNotShuttingDown();

        String clientId = validateClientId(request.clientId());
        String deviceCode = requireNonBlankSecret(request.deviceCode(), "device_code");
        int timeoutMs = validateTimeoutMs(request.timeoutMs());

        AuthProviderAdapter.DeviceCodePollResult polled =
                adapter.pollDeviceCode(clientId, deviceCode, timeoutMs);

        JsonObject result = new JsonObject();
        result.addProperty("status", polled.status().name());
        if (polled.session() != null) {
            result.add("account", sessionToJson(polled.session()));
        } else {
            result.add("account", JsonNull.INSTANCE);
        }
        if (polled.message() == null) {
            result.add("message", JsonNull.INSTANCE);
        } else {
            result.addProperty("message", polled.message());
        }
        return result;
    }

    public JsonObject refresh(RefreshRequest request) {
        Objects.requireNonNull(request, "request");
        ensureNotShuttingDown();

        String clientId = validateClientId(request.clientId());
        String refreshToken = requireNonBlankSecret(request.refreshToken(), "refresh_token");
        int timeoutMs = validateTimeoutMs(request.timeoutMs());

        AuthProviderAdapter.AuthSession session =
                adapter.refresh(clientId, refreshToken, timeoutMs);
        return sessionToJson(session);
    }

    private static JsonObject sessionToJson(AuthProviderAdapter.AuthSession session) {
        JsonObject obj = new JsonObject();
        obj.addProperty("uuid", session.uuid());
        obj.addProperty("username", session.username());
        obj.addProperty("mc_access_token", session.mcAccessToken());
        obj.addProperty("mc_expires_in", session.mcExpiresIn());
        obj.addProperty("mc_expires_at", session.mcExpiresAt());
        obj.addProperty("refresh_token", session.refreshToken());
        return obj;
    }

    private static String validateClientId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new RpcException(
                    RpcErrorCode.AUTH_NOT_CONFIGURED,
                    "Missing Microsoft OAuth client_id"
            );
        }
        String trimmed = raw.trim();
        if (!GUID_PATTERN.matcher(trimmed).matches()) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'client_id' must be a valid GUID"
            );
        }
        return trimmed;
    }

    private static String validateLoopbackRedirectUri(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Missing required string parameter 'redirect_uri'");
        }
        String trimmed = raw.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'redirect_uri' is not a valid URI");
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (!"http".equalsIgnoreCase(scheme)
                || (!"127.0.0.1".equals(host) && !"localhost".equalsIgnoreCase(host))) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'redirect_uri' must target loopback http://127.0.0.1:<port>/callback"
            );
        }
        if (uri.getRawUserInfo() != null) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'redirect_uri' must not contain userinfo");
        }
        return trimmed;
    }

    private static String requireNonBlankSecret(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Missing required string parameter '" + fieldName + "'"
            );
        }
        String trimmed = raw.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c) || c < 0x20 || c == 0x7F || Character.isISOControl(c)) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Parameter '" + fieldName + "' must not contain whitespace or control characters"
                );
            }
        }
        return trimmed;
    }

    private static int validateTimeoutMs(int timeoutMs) {
        if (timeoutMs <= 0) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'timeout_ms' must be a positive integer");
        }
        return Math.max(
                MsaAuthProviderAdapter.MIN_TIMEOUT_MS,
                Math.min(MsaAuthProviderAdapter.MAX_TIMEOUT_MS, timeoutMs)
        );
    }

    private void ensureNotShuttingDown() {
        if (shuttingDown) {
            throw new RpcException(RpcErrorCode.SHUTTING_DOWN, "Sidecar is shutting down");
        }
    }
}
