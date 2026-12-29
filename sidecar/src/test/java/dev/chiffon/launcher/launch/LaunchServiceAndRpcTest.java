package dev.chiffon.launcher.launch;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import dev.chiffon.launcher.adapter.GameInstallAdapter;
import dev.chiffon.launcher.adapter.GameLaunchAdapter;
import dev.chiffon.launcher.runtime.JavaRuntimeInspector;
import dev.chiffon.launcher.runtime.RuntimePlatform;
import dev.chiffon.launcher.runtime.RuntimeService;
import dev.chiffon.launcher.shared.SharedResourceCoordinator;
import dev.chiffon.launcher.sidecar.JsonRpcServer;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.source.SourceRecord;
import dev.chiffon.launcher.source.SourceStore;
import dev.chiffon.launcher.storage.DataDirectoryResolver;
import dev.chiffonupdater.core.crypto.Ed25519Keys;
import dev.chiffonupdater.core.crypto.HashUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LaunchServiceAndRpcTest {

    @Test
    void prepareGuardsNotInstalledRuntimeNotReadyAlreadyRunningAndSyncBusy(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair kp = generateEd25519KeyPair();
        String pubB64 = Ed25519Keys.encodePublicKeyBase64(kp.getPublic());
        String fp = Ed25519Keys.fingerprint(kp.getPublic());

        SourceStore store = new SourceStore(dataDir);
        store.saveAll(List.of(
                sampleRecord("stage-21", "1.21.1", "neoforge", "21.1.268", pubB64, fp),
                sampleRecord("stage-26", "26.1.2", "fabric", "0.16.10", pubB64, fp)
        ));

        Set<String> installed = ConcurrentHashMap.newKeySet();
        Path fakeJava21Home = createFakeJavaHome(tempDir.resolve("fake-java21"), 21);

        GameInstallAdapter mockInstall = mockInstallAdapter(dataDir.resolve("shared"), installed);
        GameLaunchAdapter mockLaunch = simpleMockLaunchAdapter();
        JavaRuntimeInspector inspector = fakeInspector(Map.of(fakeJava21Home.toAbsolutePath().normalize(), 21));

        CountDownLatch syncEntered = new CountDownLatch(1);
        CountDownLatch releaseSync = new CountDownLatch(1);

        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/pack/release.json", ex -> {
            syncEntered.countDown();
            try {
                releaseSync.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(ex, 503, "busy".getBytes(StandardCharsets.UTF_8));
        });
        http.start();
        try {
            String releaseUrl = "http://127.0.0.1:" + http.getAddress().getPort() + "/pack/release.json";
            store.saveAll(List.of(
                    sampleRecord("stage-21", "1.21.1", "neoforge", "21.1.268", pubB64, fp, releaseUrl),
                    sampleRecord("stage-26", "26.1.2", "fabric", "0.16.10", pubB64, fp, releaseUrl)
            ));

            JsonRpcServer server = new JsonRpcServer(
                    "0.1.0-test",
                    dataDir,
                    DataDirectoryResolver.MODE_EXPLICIT,
                    dataDir.resolve("cache/hmcl"),
                    null,
                    null,
                    20L,
                    null,
                    null,
                    2,
                    32,
                    RuntimePlatform.detectCurrent(),
                    inspector,
                    null,
                    mockInstall,
                    mockLaunch,
                    RuntimeService.DEFAULT_MAX_ARCHIVE_BYTES,
                    fakeJava21Home
            );
            try {
                // 1. Not installed -> GAME_NOT_INSTALLED (-32090)
                JsonObject respNotInstalled = call(server, "launch.prepare", offlinePrepareParams("stage-21", false, null));
                assertRpcError(respNotInstalled, RpcErrorCode.GAME_NOT_INSTALLED);

                // 2. Installed for 26.1.2, but Java 25 missing -> RUNTIME_NOT_READY (-32091)
                installed.add("26.1.2-fabric-0.16.10");
                JsonObject respNoRuntime = call(server, "launch.prepare", offlinePrepareParams("stage-26", false, null));
                assertRpcError(respNoRuntime, RpcErrorCode.RUNTIME_NOT_READY);

                // 3. Installed for 1.21.1 + Java 21 ready -> succeeds
                installed.add("1.21.1-neoforge-21.1.268");
                JsonObject respOk = call(server, "launch.prepare", offlinePrepareParams("stage-21", false, null));
                assertFalse(respOk.has("error"), "Unexpected error: " + respOk);

                // 4. Already running -> GAME_ALREADY_RUNNING (-32092)
                JsonObject reportRunning = new JsonObject();
                reportRunning.addProperty("stage_id", "stage-21");
                reportRunning.addProperty("version_id", "1.21.1-neoforge-21.1.268");
                reportRunning.addProperty("state", "RUNNING");
                reportRunning.addProperty("pid", 12345);
                assertFalse(call(server, "launch.reportState", reportRunning).has("error"));

                JsonObject respAlreadyRunning = call(server, "launch.prepare", offlinePrepareParams("stage-21", false, null));
                assertRpcError(respAlreadyRunning, RpcErrorCode.GAME_ALREADY_RUNNING);

                // Exit game to release mutex
                JsonObject reportExited = new JsonObject();
                reportExited.addProperty("stage_id", "stage-21");
                reportExited.addProperty("state", "EXITED");
                reportExited.addProperty("exit_code", 0);
                reportExited.addProperty("crashed", false);
                assertFalse(call(server, "launch.reportState", reportExited).has("error"));

                // 5. While sync.apply is active -> launch.prepare returns STAGE_BUSY (-32051)
                JsonObject applyParams = new JsonObject();
                applyParams.addProperty("stage_id", "stage-21");
                JsonObject applyResp = call(server, "sync.apply", applyParams);
                assertFalse(applyResp.has("error"), "sync.apply failed: " + applyResp);
                assertTrue(syncEntered.await(10, TimeUnit.SECONDS), "sync.apply did not reach pre-download hook");

                JsonObject respSyncBusy = call(server, "launch.prepare", offlinePrepareParams("stage-21", false, null));
                assertRpcError(respSyncBusy, RpcErrorCode.STAGE_BUSY);
            } finally {
                releaseSync.countDown();
                shutdownServer(server);
            }
        } finally {
            http.stop(0);
        }
    }

    @Test
    void runningGameBlocksSyncAndSourceMutationsUntilExited(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair kp = generateEd25519KeyPair();
        String pubB64 = Ed25519Keys.encodePublicKeyBase64(kp.getPublic());
        String fp = Ed25519Keys.fingerprint(kp.getPublic());

        HttpServer http = startSignedReleaseServer(kp, "smp-one");
        try {
            String releaseUrl = "http://127.0.0.1:" + http.getAddress().getPort() + "/pack/release.json";
            SourceStore store = new SourceStore(dataDir);
            store.saveAll(List.of(sampleRecord("smp-one", "1.21.1", "neoforge", "21.1.268", pubB64, fp, releaseUrl)));

            BlockingQueue<JsonObject> notifications = new LinkedBlockingQueue<>();
            JsonRpcServer server = newServer(dataDir, ConcurrentHashMap.newKeySet(), simpleMockLaunchAdapter(), null, notifications);
            try {
                // Report RUNNING
                JsonObject reportRunning = new JsonObject();
                reportRunning.addProperty("stage_id", "smp-one");
                reportRunning.addProperty("version_id", "1.21.1-neoforge-21.1.268");
                reportRunning.addProperty("state", "RUNNING");
                reportRunning.addProperty("pid", 9988);
                reportRunning.addProperty("log_file", dataDir.resolve("instances/smp-one/logs/game.log").toString());
                JsonObject runningResp = call(server, "launch.reportState", reportRunning);
                assertFalse(runningResp.has("error"), "reportState(RUNNING) failed: " + runningResp);

                JsonObject evtRunning = notifications.poll(3, TimeUnit.SECONDS);
                assertNotNull(evtRunning, "Expected event.gameStateChanged for RUNNING");
                assertEquals("event.gameStateChanged", evtRunning.get("method").getAsString());
                JsonObject evtParams = evtRunning.getAsJsonObject("params");
                assertEquals("smp-one", evtParams.get("stage_id").getAsString());
                assertEquals("1.21.1-neoforge-21.1.268", evtParams.get("version_id").getAsString());
                assertEquals("RUNNING", evtParams.get("state").getAsString());
                assertEquals(9988L, evtParams.get("pid").getAsLong());
                assertTrue(evtParams.get("exit_code").isJsonNull());
                assertFalse(evtParams.get("crashed").getAsBoolean());
                assertFalse(evtParams.get("timestamp").getAsString().isBlank());

                // sync.apply -> STAGE_BUSY
                JsonObject applyParams = new JsonObject();
                applyParams.addProperty("stage_id", "smp-one");
                assertRpcError(call(server, "sync.apply", applyParams), RpcErrorCode.STAGE_BUSY);

                // sync.setOptionalSelections -> STAGE_BUSY
                JsonObject optParams = new JsonObject();
                optParams.addProperty("stage_id", "smp-one");
                JsonObject selections = new JsonObject();
                selections.addProperty("shaders", true);
                optParams.add("selections", selections);
                assertRpcError(call(server, "sync.setOptionalSelections", optParams), RpcErrorCode.STAGE_BUSY);

                // source.remove -> STAGE_BUSY
                JsonObject removeParams = new JsonObject();
                removeParams.addProperty("stage_id", "smp-one");
                assertRpcError(call(server, "source.remove", removeParams), RpcErrorCode.STAGE_BUSY);

                // source.trust on running stage -> STAGE_BUSY
                JsonObject trustParams = new JsonObject();
                trustParams.addProperty("release_url", releaseUrl);
                trustParams.addProperty("public_key", pubB64);
                trustParams.addProperty("expected_public_key_fingerprint", fp);
                trustParams.addProperty("stage_id", "smp-one");
                assertRpcError(call(server, "source.trust", trustParams), RpcErrorCode.STAGE_BUSY);

                // Report EXITED -> releases mutex and emits event.gameStateChanged
                JsonObject reportExited = new JsonObject();
                reportExited.addProperty("stage_id", "smp-one");
                reportExited.addProperty("state", "EXITED");
                reportExited.addProperty("exit_code", 0);
                reportExited.addProperty("crashed", false);
                assertFalse(call(server, "launch.reportState", reportExited).has("error"));

                JsonObject evtExited = notifications.poll(3, TimeUnit.SECONDS);
                assertNotNull(evtExited, "Expected event.gameStateChanged for EXITED");
                assertEquals("event.gameStateChanged", evtExited.get("method").getAsString());
                assertEquals("EXITED", evtExited.getAsJsonObject("params").get("state").getAsString());
                assertEquals(0, evtExited.getAsJsonObject("params").get("exit_code").getAsInt());
                assertEquals(9988L, evtExited.getAsJsonObject("params").get("pid").getAsLong());

                // Mutex released: sync.setOptionalSelections and source.remove now succeed
                JsonObject optAfter = call(server, "sync.setOptionalSelections", optParams);
                assertFalse(optAfter.has("error"), "Expected setOptionalSelections to succeed after EXITED: " + optAfter);

                JsonObject removeAfter = call(server, "source.remove", removeParams);
                assertFalse(removeAfter.has("error"), "Expected source.remove to succeed after EXITED: " + removeAfter);
                assertTrue(removeAfter.getAsJsonObject("result").get("removed").getAsBoolean());
            } finally {
                shutdownServer(server);
            }
        } finally {
            http.stop(0);
        }
    }

    @Test
    void quickPlayTwoArgAppendFallbackRejectionAndManagedEnvInjection(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair kp = generateEd25519KeyPair();
        String pubB64 = Ed25519Keys.encodePublicKeyBase64(kp.getPublic());
        String fp = Ed25519Keys.fingerprint(kp.getPublic());

        SourceStore store = new SourceStore(dataDir);
        store.saveAll(List.of(
                sampleRecord("stage-qp", "1.21.1", "vanilla", null, pubB64, fp),
                sampleRecord("stage-fallback", "1.21.1", "vanilla", null, pubB64, fp),
                sampleRecord("stage-bad-cached", "1.21.1", "vanilla", null, pubB64, fp)
        ));

        // Seed verified cached stage.json with BOTH quick_play_address and server_address
        writeVerifiedCachedStage(dataDir, "stage-qp", kp, fp, """
                {
                  "schema_version": 1,
                  "pack_id": "stage-qp",
                  "revision": 2,
                  "quick_play_address": "Quick.Example.COM:25566",
                  "server_address": "status.example.com:25565"
                }
                """);

        // Seed verified cached stage.json with ONLY server_address (fallback case)
        writeVerifiedCachedStage(dataDir, "stage-fallback", kp, fp, """
                {
                  "schema_version": 1,
                  "pack_id": "stage-fallback",
                  "revision": 2,
                  "server_address": "Play.Fallback.Example:25570"
                }
                """);

        // Seed verified cached stage.json with malicious quick_play_address attempting arg injection
        writeVerifiedCachedStage(dataDir, "stage-bad-cached", kp, fp, """
                {
                  "schema_version": 1,
                  "pack_id": "stage-bad-cached",
                  "revision": 2,
                  "quick_play_address": "play.example.com --demo"
                }
                """);

        Set<String> installed = ConcurrentHashMap.newKeySet();
        installed.add("1.21.1");
        Path fakeJava21Home = createFakeJavaHome(tempDir.resolve("fake-java21"), 21);

        AtomicReference<GameLaunchAdapter.LaunchRequest> capturedReq = new AtomicReference<>();
        GameLaunchAdapter mockLaunch = req -> {
            capturedReq.set(req);
            List<String> baseArgs = new ArrayList<>();
            baseArgs.add("-Xmx2048m");
            baseArgs.add("net.minecraft.client.main.Main");
            baseArgs.add("--username");
            baseArgs.add(req.auth().username());
            baseArgs.add("--accessToken");
            baseArgs.add(req.auth().accessToken());
            // Intentionally return empty env and no quickPlay args to also verify LaunchService invariant enforcement
            return new GameLaunchAdapter.LaunchSpec(
                    req.stageId(),
                    req.versionId(),
                    req.mcVersion(),
                    req.javaRuntime().executable().toString(),
                    baseArgs,
                    new LinkedHashMap<>(),
                    req.instanceDir(),
                    req.instanceDir().resolve("logs/launch.log"),
                    req.quickPlayAddress()
            );
        };

        JsonRpcServer server = newServer(dataDir, installed, mockLaunch, fakeJava21Home, null);
        try {
            // 1. join_server=true prefers quick_play_address over server_address and appends 2 separate elements
            JsonObject respQp = call(server, "launch.prepare", offlinePrepareParams("stage-qp", true, null));
            assertFalse(respQp.has("error"), "Unexpected error: " + respQp);
            JsonObject resQp = respQp.getAsJsonObject("result");
            assertEquals("quick.example.com:25566", resQp.get("quick_play_address").getAsString());
            List<String> argsQp = toStringList(resQp.getAsJsonArray("args"));
            assertEquals("--quickPlayMultiplayer", argsQp.get(argsQp.size() - 2));
            assertEquals("quick.example.com:25566", argsQp.get(argsQp.size() - 1));
            assertEquals("1", resQp.getAsJsonObject("env").get("CHIFFON_LAUNCHER_MANAGED").getAsString());

            // 2. Fallback: quick_play_address absent -> falls back to server_address
            JsonObject respFb = call(server, "launch.prepare", offlinePrepareParams("stage-fallback", true, null));
            assertFalse(respFb.has("error"), "Unexpected error: " + respFb);
            JsonObject resFb = respFb.getAsJsonObject("result");
            assertEquals("play.fallback.example:25570", resFb.get("quick_play_address").getAsString());
            List<String> argsFb = toStringList(resFb.getAsJsonArray("args"));
            assertEquals("--quickPlayMultiplayer", argsFb.get(argsFb.size() - 2));
            assertEquals("play.fallback.example:25570", argsFb.get(argsFb.size() - 1));

            // 3. join_server=false omits --quickPlayMultiplayer even when stage.json has address
            JsonObject respNoJoin = call(server, "launch.prepare", offlinePrepareParams("stage-qp", false, null));
            assertFalse(respNoJoin.has("error"));
            JsonObject resNoJoin = respNoJoin.getAsJsonObject("result");
            assertTrue(resNoJoin.get("quick_play_address").isJsonNull());
            assertFalse(toStringList(resNoJoin.getAsJsonArray("args")).contains("--quickPlayMultiplayer"));

            // 4. Argument injection in explicit quick_play_address rejected with INVALID_SERVER_ADDRESS (-32071)
            for (String bad : List.of(
                    "play.example.com --demo",
                    "play.example.com\n--accessToken=leak",
                    "0.0.0.0:25565",
                    "https://play.example.com",
                    "play.example.com:99999"
            )) {
                JsonObject badResp = call(server, "launch.prepare", offlinePrepareParams("stage-qp", true, bad));
                assertRpcError(badResp, RpcErrorCode.INVALID_SERVER_ADDRESS);
            }

            // 5. Argument injection inside cached stage.json quick_play_address is also rejected
            JsonObject badCachedResp = call(server, "launch.prepare", offlinePrepareParams("stage-bad-cached", true, null));
            assertRpcError(badCachedResp, RpcErrorCode.INVALID_SERVER_ADDRESS);

            // 6. MSA mode requires non-blank access_token, validates username and UUID
            JsonObject msaNoToken = offlinePrepareParams("stage-qp", false, null);
            msaNoToken.getAsJsonObject("auth").addProperty("mode", "msa");
            msaNoToken.getAsJsonObject("auth").remove("access_token");
            assertRpcError(call(server, "launch.prepare", msaNoToken), RpcErrorCode.INVALID_PARAMS);

            JsonObject badUuid = offlinePrepareParams("stage-qp", false, null);
            badUuid.getAsJsonObject("auth").addProperty("uuid", "not-a-uuid");
            assertRpcError(call(server, "launch.prepare", badUuid), RpcErrorCode.INVALID_PARAMS);

            JsonObject badUsername = offlinePrepareParams("stage-qp", false, null);
            badUsername.getAsJsonObject("auth").addProperty("username", "bad name --arg");
            assertRpcError(call(server, "launch.prepare", badUsername), RpcErrorCode.INVALID_PARAMS);

            // Valid MSA auth with compact 32-hex UUID succeeds
            JsonObject msaOk = offlinePrepareParams("stage-qp", false, null);
            msaOk.getAsJsonObject("auth").addProperty("mode", "msa");
            msaOk.getAsJsonObject("auth").addProperty("uuid", "069a79f444e94726a5befca90e38aaf5");
            msaOk.getAsJsonObject("auth").addProperty("access_token", "eyJhbGciOiJSUzI1NiJ9.secret.sig");
            JsonObject msaResp = call(server, "launch.prepare", msaOk);
            assertFalse(msaResp.has("error"), "Expected valid MSA prepare to succeed: " + msaResp);
            assertEquals("msa", capturedReq.get().auth().userType());
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void tokenRedactorSanitizesArgsTextExceptionsAndRecordToStrings() {
        String secret = "eyJ0eXAiOiJKV1QiLCJhbGciOiJSUzI1NiJ9.super_secret_payload.sig123";

        List<String> args = List.of(
                "--username", "Steve",
                "--accessToken", secret,
                "--accessToken=" + secret,
                "--gameDir", "/tmp/inst"
        );
        List<String> redactedArgs = LaunchLogRedactor.redactArgs(args, secret);
        assertEquals(List.of(
                "--username", "Steve",
                "--accessToken", "[REDACTED]",
                "--accessToken=[REDACTED]",
                "--gameDir", "/tmp/inst"
        ), redactedArgs);

        String rawLog = "Failed launching with --accessToken " + secret
                + " and payload {\"access_token\":\"" + secret + "\"} and access_token=inline_tok_99";
        String redactedLog = LaunchLogRedactor.redactText(rawLog, secret);
        assertFalse(redactedLog.contains(secret));
        assertFalse(redactedLog.contains("inline_tok_99"));
        assertTrue(redactedLog.contains("--accessToken [REDACTED]"));
        assertTrue(redactedLog.contains("\"access_token\":\"[REDACTED]\""));
        assertTrue(redactedLog.contains("access_token=[REDACTED]"));

        RuntimeException ex = new RuntimeException("boom with token " + secret);
        String redactedEx = LaunchLogRedactor.redactThrowableMessage(ex, secret);
        assertEquals("boom with token [REDACTED]", redactedEx);

        GameLaunchAdapter.LaunchAuth auth = new GameLaunchAdapter.LaunchAuth(
                "msa", "Steve", UUID.randomUUID(), secret, "msa"
        );
        assertFalse(auth.toString().contains(secret));
        assertTrue(auth.toString().contains("[REDACTED]"));

        GameLaunchAdapter.LaunchSpec spec = new GameLaunchAdapter.LaunchSpec(
                "smp", "1.21.1", "1.21.1", "java",
                args, Map.of("CHIFFON_LAUNCHER_MANAGED", "1"),
                Path.of("/tmp/inst"), Path.of("/tmp/inst/logs/launch.log"), null
        );
        assertFalse(spec.toString().contains(secret));
        assertTrue(spec.toString().contains("[REDACTED]"));
    }

    @Test
    void syncRunningOverwritesRegistryAndReflectsInSystemGetState(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair kp = generateEd25519KeyPair();
        String pubB64 = Ed25519Keys.encodePublicKeyBase64(kp.getPublic());
        String fp = Ed25519Keys.fingerprint(kp.getPublic());

        SourceStore store = new SourceStore(dataDir);
        store.saveAll(List.of(
                sampleRecord("stage-a", "1.21.1", "neoforge", "21.1.268", pubB64, fp),
                sampleRecord("stage-b", "1.21.1", "fabric", "0.16.10", pubB64, fp)
        ));

        JsonRpcServer server = newServer(dataDir, ConcurrentHashMap.newKeySet(), simpleMockLaunchAdapter(), null, null);
        try {
            // Seed stage-a as RUNNING initially
            JsonObject reportA = new JsonObject();
            reportA.addProperty("stage_id", "stage-a");
            reportA.addProperty("version_id", "1.21.1-neoforge-21.1.268");
            reportA.addProperty("state", "RUNNING");
            reportA.addProperty("pid", 1111);
            assertFalse(call(server, "launch.reportState", reportA).has("error"));

            // Overwrite via launch.syncRunning with ONLY stage-b (simulating sidecar restart replay)
            JsonObject syncParams = new JsonObject();
            JsonArray games = new JsonArray();
            JsonObject gameB = new JsonObject();
            gameB.addProperty("stage_id", "stage-b");
            gameB.addProperty("version_id", "1.21.1-fabric-0.16.10");
            gameB.addProperty("pid", 2222);
            gameB.addProperty("state", "RUNNING");
            gameB.addProperty("started_at", "2026-12-29T08:00:00Z");
            gameB.addProperty("log_file", dataDir.resolve("instances/stage-b/logs/game.log").toString());
            games.add(gameB);
            syncParams.add("games", games);

            JsonObject syncResp = call(server, "launch.syncRunning", syncParams);
            assertFalse(syncResp.has("error"), "launch.syncRunning failed: " + syncResp);
            assertEquals(1, syncResp.getAsJsonObject("result").get("synced_count").getAsInt());

            // system.getState reflects stage-a=IDLE, stage-b=RUNNING, and running_games=[stage-b]
            JsonObject stateResp = call(server, "system.getState", new JsonObject());
            assertFalse(stateResp.has("error"));
            JsonObject stateRes = stateResp.getAsJsonObject("result");

            Map<String, String> stageStates = new LinkedHashMap<>();
            for (JsonElement el : stateRes.getAsJsonArray("stages")) {
                JsonObject obj = el.getAsJsonObject();
                stageStates.put(obj.get("stage_id").getAsString(), obj.get("state").getAsString());
            }
            assertEquals("IDLE", stageStates.get("stage-a"));
            assertEquals("RUNNING", stageStates.get("stage-b"));

            JsonArray runningGames = stateRes.getAsJsonArray("running_games");
            assertEquals(1, runningGames.size());
            JsonObject rg = runningGames.get(0).getAsJsonObject();
            assertEquals("stage-b", rg.get("stage_id").getAsString());
            assertEquals("1.21.1-fabric-0.16.10", rg.get("version_id").getAsString());
            assertEquals(2222L, rg.get("pid").getAsLong());
            assertEquals("RUNNING", rg.get("state").getAsString());

            // stage-b is now blocked for source.remove, while stage-a is unlocked
            JsonObject rmB = new JsonObject();
            rmB.addProperty("stage_id", "stage-b");
            assertRpcError(call(server, "source.remove", rmB), RpcErrorCode.STAGE_BUSY);

            JsonObject rmA = new JsonObject();
            rmA.addProperty("stage_id", "stage-a");
            assertFalse(call(server, "source.remove", rmA).has("error"));

            // Empty launch.syncRunning clears registry
            JsonObject clearParams = new JsonObject();
            clearParams.add("games", new JsonArray());
            JsonObject clearResp = call(server, "launch.syncRunning", clearParams);
            assertEquals(0, clearResp.getAsJsonObject("result").get("synced_count").getAsInt());
            JsonObject stateAfterClear = call(server, "system.getState", new JsonObject()).getAsJsonObject("result");
            assertEquals(0, stateAfterClear.getAsJsonArray("running_games").size());
        } finally {
            shutdownServer(server);
        }
    }

    // ---- Helpers ----

    private static JsonObject offlinePrepareParams(String stageId, boolean joinServer, String quickPlayAddress) {
        JsonObject params = new JsonObject();
        params.addProperty("stage_id", stageId);
        params.addProperty("join_server", joinServer);
        if (quickPlayAddress != null) {
            params.addProperty("quick_play_address", quickPlayAddress);
        }
        JsonObject auth = new JsonObject();
        auth.addProperty("mode", "offline_dev");
        auth.addProperty("username", "DevSteve");
        auth.addProperty("uuid", "069a79f4-44e9-4726-a5be-fca90e38aaf5");
        auth.addProperty("access_token", "offline-token-123");
        params.add("auth", auth);
        return params;
    }

    private static JsonRpcServer newServer(
            Path dataDir,
            Set<String> installedVersions,
            GameLaunchAdapter launchAdapter,
            Path fakeJava21Home,
            BlockingQueue<JsonObject> notifications
    ) {
        JavaRuntimeInspector inspector = fakeJava21Home != null
                ? fakeInspector(Map.of(fakeJava21Home.toAbsolutePath().normalize(), 21))
                : null;
        return new JsonRpcServer(
                "0.1.0-test",
                dataDir,
                DataDirectoryResolver.MODE_EXPLICIT,
                dataDir.resolve("cache/hmcl"),
                null,
                notifications != null ? line -> notifications.add(JsonParser.parseString(line).getAsJsonObject()) : null,
                20L,
                null,
                null,
                2,
                32,
                RuntimePlatform.detectCurrent(),
                inspector,
                null,
                mockInstallAdapter(dataDir.resolve("shared"), installedVersions),
                launchAdapter,
                RuntimeService.DEFAULT_MAX_ARCHIVE_BYTES,
                fakeJava21Home
        );
    }

    private static GameInstallAdapter mockInstallAdapter(Path sharedRoot, Set<String> installedVersions) {
        return new GameInstallAdapter() {
            @Override
            public boolean isInstalled(InstallRequest request) {
                return installedVersions.contains(request.versionId());
            }

            @Override
            public InstallResult describeInstalled(InstallRequest request) {
                Path vDir = sharedRoot.resolve("versions").resolve(request.versionId());
                return new InstallResult(
                        request.versionId(), request.mcVersion(), request.loader(), request.loaderVersion(),
                        sharedRoot, vDir, vDir.resolve(request.versionId() + ".json"), true
                );
            }

            @Override
            public InstallResult install(
                    InstallRequest request,
                    SharedResourceCoordinator.CancellationToken cancellation,
                    Consumer<InstallProgress> progressConsumer
            ) {
                installedVersions.add(request.versionId());
                return describeInstalled(request);
            }
        };
    }

    private static GameLaunchAdapter simpleMockLaunchAdapter() {
        return req -> {
            List<String> args = new ArrayList<>();
            args.add("-Xmx2048m");
            args.add("net.minecraft.client.main.Main");
            args.add("--username");
            args.add(req.auth().username());
            args.add("--accessToken");
            args.add(req.auth().accessToken());
            if (req.quickPlayAddress() != null) {
                args.add(GameLaunchAdapter.QUICK_PLAY_MULTIPLAYER_FLAG);
                args.add(req.quickPlayAddress());
            }
            Map<String, String> env = new LinkedHashMap<>();
            env.put(GameLaunchAdapter.CHIFFON_LAUNCHER_MANAGED_ENV, GameLaunchAdapter.CHIFFON_LAUNCHER_MANAGED_VALUE);
            return new GameLaunchAdapter.LaunchSpec(
                    req.stageId(),
                    req.versionId(),
                    req.mcVersion(),
                    req.javaRuntime().executable().toString(),
                    args,
                    env,
                    req.instanceDir(),
                    req.instanceDir().resolve("logs/chiffon-launch.log"),
                    req.quickPlayAddress()
            );
        };
    }

    private static Path createFakeJavaHome(Path homeDir, int major) throws IOException {
        Path bin = Files.createDirectories(homeDir.resolve("bin"));
        String exeName = RuntimePlatform.detectCurrent().isWindows() ? "java.exe" : "java";
        Path exe = bin.resolve(exeName);
        Files.writeString(exe, "fake-java", StandardCharsets.UTF_8);
        exe.toFile().setExecutable(true);
        String release = "JAVA_VERSION=\"" + major + ".0.5\"\n"
                + "OS_ARCH=\"" + RuntimePlatform.detectCurrent().arch() + "\"\n"
                + "IMPLEMENTOR=\"Eclipse Adoptium\"\n";
        Files.writeString(homeDir.resolve("release"), release, StandardCharsets.UTF_8);
        return homeDir;
    }

    private static JavaRuntimeInspector fakeInspector(Map<Path, Integer> homeToMajor) {
        RuntimePlatform platform = RuntimePlatform.detectCurrent();
        return new JavaRuntimeInspector(platform, 5_000L, javaExe -> {
            Path home = javaExe.getParent().getParent().toAbsolutePath().normalize();
            int major = homeToMajor.getOrDefault(home, 21);
            String versionLine = "openjdk version \"" + major + ".0.5\" 2026-01-01\n"
                    + "OpenJDK 64-Bit Server VM (" + platform.arch() + ")";
            if (platform.isWindows()) {
                return new ProcessBuilder("cmd", "/C", "echo openjdk version \"" + major + ".0.5\" & echo 64-Bit " + platform.arch());
            }
            return new ProcessBuilder("sh", "-c", "printf '%s\\n' '" + versionLine.replace("'", "") + "'");
        });
    }

    private static SourceRecord sampleRecord(
            String stageId,
            String mcVersion,
            String loader,
            String loaderVersion,
            String pubB64,
            String fp
    ) {
        return sampleRecord(stageId, mcVersion, loader, loaderVersion, pubB64, fp, "https://pack.example.com/" + stageId + "/release.json");
    }

    private static SourceRecord sampleRecord(
            String stageId,
            String mcVersion,
            String loader,
            String loaderVersion,
            String pubB64,
            String fp,
            String releaseUrl
    ) {
        return new SourceRecord(
                stageId,
                SourceRecord.TYPE_CHIFFON,
                stageId,
                stageId,
                releaseUrl,
                null,
                pubB64,
                fp,
                mcVersion,
                loader,
                loaderVersion,
                "1.0.0",
                "1.0.0",
                "2026-12-28T00:00:00Z",
                "2026-12-28T00:00:00Z"
        );
    }

    private static void writeVerifiedCachedStage(
            Path dataDir,
            String stageId,
            KeyPair kp,
            String fp,
            String stageJsonText
    ) throws Exception {
        Path stageDir = Files.createDirectories(dataDir.resolve("cache/stages").resolve(stageId));
        byte[] raw = stageJsonText.getBytes(StandardCharsets.UTF_8);
        String sig = signBase64(kp, raw);
        String sha = HashUtil.sha256Hex(raw);
        Files.write(stageDir.resolve("stage.json"), raw);
        Files.writeString(stageDir.resolve("stage.json.sig"), sig, StandardCharsets.UTF_8);

        JsonObject meta = new JsonObject();
        meta.addProperty("schema_version", 1);
        meta.addProperty("stage_id", stageId);
        meta.addProperty("pack_id", stageId);
        meta.addProperty("status", "ACTIVE");
        meta.addProperty("public_key_fingerprint", fp);
        meta.addProperty("last_revision", 2);
        meta.addProperty("active_revision", 2);
        meta.addProperty("manifest_sha256", sha);
        meta.addProperty("fetched_at", "2026-12-28T00:00:00Z");
        meta.add("assets", new JsonObject());
        Files.writeString(stageDir.resolve("meta.json"), meta.toString(), StandardCharsets.UTF_8);
    }

    private static HttpServer startSignedReleaseServer(KeyPair kp, String packId) throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = http.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port + "/pack";

        String packToml = "name = \"" + packId + "\"\npack-format = \"packwiz:1.1.0\"\n\n[index]\nfile = \"index.toml\"\nhash-format = \"sha256\"\nhash = \""
                + HashUtil.sha256Hex("hash-format = \"sha256\"\n".getBytes(StandardCharsets.UTF_8)) + "\"\n";
        byte[] packBytes = packToml.getBytes(StandardCharsets.UTF_8);
        byte[] indexBytes = "hash-format = \"sha256\"\n".getBytes(StandardCharsets.UTF_8);

        String releaseJson = """
                {
                  "schema_version": 2,
                  "pack_id": "%s",
                  "version": "1.0.0",
                  "channel": "stable",
                  "published": "2026-12-28T00:00:00Z",
                  "key_id": "key-1",
                  "environment": {
                    "minecraft": "1.21.1",
                    "loader": { "type": "neoforge", "version": "21.1.268" }
                  },
                  "pack": {
                    "url": "%s/pack.toml",
                    "sha256": "%s",
                    "size": %d
                  },
                  "index": {
                    "url": "%s/index.toml",
                    "sha256": "%s",
                    "size": %d
                  }
                }
                """.formatted(
                packId,
                baseUrl, HashUtil.sha256Hex(packBytes), packBytes.length,
                baseUrl, HashUtil.sha256Hex(indexBytes), indexBytes.length
        );
        byte[] releaseBytes = releaseJson.getBytes(StandardCharsets.UTF_8);
        byte[] sigBytes = signBase64(kp, releaseBytes).getBytes(StandardCharsets.UTF_8);

        http.createContext("/pack/release.json", ex -> respond(ex, 200, releaseBytes));
        http.createContext("/pack/release.json.sig", ex -> respond(ex, 200, sigBytes));
        http.createContext("/pack/pack.toml", ex -> respond(ex, 200, packBytes));
        http.createContext("/pack/index.toml", ex -> respond(ex, 200, indexBytes));
        http.start();
        return http;
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, byte[] body) throws IOException {
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(body);
        }
    }

    private static KeyPair generateEd25519KeyPair() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("Ed25519");
        return gen.generateKeyPair();
    }

    private static String signBase64(KeyPair kp, byte[] data) throws Exception {
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(kp.getPrivate());
        sig.update(data);
        return Base64.getEncoder().encodeToString(sig.sign());
    }

    private static JsonObject call(JsonRpcServer server, String method, JsonObject params) {
        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("id", 1);
        req.addProperty("method", method);
        req.add("params", params);
        JsonRpcServer.DispatchOutcome outcome = server.handleLine(req.toString());
        assertNotNull(outcome.responseJson());
        return JsonParser.parseString(outcome.responseJson()).getAsJsonObject();
    }

    private static void assertRpcError(JsonObject resp, RpcErrorCode expected) {
        assertTrue(resp.has("error"), "Expected error " + expected.appCode() + " but got: " + resp);
        JsonObject err = resp.getAsJsonObject("error");
        assertEquals(expected.rpcCode(), err.get("code").getAsInt());
        assertEquals(expected.appCode(), err.getAsJsonObject("data").get("code").getAsString());
        assertEquals(expected.retryable(), err.getAsJsonObject("data").get("retryable").getAsBoolean());
    }

    private static List<String> toStringList(JsonArray arr) {
        List<String> out = new ArrayList<>(arr.size());
        for (JsonElement el : arr) {
            out.add(el.getAsString());
        }
        return out;
    }

    private static void shutdownServer(JsonRpcServer server) {
        server.initiateShutdown();
        server.awaitShutdown(3_000L);
    }
}
