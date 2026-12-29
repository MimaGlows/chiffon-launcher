package dev.chiffon.launcher.adapter;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import dev.chiffon.launcher.launch.LaunchLogRedactor;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Pure {@link HttpClient} implementation of the official Microsoft -&gt; Xbox Live -&gt; XSTS -&gt;
 * Minecraft Services 5-hop authentication chain.
 *
 * <p>Strictly stateless: never writes files to disk and never caches tokens in memory.
 */
public final class MsaAuthProviderAdapter implements AuthProviderAdapter {
    public static final int DEFAULT_TIMEOUT_MS = 15_000;
    public static final int MIN_TIMEOUT_MS = 1_000;
    public static final int MAX_TIMEOUT_MS = 60_000;
    private static final long DEFAULT_MC_EXPIRES_IN_SECONDS = 86_400L;
    private static final int DEFAULT_DEVICE_CODE_INTERVAL_SECONDS = 5;
    private static final int DEFAULT_DEVICE_CODE_EXPIRES_IN_SECONDS = 900;
    private static final Pattern COMPACT_UUID_PATTERN = Pattern.compile("^[0-9a-fA-F]{32}$");
    private static final String DEVICE_CODE_GRANT_TYPE =
            "urn:ietf:params:oauth:grant-type:device_code";
    private static final String USER_AGENT = "ChiffonLauncher/0.1";

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final AuthEndpoints endpoints;
    private final HttpClient httpClient;
    private final Clock clock;

    public MsaAuthProviderAdapter() {
        this(AuthEndpoints.defaults(), defaultHttpClient(), Clock.systemUTC());
    }

    public MsaAuthProviderAdapter(AuthEndpoints endpoints, Clock clock) {
        this(endpoints, defaultHttpClient(), clock);
    }

    public MsaAuthProviderAdapter(AuthEndpoints endpoints, HttpClient httpClient, Clock clock) {
        this.endpoints = Objects.requireNonNull(endpoints, "endpoints");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public AuthEndpoints endpoints() {
        return endpoints;
    }

    @Override
    public AuthSession exchangeCode(
            String clientId,
            String code,
            String redirectUri,
            String codeVerifier,
            int timeoutMs
    ) {
        int clampedTimeout = clampTimeout(timeoutMs);
        Map<String, String> form = new LinkedHashMap<>();
        form.put("client_id", clientId);
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", redirectUri);
        form.put("code_verifier", codeVerifier);
        form.put("scope", MSA_SCOPE);

        HttpResponse<String> response = postForm(
                endpoints.oauthTokenUrl(),
                form,
                clampedTimeout,
                code,
                codeVerifier
        );
        OAuthTokens tokens = parseOAuthTokenResponse(
                response,
                null,
                false,
                code,
                codeVerifier
        );
        return completeXboxAndMinecraftChain(tokens, clampedTimeout);
    }

    @Override
    public DeviceCodeStartResult startDeviceCode(String clientId, int timeoutMs) {
        int clampedTimeout = clampTimeout(timeoutMs);
        Map<String, String> form = new LinkedHashMap<>();
        form.put("client_id", clientId);
        form.put("scope", MSA_SCOPE);

        HttpResponse<String> response = postForm(endpoints.oauthDeviceCodeUrl(), form, clampedTimeout);
        JsonObject body = parseJsonObject(response.body(), "Microsoft device code response");
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw buildOAuthError(
                    response.statusCode(),
                    body,
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "Failed to start Microsoft device code login"
            );
        }

        String deviceCode = requireNonBlankString(body, "device_code", "device code start");
        String userCode = requireNonBlankString(body, "user_code", "device code start");
        String verificationUri = firstNonBlank(
                optionalString(body, "verification_uri"),
                optionalString(body, "verification_url")
        );
        if (verificationUri == null) {
            throw new RpcException(
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "Microsoft device code response missing 'verification_uri'"
            );
        }
        int expiresIn = optionalPositiveInt(body, "expires_in", DEFAULT_DEVICE_CODE_EXPIRES_IN_SECONDS);
        int interval = optionalPositiveInt(body, "interval", DEFAULT_DEVICE_CODE_INTERVAL_SECONDS);
        String message = optionalString(body, "message");
        return new DeviceCodeStartResult(deviceCode, userCode, verificationUri, expiresIn, interval, message);
    }

