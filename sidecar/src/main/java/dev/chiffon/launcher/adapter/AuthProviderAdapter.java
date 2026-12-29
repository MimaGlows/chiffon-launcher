package dev.chiffon.launcher.adapter;

import dev.chiffon.launcher.launch.LaunchLogRedactor;

import java.util.Objects;

/**
 * Stateless boundary for official Microsoft OAuth 2.0 -&gt; Xbox Live -&gt; XSTS -&gt; Minecraft Services
 * authentication.
 *
 * <p><strong>Hard Boundary (SPEC Section 5.2):</strong>
 * Implementations must use pure Java {@link java.net.http.HttpClient} directly, must never reference
 * {@code org.jackhuang.hmcl.auth.*} or any {@code java.awt}/{@code javafx} classes, and must never
 * write or cache tokens to disk.
 */
public interface AuthProviderAdapter {

    /**
     * Canonical Microsoft OAuth 2.0 scope required for Xbox Live sign-in and offline refresh tokens.
     */
    String MSA_SCOPE = "XboxLive.signin offline_access";

    /**
     * Configurable endpoints for Microsoft OAuth, Xbox Live, XSTS, and Minecraft Services.
     */
    record AuthEndpoints(
            String oauthTokenUrl,
            String oauthDeviceCodeUrl,
            String xblAuthenticateUrl,
            String xstsAuthorizeUrl,
            String mcLoginWithXboxUrl,
            String mcProfileUrl
    ) {
        public static final String DEFAULT_OAUTH_TOKEN_URL =
                "https://login.microsoftonline.com/consumers/oauth2/v2.0/token";
        public static final String DEFAULT_OAUTH_DEVICE_CODE_URL =
                "https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode";
        public static final String DEFAULT_XBL_AUTHENTICATE_URL =
                "https://user.auth.xboxlive.com/user/authenticate";
        public static final String DEFAULT_XSTS_AUTHORIZE_URL =
                "https://xsts.auth.xboxlive.com/xsts/authorize";
        public static final String DEFAULT_MC_LOGIN_WITH_XBOX_URL =
                "https://api.minecraftservices.com/authentication/login_with_xbox";
        public static final String DEFAULT_MC_PROFILE_URL =
                "https://api.minecraftservices.com/minecraft/profile";

        public AuthEndpoints {
            Objects.requireNonNull(oauthTokenUrl, "oauthTokenUrl");
            Objects.requireNonNull(oauthDeviceCodeUrl, "oauthDeviceCodeUrl");
            Objects.requireNonNull(xblAuthenticateUrl, "xblAuthenticateUrl");
            Objects.requireNonNull(xstsAuthorizeUrl, "xstsAuthorizeUrl");
            Objects.requireNonNull(mcLoginWithXboxUrl, "mcLoginWithXboxUrl");
            Objects.requireNonNull(mcProfileUrl, "mcProfileUrl");
        }

        public static AuthEndpoints defaults() {
            return new AuthEndpoints(
                    DEFAULT_OAUTH_TOKEN_URL,
                    DEFAULT_OAUTH_DEVICE_CODE_URL,
                    DEFAULT_XBL_AUTHENTICATE_URL,
                    DEFAULT_XSTS_AUTHORIZE_URL,
                    DEFAULT_MC_LOGIN_WITH_XBOX_URL,
                    DEFAULT_MC_PROFILE_URL
            );
        }
    }

    /**
     * Completed 5-hop Minecraft authentication session returned to the Rust shell.
     * Sensitive tokens are redacted in {@link #toString()}.
     */
    record AuthSession(
            String uuid,
            String username,
            String mcAccessToken,
            long mcExpiresIn,
            String mcExpiresAt,
            String refreshToken
    ) {
        public AuthSession {
            Objects.requireNonNull(uuid, "uuid");
            Objects.requireNonNull(username, "username");
            Objects.requireNonNull(mcAccessToken, "mcAccessToken");
            Objects.requireNonNull(mcExpiresAt, "mcExpiresAt");
            Objects.requireNonNull(refreshToken, "refreshToken");
        }

        @Override
        public String toString() {
            return "AuthSession[uuid=" + uuid
                    + ", username=" + username
                    + ", mcAccessToken=" + LaunchLogRedactor.REDACTED
                    + ", mcExpiresIn=" + mcExpiresIn
                    + ", mcExpiresAt=" + mcExpiresAt
                    + ", refreshToken=" + LaunchLogRedactor.REDACTED + "]";
        }
    }

    /**
     * Result of initiating Microsoft OAuth 2.0 Device Code flow.
     */
    record DeviceCodeStartResult(
            String deviceCode,
            String userCode,
            String verificationUri,
            int expiresIn,
            int interval,
            String message
    ) {
        public DeviceCodeStartResult {
            Objects.requireNonNull(deviceCode, "deviceCode");
            Objects.requireNonNull(userCode, "userCode");
            Objects.requireNonNull(verificationUri, "verificationUri");
        }

        @Override
        public String toString() {
            return "DeviceCodeStartResult[deviceCode=" + LaunchLogRedactor.REDACTED
                    + ", userCode=" + userCode
                    + ", verificationUri=" + verificationUri
                    + ", expiresIn=" + expiresIn
                    + ", interval=" + interval + "]";
        }
    }

    enum DeviceCodePollStatus {
        PENDING,
        SLOW_DOWN,
        SUCCESS,
        EXPIRED,
        DECLINED
    }

    /**
     * Single-shot Device Code poll outcome. {@code session} is non-null exclusively when
     * {@code status == DeviceCodePollStatus.SUCCESS}.
     */
    record DeviceCodePollResult(
            DeviceCodePollStatus status,
            AuthSession session,
            String message
    ) {
        public DeviceCodePollResult {
            Objects.requireNonNull(status, "status");
        }

        public static DeviceCodePollResult pending() {
            return new DeviceCodePollResult(DeviceCodePollStatus.PENDING, null, null);
        }

        public static DeviceCodePollResult slowDown() {
            return new DeviceCodePollResult(DeviceCodePollStatus.SLOW_DOWN, null, null);
        }

        public static DeviceCodePollResult expired(String message) {
            return new DeviceCodePollResult(DeviceCodePollStatus.EXPIRED, null, message);
        }

        public static DeviceCodePollResult declined(String message) {
            return new DeviceCodePollResult(DeviceCodePollStatus.DECLINED, null, message);
        }

        public static DeviceCodePollResult success(AuthSession session) {
            return new DeviceCodePollResult(
                    DeviceCodePollStatus.SUCCESS,
                    Objects.requireNonNull(session, "session"),
                    null
            );
        }
    }

    /**
     * Exchanges an authorization code + PKCE verifier through the full 5-hop MSA -&gt; Minecraft chain.
     */
    AuthSession exchangeCode(
            String clientId,
            String code,
            String redirectUri,
            String codeVerifier,
            int timeoutMs
    );

    /**
     * Starts a Microsoft OAuth 2.0 Device Code grant.
     */
    DeviceCodeStartResult startDeviceCode(String clientId, int timeoutMs);

    /**
     * Performs a single poll against the Microsoft OAuth 2.0 token endpoint for a pending device code;
     * on token issuance, immediately executes hops 2–5 and returns {@link DeviceCodePollStatus#SUCCESS}.
     */
    DeviceCodePollResult pollDeviceCode(String clientId, String deviceCode, int timeoutMs);

    /**
     * Refreshes an existing Microsoft refresh token through hops 1–5, preserving rotated refresh tokens.
     */
    AuthSession refresh(String clientId, String refreshToken, int timeoutMs);
}
