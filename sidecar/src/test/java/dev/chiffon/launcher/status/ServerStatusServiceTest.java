package dev.chiffon.launcher.status;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import dev.chiffon.launcher.sidecar.JsonRpcServer;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffon.launcher.source.SourceRecord;
import dev.chiffon.launcher.source.SourceStore;
import dev.chiffon.launcher.stage.StageManifestParser;
import dev.chiffon.launcher.stage.StageService;
import dev.chiffonupdater.core.crypto.Ed25519Keys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerStatusServiceTest {

    @Test
    void stageManifestParserValidatesOptionalServerAddress() throws Exception {
        KeyPair kp = generateEd25519KeyPair();

        // Omitted server_address -> null (backward compatible)
        byte[] omitted = """
                {"schema_version":1,"pack_id":"smp","revision":1,"presentation":{}}
                """.getBytes(StandardCharsets.UTF_8);
        var parsedOmitted = StageManifestParser.verifyAndParse(omitted, signBase64(omitted, kp.getPrivate()), kp.getPublic(), "smp");
        assertNull(parsedOmitted.manifest().serverAddress());

        // Explicit null -> null
        byte[] explicitNull = """
                {"schema_version":1,"pack_id":"smp","revision":1,"server_address":null,"presentation":{}}
                """.getBytes(StandardCharsets.UTF_8);
        var parsedNull = StageManifestParser.verifyAndParse(explicitNull, signBase64(explicitNull, kp.getPrivate()), kp.getPublic(), "smp");
        assertNull(parsedNull.manifest().serverAddress());

        // Valid server_address -> normalized
        byte[] valid = """
                {"schema_version":1,"pack_id":"smp","revision":1,"server_address":"Play.Example.COM:25566","presentation":{}}
                """.getBytes(StandardCharsets.UTF_8);
        var parsedValid = StageManifestParser.verifyAndParse(valid, signBase64(valid, kp.getPrivate()), kp.getPublic(), "smp");
        assertEquals("play.example.com:25566", parsedValid.manifest().serverAddress());

        // Invalid server_address -> STAGE_MANIFEST_INVALID (-32060)
        byte[] invalid = """
                {"schema_version":1,"pack_id":"smp","revision":1,"server_address":"https://play.example.com/bad","presentation":{}}
                """.getBytes(StandardCharsets.UTF_8);
        RpcException ex = assertThrows(
                RpcException.class,
                () -> StageManifestParser.verifyAndParse(invalid, signBase64(invalid, kp.getPrivate()), kp.getPublic(), "smp")
        );
        assertEquals(RpcErrorCode.STAGE_MANIFEST_INVALID, ex.errorCode());
    }

    @Test
    void notConfiguredTtlCacheAddressChangeInvalidationSingleFlightAndForceRateLimit(@TempDir Path tempDir) throws Exception {
        KeyPair kp = generateEd25519KeyPair();
        String pubBase64 = Ed25519Keys.encodePublicKeyBase64(kp.getPublic());
        String pubFp = Ed25519Keys.fingerprint(kp.getPublic());

        AtomicReference<byte[]> currentStageBytes = new AtomicReference<>();
        AtomicReference<String> currentStageSig = new AtomicReference<>();

        HttpServer http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        http.createContext("/stage.json", exchange -> {
            byte[] body = currentStageBytes.get();
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        http.createContext("/stage.json.sig", exchange -> {
            byte[] body = currentStageSig.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        http.start();

        int httpPort = http.getAddress().getPort();
        String releaseUrl = "http://127.0.0.1:" + httpPort + "/release.json";
        String stageUrl = "http://127.0.0.1:" + httpPort + "/stage.json";

        SourceStore store = new SourceStore(tempDir);
        store.saveAll(List.of(new SourceRecord(
                "smp",
                SourceRecord.TYPE_CHIFFON,
                "Example SMP",
                "smp",
                releaseUrl,
                stageUrl,
                pubBase64,
                pubFp,
                "1.21.1",
                "fabric",
                "0.16.0",
                "1.0.0",
                null,
                "2026-12-28T00:00:00Z",
                "2026-12-28T00:00:00Z"
        )));

        MutableClock clock = new MutableClock(Instant.parse("2026-12-28T10:00:00Z"));
        StageService stageService = new StageService(store, clock);
        MinecraftSlpClient slpClient = new MinecraftSlpClient((h, t) -> Optional.empty());
        ServerStatusService statusService = new ServerStatusService(stageService, slpClient, clock);

        try (
                MockSlpServer mockServer1 = new MockSlpServer("Server One", 12, 50);
                MockSlpServer mockServer2 = new MockSlpServer("Server Two", 3, 20)
        ) {
            // 1. Before stage.json is cached -> NOT_CONFIGURED
            JsonObject unconfigured = statusService.queryServer(new ServerStatusService.QueryRequest("smp", false, 3000));
            assertEquals("NOT_CONFIGURED", unconfigured.get("status").getAsString());
            assertTrue(unconfigured.get("address").isJsonNull());

            // Non-positive timeout_ms -> INVALID_PARAMS
            RpcException badTimeout = assertThrows(
                    RpcException.class,
                    () -> statusService.queryServer(new ServerStatusService.QueryRequest("smp", false, 0))
            );
            assertEquals(RpcErrorCode.INVALID_PARAMS, badTimeout.errorCode());

            // 2. Refresh stage with server_address pointing to mockServer1
            publishStage(currentStageBytes, currentStageSig, kp.getPrivate(), 1, "127.0.0.1:" + mockServer1.port());
            JsonObject refresh1 = stageService.refreshStage(new StageService.RefreshRequest("smp", "force", 5000));
            assertEquals("127.0.0.1:" + mockServer1.port(), refresh1.get("server_address").getAsString());

            // 3. Single-flight concurrent requests: 4 threads hit simultaneously -> mockServer1 sees ONLY 1 connection
            mockServer1.setHoldResponseGate(new CountDownLatch(1));
            ExecutorService callers = Executors.newFixedThreadPool(4);
            try {
                Future<JsonObject> f1 = callers.submit(() -> statusService.queryServer(new ServerStatusService.QueryRequest("smp", false, 3000)));
                assertTrue(mockServer1.awaitFirstConnection(3, TimeUnit.SECONDS));
                Future<JsonObject> f2 = callers.submit(() -> statusService.queryServer(new ServerStatusService.QueryRequest("smp", false, 3000)));
                Future<JsonObject> f3 = callers.submit(() -> statusService.queryServer(new ServerStatusService.QueryRequest("smp", false, 3000)));
                Future<JsonObject> f4 = callers.submit(() -> statusService.queryServer(new ServerStatusService.QueryRequest("smp", false, 3000)));

                Thread.sleep(100);
                mockServer1.releaseResponseGate();

                for (Future<JsonObject> f : List.of(f1, f2, f3, f4)) {
                    JsonObject res = f.get(5, TimeUnit.SECONDS);
                    assertEquals("ONLINE", res.get("status").getAsString());
                    assertEquals(12, res.get("online_players").getAsInt());
                    assertEquals("Server One", res.get("motd_plain").getAsString());
                }
                assertEquals(1, mockServer1.connectionCount(), "Single-flight must coalesce concurrent probes into 1 socket connection");
            } finally {
                callers.shutdownNow();
            }

            // 4. Within 15s TTL -> cached hit, still 1 connection
            clock.advanceMillis(10_000L);
            JsonObject cachedHit = statusService.queryServer(new ServerStatusService.QueryRequest("smp", false, 3000));
            assertTrue(cachedHit.get("cached").getAsBoolean());
            assertEquals(1, mockServer1.connectionCount());

            // 5. force: true bypasses TTL (2nd connection) and starts 5s cooldown
            JsonObject forced = statusService.queryServer(new ServerStatusService.QueryRequest("smp", true, 3000));
            assertFalse(forced.get("cached").getAsBoolean());
            assertEquals(2, mockServer1.connectionCount());

            // Immediate second force: true within 5s -> RATE_LIMITED (-32070) with retry_after_ms
            clock.advanceMillis(2_000L);
            RpcException rateLimited = assertThrows(
                    RpcException.class,
                    () -> statusService.queryServer(new ServerStatusService.QueryRequest("smp", true, 3000))
            );
            assertEquals(RpcErrorCode.RATE_LIMITED, rateLimited.errorCode());
            assertTrue(rateLimited.errorCode().retryable());
            assertEquals(3000L, rateLimited.details().get("retry_after_ms").getAsLong());

            // After 5s cooldown passes -> force: true succeeds (3rd connection)
            clock.advanceMillis(3_000L);
            JsonObject forcedAgain = statusService.queryServer(new ServerStatusService.QueryRequest("smp", true, 3000));
            assertEquals("ONLINE", forcedAgain.get("status").getAsString());
            assertEquals(3, mockServer1.connectionCount());

            // 6. After 15s TTL expires -> normal query refreshes automatically (4th connection)
            clock.advanceMillis(15_000L);
            JsonObject expiredRefresh = statusService.queryServer(new ServerStatusService.QueryRequest("smp", false, 3000));
            assertFalse(expiredRefresh.get("cached").getAsBoolean());
            assertEquals(4, mockServer1.connectionCount());

            // 7. Address change in stage.json invalidates previous cache immediately even within 15s
            publishStage(currentStageBytes, currentStageSig, kp.getPrivate(), 2, "127.0.0.1:" + mockServer2.port());
            stageService.refreshStage(new StageService.RefreshRequest("smp", "force", 5000));
            JsonObject switched = statusService.queryServer(new ServerStatusService.QueryRequest("smp", false, 3000));
            assertEquals("ONLINE", switched.get("status").getAsString());
            assertFalse(switched.get("cached").getAsBoolean());
            assertEquals("Server Two", switched.get("motd_plain").getAsString());
            assertEquals(3, switched.get("online_players").getAsInt());
            assertEquals(1, mockServer2.connectionCount());
        } finally {
            http.stop(0);
        }
    }

    @Test
    void jsonRpcServerDispatchesStatusQueryAsyncAndShutsDownCleanly(@TempDir Path tempDir) throws Exception {
        StringWriter out = new StringWriter();
        JsonRpcServer server = new JsonRpcServer("0.1.0-test", tempDir, "explicit", tempDir.resolve("cache"), out);
        try {
            // Query unknown stage via async processLine -> STAGE_NOT_FOUND
            server.processLine("{\"jsonrpc\":\"2.0\",\"id\":101,\"method\":\"status.queryServer\",\"params\":{\"stage_id\":\"missing\"}}");
            server.processLine("{\"jsonrpc\":\"2.0\",\"id\":102,\"method\":\"system.ping\",\"params\":{}}");

            long deadline = System.currentTimeMillis() + 3000;
            while (out.toString().lines().count() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            List<String> lines = out.toString().lines().toList();
            assertEquals(2, lines.size());

            boolean sawNotFound = false;
            boolean sawPong = false;
            for (String line : lines) {
                JsonObject obj = JsonParser.parseString(line).getAsJsonObject();
                int id = obj.get("id").getAsInt();
                if (id == 101) {
                    assertEquals("STAGE_NOT_FOUND", obj.getAsJsonObject("error").getAsJsonObject("data").get("code").getAsString());
                    sawNotFound = true;
                } else if (id == 102) {
                    assertTrue(obj.getAsJsonObject("result").get("pong").getAsBoolean());
                    sawPong = true;
                }
            }
            assertTrue(sawNotFound);
            assertTrue(sawPong);
        } finally {
            server.initiateShutdown();
            server.awaitShutdown(2000);
        }
    }

    private static void publishStage(
            AtomicReference<byte[]> bytesRef,
            AtomicReference<String> sigRef,
            PrivateKey priv,
            int revision,
            String serverAddress
    ) throws Exception {
        String json = """
                {
                  "schema_version": 1,
                  "pack_id": "smp",
                  "revision": %d,
                  "display_name": "Example SMP",
                  "server_address": "%s",
                  "presentation": {}
                }
                """.formatted(revision, serverAddress);
        byte[] raw = json.getBytes(StandardCharsets.UTF_8);
        bytesRef.set(raw);
        sigRef.set(signBase64(raw, priv));
    }

    private static KeyPair generateEd25519KeyPair() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
        return kpg.generateKeyPair();
    }

    private static String signBase64(byte[] payload, PrivateKey privateKey) throws Exception {
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(privateKey);
        sig.update(payload);
        return Base64.getEncoder().encodeToString(sig.sign());
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong epochMs;

        MutableClock(Instant initial) {
            this.epochMs = new AtomicLong(initial.toEpochMilli());
        }

        void advanceMillis(long deltaMs) {
            epochMs.addAndGet(deltaMs);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(epochMs.get());
        }
    }

    private static final class MockSlpServer implements AutoCloseable {
        private final ServerSocket socket;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final AtomicInteger connections = new AtomicInteger();
        private final CountDownLatch firstConnectionLatch = new CountDownLatch(1);
        private volatile CountDownLatch holdGate;
        private volatile boolean closed;

        MockSlpServer(String motd, int online, int max) throws IOException {
            this.socket = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
            String statusJson = """
                    {"version":{"name":"Paper 1.21.1","protocol":767},"players":{"max":%d,"online":%d},"description":"%s"}
                    """.formatted(max, online, motd);
            executor.submit(() -> {
                while (!closed) {
                    try {
                        Socket client = socket.accept();
                        connections.incrementAndGet();
                        firstConnectionLatch.countDown();
                        executor.submit(() -> handleClient(client, statusJson));
                    } catch (IOException e) {
                        if (closed) break;
                    }
                }
            });
        }

        int port() {
            return socket.getLocalPort();
        }

        int connectionCount() {
            return connections.get();
        }

        void setHoldResponseGate(CountDownLatch gate) {
            this.holdGate = gate;
        }

        void releaseResponseGate() {
            CountDownLatch gate = this.holdGate;
            if (gate != null) {
                gate.countDown();
            }
        }

        boolean awaitFirstConnection(long timeout, TimeUnit unit) throws InterruptedException {
            return firstConnectionLatch.await(timeout, unit);
        }

        private void handleClient(Socket client, String statusJson) {
            try (client) {
                InputStream in = client.getInputStream();
                OutputStream out = client.getOutputStream();
                int hsLen = readVarInt(in);
                in.readNBytes(hsLen);
                int reqLen = readVarInt(in);
                in.readNBytes(reqLen);

                CountDownLatch gate = this.holdGate;
                if (gate != null) {
                    gate.await(5, TimeUnit.SECONDS);
                }

                byte[] jsonBytes = statusJson.getBytes(StandardCharsets.UTF_8);
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                MinecraftSlpClient.writeVarInt(body, 0x00);
                MinecraftSlpClient.writeVarInt(body, jsonBytes.length);
                body.write(jsonBytes);

                byte[] bodyBytes = body.toByteArray();
                ByteArrayOutputStream pkt = new ByteArrayOutputStream();
                MinecraftSlpClient.writeVarInt(pkt, bodyBytes.length);
                pkt.write(bodyBytes);
                out.write(pkt.toByteArray());
                out.flush();

                // Echo optional ping
                int pingLen = readVarInt(in);
                int pingId = readVarInt(in);
                if (pingLen == 9 && pingId == 1) {
                    byte[] payload = in.readNBytes(8);
                    out.write(0x09);
                    out.write(0x01);
                    out.write(payload);
                    out.flush();
                }
            } catch (IOException | InterruptedException ignored) {
            }
        }

        private static int readVarInt(InputStream in) throws IOException {
            int v = 0;
            int shift = 0;
            for (int i = 0; i < 5; i++) {
                int b = in.read();
                if (b == -1) throw new IOException("EOF");
                v |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return v;
                shift += 7;
            }
            throw new IOException("VarInt overflow");
        }

        @Override
        public void close() throws IOException {
            closed = true;
            releaseResponseGate();
            socket.close();
            executor.shutdownNow();
        }
    }
}