    @Override
    public DeviceCodePollResult pollDeviceCode(String clientId, String deviceCode, int timeoutMs) {
        int clampedTimeout = clampTimeout(timeoutMs);
        Map<String, String> form = new LinkedHashMap<>();
        form.put("client_id", clientId);
        form.put("grant_type", DEVICE_CODE_GRANT_TYPE);
        form.put("device_code", deviceCode);

        HttpResponse<String> response = postForm(
                endpoints.oauthTokenUrl(),
                form,
                clampedTimeout,
                deviceCode
        );
        JsonObject body = tryParseJsonObject(response.body());
        if (response.statusCode() >= 200 && response.statusCode() < 300) {
            OAuthTokens tokens = extractOAuthTokens(body, null, false, deviceCode);
            AuthSession session = completeXboxAndMinecraftChain(tokens, clampedTimeout);
            return DeviceCodePollResult.success(session);
        }

        String oauthError = body != null ? optionalString(body, "error") : null;
        if ("authorization_pending".equals(oauthError)) {
            return DeviceCodePollResult.pending();
        }
        if ("slow_down".equals(oauthError)) {
            return DeviceCodePollResult.slowDown();
        }
        if ("expired_token".equals(oauthError)) {
            return DeviceCodePollResult.expired("Device code expired before sign-in completed");
        }
        if ("authorization_declined".equals(oauthError)) {
            return DeviceCodePollResult.declined("Sign-in request was declined");
        }

        throw buildOAuthError(
                response.statusCode(),
                body,
                RpcErrorCode.AUTH_PROVIDER_ERROR,
                "Microsoft device code poll failed",
                deviceCode
        );
    }

    @Override
    public AuthSession refresh(String clientId, String refreshToken, int timeoutMs) {
        int clampedTimeout = clampTimeout(timeoutMs);
        Map<String, String> form = new LinkedHashMap<>();
        form.put("client_id", clientId);
        form.put("grant_type", "refresh_token");
        form.put("refresh_token", refreshToken);
        form.put("scope", MSA_SCOPE);

        HttpResponse<String> response = postForm(
                endpoints.oauthTokenUrl(),
                form,
                clampedTimeout,
                refreshToken
        );
        OAuthTokens tokens = parseOAuthTokenResponse(
                response,
                refreshToken,
                true,
                refreshToken
        );
        return completeXboxAndMinecraftChain(tokens, clampedTimeout);
    }

    private AuthSession completeXboxAndMinecraftChain(OAuthTokens oauthTokens, int timeoutMs) {
        // Hop 2: Xbox Live User Authenticate
        XblToken xbl = authenticateXboxLive(oauthTokens.accessToken(), timeoutMs);
        // Hop 3: XSTS Authorize for Minecraft Services
        XblToken xsts = authorizeXsts(xbl.token(), xbl.userHash(), timeoutMs);
        // Hop 4: Minecraft Services login_with_xbox
        MinecraftToken mcToken = loginMinecraftWithXbox(xsts.userHash(), xsts.token(), timeoutMs);
        // Hop 5: Minecraft Profile (ownership check & canonical dashed UUID)
        MinecraftProfile profile = fetchMinecraftProfile(mcToken.accessToken(), timeoutMs);

        return new AuthSession(
                profile.uuid(),
                profile.username(),
                mcToken.accessToken(),
                mcToken.expiresInSeconds(),
                mcToken.expiresAtIso(),
                oauthTokens.refreshToken()
        );
    }

