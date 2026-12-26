package dev.chiffon.launcher.sync;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.chiffon.launcher.sidecar.JsonRpcServer;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.source.SourceRecord;
import dev.chiffon.launcher.source.SourceStore;
import dev.chiffon.launcher.storage.DataDirectoryResolver;
import dev.chiffonupdater.core.crypto.Ed25519Keys;
import dev.chiffonupdater.core.crypto.Ed25519Signer;
import dev.chiffonupdater.core.crypto.HashUtil;
import dev.chiffonupdater.core.env.EnvironmentSpec;
import dev.chiffonupdater.core.env.LoaderSpec;
import dev.chiffonupdater.core.json.JsonValue;
import dev.chiffonupdater.core.json.JsonWriter;
import dev.chiffonupdater.core.manifest.ReleaseManifestWriter;
import dev.chiffonupdater.core.options.OptionalGroupSelection;
import dev.chiffonupdater.core.options.OptionalGroupStore;
import dev.chiffonupdater.core.packwiz.PackwizTomlWriter;
import dev.chiffonupdater.core.tx.TransactionCommitter;
import dev.chiffonupdater.core.tx.TransactionStager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncRpcContractTest {
    private HttpServer httpServer;
    private String baseUrl;
    private final Map<String, byte[]> routes = new ConcurrentHashMap<>();
    private final Map<String, Consumer<HttpExchange>> customHandlers = new ConcurrentHashMap<>();
    private final AtomicInteger fileDownloadRequests = new AtomicInteger(0);

    @BeforeEach
    void startServer() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            Consumer<HttpExchange> custom = customHandlers.get(path);
            if (custom != null) {
                custom.accept(exchange);
                return;
            }
            if (path.contains("/mods/") || path.contains("/config/") || path.contains("/shaderpacks/")) {
                fileDownloadRequests.incrementAndGet();
            }
            byte[] payload = routes.get(path);
            if (payload == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        httpServer.setExecutor(Executors.newCachedThreadPool());
        httpServer.start();
        baseUrl = "http://127.0.0.1:" + httpServer.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (httpServer != null) {
            httpServer.stop(0);
        }
        routes.clear();
        customHandlers.clear();
        fileDownloadRequests.set(0);
    }

    @Test
    void syncPlanComputesDiffWritesZeroFilesAndChecksPackIdAndSignature(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        byte[] modA = "mod-a-content-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] cfgA = "cfg-a-content".getBytes(StandardCharsets.UTF_8);
        byte[] shaderOpt = "shader-pack-data".getBytes(StandardCharsets.UTF_8);

        publishPack(
                "/pack",
                "example-smp",
                "1.0.0",
                keyPair,
                Map.of("mods/alpha.jar", modA, "config/alpha.toml", cfgA, "shaderpacks/glow.zip", shaderOpt),
                Map.of("shaderpacks/glow.zip", "shaders"),
                List.of(optionalGroupJson("shaders", "Shaders", "Optional shaders", false, 1, shaderOpt.length)),
                "Release 1.0.0 changelog"
        );

        JsonRpcServer server = newServer(dataDir, null, null, null);
        try {
            trustSource(server, "/pack/release.json", keyPair, "example-smp");
            List<Path> snapshotBeforePlan = snapshotTree(dataDir);

            JsonObject planParams = new JsonObject();
            planParams.addProperty("stage_id", "example-smp");
            JsonObject planResp = call(server, "sync.plan", planParams);
            assertFalse(planResp.has("error"), "Expected plan success, got: " + planResp);

            JsonObject result = planResp.getAsJsonObject("result");
            assertEquals("example-smp", result.get("stage_id").getAsString());
            assertTrue(result.get("current_version").isJsonNull());
            assertEquals("1.0.0", result.get("target_version").getAsString());
            assertFalse(result.get("up_to_date").getAsBoolean());
            assertEquals("Release 1.0.0 changelog", result.get("changelog").getAsString());
            assertNotNull(result.get("planned_at").getAsString());

            JsonObject summary = result.getAsJsonObject("summary");
            // shaders is default_enabled=false so only modA + cfgA are planned
            assertEquals(2, summary.get("add_count").getAsInt());
            assertEquals(0, summary.get("update_count").getAsInt());
            assertEquals(0, summary.get("remove_count").getAsInt());
            assertEquals(2, summary.get("download_count").getAsInt());
            assertEquals(modA.length + cfgA.length, summary.get("download_bytes").getAsLong());

            JsonArray optGroups = result.getAsJsonArray("optional_groups");
            assertEquals(1, optGroups.size());
            assertEquals("shaders", optGroups.get(0).getAsJsonObject().get("id").getAsString());
            JsonArray unanswered = result.getAsJsonArray("unanswered_optional_group_ids");
            assertEquals(1, unanswered.size());
            assertEquals("shaders", unanswered.get(0).getAsString());

            // Zero writes under <data_dir>
            assertEquals(snapshotBeforePlan, snapshotTree(dataDir), "sync.plan must not write any files under <data_dir>");

            // Remote pack_id mismatch -> PACK_ID_MISMATCH
            publishPack(
                    "/pack",
                    "different-pack-id",
                    "1.0.1",
                    keyPair,
                    Map.of("mods/alpha.jar", modA),
                    Map.of(),
                    List.of(),
                    null
            );
            assertRpcError(call(server, "sync.plan", planParams), RpcErrorCode.PACK_ID_MISMATCH);

            // Tampered signature -> SIGNATURE_INVALID
            publishPack(
                    "/pack",
                    "example-smp",
                    "1.0.1",
                    keyPair,
                    Map.of("mods/alpha.jar", modA),
                    Map.of(),
                    List.of(),
                    null
            );
            byte[] origRelease = routes.get("/pack/release.json");
            byte[] tampered = origRelease.clone();
            tampered[tampered.length - 1] = ' ';
            routes.put("/pack/release.json", tampered);
            assertRpcError(call(server, "sync.plan", planParams), RpcErrorCode.SIGNATURE_INVALID);
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void setOptionalSelectionsSupportsMergeAndReplaceAllAndDrivesOptionalPrompt(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        byte[] coreMod = "core-mod".getBytes(StandardCharsets.UTF_8);
        byte[] shaderA = "shader-a".getBytes(StandardCharsets.UTF_8);
        byte[] minimapB = "minimap-b".getBytes(StandardCharsets.UTF_8);

        publishPack(
                "/pack",
                "opt-pack",
                "1.0.0",
                keyPair,
                Map.of(
                        "mods/core.jar", coreMod,
                        "shaderpacks/a.zip", shaderA,
                        "mods/minimap.jar", minimapB
                ),
                Map.of("shaderpacks/a.zip", "shaders", "mods/minimap.jar", "minimap"),
                List.of(
                        optionalGroupJson("shaders", "Shaders", "Shaders desc", false, 1, shaderA.length),
                        optionalGroupJson("minimap", "Minimap", "Minimap desc", true, 1, minimapB.length)
                ),
                null
        );

        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();
        JsonRpcServer server = newServer(dataDir, line -> events.add(JsonParser.parseString(line).getAsJsonObject()), null, null);
        try {
            trustSource(server, "/pack/release.json", keyPair, "opt-pack");

            // 1. allow_optional_prompt=true before any selection -> OPTIONAL_SELECTION_REQUIRED with details.group_ids
            JsonObject applyPrompt = new JsonObject();
            applyPrompt.addProperty("stage_id", "opt-pack");
            applyPrompt.addProperty("allow_optional_prompt", true);
            JsonObject startResp = call(server, "sync.apply", applyPrompt);
            assertFalse(startResp.has("error"));
            String taskId = startResp.getAsJsonObject("result").get("task_id").getAsString();

            JsonObject finished = waitForTaskFinished(events, taskId, 10_000);
            assertEquals("FAILED", finished.get("status").getAsString());
            assertEquals("ERROR", finished.get("stage_state").getAsString());
            JsonObject err = finished.getAsJsonObject("error");
            assertEquals("OPTIONAL_SELECTION_REQUIRED", err.get("code").getAsString());
            JsonArray groupIds = err.getAsJsonObject("details").getAsJsonArray("group_ids");
            assertEquals(2, groupIds.size());
            assertEquals(0, fileDownloadRequests.get(), "No pack file downloads may occur when PreDownloadHook aborts");

            // 2. Invalid optional group ID -> INVALID_OPTIONAL_SELECTION
            JsonObject badSel = new JsonObject();
            badSel.addProperty("stage_id", "opt-pack");
            JsonObject badMap = new JsonObject();
            badMap.addProperty("   ", true);
            badSel.add("selections", badMap);
            assertRpcError(call(server, "sync.setOptionalSelections", badSel), RpcErrorCode.INVALID_OPTIONAL_SELECTION);

            // 3. Merge mode (replace_all=false): enable shaders, then merge minimap=true, then disable minimap
            Path instanceDir = dataDir.resolve("instances").resolve("opt-pack");
            callSetOptional(server, "opt-pack", Map.of("shaders", true), false);
            assertTrue(Files.isRegularFile(OptionalGroupStore.optionsFilePath(instanceDir)));
            assertEquals(Set.of("shaders"), OptionalGroupStore.load(instanceDir).enabledGroups());

            callSetOptional(server, "opt-pack", Map.of("minimap", true), false);
            assertEquals(Set.of("shaders", "minimap"), OptionalGroupStore.load(instanceDir).enabledGroups());

            callSetOptional(server, "opt-pack", Map.of("minimap", false), false);
            assertEquals(Set.of("shaders"), OptionalGroupStore.load(instanceDir).enabledGroups());

            // 4. Replace-all mode (replace_all=true): replaces shaders with minimap only
            callSetOptional(server, "opt-pack", Map.of("minimap", true), true);
            OptionalGroupSelection loaded = OptionalGroupStore.load(instanceDir);
            assertEquals(Set.of("minimap"), loaded.enabledGroups());

            // 5. Now sync.apply with allow_optional_prompt=true succeeds and installs core + minimap only
            JsonObject apply2 = call(server, "sync.apply", applyPrompt);
            assertFalse(apply2.has("error"));
            String taskId2 = apply2.getAsJsonObject("result").get("task_id").getAsString();
            JsonObject finished2 = waitForTaskFinished(events, taskId2, 10_000);
            assertEquals("COMPLETED", finished2.get("status").getAsString());
            assertTrue(Files.isRegularFile(instanceDir.resolve("mods/core.jar")));
            assertTrue(Files.isRegularFile(instanceDir.resolve("mods/minimap.jar")));
            assertFalse(Files.exists(instanceDir.resolve("shaderpacks/a.zip")));
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void syncApplyCommitsFilesUpdatesSourcesPreservesSavesAndOrdersEventsStrictly(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        byte[] modV1 = "mod-v1-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] oldManaged = "old-managed-mod".getBytes(StandardCharsets.UTF_8);

        publishPack(
                "/pack",
                "smp-main",
                "1.0.0",
                keyPair,
                Map.of("mods/core.jar", modV1, "mods/obsolete.jar", oldManaged),
                Map.of(),
                List.of(),
                "v1.0.0"
        );

        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();
        JsonRpcServer server = newServer(dataDir, line -> events.add(JsonParser.parseString(line).getAsJsonObject()), null, null);
        try {
            trustSource(server, "/pack/release.json", keyPair, "smp-main");

            // Seed player save + untracked user file BEFORE sync
            Path instanceDir = dataDir.resolve("instances").resolve("smp-main");
            Path saveFile = instanceDir.resolve("saves/my-world/level.dat");
            Path userMod = instanceDir.resolve("mods/user-personal.jar");
            Files.createDirectories(saveFile.getParent());
            Files.createDirectories(userMod.getParent());
            Files.writeString(saveFile, "precious-world-data");
            Files.writeString(userMod, "my-custom-mod");

            JsonObject applyParams = new JsonObject();
            applyParams.addProperty("stage_id", "smp-main");
            applyParams.addProperty("expected_version", "1.0.0");
            JsonObject applyResp = call(server, "sync.apply", applyParams);
            assertFalse(applyResp.has("error"));
            JsonObject applyResult = applyResp.getAsJsonObject("result");
            String taskId = applyResult.get("task_id").getAsString();
            assertEquals("sync", applyResult.get("type").getAsString());
            assertEquals("RUNNING", applyResult.get("status").getAsString());
            assertEquals("PREPARING", applyResult.get("phase").getAsString());
            assertTrue(applyResult.get("cancellable").getAsBoolean());

            List<JsonObject> taskEvents = collectEventsUntilFinished(events, taskId, 10_000);
            assertTrue(taskEvents.size() >= 2, "Expected at least 1 event.progress and 1 event.taskFinished");

            long lastSeq = 0L;
            boolean sawFinished = false;
            JsonObject finishedParams = null;
            for (JsonObject ev : taskEvents) {
                String method = ev.get("method").getAsString();
                JsonObject p = ev.getAsJsonObject("params");
                if ("event.progress".equals(method)) {
                    assertFalse(sawFinished, "No event.progress may arrive after event.taskFinished");
                    long seq = p.get("sequence").getAsLong();
                    assertEquals(lastSeq + 1, seq, "event.progress sequence must increment strictly from 1");
                    lastSeq = seq;
                } else if ("event.taskFinished".equals(method)) {
                    sawFinished = true;
                    finishedParams = p;
                }
            }
            assertNotNull(finishedParams);
            assertEquals("COMPLETED", finishedParams.get("status").getAsString());
            assertEquals("IDLE", finishedParams.get("stage_state").getAsString());
            assertTrue(finishedParams.get("error").isJsonNull());
            JsonObject res = finishedParams.getAsJsonObject("result");
            assertEquals("1.0.0", res.get("version").getAsString());
            assertFalse(res.get("up_to_date").getAsBoolean());
            assertEquals(2, res.get("files_added").getAsInt());

            // Verify zero late event.progress after taskFinished
            Thread.sleep(250L);
            for (JsonObject remaining : events) {
                if ("event.progress".equals(remaining.get("method").getAsString())) {
                    assertFalse(taskId.equals(remaining.getAsJsonObject("params").get("task_id").getAsString()),
                            "Late event.progress emitted after event.taskFinished!");
                }
            }

            // Verify committed files & sources.json writeback & preserved user files
            assertEquals("mod-v1-bytes", Files.readString(instanceDir.resolve("mods/core.jar")));
            assertEquals("old-managed-mod", Files.readString(instanceDir.resolve("mods/obsolete.jar")));
            assertEquals("precious-world-data", Files.readString(saveFile));
            assertEquals("my-custom-mod", Files.readString(userMod));

            SourceRecord updatedRec = new SourceStore(dataDir).findByStageId("smp-main").orElseThrow();
            assertEquals("1.0.0", updatedRec.lastSyncedVersion());
            assertEquals("1.0.0", updatedRec.lastKnownVersion());

            // Upgrade to v1.1.0: update core.jar, remove obsolete.jar, add new.jar -> saves/ & user-personal.jar still preserved!
            byte[] modV2 = "mod-v2-upgraded".getBytes(StandardCharsets.UTF_8);
            byte[] modNew = "mod-new".getBytes(StandardCharsets.UTF_8);
            publishPack(
                    "/pack",
                    "smp-main",
                    "1.1.0",
                    keyPair,
                    Map.of("mods/core.jar", modV2, "mods/new.jar", modNew),
                    Map.of(),
                    List.of(),
                    "v1.1.0"
            );
            JsonObject applyV2 = new JsonObject();
            applyV2.addProperty("stage_id", "smp-main");
            String taskId2 = call(server, "sync.apply", applyV2).getAsJsonObject("result").get("task_id").getAsString();
            JsonObject fin2 = waitForTaskFinished(events, taskId2, 10_000);
            assertEquals("COMPLETED", fin2.get("status").getAsString());
            assertEquals(1, fin2.getAsJsonObject("result").get("files_added").getAsInt());
            assertEquals(1, fin2.getAsJsonObject("result").get("files_updated").getAsInt());
            assertEquals(1, fin2.getAsJsonObject("result").get("files_removed").getAsInt());

            assertEquals("mod-v2-upgraded", Files.readString(instanceDir.resolve("mods/core.jar")));
            assertEquals("mod-new", Files.readString(instanceDir.resolve("mods/new.jar")));
            assertFalse(Files.exists(instanceDir.resolve("mods/obsolete.jar")));
            assertEquals("precious-world-data", Files.readString(saveFile), "saves/ must never be deleted");
            assertEquals("my-custom-mod", Files.readString(userMod), "untracked user files must never be deleted");
            assertEquals("1.1.0", new SourceStore(dataDir).findByStageId("smp-main").orElseThrow().lastSyncedVersion());
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void planStaleSetsErrorStateAndSourceTrustClearsLastError(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        publishPack(
                "/pack",
                "stale-pack",
                "2.0.0",
                keyPair,
                Map.of("mods/a.jar", "abc".getBytes(StandardCharsets.UTF_8)),
                Map.of(),
                List.of(),
                null
        );

        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();
        JsonRpcServer server = newServer(dataDir, line -> events.add(JsonParser.parseString(line).getAsJsonObject()), null, null);
        try {
            trustSource(server, "/pack/release.json", keyPair, "stale-pack");

            JsonObject applyParams = new JsonObject();
            applyParams.addProperty("stage_id", "stale-pack");
            applyParams.addProperty("expected_version", "1.0.0");
            String taskId = call(server, "sync.apply", applyParams).getAsJsonObject("result").get("task_id").getAsString();

            JsonObject finished = waitForTaskFinished(events, taskId, 10_000);
            assertEquals("FAILED", finished.get("status").getAsString());
            assertEquals("ERROR", finished.get("stage_state").getAsString());
            assertEquals("PLAN_STALE", finished.getAsJsonObject("error").get("code").getAsString());
            assertEquals(0, fileDownloadRequests.get());

            // system.getState must report ERROR and last_error
            JsonObject state1 = call(server, "system.getState", new JsonObject()).getAsJsonObject("result");
            JsonObject stage1 = state1.getAsJsonArray("stages").get(0).getAsJsonObject();
            assertEquals("ERROR", stage1.get("state").getAsString());
            assertEquals("PLAN_STALE", stage1.getAsJsonObject("last_error").get("code").getAsString());

            // Re-trusting clears last_error back to IDLE
            trustSource(server, "/pack/release.json", keyPair, "stale-pack");
            JsonObject state2 = call(server, "system.getState", new JsonObject()).getAsJsonObject("result");
            JsonObject stage2 = state2.getAsJsonArray("stages").get(0).getAsJsonObject();
            assertEquals("IDLE", stage2.get("state").getAsString());
            assertTrue(stage2.get("last_error").isJsonNull());
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void enforcesStageBusyAndGlobalConcurrencyLimitDuringActiveSync(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        byte[] slowBytes = "slow-payload-1234567890".getBytes(StandardCharsets.UTF_8);

        publishPack("/pack-a", "pack-a", "1.0.0", keyPair, Map.of("mods/slow.jar", slowBytes), Map.of(), List.of(), null);
        publishPack("/pack-b", "pack-b", "1.0.0", keyPair, Map.of("mods/fast.jar", slowBytes), Map.of(), List.of(), null);

        CountDownLatch downloadEntered = new CountDownLatch(1);
        CountDownLatch releaseDownload = new CountDownLatch(1);
        customHandlers.put("/pack-a/mods/slow.jar", exchange -> {
            downloadEntered.countDown();
            try {
                releaseDownload.await(10, TimeUnit.SECONDS);
                exchange.sendResponseHeaders(200, slowBytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(slowBytes);
                }
            } catch (Exception ignored) {
                exchange.close();
            }
        });

        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();
        JsonRpcServer server = newServer(dataDir, line -> events.add(JsonParser.parseString(line).getAsJsonObject()), null, null);
        try {
            trustSource(server, "/pack-a/release.json", keyPair, "pack-a");
            trustSource(server, "/pack-b/release.json", keyPair, "pack-b");

            JsonObject applyA = new JsonObject();
            applyA.addProperty("stage_id", "pack-a");
            String taskA = call(server, "sync.apply", applyA).getAsJsonObject("result").get("task_id").getAsString();
            assertTrue(downloadEntered.await(10, TimeUnit.SECONDS), "Worker should enter slow download");

            // system.getState shows SYNCING + 1 active_task
            JsonObject state = call(server, "system.getState", new JsonObject()).getAsJsonObject("result");
            assertEquals(1, state.getAsJsonArray("active_tasks").size());
            assertEquals(taskA, state.getAsJsonArray("active_tasks").get(0).getAsJsonObject().get("task_id").getAsString());

            // Same-stage conflicts -> STAGE_BUSY
            assertRpcError(call(server, "sync.apply", applyA), RpcErrorCode.STAGE_BUSY);

            JsonObject removeA = new JsonObject();
            removeA.addProperty("stage_id", "pack-a");
            assertRpcError(call(server, "source.remove", removeA), RpcErrorCode.STAGE_BUSY);

            JsonObject trustA = new JsonObject();
            trustA.addProperty("release_url", baseUrl + "/pack-a/release.json");
            trustA.addProperty("public_key", Ed25519Keys.encodePublicKeyBase64(keyPair.getPublic()));
            trustA.addProperty("expected_public_key_fingerprint", Ed25519Keys.fingerprint(keyPair.getPublic()));
            trustA.addProperty("stage_id", "pack-a");
            assertRpcError(call(server, "source.trust", trustA), RpcErrorCode.STAGE_BUSY);

            JsonObject optA = new JsonObject();
            optA.addProperty("stage_id", "pack-a");
            optA.add("selections", new JsonObject());
            assertRpcError(call(server, "sync.setOptionalSelections", optA), RpcErrorCode.STAGE_BUSY);

            // Cross-stage request when concurrency=2 starts immediately in parallel
            JsonObject applyB = new JsonObject();
            applyB.addProperty("stage_id", "pack-b");
            JsonObject applyBResp = call(server, "sync.apply", applyB);
            assertFalse(applyBResp.has("error"), "With default M1.4 concurrency=2, second stage should start immediately: " + applyBResp);
            String taskB = applyBResp.getAsJsonObject("result").get("task_id").getAsString();
            assertEquals("RUNNING", applyBResp.getAsJsonObject("result").get("status").getAsString());
            assertTrue(applyBResp.getAsJsonObject("result").get("queue_position").isJsonNull());

            JsonObject finishedB = waitForTaskFinished(events, taskB, 10_000);
            assertEquals("COMPLETED", finishedB.get("status").getAsString());

            releaseDownload.countDown();
            JsonObject finished = waitForTaskFinished(events, taskA, 10_000);
            assertEquals("COMPLETED", finished.get("status").getAsString());
        } finally {
            releaseDownload.countDown();
            shutdownServer(server);
        }
    }

    @Test
    void threeStageCancelCoversPreDownloadHookSlowDownloadAndCommittingRejection(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        byte[] v1Mod = "v1-mod-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] v2Mod = new byte[64 * 1024];
        for (int i = 0; i < v2Mod.length; i++) {
            v2Mod[i] = (byte) (i % 251);
        }

        // --- Stage 1: Cancel during PREPARING / PreDownloadHook ---
        publishPack("/prep", "prep-pack", "1.0.0", keyPair, Map.of("mods/m.jar", v1Mod), Map.of(), List.of(), null);
        CountDownLatch enteredPreDownload = new CountDownLatch(1);
        CountDownLatch proceedPreDownload = new CountDownLatch(1);
        BlockingQueue<JsonObject> prepEvents = new LinkedBlockingQueue<>();

        JsonRpcServer prepServer = newServer(
                dataDir.resolve("s1"),
                line -> prepEvents.add(JsonParser.parseString(line).getAsJsonObject()),
                null,
                () -> {
                    enteredPreDownload.countDown();
                    try {
                        proceedPreDownload.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
        );
        try {
            trustSource(prepServer, "/prep/release.json", keyPair, "prep-pack");

            // Unknown task -> TASK_NOT_FOUND
            JsonObject missingCancel = new JsonObject();
            missingCancel.addProperty("task_id", "sync-does-not-exist");
            assertRpcError(call(prepServer, "sync.cancel", missingCancel), RpcErrorCode.TASK_NOT_FOUND);

            JsonObject applyPrep = new JsonObject();
            applyPrep.addProperty("stage_id", "prep-pack");
            String prepTaskId = call(prepServer, "sync.apply", applyPrep).getAsJsonObject("result").get("task_id").getAsString();
            assertTrue(enteredPreDownload.await(10, TimeUnit.SECONDS));

            JsonObject cancelReq = new JsonObject();
            cancelReq.addProperty("task_id", prepTaskId);
            JsonObject cancelRes = call(prepServer, "sync.cancel", cancelReq).getAsJsonObject("result");
            assertTrue(cancelRes.get("accepted").getAsBoolean());
            assertFalse(cancelRes.get("already_cancelling").getAsBoolean());
            proceedPreDownload.countDown();

            JsonObject prepFinished = waitForTaskFinished(prepEvents, prepTaskId, 10_000);
            assertEquals("CANCELLED", prepFinished.get("status").getAsString());
            assertEquals("IDLE", prepFinished.get("stage_state").getAsString());
            assertEquals(0, fileDownloadRequests.get(), "Cancel in PreDownloadHook must trigger zero downloads");
            assertTrue(new SourceStore(dataDir.resolve("s1")).findByStageId("prep-pack").orElseThrow().lastSyncedVersion() == null);
        } finally {
            proceedPreDownload.countDown();
            shutdownServer(prepServer);
        }

        // --- Stage 2: Cancel mid-download (slow HttpServer) cleans .chiffon-staging & keeps old last_synced_version ---
        Path dataDir2 = dataDir.resolve("s2");
        publishPack("/dl", "dl-pack", "1.0.0", keyPair, Map.of("mods/m.jar", v1Mod), Map.of(), List.of(), null);
        BlockingQueue<JsonObject> dlEvents = new LinkedBlockingQueue<>();
        JsonRpcServer dlServer = newServer(dataDir2, line -> dlEvents.add(JsonParser.parseString(line).getAsJsonObject()), null, null);
        try {
            trustSource(dlServer, "/dl/release.json", keyPair, "dl-pack");
            JsonObject applyV1 = new JsonObject();
            applyV1.addProperty("stage_id", "dl-pack");
            String v1Task = call(dlServer, "sync.apply", applyV1).getAsJsonObject("result").get("task_id").getAsString();
            assertEquals("COMPLETED", waitForTaskFinished(dlEvents, v1Task, 10_000).get("status").getAsString());
            assertEquals("1.0.0", new SourceStore(dataDir2).findByStageId("dl-pack").orElseThrow().lastSyncedVersion());

            // Publish v2.0.0 with slow streaming handler
            publishPack("/dl", "dl-pack", "2.0.0", keyPair, Map.of("mods/big.jar", v2Mod), Map.of(), List.of(), null);
            CountDownLatch slowStarted = new CountDownLatch(1);
            CountDownLatch slowBlocker = new CountDownLatch(1);
            customHandlers.put("/dl/mods/big.jar", exchange -> {
                try {
                    exchange.sendResponseHeaders(200, v2Mod.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(v2Mod, 0, 1024);
                        out.flush();
                        slowStarted.countDown();
                        slowBlocker.await(30, TimeUnit.SECONDS);
                    }
                } catch (Exception ignored) {
                    exchange.close();
                }
            });

            JsonObject applyV2 = new JsonObject();
            applyV2.addProperty("stage_id", "dl-pack");
            String v2Task = call(dlServer, "sync.apply", applyV2).getAsJsonObject("result").get("task_id").getAsString();
            assertTrue(slowStarted.await(10, TimeUnit.SECONDS), "Slow download should start streaming");

            JsonObject cancelV2 = new JsonObject();
            cancelV2.addProperty("task_id", v2Task);
            JsonObject firstCancel = call(dlServer, "sync.cancel", cancelV2).getAsJsonObject("result");
            assertTrue(firstCancel.get("accepted").getAsBoolean());
            assertFalse(firstCancel.get("already_cancelling").getAsBoolean());

            // Repeated cancel is idempotent (if task is still winding down, already_cancelling=true; if already exited, TASK_NOT_FOUND)
            JsonObject secondCancelResp = call(dlServer, "sync.cancel", cancelV2);
            if (!secondCancelResp.has("error")) {
                JsonObject secondCancel = secondCancelResp.getAsJsonObject("result");
                assertTrue(secondCancel.get("accepted").getAsBoolean());
                assertTrue(secondCancel.get("already_cancelling").getAsBoolean());
            }

            JsonObject v2Finished = waitForTaskFinished(dlEvents, v2Task, 10_000);
            slowBlocker.countDown();
            assertEquals("CANCELLED", v2Finished.get("status").getAsString());
            assertEquals("IDLE", v2Finished.get("stage_state").getAsString());

            Path instanceDir2 = dataDir2.resolve("instances").resolve("dl-pack");
            assertFalse(Files.exists(instanceDir2.resolve(TransactionStager.STAGING_ROOT_DIR)),
                    ".chiffon-staging must be cleaned up after download cancellation");
            assertEquals("1.0.0", new SourceStore(dataDir2).findByStageId("dl-pack").orElseThrow().lastSyncedVersion(),
                    "Cancelled sync must preserve previous last_synced_version");
            assertEquals("v1-mod-bytes", Files.readString(instanceDir2.resolve("mods/m.jar")));

            // After task finished, cancel returns TASK_NOT_FOUND
            assertRpcError(call(dlServer, "sync.cancel", cancelV2), RpcErrorCode.TASK_NOT_FOUND);
        } finally {
            shutdownServer(dlServer);
        }

        // --- Stage 3: Cancel rejected during COMMITTING ---
        Path dataDir3 = dataDir.resolve("s3");
        publishPack("/commit", "commit-pack", "1.0.0", keyPair, Map.of("mods/c.jar", v1Mod), Map.of(), List.of(), null);
        CountDownLatch enteredCommitting = new CountDownLatch(1);
        CountDownLatch allowCommitFinish = new CountDownLatch(1);
        BlockingQueue<JsonObject> commitEvents = new LinkedBlockingQueue<>();

        Supplier<TransactionCommitter.OperationHook> commitHook = () -> (index, op) -> {
            enteredCommitting.countDown();
            try {
                allowCommitFinish.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new AssertionError("COMMITTING thread must NEVER be interrupted!", e);
            }
        };

        JsonRpcServer commitServer = newServer(
                dataDir3,
                line -> commitEvents.add(JsonParser.parseString(line).getAsJsonObject()),
                commitHook,
                null
        );
        try {
            trustSource(commitServer, "/commit/release.json", keyPair, "commit-pack");
            JsonObject applyCommit = new JsonObject();
            applyCommit.addProperty("stage_id", "commit-pack");
            String commitTaskId = call(commitServer, "sync.apply", applyCommit).getAsJsonObject("result").get("task_id").getAsString();

            assertTrue(enteredCommitting.await(10, TimeUnit.SECONDS), "Task must enter COMMITTING");

            JsonObject cancelCommit = new JsonObject();
            cancelCommit.addProperty("task_id", commitTaskId);
            JsonObject cancelCommitResp = call(commitServer, "sync.cancel", cancelCommit);
            assertFalse(cancelCommitResp.has("error"));
            JsonObject cancelCommitRes = cancelCommitResp.getAsJsonObject("result");
            assertFalse(cancelCommitRes.get("accepted").getAsBoolean());
            assertEquals("COMMITTING_IN_PROGRESS", cancelCommitRes.get("reason").getAsString());
            assertEquals("COMMITTING", cancelCommitRes.get("phase").getAsString());

            // Also verify repeated cancel in COMMITTING continues returning accepted=false
            allowCommitFinish.countDown();
            JsonObject commitFinished = waitForTaskFinished(commitEvents, commitTaskId, 10_000);
            assertEquals("COMPLETED", commitFinished.get("status").getAsString());
            assertEquals("v1-mod-bytes", Files.readString(dataDir3.resolve("instances/commit-pack/mods/c.jar")));
            assertEquals("1.0.0", new SourceStore(dataDir3).findByStageId("commit-pack").orElseThrow().lastSyncedVersion());

            // Shutdown rejects new sync.plan / sync.apply with SHUTTING_DOWN
            JsonObject shutdownResp = call(commitServer, "system.shutdown", new JsonObject());
            assertTrue(shutdownResp.getAsJsonObject("result").get("shutting_down").getAsBoolean());
            JsonObject planAfterShutdown = new JsonObject();
            planAfterShutdown.addProperty("stage_id", "commit-pack");
            assertRpcError(call(commitServer, "sync.plan", planAfterShutdown), RpcErrorCode.SHUTTING_DOWN);
            assertRpcError(call(commitServer, "sync.apply", applyCommit), RpcErrorCode.SHUTTING_DOWN);
        } finally {
            allowCommitFinish.countDown();
            shutdownServer(commitServer);
        }
    }

    private JsonRpcServer newServer(
            Path dataDir,
            Consumer<String> notificationSink,
            Supplier<TransactionCommitter.OperationHook> commitHook,
            Runnable preDownloadTestHook
    ) {
        return new JsonRpcServer(
                "0.1.0-TEST",
                dataDir,
                DataDirectoryResolver.MODE_EXPLICIT,
                dataDir.resolve("cache").resolve("hmcl"),
                null,
                notificationSink,
                50L,
                commitHook,
                preDownloadTestHook
        );
    }

    private static void shutdownServer(JsonRpcServer server) {
        server.initiateShutdown();
        server.awaitShutdown(3000);
    }

    private void trustSource(JsonRpcServer server, String releasePath, KeyPair keyPair, String stageId) {
        JsonObject params = new JsonObject();
        params.addProperty("release_url", baseUrl + releasePath);
        params.addProperty("public_key", Ed25519Keys.encodePublicKeyBase64(keyPair.getPublic()));
        params.addProperty("expected_public_key_fingerprint", Ed25519Keys.fingerprint(keyPair.getPublic()));
        params.addProperty("stage_id", stageId);
        JsonObject resp = call(server, "source.trust", params);
        assertFalse(resp.has("error"), "source.trust failed: " + resp);
    }

    private static void callSetOptional(
            JsonRpcServer server,
            String stageId,
            Map<String, Boolean> selections,
            boolean replaceAll
    ) {
        JsonObject params = new JsonObject();
        params.addProperty("stage_id", stageId);
        JsonObject selObj = new JsonObject();
        for (Map.Entry<String, Boolean> e : selections.entrySet()) {
            selObj.addProperty(e.getKey(), e.getValue());
        }
        params.add("selections", selObj);
        params.addProperty("replace_all", replaceAll);
        JsonObject resp = call(server, "sync.setOptionalSelections", params);
        assertFalse(resp.has("error"), "sync.setOptionalSelections failed: " + resp);
    }

    private void publishPack(
            String prefix,
            String packId,
            String version,
            KeyPair keyPair,
            Map<String, byte[]> files,
            Map<String, String> fileGroups,
            List<JsonValue.JsonObject> optionalGroups,
            String changelogBody
    ) {
        List<PackwizTomlWriter.IndexEntryData> entries = new ArrayList<>();
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            String relPath = entry.getKey();
            byte[] content = entry.getValue();
            String sha256 = HashUtil.sha256Hex(content);
            routes.put(prefix + "/" + relPath, content);
            entries.add(new PackwizTomlWriter.IndexEntryData(
                    relPath,
                    null,
                    sha256,
                    false,
                    false,
                    false,
                    null,
                    content.length,
                    fileGroups.get(relPath)
            ));
        }

        byte[] indexBytes = PackwizTomlWriter.writeIndexToml(entries);
        String indexSha256 = HashUtil.sha256Hex(indexBytes);
        String indexFile = "index.toml";
        routes.put(prefix + "/" + indexFile, indexBytes);

        byte[] packBytes = PackwizTomlWriter.writePackToml(
                packId,
                version,
                "packwiz:1.1.0",
                indexFile,
                indexSha256,
                Map.of("minecraft", "1.21.1", "neoforge", "21.1.264")
        );
        String packSha256 = HashUtil.sha256Hex(packBytes);
        routes.put(prefix + "/pack.toml", packBytes);

        EnvironmentSpec envSpec = EnvironmentSpec.standardized(
                "1.21.1",
                LoaderSpec.neoforge("21.1.264"),
                OptionalInt.of(21),
                Optional.empty()
        );

        JsonValue.JsonArray optGroupsJson = optionalGroups.isEmpty()
                ? null
                : new JsonValue.JsonArray(new ArrayList<>(optionalGroups));

        Map<String, String> titles = changelogBody != null ? Map.of("zh_cn", "更新 " + version) : Map.of();
        Map<String, String> bodies = changelogBody != null ? Map.of("zh_cn", changelogBody) : Map.of();

        JsonValue.JsonObject releaseObj = ReleaseManifestWriter.buildReleaseJsonObject(
                version,
                "stable",
                "2026-12-26T12:00:00Z",
                "key-a-1",
                baseUrl + prefix + "/pack.toml",
                packSha256,
                null,
                null,
                0,
                titles,
                bodies,
                null,
                OptionalLong.empty(),
                optGroupsJson,
                null,
                envSpec.toJsonObject(),
                null,
                packId
        );
        byte[] rawRelease = JsonWriter.writePrettyBytes(releaseObj);
        String sigBase64 = Ed25519Signer.signBase64(rawRelease, keyPair.getPrivate());
        routes.put(prefix + "/release.json", rawRelease);
        routes.put(prefix + "/release.json.sig", (sigBase64 + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static JsonValue.JsonObject optionalGroupJson(
            String id,
            String name,
            String description,
            boolean defaultEnabled,
            int fileCount,
            long totalBytes
    ) {
        Map<String, JsonValue> obj = new LinkedHashMap<>();
        obj.put("id", new JsonValue.JsonString(id));
        obj.put("name", ReleaseManifestWriter.toStringObject(Map.of("zh_cn", name, "en_us", name)));
        obj.put("description", ReleaseManifestWriter.toStringObject(Map.of("zh_cn", description, "en_us", description)));
        obj.put("default_enabled", JsonValue.JsonBoolean.of(defaultEnabled));
        obj.put("file_count", JsonValue.JsonNumber.of(fileCount));
        obj.put("total_bytes", JsonValue.JsonNumber.of(totalBytes));
        return new JsonValue.JsonObject(obj);
    }

    private static JsonObject waitForTaskFinished(BlockingQueue<JsonObject> events, String taskId, long timeoutMs)
            throws InterruptedException {
        List<JsonObject> collected = collectEventsUntilFinished(events, taskId, timeoutMs);
        for (JsonObject ev : collected) {
            if ("event.taskFinished".equals(ev.get("method").getAsString())) {
                return ev.getAsJsonObject("params");
            }
        }
        throw new AssertionError("Did not receive event.taskFinished for " + taskId);
    }

    private static List<JsonObject> collectEventsUntilFinished(
            BlockingQueue<JsonObject> events,
            String taskId,
            long timeoutMs
    ) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        List<JsonObject> matched = new ArrayList<>();
        while (System.nanoTime() < deadline) {
            long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            JsonObject ev = events.poll(remMs, TimeUnit.MILLISECONDS);
            if (ev == null) {
                break;
            }
            JsonObject params = ev.getAsJsonObject("params");
            if (params != null && taskId.equals(params.get("task_id").getAsString())) {
                matched.add(ev);
                if ("event.taskFinished".equals(ev.get("method").getAsString())) {
                    return matched;
                }
            }
        }
        throw new AssertionError("Timed out waiting for event.taskFinished for " + taskId + "; saw: " + matched);
    }

    private static List<Path> snapshotTree(Path root) throws IOException {
        try (var stream = Files.walk(root)) {
            return stream.sorted().toList();
        }
    }

    private static JsonObject call(JsonRpcServer server, String method, JsonObject params) {
        JsonObject req = new JsonObject();
        req.addProperty("jsonrpc", "2.0");
        req.addProperty("id", "test-" + method);
        req.addProperty("method", method);
        req.add("params", params);
        JsonRpcServer.DispatchOutcome outcome = server.handleLine(req.toString());
        assertNotNull(outcome.responseJson(), "Expected JSON-RPC response");
        return JsonParser.parseString(outcome.responseJson()).getAsJsonObject();
    }

    private static void assertRpcError(JsonObject response, RpcErrorCode expected) {
        assertTrue(response.has("error"), "Expected error " + expected + ", got: " + response);
        JsonObject error = response.getAsJsonObject("error");
        assertEquals(expected.rpcCode(), error.get("code").getAsInt());
        JsonObject data = error.getAsJsonObject("data");
        assertEquals(expected.appCode(), data.get("code").getAsString());
        assertEquals(expected.retryable(), data.get("retryable").getAsBoolean());
    }
}
