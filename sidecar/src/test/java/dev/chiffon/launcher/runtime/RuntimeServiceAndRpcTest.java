package dev.chiffon.launcher.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import dev.chiffon.launcher.config.LauncherConfigStore;
import dev.chiffon.launcher.sidecar.JsonRpcServer;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffon.launcher.storage.DataDirectoryResolver;
import dev.chiffonupdater.core.crypto.HashUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuntimeServiceAndRpcTest {
    private HttpServer httpServer;
    private String baseUrl;
    private final Map<String, byte[]> routes = new ConcurrentHashMap<>();
    private final Map<String, Integer> statusOverrides = new ConcurrentHashMap<>();
    private final AtomicInteger archiveRequests = new AtomicInteger(0);

    @BeforeEach
    void startServer() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/downloads/")) {
                archiveRequests.incrementAndGet();
            }
            Integer statusOverride = statusOverrides.get(path);
            if (statusOverride != null) {
                exchange.sendResponseHeaders(statusOverride, -1);
                exchange.close();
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
        statusOverrides.clear();
        archiveRequests.set(0);
    }

    @Test
    void configStoreTreatsMissingAsEmptyAndRejectsCorruptWithoutOverwriting(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        LauncherConfigStore store = new LauncherConfigStore(dataDir);
        assertTrue(store.load().javaOverrides().isEmpty());
        assertFalse(Files.exists(store.configFile()), "Missing config.json must not be created on read");

        Files.createDirectories(dataDir);
        String corrupt = "{ not-valid-json";
        Files.writeString(store.configFile(), corrupt, StandardCharsets.UTF_8);

        RpcException ex = assertThrows(RpcException.class, store::load);
        assertEquals(RpcErrorCode.IO_ERROR, ex.errorCode());
        assertEquals(corrupt, Files.readString(store.configFile(), StandardCharsets.UTF_8),
                "Corrupt config.json must never be silently overwritten");
    }

    @Test
    void setCustomJavaValidatesPersistsRecoversAcrossRestartAndClearsWithNull(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        RuntimePlatform platform = RuntimePlatform.detectCurrent();
        Path fakeJava25 = createFakeJavaHome(tempDir.resolve("custom-jdk-25"), platform, 25, "25.0.1");
        JavaRuntimeInspector inspector = createFakeEchoInspector(platform);

        JsonRpcServer server1 = newServer(dataDir, platform, inspector, (major, p) -> List.of(),
                RuntimeService.DEFAULT_MAX_ARCHIVE_BYTES, null, null);
        try {
            // Invalid path rejected without creating config.json
            JsonObject badParams = new JsonObject();
            badParams.addProperty("major", 25);
            badParams.addProperty("path", tempDir.resolve("missing-jdk").toString());
            assertRpcError(call(server1, "runtime.setCustomJava", badParams), RpcErrorCode.RUNTIME_NOT_FOUND);
            assertFalse(Files.exists(dataDir.resolve("config.json")));

            // Wrong major (pointing Java 25 home for major 21) rejected
            JsonObject wrongMajor = new JsonObject();
            wrongMajor.addProperty("major", 21);
            wrongMajor.addProperty("path", fakeJava25.toString());
            assertRpcError(call(server1, "runtime.setCustomJava", wrongMajor), RpcErrorCode.RUNTIME_INVALID);

            // Valid setCustomJava persists to config.json
            JsonObject setParams = new JsonObject();
            setParams.addProperty("major", 25);
            setParams.addProperty("path", fakeJava25.toString());
            JsonObject setResp = call(server1, "runtime.setCustomJava", setParams);
            assertFalse(setResp.has("error"), "Expected setCustomJava success: " + setResp);
            JsonObject setRes = setResp.getAsJsonObject("result");
            assertFalse(setRes.get("cleared").getAsBoolean());
            assertEquals(fakeJava25.toAbsolutePath().normalize().toString(), setRes.get("path").getAsString());
            assertEquals("CUSTOM", setRes.getAsJsonObject("runtime").get("source").getAsString());
            assertTrue(Files.isRegularFile(dataDir.resolve("config.json")));
        } finally {
            shutdownServer(server1);
        }

        // Restart recovery: brand new JsonRpcServer loads config.json override and returns CUSTOM
        JsonRpcServer server2 = newServer(dataDir, platform, inspector, (major, p) -> List.of(),
                RuntimeService.DEFAULT_MAX_ARCHIVE_BYTES, null, null);
        try {
            JsonObject detectParams = new JsonObject();
            detectParams.addProperty("mc_version", "26.1.2");
            JsonObject detectResp = call(server2, "runtime.detectJava", detectParams);
            assertFalse(detectResp.has("error"), "detectJava failed: " + detectResp);
            JsonObject detectRes = detectResp.getAsJsonObject("result");
            assertTrue(detectRes.get("found").getAsBoolean());
            assertEquals(25, detectRes.get("target_major").getAsInt());
            assertEquals("CUSTOM", detectRes.getAsJsonObject("selected").get("source").getAsString());
            assertEquals(fakeJava25.toAbsolutePath().normalize().toString(),
                    detectRes.getAsJsonObject("selected").get("home_dir").getAsString());

            // Clear override with path: null
            JsonObject clearParams = new JsonObject();
            clearParams.addProperty("major", 25);
            clearParams.add("path", JsonNull.INSTANCE);
            JsonObject clearResp = call(server2, "runtime.setCustomJava", clearParams);
            assertFalse(clearResp.has("error"), "clear failed: " + clearResp);
            assertTrue(clearResp.getAsJsonObject("result").get("cleared").getAsBoolean());

            JsonObject detectAfterClear = call(server2, "runtime.detectJava", detectParams).getAsJsonObject("result");
            assertFalse(detectAfterClear.get("found").getAsBoolean());
            assertTrue(detectAfterClear.get("selected").isJsonNull());
        } finally {
            shutdownServer(server2);
        }
    }

    @Test
    void ensureJavaDownloadsVerifiesExtractsWritesMarkerAndReusesOnRepeatCall(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        RuntimePlatform platform = new RuntimePlatform("Windows 11", "amd64");
        byte[] zipBytes = buildFakeJdkZip("jdk-25.0.1+8-jre/", platform, 25, "25.0.1");
        String sha256 = HashUtil.sha256Hex(zipBytes);
        routes.put("/downloads/temurin-25.zip", zipBytes);

        RuntimeCatalogProvider catalog = (major, p) -> List.of(
                new RuntimeCatalogProvider.RuntimeDownloadCandidate(
                        "adoptium",
                        major,
                        "25.0.1+8",
                        p.os(),
                        p.arch(),
                        "zip",
                        URI.create(baseUrl + "/downloads/temurin-25.zip"),
                        sha256,
                        (long) zipBytes.length
                )
        );

        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();
        JsonRpcServer server = newServer(dataDir, platform, createFakeEchoInspector(platform), catalog,
                RuntimeService.DEFAULT_MAX_ARCHIVE_BYTES, null,
                line -> events.add(JsonParser.parseString(line).getAsJsonObject()));
        try {
            JsonObject ensureParams = new JsonObject();
            ensureParams.addProperty("mc_version", "26.1.2");
            JsonObject startResp = call(server, "runtime.ensureJava", ensureParams);
            assertFalse(startResp.has("error"), "ensureJava failed: " + startResp);
            JsonObject startRes = startResp.getAsJsonObject("result");
            assertFalse(startRes.get("already_ready").getAsBoolean());
            String taskId = startRes.get("task_id").getAsString();
            assertEquals("runtime", startRes.get("type").getAsString());
            assertEquals("runtime:java:25:windows:x64", startRes.get("shared_key").getAsString());

            JsonObject finished = waitForTaskFinished(events, taskId, 10_000);
            assertEquals("COMPLETED", finished.get("status").getAsString());
            assertEquals("runtime", finished.get("type").getAsString());
            assertEquals("MANAGED", finished.getAsJsonObject("result").get("source").getAsString());
            assertEquals(25, finished.getAsJsonObject("result").get("major").getAsInt());

            Path managedDir = platform.managedRuntimeDir(dataDir, 25);
            Path markerFile = managedDir.resolve(RuntimeService.MARKER_FILE_NAME);
            assertTrue(Files.isRegularFile(markerFile), ".chiffon-runtime.json must be atomically written");
            assertNoTempFiles(RuntimePlatform.runtimesRootDir(dataDir));
            assertEquals(1, archiveRequests.get());

            // Repeat call must return already_ready: true synchronously with zero downloads
            JsonObject repeatResp = call(server, "runtime.ensureJava", ensureParams);
            assertFalse(repeatResp.has("error"));
            JsonObject repeatRes = repeatResp.getAsJsonObject("result");
            assertTrue(repeatRes.get("already_ready").getAsBoolean());
            assertTrue(repeatRes.get("task_id").isJsonNull());
            assertEquals("MANAGED", repeatRes.getAsJsonObject("runtime").get("source").getAsString());
            assertEquals(1, archiveRequests.get(), "Repeat ensureJava must not re-download");
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void ensureJavaFallsBackToBackupSourceWhenPrimaryFails(@TempDir Path tempDir) throws Exception {
        Path dataDir = tempDir.resolve("data");
        RuntimePlatform platform = new RuntimePlatform("Windows 11", "amd64");
        byte[] zipBytes = buildFakeJdkZip("jdk-25/", platform, 25, "25.0.1");
        String sha256 = HashUtil.sha256Hex(zipBytes);
        statusOverrides.put("/downloads/primary-503.zip", 503);
        routes.put("/downloads/backup-ms.zip", zipBytes);

        RuntimeCatalogProvider catalog = (major, p) -> List.of(
                new RuntimeCatalogProvider.RuntimeDownloadCandidate(
                        "adoptium", major, "25.0.1", p.os(), p.arch(), "zip",
                        URI.create(baseUrl + "/downloads/primary-503.zip"), sha256, (long) zipBytes.length
                ),
                new RuntimeCatalogProvider.RuntimeDownloadCandidate(
                        "microsoft", major, "25.0.1", p.os(), p.arch(), "zip",
                        URI.create(baseUrl + "/downloads/backup-ms.zip"), sha256, (long) zipBytes.length
                )
        );

        BlockingQueue<JsonObject> events = new LinkedBlockingQueue<>();
        JsonRpcServer server = newServer(dataDir, platform, createFakeEchoInspector(platform), catalog,
                RuntimeService.DEFAULT_MAX_ARCHIVE_BYTES, null,
                line -> events.add(JsonParser.parseString(line).getAsJsonObject()));
        try {
            JsonObject params = new JsonObject();
            params.addProperty("major", 25);
            String taskId = call(server, "runtime.ensureJava", params).getAsJsonObject("result").get("task_id").getAsString();
            JsonObject finished = waitForTaskFinished(events, taskId, 10_000);
            assertEquals("COMPLETED", finished.get("status").getAsString());
            assertEquals(2, archiveRequests.get(), "Primary 503 should fail over to backup source");
            assertNoTempFiles(RuntimePlatform.runtimesRootDir(dataDir));
        } finally {
            shutdownServer(server);
        }
    }

    @Test
    void ensureJavaRejectsHashMismatchZipSlipAndOversizeAndCleansTempFiles(@TempDir Path tempDir) throws Exception {
        RuntimePlatform platform = new RuntimePlatform("Windows 11", "amd64");

        // 1. RUNTIME_HASH_MISMATCH cleans temp files
        Path dataDir1 = tempDir.resolve("d-hash");
        byte[] zipBytes = buildFakeJdkZip("jdk-25/", platform, 25, "25.0.1");
        routes.put("/downloads/bad-hash.zip", zipBytes);
        String wrongSha = "0".repeat(64);
        RuntimeCatalogProvider badHashCatalog = (major, p) -> List.of(
                new RuntimeCatalogProvider.RuntimeDownloadCandidate(
                        "adoptium", major, "25.0.1", p.os(), p.arch(), "zip",
                        URI.create(baseUrl + "/downloads/bad-hash.zip"), wrongSha, (long) zipBytes.length
                )
        );
        BlockingQueue<JsonObject> events1 = new LinkedBlockingQueue<>();
        JsonRpcServer s1 = newServer(dataDir1, platform, createFakeEchoInspector(platform), badHashCatalog,
                RuntimeService.DEFAULT_MAX_ARCHIVE_BYTES, null,
                line -> events1.add(JsonParser.parseString(line).getAsJsonObject()));
        try {
            JsonObject p = new JsonObject();
            p.addProperty("major", 25);
            String tid = call(s1, "runtime.ensureJava", p).getAsJsonObject("result").get("task_id").getAsString();
            JsonObject fin = waitForTaskFinished(events1, tid, 10_000);
            assertEquals("FAILED", fin.get("status").getAsString());
            assertEquals("RUNTIME_HASH_MISMATCH", fin.getAsJsonObject("error").get("code").getAsString());
            assertFalse(fin.getAsJsonObject("error").get("retryable").getAsBoolean());
            assertNoTempFiles(RuntimePlatform.runtimesRootDir(dataDir1));
        } finally {
            shutdownServer(s1);
        }

        // 2. Zip Slip malicious archive rejected with RUNTIME_EXTRACT_FAILED
        Path dataDir2 = tempDir.resolve("d-zipslip");
        byte[] maliciousZip = buildZipWithEntries(Map.of(
                "jdk-25/bin/java.exe", "bin".getBytes(StandardCharsets.UTF_8),
                "../../escaped.txt", "pwned".getBytes(StandardCharsets.UTF_8)
        ));
        routes.put("/downloads/zipslip.zip", maliciousZip);
        RuntimeCatalogProvider zipSlipCatalog = (major, p) -> List.of(
                new RuntimeCatalogProvider.RuntimeDownloadCandidate(
                        "adoptium", major, "25.0.1", p.os(), p.arch(), "zip",
                        URI.create(baseUrl + "/downloads/zipslip.zip"), HashUtil.sha256Hex(maliciousZip), (long) maliciousZip.length
                )
        );
        BlockingQueue<JsonObject> events2 = new LinkedBlockingQueue<>();
        JsonRpcServer s2 = newServer(dataDir2, platform, createFakeEchoInspector(platform), zipSlipCatalog,
                RuntimeService.DEFAULT_MAX_ARCHIVE_BYTES, null,
                line -> events2.add(JsonParser.parseString(line).getAsJsonObject()));
        try {
            JsonObject p = new JsonObject();
            p.addProperty("major", 25);
            String tid = call(s2, "runtime.ensureJava", p).getAsJsonObject("result").get("task_id").getAsString();
            JsonObject fin = waitForTaskFinished(events2, tid, 10_000);
            assertEquals("FAILED", fin.get("status").getAsString());
            assertEquals("RUNTIME_EXTRACT_FAILED", fin.getAsJsonObject("error").get("code").getAsString());
            assertFalse(Files.exists(dataDir2.resolve("shared").resolve("escaped.txt")));
            assertNoTempFiles(RuntimePlatform.runtimesRootDir(dataDir2));
        } finally {
            shutdownServer(s2);
        }

        // 3. Configurable archive size cap (simulates 512 MB cap) rejected with RUNTIME_DOWNLOAD_FAILED
        Path dataDir3 = tempDir.resolve("d-oversize");
        byte[] oversized = new byte[4096];
        routes.put("/downloads/oversize.zip", oversized);
        RuntimeCatalogProvider oversizeCatalog = (major, p) -> List.of(
                new RuntimeCatalogProvider.RuntimeDownloadCandidate(
                        "adoptium", major, "25.0.1", p.os(), p.arch(), "zip",
                        URI.create(baseUrl + "/downloads/oversize.zip"), HashUtil.sha256Hex(oversized), (long) oversized.length
                )
        );
        BlockingQueue<JsonObject> events3 = new LinkedBlockingQueue<>();
        JsonRpcServer s3 = newServer(dataDir3, platform, createFakeEchoInspector(platform), oversizeCatalog,
                1024L, null,
                line -> events3.add(JsonParser.parseString(line).getAsJsonObject()));
        try {
            JsonObject p = new JsonObject();
            p.addProperty("major", 25);
            String tid = call(s3, "runtime.ensureJava", p).getAsJsonObject("result").get("task_id").getAsString();
            JsonObject fin = waitForTaskFinished(events3, tid, 10_000);
            assertEquals("FAILED", fin.get("status").getAsString());
            assertEquals("RUNTIME_DOWNLOAD_FAILED", fin.getAsJsonObject("error").get("code").getAsString());
            assertTrue(fin.getAsJsonObject("error").get("retryable").getAsBoolean());
            assertNoTempFiles(RuntimePlatform.runtimesRootDir(dataDir3));
        } finally {
            shutdownServer(s3);
        }
    }

    @Test
    void tarGzExtractionSupportsValidMacArchiveAndBlocksTarSlipAndEscapingSymlink(@TempDir Path tempDir) throws Exception {
        RuntimeArchiveExtractor extractor = new RuntimeArchiveExtractor();

        // Valid macOS .tar.gz with Contents/Home/bin/java
        byte[] validTarGz = buildTarGz(List.of(
                TarItem.file("jdk-25.0.1.jdk/Contents/Home/release", "JAVA_VERSION=\"25.0.1\"\nOS_ARCH=\"aarch64\"\n", 0644),
                TarItem.file("jdk-25.0.1.jdk/Contents/Home/bin/java", "#!/bin/sh\n", 0755)
        ));
        Path validArchive = tempDir.resolve("valid.tar.gz");
        Files.write(validArchive, validTarGz);
        Path extracted = extractor.extract(validArchive, "tar.gz", tempDir.resolve("out-valid"), null);
        assertTrue(Files.isRegularFile(extracted.resolve("Contents").resolve("Home").resolve("bin").resolve("java")));

        // Malicious Tar Slip entry (../escape.txt)
        byte[] slipTarGz = buildTarGz(List.of(
                TarItem.file("../escape.txt", "evil", 0644)
        ));
        Path slipArchive = tempDir.resolve("slip.tar.gz");
        Files.write(slipArchive, slipTarGz);
        RpcException slipEx = assertThrows(
                RpcException.class,
                () -> extractor.extract(slipArchive, "tar.gz", tempDir.resolve("out-slip"), null)
        );
        assertEquals(RpcErrorCode.RUNTIME_EXTRACT_FAILED, slipEx.errorCode());

        // Malicious out-of-bounds symlink
        byte[] symlinkTarGz = buildTarGz(List.of(
                TarItem.symlink("jdk-25/bin/badlink", "../../../../etc/passwd")
        ));
        Path symlinkArchive = tempDir.resolve("symlink.tar.gz");
        Files.write(symlinkArchive, symlinkTarGz);
        RpcException symEx = assertThrows(
                RpcException.class,
                () -> extractor.extract(symlinkArchive, "tar.gz", tempDir.resolve("out-sym"), null)
        );
        assertEquals(RpcErrorCode.RUNTIME_EXTRACT_FAILED, symEx.errorCode());
    }

    @Test
    void defaultCatalogProviderSupportsDualOfficialFallbackAndMirrorWithOfficialSha256() {
        String officialSha = "a".repeat(64);
        String adoptiumJson = """
                [
                  {
                    "release_name": "jdk-25.0.1+8",
                    "version": { "semver": "25.0.1+8" },
                    "binary": {
                      "package": {
                        "link": "%s/downloads/OpenJDK25U-jre_x64_windows_hotspot_25.0.1_8.zip",
                        "checksum": "%s",
                        "size": 45000000
                      }
                    }
                  }
                ]
                """.formatted(baseUrl, officialSha);
        routes.put("/v3/assets/latest/25/hotspot", adoptiumJson.getBytes(StandardCharsets.UTF_8));
        String msSha = "b".repeat(64);
        routes.put("/ms/microsoft-jdk-25-windows-x64.zip.sha256sum.txt",
                (msSha + "  microsoft-jdk-25-windows-x64.zip\n").getBytes(StandardCharsets.UTF_8));

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        RuntimePlatform winX64 = new RuntimePlatform("Windows 11", "amd64");

        // Mirror configured -> mirror candidate MUST carry exact official SHA-256
        DefaultRuntimeCatalogProvider withMirror = new DefaultRuntimeCatalogProvider(
                client,
                baseUrl,
                baseUrl + "/ms",
                baseUrl + "/mirror"
        );
        List<RuntimeCatalogProvider.RuntimeDownloadCandidate> candidates = withMirror.resolveCandidates(25, winX64);
        assertEquals(4, candidates.size());
        assertEquals("mirror:adoptium", candidates.get(0).providerName());
        assertEquals(baseUrl + "/mirror/OpenJDK25U-jre_x64_windows_hotspot_25.0.1_8.zip", candidates.get(0).downloadUrl().toString());
        assertEquals(officialSha, candidates.get(0).sha256(), "Mirror MUST enforce official Adoptium SHA-256");
        assertEquals("adoptium", candidates.get(1).providerName());
        assertEquals("mirror:microsoft", candidates.get(2).providerName());
        assertEquals(msSha, candidates.get(2).sha256(), "Mirror MUST enforce official Microsoft SHA-256");

        // Adoptium fails (500) -> falls back to Microsoft automatically
        statusOverrides.put("/v3/assets/latest/25/hotspot", 500);
        DefaultRuntimeCatalogProvider fallbackOnly = new DefaultRuntimeCatalogProvider(
                client, baseUrl, baseUrl + "/ms", null
        );
        List<RuntimeCatalogProvider.RuntimeDownloadCandidate> fallbackCandidates = fallbackOnly.resolveCandidates(25, winX64);
        assertEquals(1, fallbackCandidates.size());
        assertEquals("microsoft", fallbackCandidates.get(0).providerName());
        assertEquals(msSha, fallbackCandidates.get(0).sha256());
    }

    private JsonRpcServer newServer(
            Path dataDir,
            RuntimePlatform platform,
            JavaRuntimeInspector inspector,
            RuntimeCatalogProvider catalog,
            long maxArchiveBytes,
            Path hostJavaHomeOverride,
            java.util.function.Consumer<String> notificationSink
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
                platform,
                inspector,
                catalog,
                null,
                maxArchiveBytes,
                hostJavaHomeOverride
        );
    }

    private static JavaRuntimeInspector createFakeEchoInspector(RuntimePlatform platform) {
        boolean winHost = RuntimePlatform.detectCurrent().isWindows();
        return new JavaRuntimeInspector(platform, 3_000L, exe -> {
            Path home = exe.getParent().getParent();
            Map<String, String> rel = JavaRuntimeInspector.readReleaseFile(home);
            String ver = rel.getOrDefault("JAVA_VERSION", "25.0.1");
            return winHost
                    ? new ProcessBuilder("cmd.exe", "/c", "echo openjdk version \"" + ver + "\"")
                    : new ProcessBuilder("/bin/sh", "-c", "echo 'openjdk version \"" + ver + "\"'");
        });
    }

    private static Path createFakeJavaHome(Path dir, RuntimePlatform platform, int major, String version) throws IOException {
        Path bin = Files.createDirectories(dir.resolve("bin"));
        Path exe = bin.resolve(platform.isWindows() ? "java.exe" : "java");
        Files.writeString(exe, "fake-java");
        if (!platform.isWindows()) {
            exe.toFile().setExecutable(true);
        }
        Files.writeString(dir.resolve("release"),
                "JAVA_VERSION=\"" + version + "\"\nOS_ARCH=\"" + platform.arch() + "\"\nIMPLEMENTOR=\"Eclipse Adoptium\"\n");
        return dir;
    }

    private static byte[] buildFakeJdkZip(String prefix, RuntimePlatform platform, int major, String version) throws IOException {
        String exeRel = prefix + (platform.isWindows() ? "bin/java.exe" : "bin/java");
        String relContent = "JAVA_VERSION=\"" + version + "\"\nOS_ARCH=\"" + platform.arch() + "\"\nIMPLEMENTOR=\"Eclipse Adoptium\"\n";
        return buildZipWithEntries(Map.of(
                exeRel, "fake-java-binary".getBytes(StandardCharsets.UTF_8),
                prefix + "release", relContent.getBytes(StandardCharsets.UTF_8)
        ));
    }

    private static byte[] buildZipWithEntries(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private record TarItem(String name, byte[] content, String symlinkTarget, int mode) {
        static TarItem file(String name, String text, int mode) {
            return new TarItem(name, text.getBytes(StandardCharsets.UTF_8), null, mode);
        }

        static TarItem symlink(String name, String target) {
            return new TarItem(name, new byte[0], target, 0777);
        }
    }

    private static byte[] buildTarGz(List<TarItem> items) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzos = new GZIPOutputStream(baos)) {
            for (TarItem item : items) {
                byte[] header = new byte[512];
                writeAscii(header, 0, 100, item.name());
                writeOctal(header, 100, 8, item.mode());
                writeOctal(header, 108, 8, 0);
                writeOctal(header, 116, 8, 0);
                writeOctal(header, 124, 12, item.symlinkTarget() != null ? 0 : item.content().length);
                writeOctal(header, 136, 12, System.currentTimeMillis() / 1000L);
                for (int i = 148; i < 156; i++) {
                    header[i] = ' ';
                }
                header[156] = (byte) (item.symlinkTarget() != null ? '2' : '0');
                if (item.symlinkTarget() != null) {
                    writeAscii(header, 157, 100, item.symlinkTarget());
                }
                writeAscii(header, 257, 6, "ustar");
                header[263] = '0';
                header[264] = '0';

                long checksum = 0;
                for (byte b : header) {
                    checksum += (b & 0xFF);
                }
                String chk = String.format("%06o", checksum);
                writeAscii(header, 148, 6, chk);
                header[154] = 0;
                header[155] = ' ';

                gzos.write(header);
                if (item.symlinkTarget() == null && item.content().length > 0) {
                    gzos.write(item.content());
                    int rem = item.content().length % 512;
                    if (rem != 0) {
                        gzos.write(new byte[512 - rem]);
                    }
                }
            }
            // End-of-archive 2 zero blocks
            gzos.write(new byte[1024]);
        }
        return baos.toByteArray();
    }

    private static void writeAscii(byte[] buf, int offset, int maxLen, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(bytes, 0, buf, offset, Math.min(bytes.length, maxLen));
    }

    private static void writeOctal(byte[] buf, int offset, int length, long value) {
        String oct = Long.toOctalString(value);
        int digits = length - 1;
        String padded = "0".repeat(Math.max(0, digits - oct.length())) + oct;
        writeAscii(buf, offset, digits, padded.substring(padded.length() - digits));
        buf[offset + length - 1] = 0;
    }

    private static void assertNoTempFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> s = Files.list(dir)) {
            List<String> leftovers = s.map(p -> p.getFileName().toString())
                    .filter(name -> name.startsWith(".tmp-"))
                    .toList();
            assertTrue(leftovers.isEmpty(), "Expected zero leftover temp files/dirs, found: " + leftovers);
        }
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
            }
        }
        throw new AssertionError("Timed out waiting for event.taskFinished for task " + taskId);
    }

    private static void shutdownServer(JsonRpcServer server) {
        server.initiateShutdown();
        server.awaitShutdown(3_000L);
    }
}
