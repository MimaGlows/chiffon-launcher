package dev.chiffon.launcher.install;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.chiffon.launcher.adapter.GameInstallAdapter;
import dev.chiffon.launcher.adapter.HmclGameInstallAdapter;
import dev.chiffon.launcher.shared.SharedResourceCoordinator;
import dev.chiffon.launcher.sidecar.JsonRpcServer;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffon.launcher.storage.DataDirectoryResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GameInstallServiceAndRpcTest {

    @Test
    void deterministicVersionIdUnsupportedLoaderAndCompletenessMarkerCheck(@TempDir Path tempDir) throws Exception {
        assertEquals("1.21.1", GameInstallService.computeVersionId("1.21.1", "vanilla", null));
        assertEquals("1.21.1-neoforge-21.1.268", GameInstallService.computeVersionId("1.21.1", "neoforge", "21.1.268"));
        assertEquals("26.1.2-fabric-0.16.10", GameInstallService.computeVersionId("26.1.2", "fabric", "0.16.10"));

        assertEquals(RpcErrorCode.INVALID_PARAMS,
                assertThrows(RpcException.class, () -> GameInstallService.computeVersionId("../bad", "vanilla", null)).errorCode());
        assertEquals(RpcErrorCode.UNSUPPORTED_LOADER,
                assertThrows(RpcException.class, () -> GameInstallService.normalizeAndValidateLoader("forge")).errorCode());
        assertEquals(RpcErrorCode.UNSUPPORTED_LOADER,
                assertThrows(RpcException.class, () -> GameInstallService.normalizeAndValidateLoader("quilt")).errorCode());

        // Real HmclGameInstallAdapter.isInstalled checks both .chiffon-installed.json and <version_id>.json
        Path dataDir = tempDir.resolve("data");
        Path sharedRoot = dataDir.resolve("shared");
        HmclGameInstallAdapter realAdapter = new HmclGameInstallAdapter(sharedRoot, dataDir.resolve("cache/hmcl"), Clock.systemUTC());
        GameInstallAdapter.InstallRequest req = new GameInstallAdapter.InstallRequest(
                "1.21.1-neoforge-21.1.268", "1.21.1", "neoforge", "21.1.268", false
        );
        assertFalse(realAdapter.isInstalled(req));

        // Seed <version_id>.json + .chiffon-installed.json -> already_installed: true via install.ensure
        Path vDir = Files.createDirectories(sharedRoot.resolve("versions").resolve("1.21.1-neoforge-21.1.268"));
        Files.writeString(vDir.resolve("1.21.1-neoforge-21.1.268.json"), "{\"id\":\"1.21.1-neoforge-21.1.268\"}", StandardCharsets.UTF_8);
        assertFalse(realAdapter.isInstalled(req), "Must require .chiffon-installed.json marker");

        Files.writeString(vDir.resolve(GameInstallAdapter.INSTALLED_MARKER_FILE_NAME), """
                {
                  "schema_version": 1,
                  "version_id": "1.21.1-neoforge-21.1.268",
                  "mc_version": "1.21.1",
                  "loader": "neoforge",
                  "loader_version": "21.1.268",
                  "installed_at": "2026-12-28T08:00:00Z"
                }
                """, StandardCharsets.UTF_8);
        assertTrue(realAdapter.isInstalled(req));

        JsonRpcServer server = newServer(dataDir, realAdapter, null);
        try {
            // Unsupported loader returns UNSUPPORTED_LOADER (-32086)
            JsonObject badLoader = new JsonObject();
            badLoader.addProperty("mc_version", "1.21.1");
            badLoader.addProperty("loader", "forge");
            badLoader.addProperty("loader_version", "52.0.1");
            assertRpcError(call(server, "install.ensure", badLoader), RpcErrorCode.UNSUPPORTED_LOADER);

            // Completeness marker hit returns already_installed: true synchronously
            JsonObject ensureParams = new JsonObject();
            ensureParams.addProperty("mc_version", "1.21.1");
            ensureParams.addProperty("loader", "neoforge");
            ensureParams.addProperty("loader_version", "21.1.268");
            JsonObject resp = call(server, "install.ensure", ensureParams);
            assertFalse(resp.has("error"), "install.ensure failed: " + resp);
            JsonObject res = resp.getAsJsonObject("result");
            assertTrue(res.get("already_installed").getAsBoolean());
            assertTrue(res.get("task_id").isJsonNull());
            assertEquals("1.21.1-neoforge-21.1.268", res.get("version_id").getAsString());
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void sameKeySingleFlightAndRefCountedTaskCancelAndStateSnapshot(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        Path sharedRoot = dataDir.resolve("shared");
        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();

        AtomicInteger installCalls = new AtomicInteger(0);
        CountDownLatch enteredInstall = new CountDownLatch(1);
        CountDownLatch releaseInstall = new CountDownLatch(1);
        CountDownLatch underlyingCancelled = new CountDownLatch(1);
        Set<String> installedVersions = ConcurrentHashMap.newKeySet();

        GameInstallAdapter mockAdapter = new GameInstallAdapter() {
            @Override
            public boolean isInstalled(InstallRequest request) {
                return installedVersions.contains(request.versionId());
            }

            @Override
            public InstallResult describeInstalled(InstallRequest request) {
                Path vDir = sharedRoot.resolve("versions").resolve(request.versionId());
                return new InstallResult(request.versionId(), request.mcVersion(), request.loader(), request.loaderVersion(),
                        sharedRoot, vDir, vDir.resolve(request.versionId() + ".json"), true);
            }

            @Override
            public InstallResult install(
                    InstallRequest request,
                    SharedResourceCoordinator.CancellationToken cancellation,
                    Consumer<InstallProgress> progressConsumer
            ) throws Exception {
                installCalls.incrementAndGet();
                cancellation.onCancel(underlyingCancelled::countDown);
                progressConsumer.accept(new InstallProgress(SharedResourceCoordinator.PHASE_DOWNLOADING, 1, 4, "libraries"));
                enteredInstall.countDown();
                releaseInstall.await(10, TimeUnit.SECONDS);
                cancellation.throwIfCancelled();
                installedVersions.add(request.versionId());
                Path vDir = sharedRoot.resolve("versions").resolve(request.versionId());
                return new InstallResult(request.versionId(), request.mcVersion(), request.loader(), request.loaderVersion(),
                        sharedRoot, vDir, vDir.resolve(request.versionId() + ".json"), false);
            }
        };

        JsonRpcServer server = newServer(dataDir, mockAdapter, line -> events.add(JsonParser.parseString(line).getAsJsonObject()));
        try {
            JsonObject req = new JsonObject();
            req.addProperty("mc_version", "1.21.1");
            req.addProperty("loader", "neoforge");
            req.addProperty("loader_version", "21.1.268");

            // Request A starts underlying install
            JsonObject resA = call(server, "install.ensure", req).getAsJsonObject("result");
            assertFalse(resA.get("already_installed").getAsBoolean());
            String taskA = resA.get("task_id").getAsString();
            assertTrue(enteredInstall.await(10, TimeUnit.SECONDS));

            // Request B coalesces on same key -> WAITING_SHARED_RESOURCE
            JsonObject resB = call(server, "install.ensure", req).getAsJsonObject("result");
            assertFalse(resB.get("already_installed").getAsBoolean());
            String taskB = resB.get("task_id").getAsString();
            assertEquals("WAITING_SHARED_RESOURCE", resB.get("phase").getAsString());

            // system.getState must list both active install tasks
            JsonObject state = call(server, "system.getState", new JsonObject()).getAsJsonObject("result");
            JsonArray active = state.getAsJsonArray("active_tasks");
            assertEquals(2, active.size());

            // Cancel A via task.cancel -> A cancels immediately, underlying MUST stay alive, B finishes COMPLETED
            JsonObject cancelA = new JsonObject();
            cancelA.addProperty("task_id", taskA);
            JsonObject cancelARes = call(server, "task.cancel", cancelA).getAsJsonObject("result");
            assertTrue(cancelARes.get("accepted").getAsBoolean());
            assertEquals("install", cancelARes.get("type").getAsString());

            JsonObject finA = waitForTaskFinished(events, taskA, 10_000);
            assertEquals("CANCELLED", finA.get("status").getAsString());
            assertEquals("install", finA.get("type").getAsString());
            assertEquals(1, underlyingCancelled.getCount(), "Underlying install must NOT cancel while task B is still waiting");

            releaseInstall.countDown();
            JsonObject finB = waitForTaskFinished(events, taskB, 10_000);
            assertEquals("COMPLETED", finB.get("status").getAsString());
            assertEquals("install", finB.get("type").getAsString());
            assertEquals(1, installCalls.get(), "Same-key single-flight must invoke adapter exactly once");

            // Cancelling unknown task via task.cancel and sync.cancel both return TASK_NOT_FOUND
            JsonObject unknown = new JsonObject();
            unknown.addProperty("task_id", "install-unknown");
            assertRpcError(call(server, "task.cancel", unknown), RpcErrorCode.TASK_NOT_FOUND);
            assertRpcError(call(server, "sync.cancel", unknown), RpcErrorCode.TASK_NOT_FOUND);
        } finally {
            releaseInstall.countDown();
            shutdownServer(server);
        }
    }

    @Test
    void crossVersionInstallsSerializeWithSemaphoreAndShutdownCancelsInFlight(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        Path sharedRoot = dataDir.resolve("shared");
        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();

        AtomicInteger concurrentInsideAdapter = new AtomicInteger(0);
        AtomicInteger maxConcurrentObserved = new AtomicInteger(0);
        List<String> executionOrder = new CopyOnWriteArrayList<>();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);

        GameInstallAdapter serialCheckAdapter = new GameInstallAdapter() {
            @Override
            public boolean isInstalled(InstallRequest request) {
                return false;
            }

            @Override
            public InstallResult describeInstalled(InstallRequest request) {
                Path vDir = sharedRoot.resolve("versions").resolve(request.versionId());
                return new InstallResult(request.versionId(), request.mcVersion(), request.loader(), request.loaderVersion(),
                        sharedRoot, vDir, vDir.resolve(request.versionId() + ".json"), true);
            }

            @Override
            public InstallResult install(
                    InstallRequest request,
                    SharedResourceCoordinator.CancellationToken cancellation,
                    Consumer<InstallProgress> progressConsumer
            ) throws Exception {
                int now = concurrentInsideAdapter.incrementAndGet();
                maxConcurrentObserved.accumulateAndGet(now, Math::max);
                executionOrder.add("start:" + request.versionId());
                try {
                    if ("1.21.1".equals(request.versionId())) {
                        firstStarted.countDown();
                        releaseFirst.await(10, TimeUnit.SECONDS);
                    }
                    cancellation.throwIfCancelled();
                    Path vDir = sharedRoot.resolve("versions").resolve(request.versionId());
                    return new InstallResult(request.versionId(), request.mcVersion(), request.loader(), request.loaderVersion(),
                            sharedRoot, vDir, vDir.resolve(request.versionId() + ".json"), false);
                } finally {
                    executionOrder.add("end:" + request.versionId());
                    concurrentInsideAdapter.decrementAndGet();
                }
            }
        };

        JsonRpcServer server = newServer(dataDir, serialCheckAdapter, line -> events.add(JsonParser.parseString(line).getAsJsonObject()));
        try {
            JsonObject req1 = new JsonObject();
            req1.addProperty("mc_version", "1.21.1");
            req1.addProperty("loader", "vanilla");
            String task1 = call(server, "install.ensure", req1).getAsJsonObject("result").get("task_id").getAsString();
            assertTrue(firstStarted.await(10, TimeUnit.SECONDS));

            // Different version_id must wait on cross-version Semaphore(1)
            JsonObject req2 = new JsonObject();
            req2.addProperty("mc_version", "26.1.2");
            req2.addProperty("loader", "fabric");
            req2.addProperty("loader_version", "0.16.10");
            String task2 = call(server, "install.ensure", req2).getAsJsonObject("result").get("task_id").getAsString();

            // Give task2 a brief window to reach the semaphore
            Thread.sleep(150L);
            assertEquals(1, maxConcurrentObserved.get(), "Different version_id installs MUST NOT overlap inside adapter");

            releaseFirst.countDown();
            assertEquals("COMPLETED", waitForTaskFinished(events, task1, 10_000).get("status").getAsString());
            assertEquals("COMPLETED", waitForTaskFinished(events, task2, 10_000).get("status").getAsString());
            assertEquals(1, maxConcurrentObserved.get(), "Max concurrent adapter executions must strictly be 1");
            assertEquals(List.of("start:1.21.1", "end:1.21.1", "start:26.1.2-fabric-0.16.10", "end:26.1.2-fabric-0.16.10"),
                    executionOrder);

            // Shutdown rejects subsequent install.ensure & runtime.ensureJava with SHUTTING_DOWN
            JsonObject shutdownResp = call(server, "system.shutdown", new JsonObject());
            assertTrue(shutdownResp.getAsJsonObject("result").get("shutting_down").getAsBoolean());
            assertRpcError(call(server, "install.ensure", req1), RpcErrorCode.SHUTTING_DOWN);

            JsonObject runtimeReq = new JsonObject();
            runtimeReq.addProperty("major", 25);
            assertRpcError(call(server, "runtime.ensureJava", runtimeReq), RpcErrorCode.SHUTTING_DOWN);
        } finally {
            releaseFirst.countDown();
            shutdownServer(server);
        }
    }

    @Test
    void shutdownCancelsActiveInstallAndNotifiesUnderlyingAdapter(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        Path sharedRoot = dataDir.resolve("shared");
        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cancelledHook = new CountDownLatch(1);

        GameInstallAdapter blockingAdapter = new GameInstallAdapter() {
            @Override
            public boolean isInstalled(InstallRequest request) {
                return false;
            }

            @Override
            public InstallResult describeInstalled(InstallRequest request) {
                Path vDir = sharedRoot.resolve("versions").resolve(request.versionId());
                return new InstallResult(request.versionId(), request.mcVersion(), request.loader(), request.loaderVersion(),
                        sharedRoot, vDir, vDir.resolve(request.versionId() + ".json"), true);
            }

            @Override
            public InstallResult install(
                    InstallRequest request,
                    SharedResourceCoordinator.CancellationToken cancellation,
                    Consumer<InstallProgress> progressConsumer
            ) throws Exception {
                cancellation.onCancel(cancelledHook::countDown);
                entered.countDown();
                Thread.sleep(30_000L);
                throw new AssertionError("Should have been cancelled");
            }
        };

        JsonRpcServer server = newServer(dataDir, blockingAdapter, line -> events.add(JsonParser.parseString(line).getAsJsonObject()));
        try {
            JsonObject req = new JsonObject();
            req.addProperty("mc_version", "1.21.1");
            req.addProperty("loader", "vanilla");
            String taskId = call(server, "install.ensure", req).getAsJsonObject("result").get("task_id").getAsString();
            assertTrue(entered.await(10, TimeUnit.SECONDS));

            server.initiateShutdown();
            assertTrue(cancelledHook.await(5, TimeUnit.SECONDS), "system.shutdown must cancel active install task");
            JsonObject fin = waitForTaskFinished(events, taskId, 5_000);
            assertEquals("CANCELLED", fin.get("status").getAsString());
            assertTrue(server.awaitShutdown(3_000L));
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void installEnsureResolvesStageMetadataAndTaskCancelRoutesToSyncAndRuntime(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        Path sharedRoot = dataDir.resolve("shared");
        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();

        // Seed a stage record in sources.json with mc_version/loader/loader_version
        dev.chiffon.launcher.source.SourceStore store = new dev.chiffon.launcher.source.SourceStore(dataDir);
        java.security.KeyPair kp = dev.chiffonupdater.core.crypto.Ed25519Keys.generateKeyPair();
        store.saveAll(List.of(new dev.chiffon.launcher.source.SourceRecord(
                "smp-stage",
                dev.chiffon.launcher.source.SourceRecord.TYPE_CHIFFON,
                "SMP Stage",
                "smp-pack",
                "http://127.0.0.1:1/release.json",
                null,
                dev.chiffonupdater.core.crypto.Ed25519Keys.encodePublicKeyBase64(kp.getPublic()),
                dev.chiffonupdater.core.crypto.Ed25519Keys.fingerprint(kp.getPublic()),
                "1.21.1",
                "fabric",
                "0.16.10",
                "1.0.0",
                null,
                "2026-12-28T00:00:00Z",
                "2026-12-28T00:00:00Z"
        )));

        GameInstallAdapter mockAdapter = new GameInstallAdapter() {
            @Override
            public boolean isInstalled(InstallRequest request) {
                return false;
            }

            @Override
            public InstallResult describeInstalled(InstallRequest request) {
                Path vDir = sharedRoot.resolve("versions").resolve(request.versionId());
                return new InstallResult(request.versionId(), request.mcVersion(), request.loader(), request.loaderVersion(),
                        sharedRoot, vDir, vDir.resolve(request.versionId() + ".json"), true);
            }

            @Override
            public InstallResult install(
                    InstallRequest request,
                    SharedResourceCoordinator.CancellationToken cancellation,
                    Consumer<InstallProgress> progressConsumer
            ) {
                Path vDir = sharedRoot.resolve("versions").resolve(request.versionId());
                return new InstallResult(request.versionId(), request.mcVersion(), request.loader(), request.loaderVersion(),
                        sharedRoot, vDir, vDir.resolve(request.versionId() + ".json"), false);
            }
        };

        CountDownLatch runtimeEntered = new CountDownLatch(1);
        CountDownLatch runtimeCancelled = new CountDownLatch(1);
        dev.chiffon.launcher.runtime.RuntimeCatalogProvider blockingCatalog = (major, p) -> {
            runtimeEntered.countDown();
            try {
                Thread.sleep(30_000L);
            } catch (InterruptedException e) {
                runtimeCancelled.countDown();
                Thread.currentThread().interrupt();
            }
            return List.of();
        };

        JsonRpcServer server = new JsonRpcServer(
                "0.1.0-TEST",
                dataDir,
                DataDirectoryResolver.MODE_EXPLICIT,
                dataDir.resolve("cache").resolve("hmcl"),
                null,
                line -> events.add(JsonParser.parseString(line).getAsJsonObject()),
                50L,
                null,
                null,
                2,
                32,
                new dev.chiffon.launcher.runtime.RuntimePlatform("Windows 11", "amd64"),
                null,
                blockingCatalog,
                mockAdapter,
                dev.chiffon.launcher.runtime.RuntimeService.DEFAULT_MAX_ARCHIVE_BYTES,
                null
        );
        try {
            // install.ensure using only stage_id derives 1.21.1-fabric-0.16.10
            JsonObject stageInstallReq = new JsonObject();
            stageInstallReq.addProperty("stage_id", "smp-stage");
            JsonObject installRes = call(server, "install.ensure", stageInstallReq).getAsJsonObject("result");
            assertEquals("1.21.1-fabric-0.16.10", installRes.get("version_id").getAsString());
            assertEquals("smp-stage", installRes.get("stage_id").getAsString());
            assertEquals("COMPLETED", waitForTaskFinished(events, installRes.get("task_id").getAsString(), 5_000)
                    .get("status").getAsString());

            // task.cancel cancels a running runtime task
            JsonObject rtReq = new JsonObject();
            rtReq.addProperty("major", 25);
            String rtTaskId = call(server, "runtime.ensureJava", rtReq).getAsJsonObject("result").get("task_id").getAsString();
            assertTrue(runtimeEntered.await(5, TimeUnit.SECONDS));

            JsonObject cancelRt = new JsonObject();
            cancelRt.addProperty("task_id", rtTaskId);
            JsonObject cancelRtRes = call(server, "task.cancel", cancelRt).getAsJsonObject("result");
            assertTrue(cancelRtRes.get("accepted").getAsBoolean());
            assertEquals("runtime", cancelRtRes.get("type").getAsString());
            assertTrue(runtimeCancelled.await(5, TimeUnit.SECONDS));
            assertEquals("CANCELLED", waitForTaskFinished(events, rtTaskId, 5_000).get("status").getAsString());
        } finally {
            shutdownServer(server);
        }
    }

    private static JsonRpcServer newServer(
            Path dataDir,
            GameInstallAdapter adapter,
            Consumer<String> notificationSink
    ) {
        return new JsonRpcServer(
                "0.1.0-TEST",
                dataDir,
                DataDirectoryResolver.MODE_EXPLICIT,
                dataDir.resolve("cache").resolve("hmcl"),
                null,
                notificationSink,
                50L,
                null,
                null,
                2,
                32,
                null,
                null,
                null,
                adapter,
                dev.chiffon.launcher.runtime.RuntimeService.DEFAULT_MAX_ARCHIVE_BYTES,
                null
        );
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
        assertTrue(resp.has("error"), "Expected error " + expected + ", got: " + resp);
        JsonObject err = resp.getAsJsonObject("error");
        assertEquals(expected.rpcCode(), err.get("code").getAsInt());
        assertEquals(expected.appCode(), err.getAsJsonObject("data").get("code").getAsString());
    }

    private static JsonObject waitForTaskFinished(BlockingQueue<JsonObject> events, String taskId, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        java.util.List<JsonObject> deferred = new java.util.ArrayList<>();
        try {
            while (System.currentTimeMillis() < deadline) {
                JsonObject ev = events.poll(Math.max(10L, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
                if (ev == null) {
                    break;
                }
                if ("event.taskFinished".equals(ev.get("method").getAsString())) {
                    JsonObject params = ev.getAsJsonObject("params");
                    JsonElement idEl = params.get("task_id");
                    if (idEl != null && taskId.equals(idEl.getAsString())) {
                        return params;
                    }
                    deferred.add(ev);
                }
            }
            throw new AssertionError("Timed out waiting for event.taskFinished for task " + taskId);
        } finally {
            events.addAll(deferred);
        }
    }

    private static void shutdownServer(JsonRpcServer server) {
        server.initiateShutdown();
        server.awaitShutdown(3_000L);
    }
}
