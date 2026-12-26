package dev.chiffon.launcher.sync;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.chiffon.launcher.sidecar.JsonRpcServer;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.SidecarMain;
import dev.chiffon.launcher.storage.DataDirectoryResolver;
import dev.chiffonupdater.core.crypto.Ed25519Keys;
import dev.chiffonupdater.core.crypto.Ed25519Signer;
import dev.chiffonupdater.core.crypto.HashUtil;
import dev.chiffonupdater.core.env.EnvironmentSpec;
import dev.chiffonupdater.core.env.LoaderSpec;
import dev.chiffonupdater.core.json.JsonValue;
import dev.chiffonupdater.core.json.JsonWriter;
import dev.chiffonupdater.core.manifest.ReleaseManifestWriter;
import dev.chiffonupdater.core.packwiz.PackwizTomlWriter;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncConcurrencyQueueTest {
    private HttpServer httpServer;
    private String baseUrl;
    private final Map<String, byte[]> routes = new ConcurrentHashMap<>();
    private final Map<String, Consumer<HttpExchange>> customHandlers = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> pathHits = new ConcurrentHashMap<>();

    @BeforeEach
    void startServer() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            pathHits.computeIfAbsent(path, k -> new AtomicInteger(0)).incrementAndGet();
            Consumer<HttpExchange> custom = customHandlers.get(path);
            if (custom != null) {
                custom.accept(exchange);
                return;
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
        pathHits.clear();
    }

    @Test
    void resolvesAndClampsMaxConcurrentSyncsAndDownloadBudget() {
        assertEquals(2, SidecarMain.resolveMaxConcurrentSyncs(new String[0], Map.of()));
        assertEquals(3, SidecarMain.resolveMaxConcurrentSyncs(new String[0], Map.of("CHIFFON_MAX_CONCURRENT_SYNCS", "3")));
        assertEquals(4, SidecarMain.resolveMaxConcurrentSyncs(new String[]{"--max-concurrent-syncs", "99"}, Map.of("CHIFFON_MAX_CONCURRENT_SYNCS", "1")));
        assertEquals(1, SidecarMain.resolveMaxConcurrentSyncs(new String[]{"--max-concurrent-syncs=0"}, Map.of()));
        assertEquals(2, SidecarMain.resolveMaxConcurrentSyncs(new String[]{"--max-concurrent-syncs=invalid"}, Map.of()));

        assertEquals(8, SyncService.computePerTaskDownloadConcurrency(1));
        assertEquals(8, SyncService.computePerTaskDownloadConcurrency(2));
        assertEquals(8, SyncService.computePerTaskDownloadConcurrency(3));
        assertEquals(6, SyncService.computePerTaskDownloadConcurrency(4));
    }

    @Test
    void twoSourcesSyncInParallelAndThirdQueuesThenAutoStartsFifo(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        byte[] payloadA = "payload-a".getBytes(StandardCharsets.UTF_8);
        byte[] payloadB = "payload-b".getBytes(StandardCharsets.UTF_8);
        byte[] payloadC = "payload-c".getBytes(StandardCharsets.UTF_8);

        publishPack("/pack-a", "pack-a", "1.0.0", keyPair, Map.of("mods/a.jar", payloadA));
        publishPack("/pack-b", "pack-b", "1.0.0", keyPair, Map.of("mods/b.jar", payloadB));
        publishPack("/pack-c", "pack-c", "1.0.0", keyPair, Map.of("mods/c.jar", payloadC));

        CountDownLatch bothRunning = new CountDownLatch(2);
        CountDownLatch releaseA = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);

        customHandlers.put("/pack-a/mods/a.jar", exchange -> {
            bothRunning.countDown();
            try {
                releaseA.await(10, TimeUnit.SECONDS);
                exchange.sendResponseHeaders(200, payloadA.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payloadA);
                }
            } catch (Exception ignored) {
                exchange.close();
            }
        });
        customHandlers.put("/pack-b/mods/b.jar", exchange -> {
            bothRunning.countDown();
            try {
                releaseB.await(10, TimeUnit.SECONDS);
                exchange.sendResponseHeaders(200, payloadB.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payloadB);
                }
            } catch (Exception ignored) {
                exchange.close();
            }
        });

        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();
        JsonRpcServer server = newServer(dataDir, events, 2, 32);
        try {
            trustSource(server, "/pack-a/release.json", keyPair, "pack-a");
            trustSource(server, "/pack-b/release.json", keyPair, "pack-b");
            trustSource(server, "/pack-c/release.json", keyPair, "pack-c");
            pathHits.clear();

            // Start A and B -> both must enter downloads concurrently (proves true 2-source parallelism)
            JsonObject resA = call(server, "sync.apply", stageParam("pack-a")).getAsJsonObject("result");
            JsonObject resB = call(server, "sync.apply", stageParam("pack-b")).getAsJsonObject("result");
            String taskA = resA.get("task_id").getAsString();
            String taskB = resB.get("task_id").getAsString();
            assertEquals("RUNNING", resA.get("status").getAsString());
            assertTrue(resA.get("queue_position").isJsonNull());
            assertFalse(resA.get("queued_at").isJsonNull());
            assertFalse(resA.get("started_at").isJsonNull());
            assertEquals("RUNNING", resB.get("status").getAsString());

            assertTrue(bothRunning.await(10, TimeUnit.SECONDS), "Both pack-a and pack-b must download in parallel");

            // Submit C -> must enter QUEUED without touching network for /pack-c/release.json
            JsonObject resC = call(server, "sync.apply", stageParam("pack-c")).getAsJsonObject("result");
            String taskC = resC.get("task_id").getAsString();
            assertEquals("QUEUED", resC.get("status").getAsString());
            assertEquals("QUEUED", resC.get("phase").getAsString());
            assertTrue(resC.get("cancellable").getAsBoolean());
            assertEquals(1, resC.get("queue_position").getAsInt());
            assertFalse(resC.get("queued_at").isJsonNull());
            assertTrue(resC.get("started_at").isJsonNull());

            // Give a brief moment and verify zero manifest fetches for queued pack-c
            Thread.sleep(100L);
            assertEquals(0, hitsFor("/pack-c/release.json"), "Queued task must not fetch manifest before dequeue");

            // Verify system.getState ordering & stage state
            JsonObject state = call(server, "system.getState", new JsonObject()).getAsJsonObject("result");
            JsonArray activeTasks = state.getAsJsonArray("active_tasks");
            assertEquals(3, activeTasks.size());
            assertEquals("RUNNING", activeTasks.get(0).getAsJsonObject().get("status").getAsString());
            assertEquals("RUNNING", activeTasks.get(1).getAsJsonObject().get("status").getAsString());
            JsonObject queuedEntry = activeTasks.get(2).getAsJsonObject();
            assertEquals(taskC, queuedEntry.get("task_id").getAsString());
            assertEquals("QUEUED", queuedEntry.get("status").getAsString());
            assertEquals(1, queuedEntry.get("queue_position").getAsInt());
            assertTrue(queuedEntry.get("started_at").isJsonNull());

            // Queued stage must report SYNCING and enforce STAGE_BUSY
            assertEquals("SYNCING", findStageState(state.getAsJsonArray("stages"), "pack-c"));
            assertRpcError(call(server, "sync.apply", stageParam("pack-c")), RpcErrorCode.STAGE_BUSY);
            assertRpcError(call(server, "source.remove", stageParam("pack-c")), RpcErrorCode.STAGE_BUSY);
            JsonObject optC = stageParam("pack-c");
            optC.add("selections", new JsonObject());
            assertRpcError(call(server, "sync.setOptionalSelections", optC), RpcErrorCode.STAGE_BUSY);
            JsonObject trustC = new JsonObject();
            trustC.addProperty("release_url", baseUrl + "/pack-c/release.json");
            trustC.addProperty("public_key", Ed25519Keys.encodePublicKeyBase64(keyPair.getPublic()));
            trustC.addProperty("expected_public_key_fingerprint", Ed25519Keys.fingerprint(keyPair.getPublic()));
            trustC.addProperty("stage_id", "pack-c");
            assertRpcError(call(server, "source.trust", trustC), RpcErrorCode.STAGE_BUSY);

            // Release A -> A finishes, C must immediately dequeue, emit RUNNING/PREPARING progress, and finish even while B is still blocked!
            releaseA.countDown();
            List<JsonObject> allEvents = collectUntilTaskFinished(events, List.of(taskA, taskC), 10_000);

            JsonObject firstProgressC = null;
            for (JsonObject ev : allEvents) {
                if ("event.progress".equals(ev.get("method").getAsString())) {
                    JsonObject p = ev.getAsJsonObject("params");
                    if (taskC.equals(p.get("task_id").getAsString())) {
                        firstProgressC = p;
                        break;
                    }
                }
            }
            assertNotNull(firstProgressC, "Dequeued task C must immediately emit event.progress");
            assertEquals("RUNNING", firstProgressC.get("status").getAsString());
            assertEquals("PREPARING", firstProgressC.get("phase").getAsString());
            assertTrue(firstProgressC.get("cancellable").getAsBoolean());
            assertEquals(1L, firstProgressC.get("sequence").getAsLong());

            assertEquals("payload-c", Files.readString(dataDir.resolve("instances/pack-c/mods/c.jar")));

            releaseB.countDown();
            collectUntilTaskFinished(events, List.of(taskB), 10_000);
            assertEquals("payload-b", Files.readString(dataDir.resolve("instances/pack-b/mods/b.jar")));
        } finally {
            releaseA.countDown();
            releaseB.countDown();
            shutdownServer(server);
        }
    }

    @Test
    void cancelQueuedTaskEmitsCancelledUpdatesQueuePositionsAndQueueCapEnforced(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        byte[] payload = "payload-bytes".getBytes(StandardCharsets.UTF_8);

        for (String id : List.of("s1", "s2", "s3", "s4", "s5")) {
            publishPack("/" + id, id, "1.0.0", keyPair, Map.of("mods/m.jar", payload));
        }

        CountDownLatch s1Running = new CountDownLatch(1);
        CountDownLatch releaseS1 = new CountDownLatch(1);
        customHandlers.put("/s1/mods/m.jar", exchange -> {
            s1Running.countDown();
            try {
                releaseS1.await(10, TimeUnit.SECONDS);
                exchange.sendResponseHeaders(200, payload.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payload);
                }
            } catch (Exception ignored) {
                exchange.close();
            }
        });

        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();
        // maxConcurrent=1, maxQueued=2 so s1 runs, s2 & s3 queue, s4 hits SYNC_CONCURRENCY_LIMIT
        JsonRpcServer server = newServer(dataDir, events, 1, 2);
        try {
            for (String id : List.of("s1", "s2", "s3", "s4")) {
                trustSource(server, "/" + id + "/release.json", keyPair, id);
            }

            String task1 = call(server, "sync.apply", stageParam("s1")).getAsJsonObject("result").get("task_id").getAsString();
            assertTrue(s1Running.await(10, TimeUnit.SECONDS));

            JsonObject res2 = call(server, "sync.apply", stageParam("s2")).getAsJsonObject("result");
            String task2 = res2.get("task_id").getAsString();
            assertEquals(1, res2.get("queue_position").getAsInt());

            JsonObject res3 = call(server, "sync.apply", stageParam("s3")).getAsJsonObject("result");
            String task3 = res3.get("task_id").getAsString();
            assertEquals(2, res3.get("queue_position").getAsInt());

            // Queue cap (2) reached -> s4 rejected with SYNC_CONCURRENCY_LIMIT (-32052)
            assertRpcError(call(server, "sync.apply", stageParam("s4")), RpcErrorCode.SYNC_CONCURRENCY_LIMIT);

            // Cancel queued task2 (position 1)
            JsonObject cancel2Params = new JsonObject();
            cancel2Params.addProperty("task_id", task2);
            JsonObject cancel2Res = call(server, "sync.cancel", cancel2Params).getAsJsonObject("result");
            assertTrue(cancel2Res.get("accepted").getAsBoolean());
            assertFalse(cancel2Res.get("already_cancelling").getAsBoolean());
            assertEquals("CANCELLED", cancel2Res.get("status").getAsString());
            assertEquals("QUEUED", cancel2Res.get("phase").getAsString());

            // Must emit event.taskFinished(CANCELLED, duration_ms=0)
            JsonObject fin2 = waitForFinishedEvent(events, task2, 5_000);
            assertEquals("CANCELLED", fin2.get("status").getAsString());
            assertEquals("IDLE", fin2.get("stage_state").getAsString());
            assertEquals(0L, fin2.get("duration_ms").getAsLong());

            // Stage s2 is IDLE again and task3 shifted to queue_position=1
            JsonObject state = call(server, "system.getState", new JsonObject()).getAsJsonObject("result");
            assertEquals("IDLE", findStageState(state.getAsJsonArray("stages"), "s2"));
            JsonArray activeTasks = state.getAsJsonArray("active_tasks");
            assertEquals(2, activeTasks.size());
            assertEquals(task1, activeTasks.get(0).getAsJsonObject().get("task_id").getAsString());
            assertEquals(task3, activeTasks.get(1).getAsJsonObject().get("task_id").getAsString());
            assertEquals(1, activeTasks.get(1).getAsJsonObject().get("queue_position").getAsInt());

            // Re-applying s2 is now allowed (queue has 1 slot free) and goes to queue_position=2
            JsonObject res2Retry = call(server, "sync.apply", stageParam("s2")).getAsJsonObject("result");
            String task2Retry = res2Retry.get("task_id").getAsString();
            assertEquals(2, res2Retry.get("queue_position").getAsInt());

            releaseS1.countDown();
            collectUntilTaskFinished(events, List.of(task1, task3, task2Retry), 10_000);
        } finally {
            releaseS1.countDown();
            shutdownServer(server);
        }
    }

    @Test
    void shutdownCancelsAllQueuedTasksBeforeDrainingRunningTasks(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        byte[] slowBytes = new byte[32 * 1024];

        for (String id : List.of("run1", "q1", "q2")) {
            publishPack("/" + id, id, "1.0.0", keyPair, Map.of("mods/big.jar", slowBytes));
        }

        CountDownLatch run1Started = new CountDownLatch(1);
        CountDownLatch run1Hold = new CountDownLatch(1);
        customHandlers.put("/run1/mods/big.jar", exchange -> {
            try {
                exchange.sendResponseHeaders(200, slowBytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(slowBytes, 0, 512);
                    out.flush();
                    run1Started.countDown();
                    run1Hold.await(15, TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {
                exchange.close();
            }
        });

        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();
        JsonRpcServer server = newServer(dataDir, events, 1, 32);
        try {
            trustSource(server, "/run1/release.json", keyPair, "run1");
            trustSource(server, "/q1/release.json", keyPair, "q1");
            trustSource(server, "/q2/release.json", keyPair, "q2");

            String runTask = call(server, "sync.apply", stageParam("run1")).getAsJsonObject("result").get("task_id").getAsString();
            assertTrue(run1Started.await(10, TimeUnit.SECONDS));

            String q1Task = call(server, "sync.apply", stageParam("q1")).getAsJsonObject("result").get("task_id").getAsString();
            String q2Task = call(server, "sync.apply", stageParam("q2")).getAsJsonObject("result").get("task_id").getAsString();

            JsonObject shutdownResp = call(server, "system.shutdown", new JsonObject());
            assertTrue(shutdownResp.getAsJsonObject("result").get("shutting_down").getAsBoolean());

            List<JsonObject> finishedEvents = new ArrayList<>();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (finishedEvents.size() < 3 && System.nanoTime() < deadline) {
                JsonObject ev = events.poll(200, TimeUnit.MILLISECONDS);
                if (ev != null && "event.taskFinished".equals(ev.get("method").getAsString())) {
                    finishedEvents.add(ev.getAsJsonObject("params"));
                }
            }
            assertEquals(3, finishedEvents.size(), "All 3 tasks (2 queued + 1 running) must emit event.taskFinished");

            // Queued tasks must be cancelled FIRST (in FIFO order q1, q2) with duration_ms=0, then run1
            assertEquals(q1Task, finishedEvents.get(0).get("task_id").getAsString());
            assertEquals("CANCELLED", finishedEvents.get(0).get("status").getAsString());
            assertEquals(0L, finishedEvents.get(0).get("duration_ms").getAsLong());

            assertEquals(q2Task, finishedEvents.get(1).get("task_id").getAsString());
            assertEquals("CANCELLED", finishedEvents.get(1).get("status").getAsString());
            assertEquals(0L, finishedEvents.get(1).get("duration_ms").getAsLong());

            assertEquals(runTask, finishedEvents.get(2).get("task_id").getAsString());
            assertEquals("CANCELLED", finishedEvents.get(2).get("status").getAsString());

            assertTrue(server.awaitShutdown(3_000));
        } finally {
            run1Hold.countDown();
            shutdownServer(server);
        }
    }

    private JsonRpcServer newServer(Path dataDir, BlockingQueue<JsonObject> events, int maxConcurrent, int maxQueued) {
        return new JsonRpcServer(
                "0.1.0-TEST",
                dataDir,
                DataDirectoryResolver.MODE_EXPLICIT,
                dataDir.resolve("cache").resolve("hmcl"),
                null,
                line -> events.add(JsonParser.parseString(line).getAsJsonObject()),
                50L,
                null,
                null,
                maxConcurrent,
                maxQueued
        );
    }

    private static void shutdownServer(JsonRpcServer server) {
        server.initiateShutdown();
        server.awaitShutdown(3_000);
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

    private void publishPack(
            String prefix,
            String packId,
            String version,
            KeyPair keyPair,
            Map<String, byte[]> files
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
                    null
            ));
        }
        byte[] indexBytes = PackwizTomlWriter.writeIndexToml(entries);
        String indexSha256 = HashUtil.sha256Hex(indexBytes);
        routes.put(prefix + "/index.toml", indexBytes);

        byte[] packBytes = PackwizTomlWriter.writePackToml(
                packId,
                version,
                "packwiz:1.1.0",
                "index.toml",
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
                Map.of(),
                Map.of(),
                null,
                OptionalLong.empty(),
                null,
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

    private int hitsFor(String path) {
        AtomicInteger counter = pathHits.get(path);
        return counter == null ? 0 : counter.get();
    }

    private static JsonObject stageParam(String stageId) {
        JsonObject p = new JsonObject();
        p.addProperty("stage_id", stageId);
        return p;
    }

    private static String findStageState(JsonArray stages, String stageId) {
        for (int i = 0; i < stages.size(); i++) {
            JsonObject st = stages.get(i).getAsJsonObject();
            if (stageId.equals(st.get("stage_id").getAsString())) {
                return st.get("state").getAsString();
            }
        }
        throw new AssertionError("Stage not found: " + stageId);
    }

    private static JsonObject waitForFinishedEvent(BlockingQueue<JsonObject> events, String taskId, long timeoutMs)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            JsonObject ev = events.poll(remMs, TimeUnit.MILLISECONDS);
            if (ev == null) {
                break;
            }
            if ("event.taskFinished".equals(ev.get("method").getAsString())) {
                JsonObject params = ev.getAsJsonObject("params");
                if (taskId.equals(params.get("task_id").getAsString())) {
                    return params;
                }
            }
        }
        throw new AssertionError("Timed out waiting for event.taskFinished for " + taskId);
    }

    private static List<JsonObject> collectUntilTaskFinished(
            BlockingQueue<JsonObject> events,
            List<String> targetTaskIds,
            long timeoutMs
    ) throws InterruptedException {
        List<String> remaining = new ArrayList<>(targetTaskIds);
        List<JsonObject> collected = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!remaining.isEmpty() && System.nanoTime() < deadline) {
            long remMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            JsonObject ev = events.poll(remMs, TimeUnit.MILLISECONDS);
            if (ev == null) {
                break;
            }
            collected.add(ev);
            if ("event.taskFinished".equals(ev.get("method").getAsString())) {
                String finishedId = ev.getAsJsonObject("params").get("task_id").getAsString();
                remaining.remove(finishedId);
            }
        }
        assertTrue(remaining.isEmpty(), "Timed out waiting for tasks to finish: " + remaining);
        return collected;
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
