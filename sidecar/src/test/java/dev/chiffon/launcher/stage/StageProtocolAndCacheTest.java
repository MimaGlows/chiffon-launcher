package dev.chiffon.launcher.stage;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.chiffon.launcher.sidecar.JsonRpcServer;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.storage.DataDirectoryResolver;
import dev.chiffonupdater.core.crypto.Ed25519Keys;
import dev.chiffonupdater.core.crypto.Ed25519Signer;
import dev.chiffonupdater.core.crypto.HashUtil;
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
import java.io.Writer;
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

class StageProtocolAndCacheTest {
    private static final String DUMMY_SHA256 = "a".repeat(64);

    private HttpServer httpServer;
    private String baseUrl;
    private final Map<String, RouteEntry> routes = new ConcurrentHashMap<>();
    private final Map<String, Consumer<HttpExchange>> customHandlers = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> hitCounts = new ConcurrentHashMap<>();

    private record RouteEntry(byte[] body, String etag, String contentType) {
    }

    @BeforeEach
    void startServer() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            hitCounts.computeIfAbsent(path, k -> new AtomicInteger(0)).incrementAndGet();

            Consumer<HttpExchange> custom = customHandlers.get(path);
            if (custom != null) {
                custom.accept(exchange);
                return;
            }

            RouteEntry entry = routes.get(path);
            if (entry == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }

            String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
            if (entry.etag() != null && entry.etag().equals(ifNoneMatch)) {
                exchange.getResponseHeaders().set("ETag", entry.etag());
                exchange.sendResponseHeaders(304, -1);
                exchange.close();
                return;
            }

            if (entry.etag() != null) {
                exchange.getResponseHeaders().set("ETag", entry.etag());
            }
            if (entry.contentType() != null) {
                exchange.getResponseHeaders().set("Content-Type", entry.contentType());
            }
            exchange.sendResponseHeaders(200, entry.body().length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(entry.body());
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
        hitCounts.clear();
    }

