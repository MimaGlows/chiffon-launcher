package dev.chiffon.launcher.sidecar;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.chiffon.launcher.storage.DataDirectoryResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonRpcServerConcurrencyTest {
    @Test
    void concurrentRpcResponsesAndEventNotificationsNeverInterleaveNdjson(@TempDir Path tempDir) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        OutputStreamWriter writer = new OutputStreamWriter(baos, StandardCharsets.UTF_8);

        JsonRpcServer server = new JsonRpcServer(
                "0.1.0-TEST",
                tempDir.resolve("data"),
                DataDirectoryResolver.MODE_EXPLICIT,
                tempDir.resolve("cache"),
                writer
        );

        int threads = 16;
        int iterationsPerThread = 100;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int t = 0; t < threads; t++) {
                final int threadIdx = t;
                futures.add(pool.submit(() -> {
                    startGate.await();
                    for (int i = 0; i < iterationsPerThread; i++) {
                        if (threadIdx % 2 == 0) {
                            JsonObject req = new JsonObject();
                            req.addProperty("jsonrpc", "2.0");
                            req.addProperty("id", "req-" + threadIdx + "-" + i);
                            req.addProperty("method", "system.ping");
                            req.add("params", new JsonObject());
                            server.processLine(req.toString());
                        } else {
                            JsonObject params = new JsonObject();
                            params.addProperty("task_id", "sync-thread-" + threadIdx);
                            params.addProperty("stage_id", "stage-a");
                            params.addProperty("sequence", i + 1);
                            params.addProperty("status", "RUNNING");
                            params.addProperty("phase", "DOWNLOADING");
                            params.addProperty("cancellable", true);
                            params.addProperty("bytes_done", (long) i * 1024L);
                            params.addProperty("current_item", "mods/example-mod-" + i + ".jar");
                            server.emitNotification("event.progress", params);
                        }
                    }
                    return null;
                }));
            }

            startGate.countDown();
            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            server.initiateShutdown();
            server.awaitShutdown(1000);
        }

        String output = baos.toString(StandardCharsets.UTF_8);
        String[] lines = output.split("\n");
        int expectedLines = threads * iterationsPerThread;
        assertEquals(expectedLines, lines.length, "Every write must produce exactly one NDJSON line");

        int responseCount = 0;
        int notificationCount = 0;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            JsonObject obj = JsonParser.parseString(line).getAsJsonObject();
            assertEquals("2.0", obj.get("jsonrpc").getAsString(), "Invalid envelope on line " + i);
            if (obj.has("id") && obj.has("result")) {
                responseCount++;
            } else if (obj.has("method") && "event.progress".equals(obj.get("method").getAsString())) {
                notificationCount++;
            } else {
                throw new AssertionError("Unexpected NDJSON object on line " + i + ": " + line);
            }
        }

        assertEquals((threads / 2) * iterationsPerThread, responseCount);
        assertEquals((threads / 2) * iterationsPerThread, notificationCount);
        assertTrue(output.endsWith("\n"));
    }
}
