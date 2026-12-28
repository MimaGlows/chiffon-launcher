package dev.chiffon.launcher.status;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffon.launcher.source.SourceValidators;
import dev.chiffon.launcher.stage.StageService;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Implements {@code status.queryServer} with strict anti-abuse protections:
 * <ul>
 *   <li>Only accepts {@code stage_id} (never arbitrary client-supplied host/port); reads {@code server_address}
 *       from the cryptographically verified cached {@code stage.json}.</li>
 *   <li>15-second in-memory TTL cache bound to {@code (stage_id, normalized_address)} for both
 *       {@code ONLINE} and {@code OFFLINE} results.</li>
 *   <li>Single-flight request coalescing: concurrent queries for the same {@code (stage_id, address)} share
 *       one in-flight {@link CompletableFuture}.</li>
 *   <li>5-second per-{@code stage_id} cooldown on {@code force: true}, returning {@code RATE_LIMITED}
 *       ({@code -32070}) with {@code details.retry_after_ms}.</li>
 *   <li>Clamps positive {@code timeout_ms} into {@code 500..5000} (default {@code 3000}); rejects non-positive
 *       values with {@code INVALID_PARAMS}.</li>
 * </ul>
 */
public final class ServerStatusService {
    public static final int DEFAULT_TIMEOUT_MS = 3_000;
    public static final int MIN_TIMEOUT_MS = 500;
    public static final int MAX_TIMEOUT_MS = 5_000;
    public static final long CACHE_TTL_MS = 15_000L;
    public static final long FORCE_COOLDOWN_MS = 5_000L;

    public static final String STATUS_ONLINE = MinecraftSlpClient.STATUS_ONLINE;
    public static final String STATUS_OFFLINE = MinecraftSlpClient.STATUS_OFFLINE;
    public static final String STATUS_NOT_CONFIGURED = "NOT_CONFIGURED";

    private final StageService stageService;
    private final MinecraftSlpClient slpClient;
    private final Clock clock;

    private final Object stateLock = new Object();
    private final ConcurrentHashMap<CacheKey, CachedStatus> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<CacheKey, CompletableFuture<StatusSnapshot>> inFlight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastForceEpochMsByStage = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> stageEvictionGen = new ConcurrentHashMap<>();

    public ServerStatusService(StageService stageService) {
        this(stageService, new MinecraftSlpClient(), Clock.systemUTC());
    }

