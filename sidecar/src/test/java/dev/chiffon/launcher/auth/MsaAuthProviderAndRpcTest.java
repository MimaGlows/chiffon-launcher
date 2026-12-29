package dev.chiffon.launcher.auth;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.chiffon.launcher.adapter.AuthProviderAdapter;
import dev.chiffon.launcher.adapter.MsaAuthProviderAdapter;
import dev.chiffon.launcher.launch.LaunchLogRedactor;
import dev.chiffon.launcher.sidecar.JsonRpcServer;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.storage.DataDirectoryResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MsaAuthProviderAndRpcTest {
    private static final String TEST_CLIENT_ID = "12345678-1234-4123-8123-123456789abc";
    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.parse("2026-12-29T10:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path tempDir;

    private HttpServer httpServer;
    private AuthProviderAdapter.AuthEndpoints endpoints;

    private final AtomicReference<Map<String, String>> lastOAuthForm = new AtomicReference<>();
    private final AtomicReference<String> lastXblBody = new AtomicReference<>();
    private final AtomicReference<String> lastXstsBody = new AtomicReference<>();
    private final AtomicReference<String> lastMcLoginBody = new AtomicReference<>();
    private final AtomicReference<String> lastProfileAuthHeader = new AtomicReference<>();

    private volatile int oauthStatus = 200;
    private volatile String oauthResponseJson = "";
    private volatile int deviceCodeStatus = 200;
    private volatile String deviceCodeResponseJson = "";
    private volatile int xblStatus = 200;
    private volatile String xblResponseJson = "";
    private volatile int xstsStatus = 200;
    private volatile String xstsResponseJson = "";
    private volatile int mcLoginStatus = 200;
    private volatile String mcLoginResponseJson = "";
    private volatile int mcProfileStatus = 200;
    private volatile String mcProfileResponseJson = "";

    @BeforeEach
    void setUp() throws IOException {
        resetHappyPathResponses();

        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = httpServer.getAddress().getPort();
        String base = "http://127.0.0.1:" + port;

        httpServer.createContext("/oauth/token", ex -> {
            String body = readBody(ex);
            lastOAuthForm.set(parseForm(body));
            writeJson(ex, oauthStatus, oauthResponseJson);
        });
        httpServer.createContext("/oauth/devicecode", ex -> {
            String body = readBody(ex);
            lastOAuthForm.set(parseForm(body));
            writeJson(ex, deviceCodeStatus, deviceCodeResponseJson);
        });
        httpServer.createContext("/xbl/authenticate", ex -> {
            lastXblBody.set(readBody(ex));
            writeJson(ex, xblStatus, xblResponseJson);
        });
        httpServer.createContext("/xsts/authorize", ex -> {
            lastXstsBody.set(readBody(ex));
            writeJson(ex, xstsStatus, xstsResponseJson);
        });
        httpServer.createContext("/mc/login_with_xbox", ex -> {
            lastMcLoginBody.set(readBody(ex));
            writeJson(ex, mcLoginStatus, mcLoginResponseJson);
        });
        httpServer.createContext("/mc/profile", ex -> {
            lastProfileAuthHeader.set(ex.getRequestHeaders().getFirst("Authorization"));
            writeJson(ex, mcProfileStatus, mcProfileResponseJson);
        });
        httpServer.start();

        endpoints = new AuthProviderAdapter.AuthEndpoints(
                base + "/oauth/token",
                base + "/oauth/devicecode",
                base + "/xbl/authenticate",
                base + "/xsts/authorize",
                base + "/mc/login_with_xbox",
                base + "/mc/profile"
        );
    }

    @AfterEach
    void tearDown() {
        if (httpServer != null) {
            httpServer.stop(0);
        }
    }

    private void resetHappyPathResponses() {
        oauthStatus = 200;
        oauthResponseJson = """
                {"access_token":"msa-access-secret-1","refresh_token":"msa-refresh-secret-1","expires_in":3600}
                """;
        deviceCodeStatus = 200;
        deviceCodeResponseJson = """
                {
                  "device_code":"dev-code-secret-1",
                  "user_code":"ABCD-1234",
                  "verification_uri":"https://www.microsoft.com/link",
                  "expires_in":900,
                  "interval":5,
                  "message":"Open https://www.microsoft.com/link and enter ABCD-1234"
                }
                """;
        xblStatus = 200;
        xblResponseJson = """
                {"Token":"xbl-token-secret-1","DisplayClaims":{"xui":[{"uhs":"uhs-12345"}]}}
                """;
        xstsStatus = 200;
        xstsResponseJson = """
                {"Token":"xsts-token-secret-1","DisplayClaims":{"xui":[{"uhs":"uhs-12345"}]}}
                """;
        mcLoginStatus = 200;
        mcLoginResponseJson = """
                {"access_token":"mc-jwt-secret-1","expires_in":86400}
                """;
        mcProfileStatus = 200;
        mcProfileResponseJson = """
                {"id":"069a79f444e94726a5befca90e38aaf5","name":"NotchTest"}
                """;
    }

    private JsonRpcServer createServer(StringWriter writer) {
        Path dataDir = tempDir.resolve("data");
        Path cacheDir = dataDir.resolve("cache").resolve("hmcl");
        MsaAuthProviderAdapter adapter = new MsaAuthProviderAdapter(endpoints, FIXED_CLOCK);
        return new JsonRpcServer(
                "0.1.0-test",
                dataDir,
                DataDirectoryResolver.MODE_EXPLICIT,
                cacheDir,
                writer,
                null,
                50L,
                null,
                null,
                2,
                32,
                null,
                null,
                null,
                null,
                null,
                adapter,
                1024L * 1024L,
                null
        );
    }

    @Test
    void exchangeCodeCompletesFiveHopFlowPassesPkceAndWritesZeroFiles() throws Exception {
        StringWriter out = new StringWriter();
        JsonRpcServer server = createServer(out);

        String req = """
                {"jsonrpc":"2.0","id":1,"method":"auth.exchangeCode","params":{
                  "client_id":"%s",
                  "code":"auth-code-secret-99",
                  "redirect_uri":"http://127.0.0.1:43210/callback",
                  "code_verifier":"pkce-verifier-secret-99"
                }}
                """.formatted(TEST_CLIENT_ID);

        JsonRpcServer.DispatchOutcome outcome = server.handleLine(req);
        JsonObject resp = JsonParser.parseString(outcome.responseJson()).getAsJsonObject();
        JsonObject result = resp.getAsJsonObject("result");

        assertEquals("069a79f4-44e9-4726-a5be-fca90e38aaf5", result.get("uuid").getAsString());
        assertEquals("NotchTest", result.get("username").getAsString());
        assertEquals("mc-jwt-secret-1", result.get("mc_access_token").getAsString());
        assertEquals(86400L, result.get("mc_expires_in").getAsLong());
        assertEquals("2026-12-30T10:00:00Z", result.get("mc_expires_at").getAsString());
        assertEquals("msa-refresh-secret-1", result.get("refresh_token").getAsString());

        // Verify PKCE and OAuth form params
        Map<String, String> form = lastOAuthForm.get();
        assertNotNull(form);
        assertEquals(TEST_CLIENT_ID, form.get("client_id"));
        assertEquals("authorization_code", form.get("grant_type"));
        assertEquals("auth-code-secret-99", form.get("code"));
        assertEquals("http://127.0.0.1:43210/callback", form.get("redirect_uri"));
        assertEquals("pkce-verifier-secret-99", form.get("code_verifier"));
        assertEquals(AuthProviderAdapter.MSA_SCOPE, form.get("scope"));

        // Verify XBL -> XSTS -> MC Services payloads and Bearer header
        assertTrue(lastXblBody.get().contains("\"RpsTicket\":\"d=msa-access-secret-1\""));
        assertTrue(lastXstsBody.get().contains("\"xbl-token-secret-1\""));
        assertTrue(lastMcLoginBody.get().contains("\"identityToken\":\"XBL3.0 x=uhs-12345;xsts-token-secret-1\""));
        assertEquals("Bearer mc-jwt-secret-1", lastProfileAuthHeader.get());

        // Stateless invariant: zero files written under <data_dir>
        assertFalse(Files.exists(tempDir.resolve("data")));
    }

    @Test
    void deviceCodeStartAndPollTransitionsPendingSlowDownSuccessExpiredAndDeclined() {
        JsonRpcServer server = createServer(new StringWriter());

        // 1. Start device code
        String startReq = """
                {"jsonrpc":"2.0","id":10,"method":"auth.deviceCode.start","params":{"client_id":"%s"}}
                """.formatted(TEST_CLIENT_ID);
        JsonObject startResult = JsonParser.parseString(server.handleLine(startReq).responseJson())
                .getAsJsonObject()
                .getAsJsonObject("result");
        assertEquals("dev-code-secret-1", startResult.get("device_code").getAsString());
        assertEquals("ABCD-1234", startResult.get("user_code").getAsString());
        assertEquals("https://www.microsoft.com/link", startResult.get("verification_uri").getAsString());
        assertEquals(900, startResult.get("expires_in").getAsInt());
        assertEquals(5, startResult.get("interval").getAsInt());
        assertEquals(AuthProviderAdapter.MSA_SCOPE, lastOAuthForm.get().get("scope"));

        String pollReq = """
                {"jsonrpc":"2.0","id":11,"method":"auth.deviceCode.poll","params":{
                  "client_id":"%s",
                  "device_code":"dev-code-secret-1"
                }}
                """.formatted(TEST_CLIENT_ID);

        // 2. PENDING
        oauthStatus = 400;
        oauthResponseJson = """
                {"error":"authorization_pending","error_description":"Waiting for user"}
                """;
        JsonObject pendingRes = JsonParser.parseString(server.handleLine(pollReq).responseJson())
                .getAsJsonObject()
                .getAsJsonObject("result");
        assertEquals("PENDING", pendingRes.get("status").getAsString());
        assertTrue(pendingRes.get("account").isJsonNull());

        // 3. SLOW_DOWN
        oauthStatus = 400;
        oauthResponseJson = """
                {"error":"slow_down"}
                """;
        JsonObject slowRes = JsonParser.parseString(server.handleLine(pollReq).responseJson())
                .getAsJsonObject()
                .getAsJsonObject("result");
        assertEquals("SLOW_DOWN", slowRes.get("status").getAsString());
        assertTrue(slowRes.get("account").isJsonNull());

        // 4. EXPIRED
        oauthStatus = 400;
        oauthResponseJson = """
                {"error":"expired_token"}
                """;
        JsonObject expiredRes = JsonParser.parseString(server.handleLine(pollReq).responseJson())
                .getAsJsonObject()
                .getAsJsonObject("result");
        assertEquals("EXPIRED", expiredRes.get("status").getAsString());
        assertTrue(expiredRes.get("account").isJsonNull());

        // 5. DECLINED
        oauthStatus = 400;
        oauthResponseJson = """
                {"error":"authorization_declined"}
                """;
        JsonObject declinedRes = JsonParser.parseString(server.handleLine(pollReq).responseJson())
                .getAsJsonObject()
                .getAsJsonObject("result");
        assertEquals("DECLINED", declinedRes.get("status").getAsString());

        // 6. SUCCESS
        oauthStatus = 200;
        oauthResponseJson = """
                {"access_token":"msa-dev-access-2","refresh_token":"msa-dev-refresh-2","expires_in":3600}
                """;
        JsonObject okRes = JsonParser.parseString(server.handleLine(pollReq).responseJson())
                .getAsJsonObject()
                .getAsJsonObject("result");
        assertEquals("SUCCESS", okRes.get("status").getAsString());
        JsonObject acct = okRes.getAsJsonObject("account");
        assertEquals("069a79f4-44e9-4726-a5be-fca90e38aaf5", acct.get("uuid").getAsString());
        assertEquals("msa-dev-refresh-2", acct.get("refresh_token").getAsString());
        assertEquals("urn:ietf:params:oauth:grant-type:device_code", lastOAuthForm.get().get("grant_type"));
    }

    @Test
    void refreshRotatesRefreshTokenAndMaps4xxToAuthTokenRefreshFailed() {
        JsonRpcServer server = createServer(new StringWriter());

        oauthStatus = 200;
        oauthResponseJson = """
                {"access_token":"msa-refreshed-access","refresh_token":"msa-rotated-refresh-token","expires_in":3600}
                """;
        String refreshReq = """
                {"jsonrpc":"2.0","id":20,"method":"auth.refresh","params":{
                  "client_id":"%s",
                  "refresh_token":"msa-old-refresh-token"
                }}
                """.formatted(TEST_CLIENT_ID);

        JsonObject okResult = JsonParser.parseString(server.handleLine(refreshReq).responseJson())
                .getAsJsonObject()
                .getAsJsonObject("result");
        assertEquals("msa-rotated-refresh-token", okResult.get("refresh_token").getAsString());
        assertEquals("refresh_token", lastOAuthForm.get().get("grant_type"));
        assertEquals("msa-old-refresh-token", lastOAuthForm.get().get("refresh_token"));

        // When upstream revokes refresh token -> AUTH_TOKEN_REFRESH_FAILED (-32108)
        oauthStatus = 400;
        oauthResponseJson = """
                {"error":"invalid_grant","error_description":"AADSTS70000: refresh_token=msa-old-refresh-token expired"}
                """;
        JsonObject errResp = JsonParser.parseString(server.handleLine(refreshReq).responseJson())
                .getAsJsonObject()
                .getAsJsonObject("error");
        assertEquals(RpcErrorCode.AUTH_TOKEN_REFRESH_FAILED.rpcCode(), errResp.get("code").getAsInt());
        assertEquals("AUTH_TOKEN_REFRESH_FAILED", errResp.getAsJsonObject("data").get("code").getAsString());
        assertFalse(errResp.get("message").getAsString().contains("msa-old-refresh-token"));
        assertTrue(errResp.get("message").getAsString().contains(LaunchLogRedactor.REDACTED));
    }

    @Test
    void xstsErrorsMapXerrAndProfile404MapsToNoMinecraftProfile() {
        JsonRpcServer server = createServer(new StringWriter());
        String exchangeReq = """
                {"jsonrpc":"2.0","id":30,"method":"auth.exchangeCode","params":{
                  "client_id":"%s",
                  "code":"c1",
                  "redirect_uri":"http://127.0.0.1:45555/callback",
                  "code_verifier":"v1"
                }}
                """.formatted(TEST_CLIENT_ID);

        // XSTS XErr 2148916233 (No Xbox account)
        xstsStatus = 401;
        xstsResponseJson = """
                {"Identity":"0","XErr":2148916233,"Message":"","Redirect":"https://start.ui.xboxlive.com/CreateAccount"}
                """;
        JsonObject xstsErr = JsonParser.parseString(server.handleLine(exchangeReq).responseJson())
                .getAsJsonObject()
                .getAsJsonObject("error");
        assertEquals(RpcErrorCode.AUTH_XSTS_ERROR.rpcCode(), xstsErr.get("code").getAsInt());
        JsonObject xstsData = xstsErr.getAsJsonObject("data");
        assertEquals("AUTH_XSTS_ERROR", xstsData.get("code").getAsString());
        assertEquals(2148916233L, xstsData.getAsJsonObject("details").get("xerr").getAsLong());
        assertEquals("NO_XBOX_ACCOUNT", xstsData.getAsJsonObject("details").get("xsts_reason").getAsString());

        // Restore XSTS, fail profile with 404 -> AUTH_NO_MINECRAFT_PROFILE (-32107)
        resetHappyPathResponses();
        mcProfileStatus = 404;
        mcProfileResponseJson = """
                {"path":"/minecraft/profile","errorType":"NOT_FOUND","error":"NOT_FOUND"}
                """;
        JsonObject profileErr = JsonParser.parseString(server.handleLine(exchangeReq).responseJson())
                .getAsJsonObject()
                .getAsJsonObject("error");
        assertEquals(RpcErrorCode.AUTH_NO_MINECRAFT_PROFILE.rpcCode(), profileErr.get("code").getAsInt());
        assertEquals("AUTH_NO_MINECRAFT_PROFILE", profileErr.getAsJsonObject("data").get("code").getAsString());

        // Upstream 503 on XBL -> AUTH_PROVIDER_ERROR (-32110)
        resetHappyPathResponses();
        xblStatus = 503;
        xblResponseJson = "Service Unavailable";
        JsonObject providerErr = JsonParser.parseString(server.handleLine(exchangeReq).responseJson())
                .getAsJsonObject()
                .getAsJsonObject("error");
        assertEquals(RpcErrorCode.AUTH_PROVIDER_ERROR.rpcCode(), providerErr.get("code").getAsInt());
        assertEquals("AUTH_PROVIDER_ERROR", providerErr.getAsJsonObject("data").get("code").getAsString());
        assertTrue(providerErr.getAsJsonObject("data").get("retryable").getAsBoolean());
    }

    @Test
    void asyncDispatchOnAuthWorkerPoolDoesNotBlockPing() throws Exception {
        List<String> lines = new CopyOnWriteArrayList<>();
        StringWriter writer = new StringWriter() {
            @Override
            public void flush() {
                String content = getBuffer().toString();
                if (!content.isEmpty()) {
                    for (String line : content.split("\n")) {
                        if (!line.isBlank()) {
                            lines.add(line.trim());
                        }
                    }
                    getBuffer().setLength(0);
                }
            }
        };

        // Slow device code endpoint
        AtomicInteger deviceCodeCalls = new AtomicInteger();
        HttpServer slowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = slowServer.getAddress().getPort();
        slowServer.createContext("/slow/devicecode", ex -> {
            deviceCodeCalls.incrementAndGet();
            try {
                Thread.sleep(250);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            writeJson(ex, 200, deviceCodeResponseJson);
        });
        slowServer.start();
        try {
            String base = "http://127.0.0.1:" + port;
            AuthProviderAdapter.AuthEndpoints slowEndpoints = new AuthProviderAdapter.AuthEndpoints(
                    endpoints.oauthTokenUrl(),
                    base + "/slow/devicecode",
                    endpoints.xblAuthenticateUrl(),
                    endpoints.xstsAuthorizeUrl(),
                    endpoints.mcLoginWithXboxUrl(),
                    endpoints.mcProfileUrl()
            );
            JsonRpcServer rpc = new JsonRpcServer(
                    "0.1.0-test",
                    tempDir.resolve("async-data"),
                    DataDirectoryResolver.MODE_EXPLICIT,
                    tempDir.resolve("async-data/cache/hmcl"),
                    writer,
                    null,
                    50L,
                    null,
                    null,
                    2,
                    32,
                    null,
                    null,
                    null,
                    null,
                    null,
                    new MsaAuthProviderAdapter(slowEndpoints, FIXED_CLOCK),
                    1024L * 1024L,
                    null
            );

            rpc.processLine("""
                    {"jsonrpc":"2.0","id":100,"method":"auth.deviceCode.start","params":{"client_id":"%s"}}
                    """.formatted(TEST_CLIENT_ID));
            rpc.processLine("""
                    {"jsonrpc":"2.0","id":101,"method":"system.ping","params":{}}
                    """);

            // system.ping responds immediately before slow auth finishes
            assertEquals(1, lines.size());
            assertEquals(101, JsonParser.parseString(lines.get(0)).getAsJsonObject().get("id").getAsInt());

            long deadline = System.currentTimeMillis() + 3000;
            while (lines.size() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(2, lines.size());
            assertEquals(100, JsonParser.parseString(lines.get(1)).getAsJsonObject().get("id").getAsInt());
            assertEquals(1, deviceCodeCalls.get());
            rpc.initiateShutdown();
        } finally {
            slowServer.stop(0);
        }
    }

    @Test
    void secretRedactorRedactsAllAuthTokensAndHeaders() {
        String sample = "POST body refresh_token=rt_secret_1&access_token=at_secret_2&code=cd_secret_3"
                + "&code_verifier=cv_secret_4&device_code=dc_secret_5 "
                + "{\"RpsTicket\":\"d=rps_secret_6\",\"identityToken\":\"XBL3.0 x=uhs;xsts_secret_7\","
                + "\"refresh_token\":\"rt_json_8\",\"access_token\":\"at_json_9\",\"code\":\"cd_json_10\","
                + "\"code_verifier\":\"cv_json_11\",\"device_code\":\"dc_json_12\"} "
                + "Authorization: Bearer bearer_secret_13";

        String redacted = LaunchLogRedactor.redactText(sample, (String) null);

        for (String leaked : List.of(
                "rt_secret_1",
                "at_secret_2",
                "cd_secret_3",
                "cv_secret_4",
                "dc_secret_5",
                "rps_secret_6",
                "xsts_secret_7",
                "rt_json_8",
                "at_json_9",
                "cd_json_10",
                "cv_json_11",
                "dc_json_12",
                "bearer_secret_13"
        )) {
            assertFalse(redacted.contains(leaked), "Expected secret to be redacted: " + leaked + " in " + redacted);
        }
        assertTrue(redacted.contains("Authorization: Bearer [REDACTED]"));
        assertTrue(redacted.contains("\"RpsTicket\":\"[REDACTED]\""));
        assertTrue(redacted.contains("\"identityToken\":\"[REDACTED]\""));
    }

    private static String readBody(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void writeJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static Map<String, String> parseForm(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return map;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }
}