    private XblToken authenticateXboxLive(String msaAccessToken, int timeoutMs) {
        JsonObject properties = new JsonObject();
        properties.addProperty("AuthMethod", "RPS");
        properties.addProperty("SiteName", "user.auth.xboxlive.com");
        properties.addProperty("RpsTicket", "d=" + msaAccessToken);

        JsonObject payload = new JsonObject();
        payload.add("Properties", properties);
        payload.addProperty("RelyingParty", "http://auth.xboxlive.com");
        payload.addProperty("TokenType", "JWT");

        HttpResponse<String> response = postJson(
                endpoints.xblAuthenticateUrl(),
                payload,
                timeoutMs,
                msaAccessToken
        );
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            JsonObject details = new JsonObject();
            details.addProperty("stage", "xbl");
            details.addProperty("http_status", response.statusCode());
            throw new RpcException(
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "Xbox Live authentication failed with HTTP " + response.statusCode(),
                    details
            );
        }

        JsonObject body = parseJsonObject(response.body(), "Xbox Live response", msaAccessToken);
        String token = requireNonBlankString(body, "Token", "Xbox Live authentication", msaAccessToken);
        String uhs = extractUhs(body, "Xbox Live authentication");
        return new XblToken(token, uhs);
    }

    private XblToken authorizeXsts(String xblToken, String fallbackUhs, int timeoutMs) {
        JsonArray userTokens = new JsonArray();
        userTokens.add(xblToken);

        JsonObject properties = new JsonObject();
        properties.addProperty("SandboxId", "RETAIL");
        properties.add("UserTokens", userTokens);

        JsonObject payload = new JsonObject();
        payload.add("Properties", properties);
        payload.addProperty("RelyingParty", "rp://api.minecraftservices.com/");
        payload.addProperty("TokenType", "JWT");

        HttpResponse<String> response = postJson(
                endpoints.xstsAuthorizeUrl(),
                payload,
                timeoutMs,
                xblToken
        );
        JsonObject body = tryParseJsonObject(response.body());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            Long xerr = extractXerr(body);
            JsonObject details = new JsonObject();
            details.addProperty("stage", "xsts");
            details.addProperty("http_status", response.statusCode());
            if (xerr != null) {
                details.addProperty("xerr", xerr);
                details.addProperty("xsts_reason", mapXerrReason(xerr));
                throw new RpcException(
                        RpcErrorCode.AUTH_XSTS_ERROR,
                        "Xbox Live XSTS rejected sign-in (XErr=" + xerr + ", reason=" + mapXerrReason(xerr) + ")",
                        details
                );
            }
            if (response.statusCode() == 401 || response.statusCode() == 400) {
                throw new RpcException(
                        RpcErrorCode.AUTH_XSTS_ERROR,
                        "Xbox Live XSTS rejected sign-in with HTTP " + response.statusCode(),
                        details
                );
            }
            throw new RpcException(
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "Xbox Live XSTS service failed with HTTP " + response.statusCode(),
                    details
            );
        }

        if (body == null) {
            throw new RpcException(
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "XSTS response body was not a valid JSON object"
            );
        }
        String token = requireNonBlankString(body, "Token", "XSTS authorization", xblToken);
        String uhs = tryExtractUhs(body);
        if (uhs == null) {
            uhs = fallbackUhs;
        }
        if (uhs == null || uhs.isBlank()) {
            throw new RpcException(
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "XSTS response missing DisplayClaims.xui[0].uhs"
            );
        }
        return new XblToken(token, uhs);
    }

    private MinecraftToken loginMinecraftWithXbox(String uhs, String xstsToken, int timeoutMs) {
        String identityToken = "XBL3.0 x=" + uhs + ";" + xstsToken;
        JsonObject payload = new JsonObject();
        payload.addProperty("identityToken", identityToken);

        HttpResponse<String> response = postJson(
                endpoints.mcLoginWithXboxUrl(),
                payload,
                timeoutMs,
                xstsToken,
                identityToken
        );
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            JsonObject details = new JsonObject();
            details.addProperty("stage", "minecraft_login");
            details.addProperty("http_status", response.statusCode());
            throw new RpcException(
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "Minecraft Services login_with_xbox failed with HTTP " + response.statusCode(),
                    details
            );
        }

        JsonObject body = parseJsonObject(
                response.body(),
                "Minecraft login_with_xbox response",
                xstsToken,
                identityToken
        );
        String mcAccessToken = requireNonBlankString(
                body,
                "access_token",
                "Minecraft login_with_xbox",
                xstsToken,
                identityToken
        );
        long expiresIn = optionalPositiveLong(body, "expires_in", DEFAULT_MC_EXPIRES_IN_SECONDS);
        String expiresAt = Instant.now(clock).plusSeconds(expiresIn).toString();
        return new MinecraftToken(mcAccessToken, expiresIn, expiresAt);
    }

    private MinecraftProfile fetchMinecraftProfile(String mcAccessToken, int timeoutMs) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoints.mcProfileUrl()))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Authorization", "Bearer " + mcAccessToken)
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .GET()
                .build();

        HttpResponse<String> response = sendRequest(request, mcAccessToken);
        if (response.statusCode() == 404) {
            JsonObject details = new JsonObject();
            details.addProperty("stage", "minecraft_profile");
            details.addProperty("http_status", 404);
            throw new RpcException(
                    RpcErrorCode.AUTH_NO_MINECRAFT_PROFILE,
                    "This Microsoft account does not have a Minecraft: Java Edition profile",
                    details
            );
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            JsonObject details = new JsonObject();
            details.addProperty("stage", "minecraft_profile");
            details.addProperty("http_status", response.statusCode());
            throw new RpcException(
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "Minecraft profile lookup failed with HTTP " + response.statusCode(),
                    details
            );
        }

        JsonObject body = parseJsonObject(response.body(), "Minecraft profile response", mcAccessToken);
        String rawId = requireNonBlankString(body, "id", "Minecraft profile", mcAccessToken);
        String username = requireNonBlankString(body, "name", "Minecraft profile", mcAccessToken);
        String normalizedUuid = normalizeUuid(rawId);
        return new MinecraftProfile(normalizedUuid, username);
    }

    private OAuthTokens parseOAuthTokenResponse(
            HttpResponse<String> response,
            String fallbackRefreshToken,
            boolean isRefreshFlow,
            String... secrets
    ) {
        JsonObject body = tryParseJsonObject(response.body());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            RpcErrorCode errorCode;
            if (isRefreshFlow && response.statusCode() >= 400 && response.statusCode() < 500) {
                errorCode = RpcErrorCode.AUTH_TOKEN_REFRESH_FAILED;
            } else {
                errorCode = RpcErrorCode.AUTH_PROVIDER_ERROR;
            }
            throw buildOAuthError(
                    response.statusCode(),
                    body,
                    errorCode,
                    isRefreshFlow
                            ? "Failed to refresh Microsoft OAuth token"
                            : "Microsoft OAuth token exchange failed",
                    secrets
            );
        }
        return extractOAuthTokens(body, fallbackRefreshToken, isRefreshFlow, secrets);
    }

    private OAuthTokens extractOAuthTokens(
            JsonObject body,
            String fallbackRefreshToken,
            boolean isRefreshFlow,
            String... secrets
    ) {
        if (body == null) {
            throw new RpcException(
                    isRefreshFlow ? RpcErrorCode.AUTH_TOKEN_REFRESH_FAILED : RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "Microsoft OAuth token response was not a valid JSON object"
            );
        }
        String accessToken = requireNonBlankString(body, "access_token", "Microsoft OAuth token", secrets);
        String rotatedRefresh = optionalString(body, "refresh_token");
        String effectiveRefresh = (rotatedRefresh != null && !rotatedRefresh.isBlank())
                ? rotatedRefresh
                : fallbackRefreshToken;
        if (effectiveRefresh == null || effectiveRefresh.isBlank()) {
            throw new RpcException(
                    isRefreshFlow ? RpcErrorCode.AUTH_TOKEN_REFRESH_FAILED : RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "Microsoft OAuth token response missing 'refresh_token' (ensure offline_access scope)"
            );
        }
        return new OAuthTokens(accessToken, effectiveRefresh);
    }

    private HttpResponse<String> postForm(
            String url,
            Map<String, String> formParams,
            int timeoutMs,
            String... secrets
    ) {
        String encodedBody = encodeForm(formParams);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .POST(HttpRequest.BodyPublishers.ofString(encodedBody, StandardCharsets.UTF_8))
                .build();
        return sendRequest(request, secrets);
    }

    private HttpResponse<String> postJson(
            String url,
            JsonObject payload,
            int timeoutMs,
            String... secrets
    ) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(payload), StandardCharsets.UTF_8))
                .build();
        return sendRequest(request, secrets);
    }

    private HttpResponse<String> sendRequest(HttpRequest request, String... secrets) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            throw new RpcException(
                    RpcErrorCode.AUTH_TIMEOUT,
                    "Authentication request timed out: " + LaunchLogRedactor.redactThrowableMessage(e, secrets)
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RpcException(RpcErrorCode.AUTH_CANCELLED, "Authentication request was interrupted");
        } catch (IOException e) {
            throw new RpcException(
                    RpcErrorCode.NETWORK_ERROR,
                    "Authentication network request failed: " + LaunchLogRedactor.redactThrowableMessage(e, secrets)
            );
        }
    }

    private static RpcException buildOAuthError(
            int statusCode,
            JsonObject body,
            RpcErrorCode errorCode,
            String prefix,
            String... secrets
    ) {
        String oauthError = body != null ? optionalString(body, "error") : null;
        String rawDesc = body != null ? optionalString(body, "error_description") : null;
        String safeDesc = rawDesc != null ? LaunchLogRedactor.redactText(rawDesc, secrets) : null;

        JsonObject details = new JsonObject();
        details.addProperty("stage", "microsoft_oauth");
        details.addProperty("http_status", statusCode);
        if (oauthError != null) {
            details.addProperty("oauth_error", oauthError);
        }

        StringBuilder msg = new StringBuilder(prefix)
                .append(" (HTTP ")
                .append(statusCode);
        if (oauthError != null) {
            msg.append(", error=").append(oauthError);
        }
        msg.append(')');
        if (safeDesc != null && !safeDesc.isBlank()) {
            String compact = safeDesc.replace('\r', ' ').replace('\n', ' ').trim();
            if (compact.length() > 240) {
                compact = compact.substring(0, 240) + "...";
            }
            msg.append(": ").append(compact);
        }
        return new RpcException(errorCode, msg.toString(), details);
    }

    static String mapXerrReason(long xerr) {
        if (xerr == 2148916233L) {
            return "NO_XBOX_ACCOUNT";
        }
        if (xerr == 2148916235L) {
            return "XBOX_UNAVAILABLE_IN_COUNTRY";
        }
        if (xerr == 2148916236L || xerr == 2148916237L) {
            return "ADULT_VERIFICATION_REQUIRED";
        }
        if (xerr == 2148916238L) {
            return "CHILD_ACCOUNT_FAMILY_REQUIRED";
        }
        return "UNKNOWN";
    }

    static String normalizeUuid(String rawId) {
        String trimmed = rawId == null ? "" : rawId.trim();
        if (COMPACT_UUID_PATTERN.matcher(trimmed).matches()) {
            trimmed = trimmed.substring(0, 8) + "-"
                    + trimmed.substring(8, 12) + "-"
                    + trimmed.substring(12, 16) + "-"
                    + trimmed.substring(16, 20) + "-"
                    + trimmed.substring(20, 32);
        }
        if (trimmed.length() != 36) {
            throw new RpcException(
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "Minecraft profile returned invalid UUID format"
            );
        }
        try {
            return UUID.fromString(trimmed).toString();
        } catch (IllegalArgumentException e) {
            throw new RpcException(
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "Minecraft profile returned invalid UUID format"
            );
        }
    }

    private static Long extractXerr(JsonObject body) {
        if (body == null || !body.has("XErr") || body.get("XErr").isJsonNull()) {
            return null;
        }
        JsonElement el = body.get("XErr");
        if (!el.isJsonPrimitive()) {
            return null;
        }
        try {
            if (el.getAsJsonPrimitive().isNumber()) {
                return el.getAsLong();
            }
            if (el.getAsJsonPrimitive().isString()) {
                return Long.parseLong(el.getAsString().trim());
            }
        } catch (NumberFormatException ignored) {
        }
        return null;
    }

    private static String extractUhs(JsonObject body, String stageLabel) {
        String uhs = tryExtractUhs(body);
        if (uhs == null || uhs.isBlank()) {
            throw new RpcException(
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    stageLabel + " response missing DisplayClaims.xui[0].uhs"
            );
        }
        return uhs;
    }

    private static String tryExtractUhs(JsonObject body) {
        if (body == null || !body.has("DisplayClaims") || !body.get("DisplayClaims").isJsonObject()) {
            return null;
        }
        JsonObject claims = body.getAsJsonObject("DisplayClaims");
        if (!claims.has("xui") || !claims.get("xui").isJsonArray()) {
            return null;
        }
        JsonArray xui = claims.getAsJsonArray("xui");
        if (xui.isEmpty() || !xui.get(0).isJsonObject()) {
            return null;
        }
        return optionalString(xui.get(0).getAsJsonObject(), "uhs");
    }

    private static JsonObject parseJsonObject(String raw, String label, String... secrets) {
        JsonObject parsed = tryParseJsonObject(raw);
        if (parsed == null) {
            throw new RpcException(
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    "Expected JSON object in " + label + " (body=" + LaunchLogRedactor.redactText(truncate(raw, 120), secrets) + ")"
            );
        }
        return parsed;
    }

    private static JsonObject tryParseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonElement el = JsonParser.parseString(raw);
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (JsonParseException e) {
            return null;
        }
    }

    private static String requireNonBlankString(JsonObject obj, String key, String context, String... secrets) {
        String val = optionalString(obj, key);
        if (val == null || val.isBlank()) {
            throw new RpcException(
                    RpcErrorCode.AUTH_PROVIDER_ERROR,
                    LaunchLogRedactor.redactText(context + " response missing required field '" + key + "'", secrets)
            );
        }
        return val;
    }

    private static String optionalString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        JsonElement el = obj.get(key);
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
            return el.getAsString();
        }
        return null;
    }

    private static int optionalPositiveInt(JsonObject obj, String key, int defaultValue) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return defaultValue;
        }
        JsonElement el = obj.get(key);
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            try {
                int v = el.getAsInt();
                return v > 0 ? v : defaultValue;
            } catch (NumberFormatException ignored) {
            }
        }
        return defaultValue;
    }

    private static long optionalPositiveLong(JsonObject obj, String key, long defaultValue) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return defaultValue;
        }
        JsonElement el = obj.get(key);
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            try {
                long v = el.getAsLong();
                return v > 0L ? v : defaultValue;
            } catch (NumberFormatException ignored) {
            }
        }
        return defaultValue;
    }

    private static String firstNonBlank(String primary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        if (fallback != null && !fallback.isBlank()) {
            return fallback;
        }
        return null;
    }

    private static int clampTimeout(int timeoutMs) {
        if (timeoutMs <= 0) {
            return DEFAULT_TIMEOUT_MS;
        }
        return Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, timeoutMs));
    }

    private static String encodeForm(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8));
            sb.append('=');
            sb.append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }

    private record OAuthTokens(String accessToken, String refreshToken) {
    }

    private record XblToken(String token, String userHash) {
    }

    private record MinecraftToken(String accessToken, long expiresInSeconds, String expiresAtIso) {
    }

    private record MinecraftProfile(String uuid, String username) {
    }
}