    public ServerStatusService(StageService stageService, MinecraftSlpClient slpClient, Clock clock) {
        this.stageService = Objects.requireNonNull(stageService, "stageService");
        this.slpClient = Objects.requireNonNull(slpClient, "slpClient");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public record QueryRequest(
            String stageId,
            boolean force,
            int timeoutMs
    ) {
    }

    private record CacheKey(String stageId, String normalizedAddress) {
    }

    private record StatusSnapshot(
            String stageId,
            String status,
            String address,
            String resolvedHost,
            Integer resolvedPort,
            boolean srvResolved,
            Integer onlinePlayers,
            Integer maxPlayers,
            String versionName,
            Integer protocolVersion,
            String motdPlain,
            Long latencyMs,
            String reason,
            String checkedAt
    ) {
        JsonObject toJsonObject(boolean cached) {
            JsonObject obj = new JsonObject();
            obj.addProperty("stage_id", stageId);
            obj.addProperty("status", status);
            addNullableString(obj, "address", address);
            addNullableString(obj, "resolved_host", resolvedHost);
            addNullableInt(obj, "resolved_port", resolvedPort);
            obj.addProperty("srv_resolved", srvResolved);
            addNullableInt(obj, "online_players", onlinePlayers);
            addNullableInt(obj, "max_players", maxPlayers);
            addNullableString(obj, "version_name", versionName);
            addNullableInt(obj, "protocol_version", protocolVersion);
            addNullableString(obj, "motd_plain", motdPlain);
            addNullableLong(obj, "latency_ms", latencyMs);
            addNullableString(obj, "reason", reason);
            obj.addProperty("checked_at", checkedAt);
            obj.addProperty("cached", cached);
            return obj;
        }
    }

    private record CachedStatus(StatusSnapshot snapshot, long cachedAtMs) {
        boolean isFresh(long nowMs) {
            long age = nowMs - cachedAtMs;
            return age >= 0L && age < CACHE_TTL_MS;
        }
    }

    /**
     * Evicts cached status entries and cooldown timestamps for a removed or key-rotated stage.
     */
    public void onStageRemoved(String stageId) {
        if (stageId == null) {
            return;
        }
        synchronized (stateLock) {
            stageEvictionGen.merge(stageId, 1L, Long::sum);
            cache.keySet().removeIf(k -> stageId.equals(k.stageId()));
            lastForceEpochMsByStage.remove(stageId);
        }
    }

    public JsonObject queryServer(QueryRequest request) {
        Objects.requireNonNull(request, "request");
        String stageId = SourceValidators.validateStageId(request.stageId());
        if (request.timeoutMs() <= 0) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'timeout_ms' must be a positive integer, got " + request.timeoutMs()
            );
        }
        int effectiveTimeoutMs = Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, request.timeoutMs()));

        Optional<String> addressOpt = stageService.readVerifiedServerAddress(stageId);
        if (addressOpt.isEmpty()) {
            StatusSnapshot notConfigured = new StatusSnapshot(
                    stageId,
                    STATUS_NOT_CONFIGURED,
                    null,
                    null,
                    null,
                    false,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    Instant.now(clock).toString()
            );
            return notConfigured.toJsonObject(false);
        }

        ServerAddressParser.ParsedServerAddress parsed = ServerAddressParser.parse(addressOpt.get());
        CacheKey key = new CacheKey(stageId, parsed.normalized());

        CompletableFuture<StatusSnapshot> futureToJoin;
        boolean leader = false;
        long startEvictionGen;

        synchronized (stateLock) {
            startEvictionGen = stageEvictionGen.getOrDefault(stageId, 0L);
            long nowMs = clock.millis();

            // Evict any stale cache entries for the same stage_id that belonged to an older address
            cache.keySet().removeIf(k -> stageId.equals(k.stageId()) && !key.equals(k));

            if (request.force()) {
                Long lastForceMs = lastForceEpochMsByStage.get(stageId);
                if (lastForceMs != null) {
                    long elapsed = nowMs - lastForceMs;
                    if (elapsed >= 0L && elapsed < FORCE_COOLDOWN_MS) {
                        long retryAfterMs = Math.max(1L, FORCE_COOLDOWN_MS - elapsed);
                        JsonObject details = new JsonObject();
                        details.addProperty("stage_id", stageId);
                        details.addProperty("retry_after_ms", retryAfterMs);
                        throw new RpcException(
                                RpcErrorCode.RATE_LIMITED,
                                "Server status force refresh is rate limited; retry after " + retryAfterMs + "ms",
                                details
                        );
                    }
                }
                lastForceEpochMsByStage.put(stageId, nowMs);
            } else {
                CachedStatus cached = cache.get(key);
                if (cached != null && cached.isFresh(nowMs)) {
                    return cached.snapshot().toJsonObject(true);
                }
            }

            CompletableFuture<StatusSnapshot> existing = inFlight.get(key);
            if (existing != null) {
                futureToJoin = existing;
            } else {
                futureToJoin = new CompletableFuture<>();
                inFlight.put(key, futureToJoin);
                leader = true;
            }
        }

        if (leader) {
            try {
                MinecraftSlpClient.SlpQueryResult res = slpClient.query(parsed, effectiveTimeoutMs);
                long completedMs = clock.millis();
                String checkedAt = Instant.ofEpochMilli(completedMs).toString();
                StatusSnapshot snapshot = new StatusSnapshot(
                        stageId,
                        res.online() ? STATUS_ONLINE : STATUS_OFFLINE,
                        parsed.normalized(),
                        res.resolvedHost(),
                        res.resolvedPort(),
                        res.srvResolved(),
                        res.onlinePlayers(),
                        res.maxPlayers(),
                        res.versionName(),
                        res.protocolVersion(),
                        res.motdPlain(),
                        res.latencyMs(),
                        res.reason(),
                        checkedAt
                );
                synchronized (stateLock) {
                    if (stageEvictionGen.getOrDefault(stageId, 0L) == startEvictionGen) {
                        cache.put(key, new CachedStatus(snapshot, completedMs));
                    }
                    inFlight.remove(key, futureToJoin);
                }
                futureToJoin.complete(snapshot);
                return snapshot.toJsonObject(false);
            } catch (Throwable t) {
                synchronized (stateLock) {
                    inFlight.remove(key, futureToJoin);
                }
                futureToJoin.completeExceptionally(t);
                if (t instanceof RpcException rpcEx) {
                    throw rpcEx;
                }
                throw new RpcException(RpcErrorCode.INTERNAL_ERROR, "Server status query failed: " + t.getMessage(), t);
            }
        }

        // Follower: join the in-flight single-flight future
        try {
            StatusSnapshot snapshot = futureToJoin.join();
            return snapshot.toJsonObject(false);
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RpcException rpcEx) {
                throw rpcEx;
            }
            throw new RpcException(
                    RpcErrorCode.INTERNAL_ERROR,
                    "Server status query failed: " + (cause != null ? cause.getMessage() : e.getMessage()),
                    cause != null ? cause : e
            );
        }
    }

    private static void addNullableString(JsonObject obj, String key, String value) {
        if (value == null) {
            obj.add(key, JsonNull.INSTANCE);
        } else {
            obj.addProperty(key, value);
        }
    }

    private static void addNullableInt(JsonObject obj, String key, Integer value) {
        if (value == null) {
            obj.add(key, JsonNull.INSTANCE);
        } else {
            obj.addProperty(key, value);
        }
    }

    private static void addNullableLong(JsonObject obj, String key, Long value) {
        if (value == null) {
            obj.add(key, JsonNull.INSTANCE);
        } else {
            obj.addProperty(key, value);
        }
    }
}