    @Test
    void siblingDiscoveryExplicitStageUrlAndValidationRules(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        JsonRpcServer server = newServer(dataDir);
        try {
            // 1. Default sibling discovery (release_url = /pack/release.json -> probes /pack/stage.json)
            publishSignedRelease("/pack/release.json", "example-smp", "1.0.0", "key-a-1", keyPair, null);
            trustSource(server, "/pack/release.json", null, keyPair, "example-smp");

            byte[] logoPng = StageAssetValidatorTest.buildPng(256, 256);
            byte[] bgWebp = StageAssetValidatorTest.buildWebpVp8l(1920, 1080);
            String logoSha = HashUtil.sha256Hex(logoPng);
            String bgSha = HashUtil.sha256Hex(bgWebp);
            routes.put("/assets/logo.png", new RouteEntry(logoPng, "\"logo-1\"", "text/plain")); // intentionally wrong Content-Type
            routes.put("/assets/bg1.bin", new RouteEntry(bgWebp, "\"bg-1\"", "application/octet-stream")); // intentionally wrong ext

            JsonObject stageSpecFormat = new JsonObject();
            stageSpecFormat.addProperty("schema_version", 1);
            stageSpecFormat.addProperty("pack_id", "example-smp");
            stageSpecFormat.addProperty("revision", 1);
            stageSpecFormat.addProperty("display_name", "Example Stage");
            JsonObject pres = new JsonObject();
            pres.addProperty("theme_color", "#4f8ef7"); // lowercase -> normalized uppercase
            pres.add("logo", assetRef(baseUrl + "/assets/logo.png", logoSha));
            JsonObject bgObj = new JsonObject();
            bgObj.addProperty("mode", "slideshow");
            bgObj.addProperty("interval_seconds", 10);
            JsonArray bgImages = new JsonArray();
            bgImages.add(assetRef(baseUrl + "/assets/bg1.bin", bgSha));
            bgObj.add("images", bgImages);
            pres.add("background", bgObj);
            JsonArray anns = new JsonArray();
            JsonObject ann = new JsonObject();
            ann.addProperty("id", "ann-1");
            ann.addProperty("title", "Welcome");
            ann.addProperty("body_markdown", "Hello **players**!");
            ann.addProperty("date", "2026-12-27");
            anns.add(ann);
            pres.add("announcements", anns);
            JsonArray links = new JsonArray();
            JsonObject link = new JsonObject();
            link.addProperty("label", "Wiki");
            link.addProperty("url", "https://wiki.example.com");
            link.addProperty("icon", "wiki");
            links.add(link);
            pres.add("social_links", links);
            stageSpecFormat.add("presentation", pres);

            publishSignedStage("/pack/stage.json", stageSpecFormat, keyPair, "\"rev-1\"");

            JsonObject resp = refreshStage(server, "example-smp", "conditional");
            assertFalse(resp.has("error"), "Unexpected error: " + resp);
            JsonObject res = resp.getAsJsonObject("result");
            assertEquals("UPDATED", res.get("status").getAsString());
            assertFalse(res.get("stale").getAsBoolean());
            assertEquals(baseUrl + "/pack/stage.json", res.get("stage_url").getAsString());
            assertEquals(1L, res.get("revision").getAsLong());
            assertEquals("STAGE", res.get("announcements_source").getAsString());

            JsonObject outPres = res.getAsJsonObject("presentation");
            assertEquals("#4F8EF7", outPres.get("theme_color").getAsString());
            assertEquals(10_000, outPres.get("background_interval_ms").getAsInt());

            JsonObject outLogo = outPres.getAsJsonObject("logo");
            assertEquals("png", outLogo.get("format").getAsString());
            assertEquals(256, outLogo.get("width").getAsInt());
            assertEquals(256, outLogo.get("height").getAsInt());
            String logoLocalPath = outLogo.get("local_path").getAsString();
            assertFalse(logoLocalPath.startsWith("file://"), "local_path must not be a file:// URL");
            assertTrue(logoLocalPath.endsWith(logoSha + ".png"));
            assertTrue(Files.isRegularFile(Path.of(logoLocalPath)));

            JsonObject outBg = outPres.getAsJsonArray("backgrounds").get(0).getAsJsonObject();
            assertEquals("webp", outBg.get("format").getAsString());
            assertEquals(1920, outBg.get("width").getAsInt());
            assertTrue(outBg.get("local_path").getAsString().endsWith(bgSha + ".webp"));

            // Verify StageSummary in system.getState and source.list
            JsonObject stateStage = call(server, "system.getState", new JsonObject())
                    .getAsJsonObject("result").getAsJsonArray("stages").get(0).getAsJsonObject();
            assertEquals(1L, stateStage.get("stage_revision").getAsLong());
            assertEquals("#4F8EF7", stateStage.get("stage_theme_color").getAsString());

            JsonObject listStage = call(server, "source.list", new JsonObject())
                    .getAsJsonObject("result").getAsJsonArray("stages").get(0).getAsJsonObject();
            assertEquals(1L, listStage.get("stage_revision").getAsLong());
            assertEquals("#4F8EF7", listStage.get("stage_theme_color").getAsString());

            // 2. Explicit stage_url + negative validation checks
            publishSignedRelease("/explicit/release.json", "explicit-pack", "1.0.0", "key-a-1", keyPair, null);
            trustSource(server, "/explicit/release.json", baseUrl + "/custom/my-stage.json", keyPair, "explicit-pack");

            // 2a. stage.json 200 but .sig 404 -> SIGNATURE_INVALID
            JsonObject validFlat = flatStage("explicit-pack", 1, "#112233");
            byte[] raw = validFlat.toString().getBytes(StandardCharsets.UTF_8);
            routes.put("/custom/my-stage.json", new RouteEntry(raw, "\"e1\"", "application/json"));
            routes.remove("/custom/my-stage.json.sig");
            assertRpcError(refreshStage(server, "explicit-pack", "force"), RpcErrorCode.SIGNATURE_INVALID);

            // 2b. Tampered signature -> SIGNATURE_INVALID
            publishSignedStage("/custom/my-stage.json", validFlat, keyPair, "\"e2\"");
            RouteEntry orig = routes.get("/custom/my-stage.json");
            byte[] tampered = orig.body().clone();
            tampered[tampered.length - 1] = ' ';
            routes.put("/custom/my-stage.json", new RouteEntry(tampered, "\"e2\"", "application/json"));
            assertRpcError(refreshStage(server, "explicit-pack", "force"), RpcErrorCode.SIGNATURE_INVALID);

            // 2c. pack_id mismatch -> PACK_ID_MISMATCH
            publishSignedStage("/custom/my-stage.json", flatStage("wrong-pack", 1, "#112233"), keyPair, "\"e3\"");
            assertRpcError(refreshStage(server, "explicit-pack", "force"), RpcErrorCode.PACK_ID_MISMATCH);

            // 2d. Invalid theme_color -> STAGE_MANIFEST_INVALID
            publishSignedStage("/custom/my-stage.json", flatStage("explicit-pack", 1, "red"), keyPair, "\"e4\"");
            assertRpcError(refreshStage(server, "explicit-pack", "force"), RpcErrorCode.STAGE_MANIFEST_INVALID);

            // 2e. Non-https:// links (http:// and javascript:) -> STAGE_MANIFEST_INVALID
            JsonObject httpLinkStage = flatStage("explicit-pack", 1, "#112233");
            JsonArray httpLinks = new JsonArray();
            JsonObject lHttp = new JsonObject();
            lHttp.addProperty("label", "Insecure");
            lHttp.addProperty("url", "http://example.com");
            lHttp.addProperty("icon", "website");
            httpLinks.add(lHttp);
            httpLinkStage.add("links", httpLinks);
            publishSignedStage("/custom/my-stage.json", httpLinkStage, keyPair, "\"e5\"");
            assertRpcError(refreshStage(server, "explicit-pack", "force"), RpcErrorCode.STAGE_MANIFEST_INVALID);

            JsonObject jsLinkStage = flatStage("explicit-pack", 1, "#112233");
            JsonArray jsLinks = new JsonArray();
            JsonObject lJs = new JsonObject();
            lJs.addProperty("label", "XSS");
            lJs.addProperty("url", "javascript:alert(1)");
            lJs.addProperty("icon", "other");
            jsLinks.add(lJs);
            jsLinkStage.add("links", jsLinks);
            publishSignedStage("/custom/my-stage.json", jsLinkStage, keyPair, "\"e6\"");
            assertRpcError(refreshStage(server, "explicit-pack", "force"), RpcErrorCode.STAGE_MANIFEST_INVALID);

            // 2f. More than 6 backgrounds -> STAGE_MANIFEST_INVALID
            JsonObject tooManyBgs = flatStage("explicit-pack", 1, "#112233");
            JsonArray sevenBgs = new JsonArray();
            for (int i = 0; i < 7; i++) {
                sevenBgs.add(assetRef(baseUrl + "/assets/logo.png", logoSha));
            }
            tooManyBgs.add("backgrounds", sevenBgs);
            publishSignedStage("/custom/my-stage.json", tooManyBgs, keyPair, "\"e7\"");
            assertRpcError(refreshStage(server, "explicit-pack", "force"), RpcErrorCode.STAGE_MANIFEST_INVALID);
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void antiReplayDowngradeSameRevTamperSameRevIdempotentAndKeyRotationReset(@TempDir Path tempDir) {
        Path dataDir = tempDir.resolve("data");
        KeyPair key1 = Ed25519Keys.generateKeyPair();
        KeyPair key2 = Ed25519Keys.generateKeyPair();
        JsonRpcServer server = newServer(dataDir);
        try {
            publishSignedRelease("/pack/release.json", "replay-smp", "1.0.0", "key-a-1", key1, null);
            trustSource(server, "/pack/release.json", null, key1, "replay-smp");

            // Initial rev 3 succeeds
            JsonObject rev3 = flatStage("replay-smp", 3, "#AA11BB");
            publishSignedStage("/pack/stage.json", rev3, key1, "\"r3\"");
            JsonObject r3Resp = refreshStage(server, "replay-smp", "conditional");
            assertEquals("UPDATED", r3Resp.getAsJsonObject("result").get("status").getAsString());

            // Same revision, identical content (force bypasses ETag -> 200 OK) -> NOT_MODIFIED
            JsonObject sameResp = refreshStage(server, "replay-smp", "force");
            assertFalse(sameResp.has("error"), "Unexpected error: " + sameResp);
            assertEquals("NOT_MODIFIED", sameResp.getAsJsonObject("result").get("status").getAsString());

            // Revision downgrade (rev 2 < 3) -> STAGE_REPLAY_DETECTED
            publishSignedStage("/pack/stage.json", flatStage("replay-smp", 2, "#AA11BB"), key1, "\"r2\"");
            assertRpcError(refreshStage(server, "replay-smp", "force"), RpcErrorCode.STAGE_REPLAY_DETECTED);

            // Same revision (rev 3) with tampered/different content -> STAGE_REPLAY_DETECTED
            publishSignedStage("/pack/stage.json", flatStage("replay-smp", 3, "#FFFFFF"), key1, "\"r3-tampered\"");
            assertRpcError(refreshStage(server, "replay-smp", "force"), RpcErrorCode.STAGE_REPLAY_DETECTED);

            // Existing valid rev 3 cache must remain completely intact after rejected attacks!
            JsonObject cacheHit = refreshStage(server, "replay-smp", "cache_only");
            assertFalse(cacheHit.has("error"));
            assertEquals(3L, cacheHit.getAsJsonObject("result").get("revision").getAsLong());
            assertEquals("#AA11BB", cacheHit.getAsJsonObject("result").getAsJsonObject("presentation").get("theme_color").getAsString());

            // Key rotation via source.trust -> resets old cache, ETag, and last_revision watermark
            publishSignedRelease("/pack/release.json", "replay-smp", "2.0.0", "key-a-2", key2, null);
            JsonObject rotateParams = new JsonObject();
            rotateParams.addProperty("release_url", baseUrl + "/pack/release.json");
            rotateParams.addProperty("public_key", Ed25519Keys.encodePublicKeyBase64(key2.getPublic()));
            rotateParams.addProperty("expected_public_key_fingerprint", Ed25519Keys.fingerprint(key2.getPublic()));
            rotateParams.addProperty("allow_key_rotation", true);
            JsonObject rotateResp = call(server, "source.trust", rotateParams);
            assertFalse(rotateResp.has("error"), "Key rotation trust failed: " + rotateResp);
            assertEquals("KEY_ROTATED", rotateResp.getAsJsonObject("result").get("trust_status").getAsString());

            // StageSummary must be reset after key rotation
            JsonObject rotatedStageSummary = call(server, "source.list", new JsonObject())
                    .getAsJsonObject("result").getAsJsonArray("stages").get(0).getAsJsonObject();
            assertTrue(rotatedStageSummary.get("stage_revision").isJsonNull());
            assertTrue(rotatedStageSummary.get("stage_theme_color").isJsonNull());

            // New key starting at revision 1 must now succeed!
            publishSignedStage("/pack/stage.json", flatStage("replay-smp", 1, "#00CC88"), key2, "\"k2-r1\"");
            JsonObject postRotateResp = refreshStage(server, "replay-smp", "conditional");
            assertFalse(postRotateResp.has("error"), "Unexpected error after key rotation: " + postRotateResp);
            assertEquals("UPDATED", postRotateResp.getAsJsonObject("result").get("status").getAsString());
            assertEquals(1L, postRotateResp.getAsJsonObject("result").get("revision").getAsLong());
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void etag304ReverifiesCacheDetectsLocalTamperBackfillsMissingAssetDedupsByShaAndSweepsOrphans(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        JsonRpcServer server = newServer(dataDir);
        try {
            publishSignedRelease("/pack/release.json", "cache-smp", "1.0.0", "key-a-1", keyPair, null);
            trustSource(server, "/pack/release.json", null, keyPair, "cache-smp");

            byte[] logo1 = StageAssetValidatorTest.buildPng(128, 128);
            byte[] bg1 = StageAssetValidatorTest.buildJpeg(800, 600, 0xC0);
            byte[] bg2 = StageAssetValidatorTest.buildWebpVp8(1024, 768);
            String logo1Sha = HashUtil.sha256Hex(logo1);
            String bg1Sha = HashUtil.sha256Hex(bg1);
            String bg2Sha = HashUtil.sha256Hex(bg2);
            routes.put("/img/logo1.png", new RouteEntry(logo1, "\"l1\"", "image/png"));
            routes.put("/img/bg1.jpg", new RouteEntry(bg1, "\"b1\"", "image/jpeg"));
            routes.put("/img/bg2.webp", new RouteEntry(bg2, "\"b2\"", "image/webp"));

            JsonObject rev1 = flatStage("cache-smp", 1, "#224466");
            rev1.add("logo", assetRef(baseUrl + "/img/logo1.png", logo1Sha));
            JsonArray bgs1 = new JsonArray();
            bgs1.add(assetRef(baseUrl + "/img/bg1.jpg", bg1Sha));
            rev1.add("backgrounds", bgs1);
            publishSignedStage("/pack/stage.json", rev1, keyPair, "\"rev-1\"");

            // Initial fetch
            JsonObject r1 = refreshStage(server, "cache-smp", "conditional");
            assertEquals("UPDATED", r1.getAsJsonObject("result").get("status").getAsString());
            assertEquals(1, hitCounts.get("/img/logo1.png").get());
            assertEquals(1, hitCounts.get("/img/bg1.jpg").get());

            // 1. Conditional 304 hit: zero asset re-downloads
            JsonObject r304 = refreshStage(server, "cache-smp", "conditional");
            assertFalse(r304.has("error"));
            assertEquals("NOT_MODIFIED", r304.getAsJsonObject("result").get("status").getAsString());
            assertEquals(1, hitCounts.get("/img/logo1.png").get());
            assertEquals(1, hitCounts.get("/img/bg1.jpg").get());

            // 2. cache_only: strictly ZERO HTTP hits
            int stageHitsBeforeCacheOnly = hitCounts.get("/pack/stage.json").get();
            JsonObject rCacheOnly = refreshStage(server, "cache-smp", "cache_only");
            assertFalse(rCacheOnly.has("error"));
            assertEquals("NOT_MODIFIED", rCacheOnly.getAsJsonObject("result").get("status").getAsString());
            assertEquals(stageHitsBeforeCacheOnly, hitCounts.get("/pack/stage.json").get(), "cache_only must make zero HTTP requests");

            // 3. Delete local bg1 asset -> 304 must auto-backfill it
            Path stageCacheDir = dataDir.resolve("cache").resolve("stages").resolve("cache-smp");
            Path bg1Path = stageCacheDir.resolve("assets").resolve(bg1Sha + ".jpg");
            Files.delete(bg1Path);
            assertFalse(Files.exists(bg1Path));
            JsonObject rBackfill = refreshStage(server, "cache-smp", "conditional");
            assertFalse(rBackfill.has("error"), "Auto-backfill on 304 failed: " + rBackfill);
            assertEquals("NOT_MODIFIED", rBackfill.getAsJsonObject("result").get("status").getAsString());
            assertTrue(Files.isRegularFile(bg1Path), "Missing asset must be auto-backfilled on 304");
            assertEquals(2, hitCounts.get("/img/bg1.jpg").get());

            // 4. Tamper local cached asset -> 304 and cache_only must intercept with STAGE_ASSET_HASH_MISMATCH
            byte[] originalBg1 = Files.readAllBytes(bg1Path);
            byte[] tamperedBg1 = originalBg1.clone();
            tamperedBg1[tamperedBg1.length - 1] ^= 0x55;
            Files.write(bg1Path, tamperedBg1);
            assertRpcError(refreshStage(server, "cache-smp", "conditional"), RpcErrorCode.STAGE_ASSET_HASH_MISMATCH);
            assertRpcError(refreshStage(server, "cache-smp", "cache_only"), RpcErrorCode.STAGE_ASSET_HASH_MISMATCH);
            Files.write(bg1Path, originalBg1); // restore

            // 5. Tamper local stage.json -> 304 must intercept with SIGNATURE_INVALID
            Path cachedStageJson = stageCacheDir.resolve("stage.json");
            byte[] originalStageBytes = Files.readAllBytes(cachedStageJson);
            byte[] tamperedStageBytes = originalStageBytes.clone();
            tamperedStageBytes[tamperedStageBytes.length - 1] = ' ';
            Files.write(cachedStageJson, tamperedStageBytes);
            assertRpcError(refreshStage(server, "cache-smp", "conditional"), RpcErrorCode.SIGNATURE_INVALID);
            assertRpcError(refreshStage(server, "cache-smp", "cache_only"), RpcErrorCode.SIGNATURE_INVALID);
            Files.write(cachedStageJson, originalStageBytes); // restore

            // 6. Security failure on rev 2 (SVG asset) MUST NOT overwrite existing valid rev 1 cache
            routes.put("/img/evil.svg", new RouteEntry("<svg></svg>".getBytes(StandardCharsets.UTF_8), "\"svg\"", "image/png"));
            JsonObject badRev2 = flatStage("cache-smp", 2, "#990000");
            badRev2.add("logo", assetRef(baseUrl + "/img/evil.svg", null));
            publishSignedStage("/pack/stage.json", badRev2, keyPair, "\"rev-2-bad\"");
            assertRpcError(refreshStage(server, "cache-smp", "force"), RpcErrorCode.STAGE_ASSET_INVALID);

            JsonObject stillRev1 = refreshStage(server, "cache-smp", "cache_only");
            assertFalse(stillRev1.has("error"));
            assertEquals(1L, stillRev1.getAsJsonObject("result").get("revision").getAsLong());
            assertEquals("#224466", stillRev1.getAsJsonObject("result").getAsJsonObject("presentation").get("theme_color").getAsString());

            // 7. Valid rev 2 reuses logo1 by sha256 (ZERO network download!) and replaces bg1 with bg2 -> orphan bg1 + leftover .tmp swept
            Path staleTmp = stageCacheDir.resolve("assets").resolve("leftover.tmp");
            Files.writeString(staleTmp, "junk");
            int logoHitsBeforeRev2 = hitCounts.get("/img/logo1.png").get();

            JsonObject rev2 = flatStage("cache-smp", 2, "#335577");
            rev2.add("logo", assetRef(baseUrl + "/img/logo1.png", logo1Sha));
            JsonArray bgs2 = new JsonArray();
            bgs2.add(assetRef(baseUrl + "/img/bg2.webp", bg2Sha));
            rev2.add("backgrounds", bgs2);
            publishSignedStage("/pack/stage.json", rev2, keyPair, "\"rev-2\"");

            JsonObject r2 = refreshStage(server, "cache-smp", "conditional");
            assertFalse(r2.has("error"), "Rev 2 update failed: " + r2);
            assertEquals("UPDATED", r2.getAsJsonObject("result").get("status").getAsString());
            assertEquals(logoHitsBeforeRev2, hitCounts.get("/img/logo1.png").get(),
                    "Asset matching cached sha256 must be reused with zero network requests");
            assertTrue(Files.isRegularFile(stageCacheDir.resolve("assets").resolve(logo1Sha + ".png")));
            assertTrue(Files.isRegularFile(stageCacheDir.resolve("assets").resolve(bg2Sha + ".webp")));
            assertFalse(Files.exists(bg1Path), "Unreferenced orphan asset bg1 must be swept after commit");
            assertFalse(Files.exists(staleTmp), "Leftover .tmp file must be swept after commit");

            // 8. Offline STALE_OFFLINE fallback when server goes down
            httpServer.stop(0);
            httpServer = null;
            JsonObject offlineResp = refreshStage(server, "cache-smp", "conditional");
            assertFalse(offlineResp.has("error"), "Offline with valid cache must return STALE_OFFLINE success, got: " + offlineResp);
            JsonObject offlineRes = offlineResp.getAsJsonObject("result");
            assertEquals("STALE_OFFLINE", offlineRes.get("status").getAsString());
            assertTrue(offlineRes.get("stale").getAsBoolean());
            assertEquals("NETWORK_ERROR", offlineRes.getAsJsonObject("refresh_error").get("code").getAsString());
            assertEquals(2L, offlineRes.get("revision").getAsLong());
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void http404SilentFallbackPreservesReplayWatermarkAndEmptyAnnouncementFallback(@TempDir Path tempDir) {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        JsonRpcServer server = newServer(dataDir);
        try {
            // 1. source.inspect with changelog writes ZERO files (no fallback-changelog.json)
            publishSignedRelease("/pack/release.json", "ann-smp", "1.0.0", "key-a-1", keyPair, "Changelog v1.0.0 body");
            JsonObject inspectParams = new JsonObject();
            inspectParams.addProperty("release_url", baseUrl + "/pack/release.json");
            inspectParams.addProperty("public_key", Ed25519Keys.encodePublicKeyBase64(keyPair.getPublic()));
            assertFalse(call(server, "source.inspect", inspectParams).has("error"));
            assertFalse(Files.exists(dataDir), "source.inspect must remain strictly zero-write");

            // 2. source.trust writes fallback-changelog.json; stage.json 404 -> NOT_FOUND + RELEASE_CHANGELOG
            trustSource(server, "/pack/release.json", null, keyPair, "ann-smp");
            JsonObject notFoundResp = refreshStage(server, "ann-smp", "conditional");
            assertFalse(notFoundResp.has("error"), "404 must silently degrade, got: " + notFoundResp);
            JsonObject nfRes = notFoundResp.getAsJsonObject("result");
            assertEquals("NOT_FOUND", nfRes.get("status").getAsString());
            assertEquals("RELEASE_CHANGELOG", nfRes.get("announcements_source").getAsString());
            JsonArray fallbackAnns = nfRes.getAsJsonObject("presentation").getAsJsonArray("announcements");
            assertEquals(1, fallbackAnns.size());
            assertEquals("Changelog v1.0.0 body", fallbackAnns.get(0).getAsJsonObject().get("body_markdown").getAsString());

            // 3. Publish rev 5 with empty announcements -> announcements_source still RELEASE_CHANGELOG
            publishSignedStage("/pack/stage.json", flatStage("ann-smp", 5, "#112233"), keyPair, "\"r5\"");
            JsonObject r5 = refreshStage(server, "ann-smp", "conditional").getAsJsonObject("result");
            assertEquals("UPDATED", r5.get("status").getAsString());
            assertEquals("RELEASE_CHANGELOG", r5.get("announcements_source").getAsString());

            // 4. Remove stage.json (404) -> NOT_FOUND, then try rev 4 -> MUST still trigger STAGE_REPLAY_DETECTED!
            routes.remove("/pack/stage.json");
            routes.remove("/pack/stage.json.sig");
            JsonObject after404 = refreshStage(server, "ann-smp", "conditional").getAsJsonObject("result");
            assertEquals("NOT_FOUND", after404.get("status").getAsString());

            publishSignedStage("/pack/stage.json", flatStage("ann-smp", 4, "#112233"), keyPair, "\"r4\"");
            assertRpcError(refreshStage(server, "ann-smp", "conditional"), RpcErrorCode.STAGE_REPLAY_DETECTED);

            // 5. Stage without changelog and without stage announcements -> announcements_source = NONE
            publishSignedRelease("/noann/release.json", "none-smp", "1.0.0", "key-a-1", keyPair, null);
            trustSource(server, "/noann/release.json", null, keyPair, "none-smp");
            JsonObject noneRes = refreshStage(server, "none-smp", "conditional").getAsJsonObject("result");
            assertEquals("NOT_FOUND", noneRes.get("status").getAsString());
            assertEquals("NONE", noneRes.get("announcements_source").getAsString());
            assertEquals(0, noneRes.getAsJsonObject("presentation").getAsJsonArray("announcements").size());

            // 6. Offline without any cached stage -> NETWORK_ERROR
            httpServer.stop(0);
            httpServer = null;
            assertRpcError(refreshStage(server, "none-smp", "conditional"), RpcErrorCode.NETWORK_ERROR);
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void slowStageRefreshDoesNotBlockSystemPingAndConcurrentRemoveDoesNotRecreateCache(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();

        BlockingQueue<JsonObject> responses = new LinkedBlockingQueue<>();
        Writer queueWriter = new Writer() {
            private final StringBuilder buf = new StringBuilder();

            @Override
            public void write(char[] cbuf, int off, int len) {
                buf.append(cbuf, off, len);
                int nl;
                while ((nl = buf.indexOf("\n")) >= 0) {
                    String line = buf.substring(0, nl).trim();
                    buf.delete(0, nl + 1);
                    if (!line.isEmpty()) {
                        responses.add(JsonParser.parseString(line).getAsJsonObject());
                    }
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        JsonRpcServer server = new JsonRpcServer(
                "0.1.0-TEST",
                dataDir,
                DataDirectoryResolver.MODE_EXPLICIT,
                dataDir.resolve("cache").resolve("hmcl"),
                queueWriter
        );

        try {
            publishSignedRelease("/slow/release.json", "slow-smp", "1.0.0", "key-a-1", keyPair, null);
            trustSource(server, "/slow/release.json", null, keyPair, "slow-smp");

            byte[] bgPng = StageAssetValidatorTest.buildPng(1920, 1080);
            CountDownLatch assetRequestStarted = new CountDownLatch(1);
            CountDownLatch releaseAssetDownload = new CountDownLatch(1);

            customHandlers.put("/slow/bg.png", exchange -> {
                assetRequestStarted.countDown();
                try {
                    releaseAssetDownload.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                try {
                    exchange.sendResponseHeaders(200, bgPng.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(bgPng);
                    }
                } catch (IOException ignored) {
                }
            });

            JsonObject slowStage = flatStage("slow-smp", 1, "#556677");
            JsonArray bgs = new JsonArray();
            bgs.add(assetRef(baseUrl + "/slow/bg.png", HashUtil.sha256Hex(bgPng)));
            slowStage.add("backgrounds", bgs);
            publishSignedStage("/slow/stage.json", slowStage, keyPair, "\"slow-1\"");

            // Dispatch slow source.refreshStage via processLine (non-blocking!)
            JsonObject refreshReq = new JsonObject();
            refreshReq.addProperty("jsonrpc", "2.0");
            refreshReq.addProperty("id", "refresh-1");
            refreshReq.addProperty("method", "source.refreshStage");
            JsonObject refreshParams = new JsonObject();
            refreshParams.addProperty("stage_id", "slow-smp");
            refreshReq.add("params", refreshParams);

            long dispatchStartMs = System.currentTimeMillis();
            server.processLine(refreshReq.toString());
            assertTrue(assetRequestStarted.await(5, TimeUnit.SECONDS), "Slow asset download should have started");

            // Immediately send system.ping while asset download is blocked -> must return in milliseconds!
            JsonObject pingReq = new JsonObject();
            pingReq.addProperty("jsonrpc", "2.0");
            pingReq.addProperty("id", "ping-1");
            pingReq.addProperty("method", "system.ping");
            pingReq.add("params", new JsonObject());

            long pingStart = System.nanoTime();
            server.processLine(pingReq.toString());
            JsonObject pingResp = responses.poll(2, TimeUnit.SECONDS);
            long pingElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pingStart);

            assertNotNull(pingResp, "system.ping must respond while source.refreshStage is downloading");
            assertEquals("ping-1", pingResp.get("id").getAsString());
            assertTrue(pingResp.getAsJsonObject("result").get("pong").getAsBoolean());
            assertTrue(pingElapsedMs < 500, "system.ping must return in milliseconds, took " + pingElapsedMs + "ms (dispatch=" + dispatchStartMs + ")");

            // While slow download is STILL in progress, call source.remove!
            JsonObject removeReq = new JsonObject();
            removeReq.addProperty("jsonrpc", "2.0");
            removeReq.addProperty("id", "remove-1");
            removeReq.addProperty("method", "source.remove");
            JsonObject removeParams = new JsonObject();
            removeParams.addProperty("stage_id", "slow-smp");
            removeReq.add("params", removeParams);
            server.processLine(removeReq.toString());

            JsonObject removeResp = responses.poll(2, TimeUnit.SECONDS);
            assertNotNull(removeResp);
            assertEquals("remove-1", removeResp.get("id").getAsString());
            assertTrue(removeResp.getAsJsonObject("result").get("removed").getAsBoolean());

            // Now unblock the slow download -> refreshStage must fail with STAGE_NOT_FOUND and MUST NOT recreate cache dir!
            releaseAssetDownload.countDown();
            JsonObject refreshResp = responses.poll(5, TimeUnit.SECONDS);
            assertNotNull(refreshResp);
            assertEquals("refresh-1", refreshResp.get("id").getAsString());
            assertRpcError(refreshResp, RpcErrorCode.STAGE_NOT_FOUND);

            Path stageCacheDir = dataDir.resolve("cache").resolve("stages").resolve("slow-smp");
            assertFalse(Files.exists(stageCacheDir), "source.refreshStage must never recreate cache dir after source.remove");
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void assetConditionalEtagWithoutSha256KeyIdSupportMetaFpMismatchAndAnnouncementLimits(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        KeyPair keyPair = Ed25519Keys.generateKeyPair();
        JsonRpcServer server = newServer(dataDir);
        try {
            publishSignedRelease("/extra/release.json", "extra-smp", "1.0.0", "key-a-1", keyPair, null);
            trustSource(server, "/extra/release.json", null, keyPair, "extra-smp");

            byte[] logo = StageAssetValidatorTest.buildPng(64, 64);
            routes.put("/extra/logo.png", new RouteEntry(logo, "\"logo-etag-1\"", "image/png"));

            // 1. Stage with explicit key_id and asset WITHOUT sha256 -> uses asset ETag on subsequent conditional refresh
            JsonObject rev1 = flatStage("extra-smp", 1, "#ABCDEF");
            rev1.addProperty("key_id", "key-a-1");
            rev1.add("logo", assetRef(baseUrl + "/extra/logo.png", null));
            publishSignedStage("/extra/stage.json", rev1, keyPair, "\"stage-etag-1\"");

            JsonObject r1 = refreshStage(server, "extra-smp", "conditional");
            assertFalse(r1.has("error"), "Expected success: " + r1);
            assertEquals("UPDATED", r1.getAsJsonObject("result").get("status").getAsString());
            assertEquals(1, hitCounts.get("/extra/logo.png").get());

            // Publish rev 2 pointing to same logo URL (still without sha256): asset receives If-None-Match -> 304!
            JsonObject rev2 = flatStage("extra-smp", 2, "#FEDCBA");
            rev2.addProperty("key_id", "key-a-1");
            rev2.add("logo", assetRef(baseUrl + "/extra/logo.png", null));
            publishSignedStage("/extra/stage.json", rev2, keyPair, "\"stage-etag-2\"");

            JsonObject r2 = refreshStage(server, "extra-smp", "conditional");
            assertFalse(r2.has("error"), "Expected success on rev 2 with asset 304: " + r2);
            assertEquals("UPDATED", r2.getAsJsonObject("result").get("status").getAsString());
            assertEquals(2L, r2.getAsJsonObject("result").get("revision").getAsLong());
            assertEquals(2, hitCounts.get("/extra/logo.png").get()); // 1st was 200, 2nd was 304

            // 2. Tamper meta.json public_key_fingerprint directly -> StageService auto-invalidates cache & watermark so rev 1 succeeds!
            Path metaPath = dataDir.resolve("cache").resolve("stages").resolve("extra-smp").resolve("meta.json");
            JsonObject metaObj = JsonParser.parseString(Files.readString(metaPath, StandardCharsets.UTF_8)).getAsJsonObject();
            metaObj.addProperty("public_key_fingerprint", "0".repeat(64));
            Files.writeString(metaPath, metaObj.toString(), StandardCharsets.UTF_8);

            publishSignedStage("/extra/stage.json", rev1, keyPair, "\"stage-etag-1\"");
            JsonObject rAfterFpMismatch = refreshStage(server, "extra-smp", "conditional");
            assertFalse(rAfterFpMismatch.has("error"), "Expected cache/watermark reset on meta fingerprint mismatch: " + rAfterFpMismatch);
            assertEquals("UPDATED", rAfterFpMismatch.getAsJsonObject("result").get("status").getAsString());
            assertEquals(1L, rAfterFpMismatch.getAsJsonObject("result").get("revision").getAsLong());

            // 3. Announcement body > 16 KB -> STAGE_MANIFEST_INVALID
            JsonObject bigAnnStage = flatStage("extra-smp", 2, "#123456");
            JsonArray anns = new JsonArray();
            JsonObject bigAnn = new JsonObject();
            bigAnn.addProperty("id", "big-1");
            bigAnn.addProperty("title", "Too Big");
            bigAnn.addProperty("body_markdown", "x".repeat(16 * 1024 + 1));
            anns.add(bigAnn);
            bigAnnStage.add("announcements", anns);
            publishSignedStage("/extra/stage.json", bigAnnStage, keyPair, "\"big-ann\"");
            assertRpcError(refreshStage(server, "extra-smp", "force"), RpcErrorCode.STAGE_MANIFEST_INVALID);

            // 4. Invalid link icon -> STAGE_MANIFEST_INVALID
            JsonObject badIconStage = flatStage("extra-smp", 2, "#123456");
            JsonArray links = new JsonArray();
            JsonObject badLink = new JsonObject();
            badLink.addProperty("label", "Bad Icon");
            badLink.addProperty("url", "https://example.com");
            badLink.addProperty("icon", "tiktok");
            links.add(badLink);
            badIconStage.add("links", links);
            publishSignedStage("/extra/stage.json", badIconStage, keyPair, "\"bad-icon\"");
            assertRpcError(refreshStage(server, "extra-smp", "force"), RpcErrorCode.STAGE_MANIFEST_INVALID);
        } finally {
            shutdownServer(server);
        }
    }

    private JsonRpcServer newServer(Path dataDir) {
        return new JsonRpcServer(
                "0.1.0-TEST",
                dataDir,
                DataDirectoryResolver.MODE_EXPLICIT,
                dataDir.resolve("cache").resolve("hmcl")
        );
    }

    private static void shutdownServer(JsonRpcServer server) {
        server.initiateShutdown();
        server.awaitShutdown(2000);
    }

    private void trustSource(
            JsonRpcServer server,
            String releasePath,
            String explicitStageUrl,
            KeyPair keyPair,
            String stageId
    ) {
        JsonObject params = new JsonObject();
        params.addProperty("release_url", baseUrl + releasePath);
        params.addProperty("public_key", Ed25519Keys.encodePublicKeyBase64(keyPair.getPublic()));
        params.addProperty("expected_public_key_fingerprint", Ed25519Keys.fingerprint(keyPair.getPublic()));
        params.addProperty("stage_id", stageId);
        if (explicitStageUrl != null) {
            params.addProperty("stage_url", explicitStageUrl);
        }
        JsonObject resp = call(server, "source.trust", params);
        assertFalse(resp.has("error"), "source.trust failed: " + resp);
    }

    private void publishSignedRelease(
            String path,
            String packId,
            String version,
            String keyId,
            KeyPair keyPair,
            String changelogBody
    ) {
        EnvironmentSpec envSpec = EnvironmentSpec.standardized(
                "1.21.1",
                LoaderSpec.neoforge("21.1.264"),
                OptionalInt.of(21),
                Optional.empty()
        );
        Map<String, String> titles = changelogBody != null ? Map.of("zh_cn", "Update " + version) : Map.of();
        Map<String, String> bodies = changelogBody != null ? Map.of("zh_cn", changelogBody) : Map.of();
        JsonValue.JsonObject releaseObj = ReleaseManifestWriter.buildReleaseJsonObject(
                version,
                "stable",
                "2026-12-27T09:00:00Z",
                keyId,
                baseUrl + "/pack/pack.toml",
                DUMMY_SHA256,
                null,
                null,
                0,
                titles,
                bodies,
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
        routes.put(path, new RouteEntry(rawJson, null, "application/json"));
        routes.put(path + ".sig", new RouteEntry((sigBase64 + "\n").getBytes(StandardCharsets.UTF_8), null, "text/plain"));
    }

    private void publishSignedStage(String path, JsonObject stageObj, KeyPair keyPair, String etag) {
        byte[] rawBytes = stageObj.toString().getBytes(StandardCharsets.UTF_8);
        String sig = Ed25519Signer.signBase64(rawBytes, keyPair.getPrivate());
        routes.put(path, new RouteEntry(rawBytes, etag, "application/json"));
        routes.put(path + ".sig", new RouteEntry((sig + "\n").getBytes(StandardCharsets.UTF_8), null, "text/plain"));
    }

    private static JsonObject flatStage(String packId, long revision, String themeColor) {
        JsonObject obj = new JsonObject();
        obj.addProperty("schema_version", 1);
        obj.addProperty("pack_id", packId);
        obj.addProperty("revision", revision);
        if (themeColor != null) {
            obj.addProperty("theme_color", themeColor);
        }
        return obj;
    }

    private static JsonObject assetRef(String url, String sha256) {
        JsonObject obj = new JsonObject();
        obj.addProperty("url", url);
        if (sha256 != null) {
            obj.addProperty("sha256", sha256);
        }
        return obj;
    }

    private static JsonObject refreshStage(JsonRpcServer server, String stageId, String policy) {
        JsonObject params = new JsonObject();
        params.addProperty("stage_id", stageId);
        if (policy != null) {
            params.addProperty("policy", policy);
        }
        return call(server, "source.refreshStage", params);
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
