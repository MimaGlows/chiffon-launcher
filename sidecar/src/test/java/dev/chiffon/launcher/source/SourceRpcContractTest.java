package dev.chiffon.launcher.source;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import dev.chiffon.launcher.sidecar.JsonRpcServer;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.storage.DataDirectoryResolver;
import dev.chiffonupdater.core.crypto.Ed25519Keys;
import dev.chiffonupdater.core.crypto.Ed25519Signer;
import dev.chiffonupdater.core.env.EnvironmentSpec;
import dev.chiffonupdater.core.env.LoaderSpec;
import dev.chiffonupdater.core.json.JsonValue;
import dev.chiffonupdater.core.json.JsonWriter;
import dev.chiffonupdater.core.manifest.ReleaseManifestWriter;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceRpcContractTest {
    private static final String DUMMY_SHA256 = "a".repeat(64);

    private HttpServer httpServer;
    private String baseUrl;
    private final Map<String, byte[]> routes = new ConcurrentHashMap<>();

    @BeforeEach
    void startServer() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] payload = routes.get(path);
            if (payload == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", path.endsWith(".sig") ? "text/plain" : "application/json");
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
    }

    @Test
    void inspectVerifiesSignatureAndWritesZeroFilesToDataDir(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        String pubBase64 = Ed25519Keys.encodePublicKeyBase64(keyPair.getPublic());
        String expectedFp = Ed25519Keys.fingerprint(keyPair.getPublic());

        publishSignedRelease("/pack/release.json", "example-smp", "1.0.0", "key-a-1", keyPair, "1.21.1", "neoforge", "21.1.264");

        JsonRpcServer server = newServer(dataDir);
        JsonObject params = new JsonObject();
        params.addProperty("release_url", baseUrl + "/pack/release.json");
        params.addProperty("public_key", pubBase64);
        params.addProperty("stage_url", baseUrl + "/pack/stage.json");

        JsonObject response = call(server, "source.inspect", params);
        assertFalse(response.has("error"), "Expected success, got: " + response);
        JsonObject result = response.getAsJsonObject("result");

        assertEquals("NEW", result.get("trust_status").getAsString());
        assertTrue(result.get("existing_stage_id").isJsonNull());
        assertTrue(result.get("previous_fingerprint").isJsonNull());
        assertEquals("example-smp", result.get("suggested_stage_id").getAsString());
        assertEquals("example-smp", result.get("pack_id").getAsString());
        assertEquals("1.0.0", result.get("version").getAsString());
        assertEquals("1.21.1", result.get("mc_version").getAsString());
        assertEquals("neoforge", result.get("loader").getAsString());
        assertEquals("21.1.264", result.get("loader_version").getAsString());
        assertEquals(pubBase64, result.get("public_key").getAsString());
        assertEquals(expectedFp, result.get("public_key_fingerprint").getAsString());
        assertEquals(baseUrl + "/pack/stage.json", result.get("stage_url").getAsString());

        // Strictly zero files/directories written to <data_dir>
        assertFalse(Files.exists(dataDir), "source.inspect must not create <data_dir> or any files inside it");

        // Also test when <data_dir> already exists and is empty: still zero new entries
        Files.createDirectories(dataDir);
        JsonObject secondResponse = call(server, "source.inspect", params);
        assertFalse(secondResponse.has("error"));
        try (var entries = Files.walk(dataDir)) {
            assertEquals(List.of(dataDir), entries.toList(), "source.inspect must leave <data_dir> untouched");
        }
    }

    @Test
    void inspectRejectsTamperedSignatureAndMissingPackId(@TempDir Path tempDir) {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        String pubBase64 = Ed25519Keys.encodePublicKeyBase64(keyPair.getPublic());

        publishSignedRelease("/tampered/release.json", "tampered-pack", "1.0.0", "key-a-1", keyPair, "1.21.1", "fabric", "0.16.10");
        // Tamper one byte of release.json after signing
        byte[] orig = routes.get("/tampered/release.json");
        byte[] tampered = orig.clone();
        tampered[tampered.length - 1] = ' ';
        routes.put("/tampered/release.json", tampered);

        JsonRpcServer server = newServer(dataDir);
        JsonObject tamperParams = new JsonObject();
        tamperParams.addProperty("release_url", baseUrl + "/tampered/release.json");
        tamperParams.addProperty("public_key", pubBase64);

        JsonObject tamperResp = call(server, "source.inspect", tamperParams);
        assertRpcError(tamperResp, RpcErrorCode.SIGNATURE_INVALID);

        // Missing pack_id -> MANIFEST_INVALID
        publishSignedRelease("/nopackid/release.json", null, "1.0.0", "key-a-1", keyPair, "1.21.1", "fabric", "0.16.10");
        JsonObject noPackParams = new JsonObject();
        noPackParams.addProperty("release_url", baseUrl + "/nopackid/release.json");
        noPackParams.addProperty("public_key", pubBase64);

        JsonObject noPackResp = call(server, "source.inspect", noPackParams);
        assertRpcError(noPackResp, RpcErrorCode.MANIFEST_INVALID);
        assertFalse(Files.exists(dataDir));
    }

    @Test
    void trustCreateToctouConflictRotationIdempotentAndRestartRecovery(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair key1 = Ed25519Keys.generateKeyPair();
        KeyPair key2 = Ed25519Keys.generateKeyPair();
        String pub1 = Ed25519Keys.encodePublicKeyBase64(key1.getPublic());
        String fp1 = Ed25519Keys.fingerprint(key1.getPublic());
        String pub2 = Ed25519Keys.encodePublicKeyBase64(key2.getPublic());
        String fp2 = Ed25519Keys.fingerprint(key2.getPublic());

        publishSignedRelease("/smp/release.json", "example-smp", "1.0.0", "key-a-1", key1, "1.21.1", "neoforge", "21.1.264");

        JsonRpcServer server = newServer(dataDir);

        // 1. TOCTOU fingerprint mismatch must be rejected with zero persistence
        JsonObject mismatchParams = new JsonObject();
        mismatchParams.addProperty("release_url", baseUrl + "/smp/release.json");
        mismatchParams.addProperty("public_key", pub1);
        mismatchParams.addProperty("expected_public_key_fingerprint", fp2);
        assertRpcError(call(server, "source.trust", mismatchParams), RpcErrorCode.TRUST_FINGERPRINT_MISMATCH);
        assertFalse(Files.exists(dataDir.resolve("sources.json")));

        // 2. Normal trust creates sources.json and empty instances/<stage_id>/
        JsonObject trustParams = new JsonObject();
        trustParams.addProperty("release_url", baseUrl + "/smp/release.json");
        trustParams.addProperty("public_key", pub1);
        trustParams.addProperty("expected_public_key_fingerprint", fp1);
        trustParams.addProperty("stage_id", "example-smp");
        trustParams.addProperty("display_name", "Example SMP");
        trustParams.addProperty("stage_url", baseUrl + "/smp/stage.json");

        JsonObject trustResp = call(server, "source.trust", trustParams);
        assertFalse(trustResp.has("error"), "Unexpected error: " + trustResp);
        JsonObject trustResult = trustResp.getAsJsonObject("result");
        assertEquals("NEW", trustResult.get("trust_status").getAsString());
        JsonObject stage = trustResult.getAsJsonObject("stage");
        assertEquals("example-smp", stage.get("stage_id").getAsString());
        assertEquals("IDLE", stage.get("state").getAsString());
        assertEquals("Example SMP", stage.get("display_name").getAsString());
        assertTrue(stage.get("last_synced_version").isJsonNull());
        String initialAddedAt = stage.get("added_at").getAsString();
        assertNotNull(initialAddedAt);

        assertTrue(Files.isRegularFile(dataDir.resolve("sources.json")));
        assertTrue(Files.isDirectory(dataDir.resolve("instances").resolve("example-smp")));

        // 3. Stage ID conflict for a different pack_id -> STAGE_ALREADY_EXISTS
        publishSignedRelease("/other/release.json", "another-pack", "1.0.0", "key-a-1", key1, "1.21.1", "fabric", "0.16.10");
        JsonObject conflictParams = new JsonObject();
        conflictParams.addProperty("release_url", baseUrl + "/other/release.json");
        conflictParams.addProperty("public_key", pub1);
        conflictParams.addProperty("expected_public_key_fingerprint", fp1);
        conflictParams.addProperty("stage_id", "example-smp");
        assertRpcError(call(server, "source.trust", conflictParams), RpcErrorCode.STAGE_ALREADY_EXISTS);

        // 4. Simulate a persisted last_synced_version, then test TRUSTED idempotent update
        SourceStore store = new SourceStore(dataDir);
        SourceRecord saved = store.findByStageId("example-smp").orElseThrow();
        store.saveAll(List.of(new SourceRecord(
                saved.stageId(),
                saved.type(),
                saved.displayName(),
                saved.packId(),
                saved.releaseUrl(),
                saved.stageUrl(),
                saved.publicKey(),
                saved.publicKeyFingerprint(),
                saved.mcVersion(),
                saved.loader(),
                saved.loaderVersion(),
                saved.lastKnownVersion(),
                "1.0.0",
                saved.addedAt(),
                saved.updatedAt()
        )));

        publishSignedRelease("/smp/release.json", "example-smp", "1.1.0", "key-a-1", key1, "1.21.1", "neoforge", "21.1.265");
        JsonObject retrustParams = new JsonObject();
        retrustParams.addProperty("release_url", baseUrl + "/smp/release.json");
        retrustParams.addProperty("public_key", pub1);
        retrustParams.addProperty("expected_public_key_fingerprint", fp1);
        retrustParams.addProperty("display_name", "Example SMP Updated");

        JsonObject retrustResp = call(server, "source.trust", retrustParams);
        assertFalse(retrustResp.has("error"), "Unexpected error: " + retrustResp);
        assertEquals("TRUSTED", retrustResp.getAsJsonObject("result").get("trust_status").getAsString());
        JsonObject updatedStage = retrustResp.getAsJsonObject("result").getAsJsonObject("stage");
        assertEquals("1.1.0", updatedStage.get("last_known_version").getAsString());
        assertEquals("1.0.0", updatedStage.get("last_synced_version").getAsString(), "last_synced_version must be preserved");
        assertEquals(initialAddedAt, updatedStage.get("added_at").getAsString(), "added_at must be preserved");
        assertEquals("Example SMP Updated", updatedStage.get("display_name").getAsString());
        assertEquals(baseUrl + "/smp/stage.json", updatedStage.get("stage_url").getAsString(), "omitted stage_url must be preserved");

        // 5. Key rotation: inspect flags KEY_ROTATED, trust without allow_key_rotation fails, with true succeeds
        publishSignedRelease("/smp/release.json", "example-smp", "1.2.0", "key-a-2", key2, "26.1.2", "neoforge", "26.1.2");

        JsonObject inspectRotatedParams = new JsonObject();
        inspectRotatedParams.addProperty("release_url", baseUrl + "/smp/release.json");
        inspectRotatedParams.addProperty("public_key", pub2);
        JsonObject inspectRotated = call(server, "source.inspect", inspectRotatedParams).getAsJsonObject("result");
        assertEquals("KEY_ROTATED", inspectRotated.get("trust_status").getAsString());
        assertEquals("example-smp", inspectRotated.get("existing_stage_id").getAsString());
        assertEquals(fp1, inspectRotated.get("previous_fingerprint").getAsString());

        JsonObject rotateBlockedParams = new JsonObject();
        rotateBlockedParams.addProperty("release_url", baseUrl + "/smp/release.json");
        rotateBlockedParams.addProperty("public_key", pub2);
        rotateBlockedParams.addProperty("expected_public_key_fingerprint", fp2);
        assertRpcError(call(server, "source.trust", rotateBlockedParams), RpcErrorCode.KEY_ROTATION_REQUIRES_CONFIRM);

        rotateBlockedParams.addProperty("allow_key_rotation", true);
        JsonObject rotateAllowedResp = call(server, "source.trust", rotateBlockedParams);
        assertFalse(rotateAllowedResp.has("error"), "Unexpected error: " + rotateAllowedResp);
        assertEquals("KEY_ROTATED", rotateAllowedResp.getAsJsonObject("result").get("trust_status").getAsString());
        JsonObject rotatedStage = rotateAllowedResp.getAsJsonObject("result").getAsJsonObject("stage");
        assertEquals(pub2, rotatedStage.get("public_key").getAsString());
        assertEquals(fp2, rotatedStage.get("public_key_fingerprint").getAsString());
        assertEquals(initialAddedAt, rotatedStage.get("added_at").getAsString());
        assertEquals("1.0.0", rotatedStage.get("last_synced_version").getAsString());
        assertEquals("26.1.2", rotatedStage.get("mc_version").getAsString());

        // 6. Simulate sidecar restart (new JsonRpcServer instance) -> system.getState restores all stages
        JsonRpcServer restartedServer = newServer(dataDir);
        JsonObject stateResp = call(restartedServer, "system.getState", new JsonObject());
        assertFalse(stateResp.has("error"));
        JsonObject state = stateResp.getAsJsonObject("result");
        assertEquals(1, state.get("schema_version").getAsInt());
        assertEquals(dataDir.toAbsolutePath().normalize().toString(), state.get("data_dir").getAsString());
        assertEquals(DataDirectoryResolver.MODE_EXPLICIT, state.get("data_dir_mode").getAsString());
        assertEquals(0, state.getAsJsonArray("active_tasks").size());
        JsonArray stages = state.getAsJsonArray("stages");
        assertEquals(1, stages.size());
        assertEquals("example-smp", stages.get(0).getAsJsonObject().get("stage_id").getAsString());
        assertEquals("IDLE", stages.get(0).getAsJsonObject().get("state").getAsString());
        assertEquals(fp2, stages.get(0).getAsJsonObject().get("public_key_fingerprint").getAsString());

        // Verify system.info includes data_dir & data_dir_mode while keeping M1.1 fields
        JsonObject info = call(restartedServer, "system.info", new JsonObject()).getAsJsonObject("result");
        assertEquals(dataDir.toAbsolutePath().normalize().toString(), info.get("data_dir").getAsString());
        assertEquals(DataDirectoryResolver.MODE_EXPLICIT, info.get("data_dir_mode").getAsString());
        assertTrue(info.get("chiffon_core_present").getAsBoolean());
    }

    @Test
    void removePreservesInstanceSavesByDefaultAndDeletesWhenRequested(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        String pub = Ed25519Keys.encodePublicKeyBase64(keyPair.getPublic());
        String fp = Ed25519Keys.fingerprint(keyPair.getPublic());
        JsonRpcServer server = newServer(dataDir);

        // Trust stage A (default removal preserves instances/<stage>/saves/)
        publishSignedRelease("/a/release.json", "pack-a", "1.0.0", "key-a", keyPair, "1.21.1", "fabric", "0.16.10");
        JsonObject trustA = new JsonObject();
        trustA.addProperty("release_url", baseUrl + "/a/release.json");
        trustA.addProperty("public_key", pub);
        trustA.addProperty("expected_public_key_fingerprint", fp);
        trustA.addProperty("stage_id", "pack-a");
        assertFalse(call(server, "source.trust", trustA).has("error"));

        Path saveFileA = dataDir.resolve("instances").resolve("pack-a").resolve("saves").resolve("world").resolve("level.dat");
        Files.createDirectories(saveFileA.getParent());
        Files.writeString(saveFileA, "player-world-data");

        Path cacheFileA = dataDir.resolve("cache").resolve("stages").resolve("pack-a").resolve("bg.webp");
        Files.createDirectories(cacheFileA.getParent());
        Files.writeString(cacheFileA, "cached-image");

        JsonObject removeA = new JsonObject();
        removeA.addProperty("stage_id", "pack-a");
        JsonObject removeAResp = call(server, "source.remove", removeA);
        assertFalse(removeAResp.has("error"));
        JsonObject removeAResult = removeAResp.getAsJsonObject("result");
        assertTrue(removeAResult.get("removed").getAsBoolean());
        assertFalse(removeAResult.get("deleted_instance_files").getAsBoolean());
        assertTrue(removeAResult.get("deleted_stage_cache").getAsBoolean());

        assertTrue(Files.isRegularFile(saveFileA), "Default source.remove must preserve instances/<stage_id>/saves/");
        assertFalse(Files.exists(dataDir.resolve("cache").resolve("stages").resolve("pack-a")));

        // Removing again -> STAGE_NOT_FOUND
        assertRpcError(call(server, "source.remove", removeA), RpcErrorCode.STAGE_NOT_FOUND);

        // Trust stage B, then remove with delete_instance_files=true
        publishSignedRelease("/b/release.json", "pack-b", "1.0.0", "key-a", keyPair, "1.21.1", "fabric", "0.16.10");
        JsonObject trustB = new JsonObject();
        trustB.addProperty("release_url", baseUrl + "/b/release.json");
        trustB.addProperty("public_key", pub);
        trustB.addProperty("expected_public_key_fingerprint", fp);
        trustB.addProperty("stage_id", "pack-b");
        assertFalse(call(server, "source.trust", trustB).has("error"));

        Path saveFileB = dataDir.resolve("instances").resolve("pack-b").resolve("saves").resolve("world").resolve("level.dat");
        Files.createDirectories(saveFileB.getParent());
        Files.writeString(saveFileB, "world-b");

        JsonObject removeB = new JsonObject();
        removeB.addProperty("stage_id", "pack-b");
        removeB.addProperty("delete_instance_files", true);
        JsonObject removeBResp = call(server, "source.remove", removeB);
        assertFalse(removeBResp.has("error"));
        assertTrue(removeBResp.getAsJsonObject("result").get("deleted_instance_files").getAsBoolean());
        assertFalse(Files.exists(dataDir.resolve("instances").resolve("pack-b")));
    }

    @Test
    void corruptSourcesJsonReturnsIoErrorWithoutOverwritingFile(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        Files.createDirectories(dataDir);
        Path sourcesFile = dataDir.resolve("sources.json");

        String corruptContent = "{ not valid json !!!";
        Files.writeString(sourcesFile, corruptContent, StandardCharsets.UTF_8);

        JsonRpcServer server = newServer(dataDir);
        assertRpcError(call(server, "source.list", new JsonObject()), RpcErrorCode.IO_ERROR);
        assertRpcError(call(server, "system.getState", new JsonObject()), RpcErrorCode.IO_ERROR);
        assertEquals(corruptContent, Files.readString(sourcesFile, StandardCharsets.UTF_8),
                "Corrupt sources.json must never be overwritten or cleared");

        String unsupportedSchema = "{\"schema_version\": 99, \"stages\": []}";
        Files.writeString(sourcesFile, unsupportedSchema, StandardCharsets.UTF_8);
        assertRpcError(call(server, "source.list", new JsonObject()), RpcErrorCode.IO_ERROR);
        assertEquals(unsupportedSchema, Files.readString(sourcesFile, StandardCharsets.UTF_8),
                "Unsupported schema_version sources.json must never be overwritten");
    }

    private JsonRpcServer newServer(Path dataDir) {
        return new JsonRpcServer(
                "0.1.0-TEST",
                dataDir,
                DataDirectoryResolver.MODE_EXPLICIT,
                dataDir.resolve("cache").resolve("hmcl")
        );
    }

    private void publishSignedRelease(
            String path,
            String packId,
            String version,
            String keyId,
            KeyPair keyPair,
            String mcVersion,
            String loaderType,
            String loaderVersion
    ) {
        EnvironmentSpec envSpec = EnvironmentSpec.standardized(
                mcVersion,
                LoaderSpec.of(loaderType, loaderVersion),
                OptionalInt.of(21),
                Optional.empty()
        );
        String packUrl = baseUrl + "/pack/pack.toml";
        JsonValue.JsonObject releaseObj = ReleaseManifestWriter.buildReleaseJsonObject(
                version,
                "stable",
                "2026-12-26T09:00:00Z",
                keyId,
                packUrl,
                DUMMY_SHA256,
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
        byte[] rawJson = JsonWriter.writePrettyBytes(releaseObj);
        String sigBase64 = Ed25519Signer.signBase64(rawJson, keyPair.getPrivate());
        routes.put(path, rawJson);
        routes.put(path + ".sig", (sigBase64 + "\n").getBytes(StandardCharsets.UTF_8));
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
