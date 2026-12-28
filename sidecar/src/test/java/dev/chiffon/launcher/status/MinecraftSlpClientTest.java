package dev.chiffon.launcher.status;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MinecraftSlpClientTest {

    @Test
    void fullHandshakeStatusAndPongSucceedsAndSendsOriginalHostThroughSrv() throws Exception {
        AtomicReference<String> receivedHost = new AtomicReference<>();
        AtomicInteger receivedPort = new AtomicInteger(-1);
        AtomicInteger receivedState = new AtomicInteger(-1);

        try (ServerSocket server = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<?> serverTask = exec.submit(() -> {
                    try (Socket client = server.accept()) {
                        InputStream in = client.getInputStream();
                        OutputStream out = client.getOutputStream();

                        // Read handshake
                        int hsLen = readTestVarInt(in);
                        byte[] hsBody = in.readNBytes(hsLen);
                        parseHandshake(hsBody, receivedHost, receivedPort, receivedState);

                        // Read status request (0x01 0x00)
                        int reqLen = readTestVarInt(in);
                        int reqId = readTestVarInt(in);
                        assertEquals(1, reqLen);
                        assertEquals(0, reqId);

                        // Send status response with Chat Component MOTD, section codes, favicon, sample, forgeData, modinfo
                        String statusJson = """
                                {
                                  "version": { "name": "\\u00a7aPaper \\u00a7l1.21.1\\u0007", "protocol": 767 },
                                  "players": {
                                    "max": 100,
                                    "online": 23,
                                    "sample": [{ "name": "Steve", "id": "00000000-0000-0000-0000-000000000000" }]
                                  },
                                  "description": {
                                    "text": "\\u00a7bChiffon ",
                                    "extra": [
                                      { "text": "\\u00a7lSMP\\n" },
                                      { "text": "\\u00a7eSeason 3\\u0000!" }
                                    ]
                                  },
                                  "favicon": "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAAB",
                                  "forgeData": { "mods": [] },
                                  "modinfo": { "type": "FML", "modList": [] }
                                }
                                """;
                        writeStatusResponse(out, statusJson);

                        // Read ping & echo pong
                        int pingLen = readTestVarInt(in);
                        int pingId = readTestVarInt(in);
                        assertEquals(9, pingLen);
                        assertEquals(1, pingId);
                        byte[] payload = in.readNBytes(8);
                        out.write(0x09);
                        out.write(0x01);
                        out.write(payload);
                        out.flush();
                    } catch (IOException ignored) {
                    }
                });

                MinecraftSlpClient slp = new MinecraftSlpClient(
                        (host, timeoutMs) -> Optional.of(new MinecraftSlpClient.ResolvedTarget("127.0.0.1", port))
                );
                var parsedAddr = ServerAddressParser.parse("play.example.com");
                var res = slp.query(parsedAddr, 2000);
                serverTask.get();

                assertTrue(res.online());
                assertTrue(res.srvResolved());
                assertEquals("127.0.0.1", res.resolvedHost());
                assertEquals(port, res.resolvedPort());
                // Handshake must carry ORIGINAL host & port for proxy routing
                assertEquals("play.example.com", receivedHost.get());
                assertEquals(25565, receivedPort.get());
                assertEquals(1, receivedState.get());

                assertEquals(23, res.onlinePlayers());
                assertEquals(100, res.maxPlayers());
                assertEquals("Paper 1.21.1", res.versionName());
                assertEquals(767, res.protocolVersion());
                assertEquals("Chiffon SMP Season 3!", res.motdPlain());
                assertNotNull(res.latencyMs());
                assertTrue(res.latencyMs() >= 0);
                assertNull(res.reason());
            } finally {
                exec.shutdownNow();
            }
        }
    }

    @Test
    void missingPongStillReturnsOnlineWithNullLatency() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<?> serverTask = exec.submit(() -> {
                    try (Socket client = server.accept()) {
                        InputStream in = client.getInputStream();
                        OutputStream out = client.getOutputStream();

                        int hsLen = readTestVarInt(in);
                        in.readNBytes(hsLen);
                        int reqLen = readTestVarInt(in);
                        in.readNBytes(reqLen);

                        writeStatusResponse(out, """
                                {"version":{"name":"Fabric 1.21.1","protocol":767},"players":{"max":20,"online":5},"description":"Hello World"}
                                """);
                        // Immediately close without answering Ping/Pong
                    } catch (IOException ignored) {
                    }
                });

                AtomicBoolean srvCalled = new AtomicBoolean(false);
                MinecraftSlpClient slp = new MinecraftSlpClient((h, t) -> {
                    srvCalled.set(true);
                    return Optional.empty();
                });

                var res = slp.query(ServerAddressParser.parse("127.0.0.1:" + port), 2000);
                serverTask.get();

                assertFalse(srvCalled.get(), "SRV must not run for explicit port or IP literal");
                assertTrue(res.online());
                assertEquals(5, res.onlinePlayers());
                assertEquals(20, res.maxPlayers());
                assertEquals("Hello World", res.motdPlain());
                assertNull(res.latencyMs());
                assertNull(res.reason());
            } finally {
                exec.shutdownNow();
            }
        }
    }

    @Test
    void rejectsVarIntOver5BytesAndNegativeVarInt() throws Exception {
        // Case 1: 6-byte VarInt (all continuation bits set)
        assertOfflineReasonForRawResponse(
                new byte[]{(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80, 0x01},
                MinecraftSlpClient.REASON_INVALID_RESPONSE
        );

        // Case 2: 5-byte negative signed 32-bit VarInt (-1 = FF FF FF FF 0F)
        assertOfflineReasonForRawResponse(
                new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x0F},
                MinecraftSlpClient.REASON_INVALID_RESPONSE
        );
    }

    @Test
    void rejectsOversizedPacketAndJsonLengthBeforeAllocation() throws Exception {
        // Huge packetLength (1 GB) declared in VarInt; client must reject BEFORE allocation
        ByteArrayOutputStream hugePacketLen = new ByteArrayOutputStream();
        MinecraftSlpClient.writeVarInt(hugePacketLen, 1_000_000_000);
        assertOfflineReasonForRawResponse(hugePacketLen.toByteArray(), MinecraftSlpClient.REASON_RESPONSE_TOO_LARGE);

        // Just over 512 KB (524,289 bytes)
        ByteArrayOutputStream justOver512k = new ByteArrayOutputStream();
        MinecraftSlpClient.writeVarInt(justOver512k, MinecraftSlpClient.MAX_RESPONSE_BYTES + 1);
        assertOfflineReasonForRawResponse(justOver512k.toByteArray(), MinecraftSlpClient.REASON_RESPONSE_TOO_LARGE);

        // packetLength == 512 KB, packetId == 0x00, jsonLength == 524,289 -> RESPONSE_TOO_LARGE before byte[] allocation
        ByteArrayOutputStream hugeJsonLen = new ByteArrayOutputStream();
        MinecraftSlpClient.writeVarInt(hugeJsonLen, MinecraftSlpClient.MAX_RESPONSE_BYTES);
        MinecraftSlpClient.writeVarInt(hugeJsonLen, 0x00);
        MinecraftSlpClient.writeVarInt(hugeJsonLen, MinecraftSlpClient.MAX_RESPONSE_BYTES + 1);
        assertOfflineReasonForRawResponse(hugeJsonLen.toByteArray(), MinecraftSlpClient.REASON_RESPONSE_TOO_LARGE);
    }

    @Test
    void slowDripResponseHitsTotalDeadlineTimeout() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                exec.submit(() -> {
                    try (Socket client = server.accept()) {
                        InputStream in = client.getInputStream();
                        OutputStream out = client.getOutputStream();
                        int hsLen = readTestVarInt(in);
                        in.readNBytes(hsLen);
                        int reqLen = readTestVarInt(in);
                        in.readNBytes(reqLen);

                        // Declare 100-byte packet, then drip 1 byte every 120ms (would take 12s without deadline!)
                        out.write(100);
                        out.write(0x00);
                        out.write(98);
                        out.flush();
                        for (int i = 0; i < 98; i++) {
                            Thread.sleep(120);
                            out.write(' ');
                            out.flush();
                        }
                    } catch (IOException | InterruptedException ignored) {
                    }
                });

                MinecraftSlpClient slp = new MinecraftSlpClient((h, t) -> Optional.empty());
                long startNs = System.nanoTime();
                var res = slp.query(ServerAddressParser.parse("127.0.0.1:" + port), 500);
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

                assertFalse(res.online());
                assertEquals(MinecraftSlpClient.REASON_TIMEOUT, res.reason());
                assertTrue(elapsedMs < 2000, "Slow-drip should abort promptly near 500ms timeout, took " + elapsedMs + "ms");
            } finally {
                exec.shutdownNow();
            }
        }
    }

    @Test
    void connectionRefusedReturnsOfflineConnectionRefused() throws Exception {
        int unusedPort;
        try (ServerSocket tmp = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            unusedPort = tmp.getLocalPort();
        }
        MinecraftSlpClient slp = new MinecraftSlpClient((h, t) -> Optional.empty());
        var res = slp.query(ServerAddressParser.parse("127.0.0.1:" + unusedPort), 1000);
        assertFalse(res.online());
        assertEquals(MinecraftSlpClient.REASON_CONNECTION_REFUSED, res.reason());
    }

    @Test
    void motdFlatteningEnforcesDepthNodeAndLengthCaps() {
        // Deeply nested component (>16 levels)
        JsonObject deepest = new JsonObject();
        deepest.addProperty("text", "TOO_DEEP");
        JsonObject current = deepest;
        for (int i = 0; i < 20; i++) {
            JsonObject parent = new JsonObject();
            parent.addProperty("text", "L" + i + " ");
            JsonArray extra = new JsonArray();
            extra.add(current);
            parent.add("extra", extra);
            current = parent;
        }
        String flattened = MinecraftSlpClient.flattenMotd(current);
        assertFalse(flattened.contains("TOO_DEEP"), "Depth > 16 should not be traversed");

        // Long string capped to 256 chars, version_name capped to 64 chars
        String longMotd = "§a" + "X".repeat(400);
        String sanitizedMotd = MinecraftSlpClient.sanitizeText(longMotd, MinecraftSlpClient.MAX_MOTD_CHARS);
        assertEquals(256, sanitizedMotd.length());
        assertFalse(sanitizedMotd.contains("§"));

        String longVer = "§c" + "V".repeat(120);
        String sanitizedVer = MinecraftSlpClient.sanitizeText(longVer, MinecraftSlpClient.MAX_VERSION_NAME_CHARS);
        assertEquals(64, sanitizedVer.length());
    }

    private static void assertOfflineReasonForRawResponse(byte[] rawResponse, String expectedReason) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<?> serverTask = exec.submit(() -> {
                    try (Socket client = server.accept()) {
                        InputStream in = client.getInputStream();
                        OutputStream out = client.getOutputStream();
                        int hsLen = readTestVarInt(in);
                        in.readNBytes(hsLen);
                        int reqLen = readTestVarInt(in);
                        in.readNBytes(reqLen);
                        out.write(rawResponse);
                        out.flush();
                    } catch (IOException ignored) {
                    }
                });

                MinecraftSlpClient slp = new MinecraftSlpClient((h, t) -> Optional.empty());
                var res = slp.query(ServerAddressParser.parse("127.0.0.1:" + port), 1500);
                serverTask.get();

                assertFalse(res.online());
                assertEquals(expectedReason, res.reason());
            } finally {
                exec.shutdownNow();
            }
        }
    }

    private static void writeStatusResponse(OutputStream out, String json) throws IOException {
        byte[] jsonBytes = json.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        MinecraftSlpClient.writeVarInt(body, 0x00);
        MinecraftSlpClient.writeVarInt(body, jsonBytes.length);
        body.write(jsonBytes);

        byte[] bodyBytes = body.toByteArray();
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        MinecraftSlpClient.writeVarInt(packet, bodyBytes.length);
        packet.write(bodyBytes);
        out.write(packet.toByteArray());
        out.flush();
    }

    private static int readTestVarInt(InputStream in) throws IOException {
        int val = 0;
        int shift = 0;
        for (int i = 0; i < 5; i++) {
            int b = in.read();
            if (b == -1) throw new IOException("EOF");
            val |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return val;
            shift += 7;
        }
        throw new IOException("VarInt too big");
    }

    private static void parseHandshake(
            byte[] body,
            AtomicReference<String> hostOut,
            AtomicInteger portOut,
            AtomicInteger stateOut
    ) throws IOException {
        var in = new DataInputStream(new java.io.ByteArrayInputStream(body));
        int packetId = readTestVarInt(in);
        assertEquals(0, packetId);
        readTestVarInt(in); // protocol version
        int hostLen = readTestVarInt(in);
        byte[] hostBytes = in.readNBytes(hostLen);
        hostOut.set(new String(hostBytes, StandardCharsets.UTF_8));
        portOut.set(in.readUnsignedShort());
        stateOut.set(readTestVarInt(in));
    }
}
