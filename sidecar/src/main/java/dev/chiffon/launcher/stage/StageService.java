package dev.chiffon.launcher.stage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffon.launcher.source.SourceRecord;
import dev.chiffon.launcher.source.SourceService;
import dev.chiffon.launcher.source.SourceStore;
import dev.chiffon.launcher.source.SourceValidators;
import dev.chiffonupdater.core.crypto.Ed25519Keys;
import dev.chiffonupdater.core.crypto.HashUtil;
import dev.chiffonupdater.core.download.UrlValidator;
import dev.chiffonupdater.core.manifest.AnnouncementContent;
import dev.chiffonupdater.core.manifest.ReleaseManifest;
import dev.chiffonupdater.core.packwiz.PackUrlEncoder;
import dev.chiffonupdater.core.security.SecurityPolicyException;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages independent {@code stage.json} discovery, detached Ed25519 verification, anti-replay watermarks,
 * content-addressed raster asset caching, ETag / Last-Modified conditional fetches, offline stale fallback,
 * orphan asset cleanup, and {@code release.json} changelog announcement fallback.
 *
 * <p>Locking discipline:
 * <ul>
 *   <li>Each {@code stage_id} has its own private refresh lock in {@link #stageLocks}, completely decoupled from
 *       {@code SyncService} so refreshing stage presentation never blocks or gets blocked by {@code STAGE_BUSY}.</li>
 *   <li>Slow network downloads stream into an isolated temporary directory in {@code java.io.tmpdir}.</li>
 *   <li>Local cache commits and {@code fallback-changelog.json} writes run under {@link SourceStore#withReadLock},
 *       re-checking {@link SourceStore#findByStageId} so a concurrent {@code source.remove} (which holds
 *       {@link SourceStore#withWriteLock}) can never have its deleted cache directory recreated.</li>
 * </ul>
 */
public final class StageService {
    public static final int DEFAULT_TIMEOUT_MS = SourceService.DEFAULT_TIMEOUT_MS;
    public static final int MAX_TIMEOUT_MS = SourceService.MAX_TIMEOUT_MS;

    public static final String POLICY_CONDITIONAL = "conditional";
    public static final String POLICY_FORCE = "force";
    public static final String POLICY_CACHE_ONLY = "cache_only";

    public static final String STATUS_UPDATED = "UPDATED";
    public static final String STATUS_NOT_MODIFIED = "NOT_MODIFIED";
    public static final String STATUS_NOT_FOUND = "NOT_FOUND";
    public static final String STATUS_STALE_OFFLINE = "STALE_OFFLINE";

    public static final String META_STATUS_ACTIVE = "ACTIVE";
    public static final String META_STATUS_NOT_FOUND = "NOT_FOUND";

    public static final String ANNOUNCEMENTS_SOURCE_STAGE = "STAGE";
    public static final String ANNOUNCEMENTS_SOURCE_RELEASE_CHANGELOG = "RELEASE_CHANGELOG";
    public static final String ANNOUNCEMENTS_SOURCE_NONE = "NONE";

    public static final int META_SCHEMA_VERSION = 1;
    public static final int FALLBACK_CHANGELOG_SCHEMA_VERSION = 1;

    private static final String FILE_META = "meta.json";
    private static final String FILE_STAGE_JSON = "stage.json";
    private static final String FILE_STAGE_SIG = "stage.json.sig";
    private static final String FILE_FALLBACK_CHANGELOG = "fallback-changelog.json";
    private static final String DIR_ASSETS = "assets";

    private static final int MAX_REDIRECTS = 3;
    private static final String USER_AGENT = "ChiffonLauncher-Sidecar/0.1.0 (Java 21)";

    private static final Gson PRETTY_GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .serializeNulls()
            .setPrettyPrinting()
            .create();

    private final SourceStore store;
    private final Clock clock;
    private final ConcurrentHashMap<String, Object> stageLocks = new ConcurrentHashMap<>();

    public StageService(SourceStore store) {
        this(store, Clock.systemUTC());
    }

    public StageService(SourceStore store, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public record RefreshRequest(
            String stageId,
            String policy,
            int timeoutMs
    ) {
    }

    public record StageSummary(
            Long stageRevision,
            String stageThemeColor
    ) {
        public static final StageSummary EMPTY = new StageSummary(null, null);
    }

    /**
     * Reads lightweight cached stage summary ({@code stage_revision}, {@code stage_theme_color})
     * for {@code system.getState} / {@code source.list} without performing network I/O or failing on corrupt cache.
     */
    public StageSummary readStageSummary(String stageId, String expectedPublicKeyFingerprint) {
        if (stageId == null || expectedPublicKeyFingerprint == null) {
            return StageSummary.EMPTY;
        }
        try {
            return store.withReadLock(() -> {
                Path stageDir = resolveStageCacheDir(stageId);
                CacheMeta meta = readMetaQuietly(stageDir);
                if (meta == null) {
                    return StageSummary.EMPTY;
                }
                if (!HashUtil.constantTimeEqualsHex(expectedPublicKeyFingerprint, meta.publicKeyFingerprint())) {
                    return StageSummary.EMPTY;
                }
                if (!META_STATUS_ACTIVE.equals(meta.status()) || meta.activeRevision() == null) {
                    return StageSummary.EMPTY;
                }
                return new StageSummary(meta.activeRevision(), meta.themeColor());
            });
        } catch (RuntimeException e) {
            return StageSummary.EMPTY;
        }
    }

    /**
     * Invalidates cached {@code stage.json}, {@code stage.json.sig}, {@code meta.json} (including ETag and
     * {@code last_revision} watermark), and cached {@code assets/} on key rotation.
     * Leaves {@code fallback-changelog.json} untouched so caller can update it from the newly verified release.
     */
    public void invalidateStageCache(String stageId) {
        String validatedStageId = SourceValidators.validateStageId(stageId);
        Path stageDir = resolveStageCacheDir(validatedStageId);
        if (!Files.exists(stageDir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        deleteStagePresentationFilesOnly(stageDir);
    }

    /**
     * Drops per-stage lock bookkeeping after {@code source.remove}.
     */
    public void onStageRemoved(String stageId) {
        if (stageId != null) {
            stageLocks.remove(stageId);
        }
    }

    /**
     * Reads and cryptographically re-verifies the cached {@code stage.json} for {@code stageId}
     * and returns its optional top-level {@code server_address}.
     *
     * <p>Throws {@link RpcErrorCode#STAGE_NOT_FOUND} when {@code stageId} is absent from {@link SourceStore}.
     * Returns {@link Optional#empty()} when no active verified cache exists or {@code server_address} is unset.
     */
    public Optional<String> readVerifiedServerAddress(String stageId) {
        return readVerifiedCachedManifest(stageId)
                .map(StageManifest::serverAddress)
                .filter(s -> !s.isBlank());
    }

    /**
     * Reads and cryptographically re-verifies the cached {@code stage.json} for {@code stageId}
     * and returns its quick-play address following precedence {@code quick_play_address} &rarr; {@code server_address}.
     *
     * <p>Throws {@link RpcErrorCode#STAGE_NOT_FOUND} when {@code stageId} is absent from {@link SourceStore}.
     * Returns {@link Optional#empty()} when no active verified cache exists or neither field is configured.
     */
    public Optional<String> readVerifiedQuickPlayAddress(String stageId) {
        return readVerifiedCachedManifest(stageId).flatMap(manifest -> {
            if (manifest.quickPlayAddress() != null && !manifest.quickPlayAddress().isBlank()) {
                return Optional.of(manifest.quickPlayAddress().trim());
            }
            if (manifest.serverAddress() != null && !manifest.serverAddress().isBlank()) {
                return Optional.of(manifest.serverAddress().trim());
            }
            return Optional.empty();
        });
    }

    private Optional<StageManifest> readVerifiedCachedManifest(String stageId) {
        String validatedStageId = SourceValidators.validateStageId(stageId);
        return store.withReadLock(() -> {
            SourceRecord record = store.findByStageId(validatedStageId)
                    .orElseThrow(() -> stageNotFoundException(validatedStageId));
            Path stageDir = resolveStageCacheDir(validatedStageId);
            CacheMeta meta = readMetaQuietly(stageDir);
            if (meta == null
                    || !META_STATUS_ACTIVE.equals(meta.status())
                    || !HashUtil.constantTimeEqualsHex(record.publicKeyFingerprint(), meta.publicKeyFingerprint())) {
                return Optional.empty();
            }
            Path stageFile = resolveContainedFile(stageDir, FILE_STAGE_JSON);
            Path sigFile = resolveContainedFile(stageDir, FILE_STAGE_SIG);
            if (!Files.isRegularFile(stageFile) || Files.isSymbolicLink(stageFile)
                    || !Files.isRegularFile(sigFile) || Files.isSymbolicLink(sigFile)) {
                return Optional.empty();
            }
            try {
                byte[] rawStageBytes = Files.readAllBytes(stageFile);
                if (rawStageBytes.length > StageAssetValidator.MAX_STAGE_JSON_BYTES) {
                    throw new RpcException(
                            RpcErrorCode.STAGE_MANIFEST_INVALID,
                            "Cached stage.json exceeds maximum allowed size"
                    );
                }
                if (meta.manifestSha256() != null) {
                    String actualSha = HashUtil.sha256Hex(rawStageBytes);
                    if (!HashUtil.constantTimeEqualsHex(meta.manifestSha256(), actualSha)) {
                        throw new RpcException(
                                RpcErrorCode.SIGNATURE_INVALID,
                                "Cached stage.json SHA-256 mismatch for stage '" + validatedStageId + "'"
                        );
                    }
                }
                byte[] rawSigBytes = Files.readAllBytes(sigFile);
                String sigText = new String(rawSigBytes, StandardCharsets.UTF_8).trim();
                PublicKey pinnedKey = decodePinnedPublicKey(record.publicKey());
                StageManifestParser.VerifiedStageManifest verified = StageManifestParser.verifyAndParse(
                        rawStageBytes,
                        sigText,
                        pinnedKey,
                        record.packId()
                );
                return Optional.of(verified.manifest());
            } catch (IOException e) {
                throw new RpcException(
                        RpcErrorCode.IO_ERROR,
                        "Failed to read cached stage.json for '" + validatedStageId + "': " + e.getMessage(),
                        e
                );
            }
        });
    }

    /**
     * Atomically records the latest verified {@code release.json} changelog into
     * {@code <data_dir>/cache/stages/<stage_id>/fallback-changelog.json}.
     * Must ONLY be called after {@code release.json} signature verification succeeds
     * (from {@code source.trust}, {@code sync.plan}, or {@code sync.apply} — NEVER {@code source.inspect}).
     */
    public void recordFallbackChangelog(String stageId, ReleaseManifest manifest) {
        if (stageId == null || manifest == null) {
            return;
        }
        String validatedStageId = SourceValidators.validateStageId(stageId);
        FallbackChangelog changelog = extractFallbackChangelog(manifest, Instant.now(clock).toString());

        store.withReadLock(() -> {
            if (store.findByStageId(validatedStageId).isEmpty()) {
                return null;
            }
            Path stageDir = resolveStageCacheDir(validatedStageId);
            Path fallbackFile = resolveContainedFile(stageDir, FILE_FALLBACK_CHANGELOG);
            if (changelog == null) {
                try {
                    if (Files.exists(fallbackFile, LinkOption.NOFOLLOW_LINKS)) {
                        Files.deleteIfExists(fallbackFile);
                    }
                } catch (IOException ignored) {
                }
                return null;
            }

            byte[] serialized = serializeFallbackChangelog(changelog);
            try {
                if (Files.isRegularFile(fallbackFile) && !Files.isSymbolicLink(fallbackFile)) {
                    byte[] existing = Files.readAllBytes(fallbackFile);
                    // Compare ignoring updated_at so repeated sync.plan on identical release avoids unnecessary writes
                    FallbackChangelog existingParsed = parseFallbackChangelogQuietly(existing);
                    if (existingParsed != null
                            && Objects.equals(existingParsed.version(), changelog.version())
                            && Objects.equals(existingParsed.title(), changelog.title())
                            && Objects.equals(existingParsed.bodyMarkdown(), changelog.bodyMarkdown())
                            && Objects.equals(existingParsed.publishedAt(), changelog.publishedAt())) {
                        return null;
                    }
                }
                Files.createDirectories(stageDir);
                writeBytesAtomically(stageDir, fallbackFile, serialized);
            } catch (IOException e) {
                System.err.println("[chiffon-sidecar] Failed to write fallback-changelog.json for stage '"
                        + validatedStageId + "': " + e.getMessage());
            }
            return null;
        });
    }

    /**
     * Implements {@code source.refreshStage}.
     */
    public JsonObject refreshStage(RefreshRequest request) {
        Objects.requireNonNull(request, "request");
        String stageId = SourceValidators.validateStageId(request.stageId());
        String policy = validatePolicy(request.policy());
        validateTimeout(request.timeoutMs());

        Object stageLock = stageLocks.computeIfAbsent(stageId, k -> new Object());
        synchronized (stageLock) {
            SourceRecord record = requireSourceRecord(stageId);
            URI stageUri = resolveStageUri(record);
            PublicKey pinnedKey = decodePinnedPublicKey(record.publicKey());

            // Snapshot initial cache metadata under read lock (detecting key rotation mismatch)
            CacheMeta initialMeta = loadOrInvalidateMetaForKey(stageId, record);

            if (POLICY_CACHE_ONLY.equals(policy)) {
                return handleCacheOnly(stageId, record, stageUri, pinnedKey, initialMeta);
            }

            return handleNetworkRefresh(stageId, record, stageUri, pinnedKey, initialMeta, policy, request.timeoutMs());
        }
    }

    private JsonObject handleCacheOnly(
            String stageId,
            SourceRecord record,
            URI stageUri,
            PublicKey pinnedKey,
            CacheMeta meta
    ) {
        return store.withReadLock(() -> {
            if (store.findByStageId(stageId).isEmpty()) {
                throw stageNotFoundException(stageId);
            }
            Path stageDir = resolveStageCacheDir(stageId);
            FallbackChangelog fallback = readFallbackChangelogQuietly(stageDir);
            if (meta == null || !META_STATUS_ACTIVE.equals(meta.status())) {
                return buildNotFoundResponse(stageId, record, stageUri, meta != null ? meta.fetchedAt() : null, fallback);
            }
            VerifiedLocalCache verified = verifyCompleteLocalCacheStrict(stageDir, meta, pinnedKey, record.packId());
            return buildActiveResponse(
                    stageId,
                    record,
                    stageUri,
                    STATUS_NOT_MODIFIED,
                    false,
                    null,
                    verified.manifest(),
                    verified.manifestSha256(),
                    meta.etag(),
                    meta.fetchedAt(),
                    verified.resolvedLogo(),
                    verified.resolvedBackgrounds(),
                    fallback
            );
        });
    }

    private JsonObject handleNetworkRefresh(
            String stageId,
            SourceRecord record,
            URI stageUri,
            PublicKey pinnedKey,
            CacheMeta initialMeta,
            String policy,
            int timeoutMs
    ) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        boolean useConditionalHeaders = POLICY_CONDITIONAL.equals(policy)
                && initialMeta != null
                && META_STATUS_ACTIVE.equals(initialMeta.status())
                && stageUri.toASCIIString().equals(initialMeta.stageUrl());

        String reqEtag = useConditionalHeaders ? initialMeta.etag() : null;
        String reqLastModified = useConditionalHeaders ? initialMeta.lastModified() : null;

        HttpFetchBytesResult manifestResp;
        try {
            manifestResp = fetchBytesWithRedirects(
                    client,
                    stageUri,
                    StageAssetValidator.MAX_STAGE_JSON_BYTES,
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    "stage.json",
                    timeoutMs,
                    reqEtag,
                    reqLastModified,
                    true,
                    false
            );
        } catch (RpcException e) {
            if (e.errorCode() == RpcErrorCode.NETWORK_ERROR) {
                return handleNetworkFailureWithStaleFallback(stageId, record, stageUri, pinnedKey, initialMeta, e);
            }
            throw e;
        }

        // Case 1: HTTP 404 -> silent fallback to default empty 5 slots, preserving last_revision watermark
        if (manifestResp.statusCode() == 404) {
            String fetchedAt = Instant.now(clock).toString();
            return commitNotFoundAndBuildResponse(stageId, record, stageUri, initialMeta, fetchedAt);
        }

        // Case 2: HTTP 304 -> re-verify local stage.json + .sig + assets; auto-backfill missing local assets
        if (manifestResp.statusCode() == 304) {
            return handleNotModified304(stageId, record, stageUri, pinnedKey, initialMeta, manifestResp, client, timeoutMs);
        }

        // Case 3: HTTP 200 -> fetch stage.json.sig, verify Ed25519 signature, validate schema & anti-replay
        URI sigUri = deriveSignatureUri(stageUri);
        HttpFetchBytesResult sigResp;
        try {
            sigResp = fetchBytesWithRedirects(
                    client,
                    sigUri,
                    StageAssetValidator.MAX_STAGE_SIG_BYTES,
                    RpcErrorCode.SIGNATURE_INVALID,
                    "stage.json.sig",
                    timeoutMs,
                    null,
                    null,
                    false,
                    true
            );
        } catch (RpcException e) {
            if (e.errorCode() == RpcErrorCode.NETWORK_ERROR) {
                return handleNetworkFailureWithStaleFallback(stageId, record, stageUri, pinnedKey, initialMeta, e);
            }
            throw e;
        }

        byte[] rawStageBytes = manifestResp.bytes();
        byte[] rawSigBytes = sigResp.bytes();
        String sigText = new String(rawSigBytes, StandardCharsets.UTF_8).trim();

        StageManifestParser.VerifiedStageManifest verified = StageManifestParser.verifyAndParse(
                rawStageBytes,
                sigText,
                pinnedKey,
                record.packId()
        );
        StageManifest manifest = verified.manifest();
        String manifestSha256 = verified.manifestSha256();

        // Anti-replay check against cached watermark (even if cached status was NOT_FOUND!)
        boolean sameRevisionIdenticalContent = false;
        if (initialMeta != null && initialMeta.lastRevision() != null) {
            long cachedRev = initialMeta.lastRevision();
            if (manifest.revision() < cachedRev) {
                JsonObject details = new JsonObject();
                details.addProperty("cached_revision", cachedRev);
                details.addProperty("incoming_revision", manifest.revision());
                throw new RpcException(
                        RpcErrorCode.STAGE_REPLAY_DETECTED,
                        "stage.json revision downgrade detected: cached=" + cachedRev + ", incoming=" + manifest.revision(),
                        details
                );
            }
            if (manifest.revision() == cachedRev) {
                if (initialMeta.lastManifestSha256() != null
                        && !HashUtil.constantTimeEqualsHex(initialMeta.lastManifestSha256(), manifestSha256)) {
                    JsonObject details = new JsonObject();
                    details.addProperty("revision", manifest.revision());
                    details.addProperty("expected_manifest_sha256", initialMeta.lastManifestSha256());
                    details.addProperty("actual_manifest_sha256", manifestSha256);
                    throw new RpcException(
                            RpcErrorCode.STAGE_REPLAY_DETECTED,
                            "stage.json content tampered for existing revision " + manifest.revision(),
                            details
                    );
                }
                sameRevisionIdenticalContent = META_STATUS_ACTIVE.equals(initialMeta.status());
            }
        }

        // Download & validate ALL referenced assets into an isolated temp directory outside <data_dir>/cache/stages/<stage_id>
        Path dlTempDir = createTempDownloadDir(stageId);
        try {
            AssetResolutionOutcome assetOutcome;
            try {
                assetOutcome = resolveAndDownloadAllAssets(
                        stageId,
                        manifest,
                        initialMeta,
                        policy,
                        client,
                        timeoutMs,
                        dlTempDir
                );
            } catch (RpcException e) {
                if (e.errorCode() == RpcErrorCode.NETWORK_ERROR) {
                    return handleNetworkFailureWithStaleFallback(stageId, record, stageUri, pinnedKey, initialMeta, e);
                }
                throw e;
            }

            String fetchedAt = Instant.now(clock).toString();
            String responseStatus = (sameRevisionIdenticalContent && !assetOutcome.anyAssetChanged())
                    ? STATUS_NOT_MODIFIED
                    : STATUS_UPDATED;

            return commitActiveAndBuildResponse(
                    stageId,
                    record,
                    stageUri,
                    responseStatus,
                    manifest,
                    manifestSha256,
                    rawStageBytes,
                    rawSigBytes,
                    manifestResp.etag(),
                    manifestResp.lastModified(),
                    fetchedAt,
                    assetOutcome
            );
        } finally {
            deleteDirectoryQuietly(dlTempDir);
        }
    }

    private JsonObject handleNotModified304(
            String stageId,
            SourceRecord record,
            URI stageUri,
            PublicKey pinnedKey,
            CacheMeta initialMeta,
            HttpFetchBytesResult resp304,
            HttpClient client,
            int timeoutMs
    ) {
        if (initialMeta == null || !META_STATUS_ACTIVE.equals(initialMeta.status())) {
            throw new RpcException(
                    RpcErrorCode.NETWORK_ERROR,
                    "Server returned HTTP 304 Not Modified without a valid local stage cache"
            );
        }

        // Step 1: Strictly re-verify local stage.json SHA-256 and Ed25519 signature (never trust unverified cache!)
        LocalManifestCheck localCheck = store.withReadLock(() -> {
            if (store.findByStageId(stageId).isEmpty()) {
                throw stageNotFoundException(stageId);
            }
            Path stageDir = resolveStageCacheDir(stageId);
            return verifyLocalManifestAndInspectAssets(stageDir, initialMeta, pinnedKey, record.packId());
        });

        // Step 2: If any referenced asset is missing on disk, auto-backfill it over HTTP into temp dir
        Path dlTempDir = null;
        try {
            Map<String, StagedAsset> backfilled = new LinkedHashMap<>();
            if (!localCheck.missingAssets().isEmpty()) {
                dlTempDir = createTempDownloadDir(stageId);
                for (AssetNeed need : localCheck.missingAssets()) {
                    StagedAsset fetched = fetchAssetFresh(client, need, timeoutMs, dlTempDir);
                    backfilled.put(need.dedupKey(), fetched);
                }
            }

            String fetchedAt = Instant.now(clock).toString();
            String nextEtag = resp304.etag() != null ? resp304.etag() : initialMeta.etag();
            String nextLastModified = resp304.lastModified() != null ? resp304.lastModified() : initialMeta.lastModified();

            return commitNotModified304Update(
                    stageId,
                    record,
                    stageUri,
                    initialMeta,
                    localCheck,
                    backfilled,
                    nextEtag,
                    nextLastModified,
                    fetchedAt
            );
        } finally {
            if (dlTempDir != null) {
                deleteDirectoryQuietly(dlTempDir);
            }
        }
    }

    private JsonObject commitNotModified304Update(
            String stageId,
            SourceRecord record,
            URI stageUri,
            CacheMeta initialMeta,
            LocalManifestCheck localCheck,
            Map<String, StagedAsset> backfilled,
            String nextEtag,
            String nextLastModified,
            String fetchedAt
    ) {
        return store.withReadLock(() -> {
            SourceRecord current = store.findByStageId(stageId).orElseThrow(() -> stageNotFoundException(stageId));
            if (!HashUtil.constantTimeEqualsHex(record.publicKeyFingerprint(), current.publicKeyFingerprint())) {
                throw new RpcException(
                        RpcErrorCode.SIGNATURE_INVALID,
                        "Trusted key rotated concurrently during stage refresh for '" + stageId + "'"
                );
            }
            Path stageDir = resolveStageCacheDir(stageId);
            Path assetsDir = resolveContainedSubdir(stageDir, DIR_ASSETS);
            try {
                Files.createDirectories(assetsDir);

                Map<String, CachedAssetMeta> updatedAssetsMap = new LinkedHashMap<>(initialMeta.assets());
                Map<String, ResolvedAsset> allResolvedByKey = new LinkedHashMap<>(localCheck.existingResolved());

                for (Map.Entry<String, StagedAsset> entry : backfilled.entrySet()) {
                    StagedAsset staged = entry.getValue();
                    String fileName = staged.validated().sha256() + "." + staged.validated().format().extension();
                    Path targetAsset = resolveContainedFile(assetsDir, fileName);
                    copyFileAtomically(assetsDir, staged.tempFile(), targetAsset);
                    CachedAssetMeta cam = new CachedAssetMeta(
                            staged.url(),
                            staged.validated().sha256(),
                            staged.validated().format().extension(),
                            staged.validated().width(),
                            staged.validated().height(),
                            staged.validated().sizeBytes(),
                            staged.etag(),
                            staged.lastModified()
                    );
                    updatedAssetsMap.put(staged.url(), cam);
                    allResolvedByKey.put(entry.getKey(), toResolvedAsset(cam, targetAsset));
                }

                StageManifest manifest = localCheck.manifest();
                ResolvedAsset logo = manifest.logo() != null
                        ? allResolvedByKey.get(assetDedupKey(manifest.logo(), StageAssetValidator.MAX_LOGO_BYTES))
                        : null;
                List<ResolvedAsset> backgrounds = new ArrayList<>(manifest.backgrounds().size());
                for (StageManifest.AssetRef bg : manifest.backgrounds()) {
                    backgrounds.add(allResolvedByKey.get(assetDedupKey(bg, StageAssetValidator.MAX_BACKGROUND_BYTES)));
                }

                // Prune meta.assets to only referenced URLs and sweep orphan files if any backfilled
                Map<String, CachedAssetMeta> activeAssetsByUrl = new LinkedHashMap<>();
                Set<String> keepAssetFiles = new LinkedHashSet<>();
                if (logo != null) {
                    activeAssetsByUrl.put(logo.url(), updatedAssetsMap.get(logo.url()));
                    keepAssetFiles.add(logo.sha256() + "." + logo.format());
                }
                for (ResolvedAsset bg : backgrounds) {
                    activeAssetsByUrl.put(bg.url(), updatedAssetsMap.get(bg.url()));
                    keepAssetFiles.add(bg.sha256() + "." + bg.format());
                }

                CacheMeta nextMeta = new CacheMeta(
                        META_SCHEMA_VERSION,
                        stageId,
                        record.packId(),
                        record.publicKeyFingerprint(),
                        stageUri.toASCIIString(),
                        META_STATUS_ACTIVE,
                        initialMeta.lastRevision(),
                        initialMeta.lastManifestSha256(),
                        initialMeta.activeRevision(),
                        localCheck.manifestSha256(),
                        manifest.themeColor(),
                        nextEtag,
                        nextLastModified,
                        fetchedAt,
                        activeAssetsByUrl
                );
                Path metaFile = resolveContainedFile(stageDir, FILE_META);
                writeBytesAtomically(stageDir, metaFile, serializeMeta(nextMeta));
                sweepOrphanAssets(assetsDir, keepAssetFiles);

                FallbackChangelog fallback = readFallbackChangelogQuietly(stageDir);
                return buildActiveResponse(
                        stageId,
                        record,
                        stageUri,
                        STATUS_NOT_MODIFIED,
                        false,
                        null,
                        manifest,
                        localCheck.manifestSha256(),
                        nextEtag,
                        fetchedAt,
                        logo,
                        backgrounds,
                        fallback
                );
            } catch (IOException e) {
                throw new RpcException(
                        RpcErrorCode.IO_ERROR,
                        "Failed to update cached stage metadata for '" + stageId + "': " + e.getMessage(),
                        e
                );
            }
        });
    }

    private JsonObject commitActiveAndBuildResponse(
            String stageId,
            SourceRecord record,
            URI stageUri,
            String responseStatus,
            StageManifest manifest,
            String manifestSha256,
            byte[] rawStageBytes,
            byte[] rawSigBytes,
            String etag,
            String lastModified,
            String fetchedAt,
            AssetResolutionOutcome assetOutcome
    ) {
        return store.withReadLock(() -> {
            // Mandatory pre-commit re-check: refuse to write/recreate cache dir if stage was removed!
            SourceRecord current = store.findByStageId(stageId).orElseThrow(() -> stageNotFoundException(stageId));
            if (!HashUtil.constantTimeEqualsHex(record.publicKeyFingerprint(), current.publicKeyFingerprint())) {
                throw new RpcException(
                        RpcErrorCode.SIGNATURE_INVALID,
                        "Trusted key rotated concurrently during stage refresh for '" + stageId + "'"
                );
            }

            Path stageDir = resolveStageCacheDir(stageId);
            Path assetsDir = resolveContainedSubdir(stageDir, DIR_ASSETS);
            try {
                Files.createDirectories(assetsDir);

                // 1. Atomically install all newly downloaded assets into assets/<sha256>.<ext>
                Map<String, ResolvedAsset> resolvedByKey = new LinkedHashMap<>();
                Map<String, CachedAssetMeta> activeAssetsByUrl = new LinkedHashMap<>();
                Set<String> keepAssetFiles = new LinkedHashSet<>();

                for (Map.Entry<String, AssetMaterial> entry : assetOutcome.materialsByKey().entrySet()) {
                    AssetMaterial mat = entry.getValue();
                    String fileName = mat.meta().sha256() + "." + mat.meta().format();
                    Path targetAsset = resolveContainedFile(assetsDir, fileName);
                    if (mat.stagedTempFile() != null) {
                        copyFileAtomically(assetsDir, mat.stagedTempFile(), targetAsset);
                    }
                    keepAssetFiles.add(fileName);
                    activeAssetsByUrl.put(mat.meta().url(), mat.meta());
                    resolvedByKey.put(entry.getKey(), toResolvedAsset(mat.meta(), targetAsset));
                }

                // 2. Atomically replace stage.json, stage.json.sig, then meta.json
                Path stageFile = resolveContainedFile(stageDir, FILE_STAGE_JSON);
                Path sigFile = resolveContainedFile(stageDir, FILE_STAGE_SIG);
                Path metaFile = resolveContainedFile(stageDir, FILE_META);

                writeBytesAtomically(stageDir, stageFile, rawStageBytes);
                writeBytesAtomically(stageDir, sigFile, rawSigBytes);

                CacheMeta nextMeta = new CacheMeta(
                        META_SCHEMA_VERSION,
                        stageId,
                        record.packId(),
                        record.publicKeyFingerprint(),
                        stageUri.toASCIIString(),
                        META_STATUS_ACTIVE,
                        manifest.revision(),
                        manifestSha256,
                        manifest.revision(),
                        manifestSha256,
                        manifest.themeColor(),
                        etag,
                        lastModified,
                        fetchedAt,
                        activeAssetsByUrl
                );
                writeBytesAtomically(stageDir, metaFile, serializeMeta(nextMeta));

                // 3. Sweep orphan assets and leftover .tmp files ONLY after meta.json commit succeeds
                sweepOrphanAssets(assetsDir, keepAssetFiles);

                ResolvedAsset logo = manifest.logo() != null
                        ? resolvedByKey.get(assetDedupKey(manifest.logo(), StageAssetValidator.MAX_LOGO_BYTES))
                        : null;
                List<ResolvedAsset> backgrounds = new ArrayList<>(manifest.backgrounds().size());
                for (StageManifest.AssetRef bg : manifest.backgrounds()) {
                    backgrounds.add(resolvedByKey.get(assetDedupKey(bg, StageAssetValidator.MAX_BACKGROUND_BYTES)));
                }

                FallbackChangelog fallback = readFallbackChangelogQuietly(stageDir);
                return buildActiveResponse(
                        stageId,
                        record,
                        stageUri,
                        responseStatus,
                        false,
                        null,
                        manifest,
                        manifestSha256,
                        etag,
                        fetchedAt,
                        logo,
                        backgrounds,
                        fallback
                );
            } catch (IOException e) {
                throw new RpcException(
                        RpcErrorCode.IO_ERROR,
                        "Failed to commit stage cache for '" + stageId + "': " + e.getMessage(),
                        e
                );
            }
        });
    }

    private JsonObject commitNotFoundAndBuildResponse(
            String stageId,
            SourceRecord record,
            URI stageUri,
            CacheMeta previousMeta,
            String fetchedAt
    ) {
        return store.withReadLock(() -> {
            SourceRecord current = store.findByStageId(stageId).orElseThrow(() -> stageNotFoundException(stageId));
            if (!HashUtil.constantTimeEqualsHex(record.publicKeyFingerprint(), current.publicKeyFingerprint())) {
                throw new RpcException(
                        RpcErrorCode.SIGNATURE_INVALID,
                        "Trusted key rotated concurrently during stage refresh for '" + stageId + "'"
                );
            }
            Path stageDir = resolveStageCacheDir(stageId);
            try {
                Files.createDirectories(stageDir);

                Long preservedLastRev = previousMeta != null ? previousMeta.lastRevision() : null;
                String preservedLastSha = previousMeta != null ? previousMeta.lastManifestSha256() : null;

                CacheMeta notFoundMeta = new CacheMeta(
                        META_SCHEMA_VERSION,
                        stageId,
                        record.packId(),
                        record.publicKeyFingerprint(),
                        stageUri.toASCIIString(),
                        META_STATUS_NOT_FOUND,
                        preservedLastRev,
                        preservedLastSha,
                        null,
                        null,
                        null,
                        null,
                        null,
                        fetchedAt,
                        Map.of()
                );
                Path metaFile = resolveContainedFile(stageDir, FILE_META);
                writeBytesAtomically(stageDir, metaFile, serializeMeta(notFoundMeta));

                // Clean obsolete stage.json / stage.json.sig / assets while keeping meta.json & fallback-changelog.json
                Files.deleteIfExists(resolveContainedFile(stageDir, FILE_STAGE_JSON));
                Files.deleteIfExists(resolveContainedFile(stageDir, FILE_STAGE_SIG));
                Path assetsDir = resolveContainedSubdir(stageDir, DIR_ASSETS);
                if (Files.isDirectory(assetsDir)) {
                    sweepOrphanAssets(assetsDir, Set.of());
                }

                FallbackChangelog fallback = readFallbackChangelogQuietly(stageDir);
                return buildNotFoundResponse(stageId, record, stageUri, fetchedAt, fallback);
            } catch (IOException e) {
                throw new RpcException(
                        RpcErrorCode.IO_ERROR,
                        "Failed to persist NOT_FOUND stage metadata for '" + stageId + "': " + e.getMessage(),
                        e
                );
            }
        });
    }

    private JsonObject handleNetworkFailureWithStaleFallback(
            String stageId,
            SourceRecord record,
            URI stageUri,
            PublicKey pinnedKey,
            CacheMeta initialMeta,
            RpcException networkError
    ) {
        if (initialMeta == null || !META_STATUS_ACTIVE.equals(initialMeta.status())) {
            throw networkError;
        }
        return store.withReadLock(() -> {
            if (store.findByStageId(stageId).isEmpty()) {
                throw stageNotFoundException(stageId);
            }
            Path stageDir = resolveStageCacheDir(stageId);
            // Re-verify cached manifest, signature, and all local assets strictly before serving STALE_OFFLINE.
            // Any integrity/tampering failure propagates as an RPC error (NEVER silently served as STALE_OFFLINE).
            VerifiedLocalCache verified = verifyCompleteLocalCacheStrict(stageDir, initialMeta, pinnedKey, record.packId());
            FallbackChangelog fallback = readFallbackChangelogQuietly(stageDir);
            return buildActiveResponse(
                    stageId,
                    record,
                    stageUri,
                    STATUS_STALE_OFFLINE,
                    true,
                    buildErrorObject(networkError),
                    verified.manifest(),
                    verified.manifestSha256(),
                    initialMeta.etag(),
                    initialMeta.fetchedAt(),
                    verified.resolvedLogo(),
                    verified.resolvedBackgrounds(),
                    fallback
            );
        });
    }

    private record AssetNeed(
            String dedupKey,
            StageManifest.AssetRef ref,
            long maxBytes,
            String label
    ) {
    }

    private record StagedAsset(
            String url,
            Path tempFile,
            StageAssetValidator.ValidatedImage validated,
            String etag,
            String lastModified
    ) {
    }

    private record AssetMaterial(
            CachedAssetMeta meta,
            Path stagedTempFile
    ) {
    }

    private record AssetResolutionOutcome(
            Map<String, AssetMaterial> materialsByKey,
            boolean anyAssetChanged
    ) {
    }

    private AssetResolutionOutcome resolveAndDownloadAllAssets(
            String stageId,
            StageManifest manifest,
            CacheMeta previousMeta,
            String policy,
            HttpClient client,
            int timeoutMs,
            Path dlTempDir
    ) {
        List<AssetNeed> needs = collectUniqueAssetNeeds(manifest);
        Map<String, AssetMaterial> materials = new LinkedHashMap<>();
        boolean anyChanged = false;

        for (AssetNeed need : needs) {
            // 1. Content-addressed zero-network dedup by explicit AssetRef.sha256
            if (need.ref().sha256() != null) {
                Optional<CachedAssetMeta> reused = tryReuseExistingAssetBySha256(
                        stageId,
                        need.ref().url(),
                        need.ref().sha256(),
                        need.maxBytes(),
                        need.label(),
                        previousMeta
                );
                if (reused.isPresent()) {
                    materials.put(need.dedupKey(), new AssetMaterial(reused.get(), null));
                    continue;
                }
            }

            // 2. Conditional ETag / Last-Modified request when policy=conditional and local asset exists
            CachedAssetMeta prevByUrl = (POLICY_CONDITIONAL.equals(policy) && previousMeta != null)
                    ? previousMeta.assets().get(need.ref().url())
                    : null;
            boolean hasValidLocalForPrev = prevByUrl != null && localAssetExists(stageId, prevByUrl);
            String assetEtag = hasValidLocalForPrev ? prevByUrl.etag() : null;
            String assetLastMod = hasValidLocalForPrev ? prevByUrl.lastModified() : null;

            AssetFetchResult fetched = fetchAssetWithRedirects(
                    client,
                    need,
                    timeoutMs,
                    dlTempDir,
                    assetEtag,
                    assetLastMod
            );

            if (fetched.notModified304()) {
                // Re-verify existing local file on asset 304
                CachedAssetMeta verifiedLocal = verifyExistingLocalAsset(
                        stageId,
                        prevByUrl,
                        need.ref().sha256(),
                        need.maxBytes(),
                        need.label(),
                        fetched.etag() != null ? fetched.etag() : prevByUrl.etag(),
                        fetched.lastModified() != null ? fetched.lastModified() : prevByUrl.lastModified()
                );
                materials.put(need.dedupKey(), new AssetMaterial(verifiedLocal, null));
            } else {
                StagedAsset staged = fetched.staged();
                CachedAssetMeta newMeta = new CachedAssetMeta(
                        staged.url(),
                        staged.validated().sha256(),
                        staged.validated().format().extension(),
                        staged.validated().width(),
                        staged.validated().height(),
                        staged.validated().sizeBytes(),
                        staged.etag(),
                        staged.lastModified()
                );
                CachedAssetMeta prior = previousMeta != null ? previousMeta.assets().get(staged.url()) : null;
                if (prior == null || !HashUtil.constantTimeEqualsHex(prior.sha256(), newMeta.sha256())) {
                    anyChanged = true;
                }
                materials.put(need.dedupKey(), new AssetMaterial(newMeta, staged.tempFile()));
            }
        }

        return new AssetResolutionOutcome(materials, anyChanged);
    }

    private Optional<CachedAssetMeta> tryReuseExistingAssetBySha256(
            String stageId,
            String url,
            String expectedSha256,
            long maxBytes,
            String label,
            CacheMeta previousMeta
    ) {
        return store.withReadLock(() -> {
            Path stageDir = resolveStageCacheDir(stageId);
            Path assetsDir = resolveContainedSubdir(stageDir, DIR_ASSETS);
            if (!Files.isDirectory(assetsDir)) {
                return Optional.empty();
            }
            for (StageAssetValidator.ImageFormat fmt : StageAssetValidator.ImageFormat.values()) {
                Path candidate = resolveContainedFile(assetsDir, expectedSha256 + "." + fmt.extension());
                if (Files.isRegularFile(candidate) && !Files.isSymbolicLink(candidate)) {
                    StageAssetValidator.ValidatedImage validated = StageAssetValidator.validateExistingFile(
                            candidate,
                            maxBytes,
                            expectedSha256,
                            label
                    );
                    CachedAssetMeta prev = previousMeta != null ? previousMeta.assets().get(url) : null;
                    return Optional.of(new CachedAssetMeta(
                            url,
                            validated.sha256(),
                            validated.format().extension(),
                            validated.width(),
                            validated.height(),
                            validated.sizeBytes(),
                            prev != null ? prev.etag() : null,
                            prev != null ? prev.lastModified() : null
                    ));
                }
            }
            return Optional.empty();
        });
    }

    private boolean localAssetExists(String stageId, CachedAssetMeta assetMeta) {
        return store.withReadLock(() -> {
            Path assetsDir = resolveContainedSubdir(resolveStageCacheDir(stageId), DIR_ASSETS);
            Path file = resolveContainedFile(assetsDir, assetMeta.sha256() + "." + assetMeta.format());
            return Files.isRegularFile(file) && !Files.isSymbolicLink(file);
        });
    }

    private CachedAssetMeta verifyExistingLocalAsset(
            String stageId,
            CachedAssetMeta prev,
            String manifestDeclaredSha256,
            long maxBytes,
            String label,
            String nextEtag,
            String nextLastMod
    ) {
        return store.withReadLock(() -> {
            Path assetsDir = resolveContainedSubdir(resolveStageCacheDir(stageId), DIR_ASSETS);
            Path file = resolveContainedFile(assetsDir, prev.sha256() + "." + prev.format());
            String expectedHash = manifestDeclaredSha256 != null ? manifestDeclaredSha256 : prev.sha256();
            StageAssetValidator.ValidatedImage validated = StageAssetValidator.validateExistingFile(
                    file,
                    maxBytes,
                    expectedHash,
                    label
            );
            return new CachedAssetMeta(
                    prev.url(),
                    validated.sha256(),
                    validated.format().extension(),
                    validated.width(),
                    validated.height(),
                    validated.sizeBytes(),
                    nextEtag,
                    nextLastMod
            );
        });
    }

    private record VerifiedLocalCache(
            StageManifest manifest,
            String manifestSha256,
            ResolvedAsset resolvedLogo,
            List<ResolvedAsset> resolvedBackgrounds
    ) {
    }

    private record LocalManifestCheck(
            StageManifest manifest,
            String manifestSha256,
            Map<String, ResolvedAsset> existingResolved,
            List<AssetNeed> missingAssets
    ) {
    }

    private VerifiedLocalCache verifyCompleteLocalCacheStrict(
            Path stageDir,
            CacheMeta meta,
            PublicKey pinnedKey,
            String expectedPackId
    ) {
        LocalManifestCheck check = verifyLocalManifestAndInspectAssets(stageDir, meta, pinnedKey, expectedPackId);
        if (!check.missingAssets().isEmpty()) {
            AssetNeed firstMissing = check.missingAssets().get(0);
            throw new RpcException(
                    RpcErrorCode.STAGE_ASSET_INVALID,
                    "Cached stage asset is missing on disk: " + firstMissing.label()
            );
        }
        StageManifest manifest = check.manifest();
        ResolvedAsset logo = manifest.logo() != null
                ? check.existingResolved().get(assetDedupKey(manifest.logo(), StageAssetValidator.MAX_LOGO_BYTES))
                : null;
        List<ResolvedAsset> backgrounds = new ArrayList<>(manifest.backgrounds().size());
        for (StageManifest.AssetRef bg : manifest.backgrounds()) {
            backgrounds.add(check.existingResolved().get(assetDedupKey(bg, StageAssetValidator.MAX_BACKGROUND_BYTES)));
        }
        return new VerifiedLocalCache(manifest, check.manifestSha256(), logo, backgrounds);
    }

    private LocalManifestCheck verifyLocalManifestAndInspectAssets(
            Path stageDir,
            CacheMeta meta,
            PublicKey pinnedKey,
            String expectedPackId
    ) {
        Path stageFile = resolveContainedFile(stageDir, FILE_STAGE_JSON);
        Path sigFile = resolveContainedFile(stageDir, FILE_STAGE_SIG);
        if (!Files.isRegularFile(stageFile) || Files.isSymbolicLink(stageFile)) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, "Cached stage.json is missing or invalid");
        }
        if (!Files.isRegularFile(sigFile) || Files.isSymbolicLink(sigFile)) {
            throw new RpcException(RpcErrorCode.SIGNATURE_INVALID, "Cached stage.json.sig is missing or invalid");
        }

        byte[] rawStageBytes;
        byte[] rawSigBytes;
        try {
            long stageSize = Files.size(stageFile);
            if (stageSize > StageAssetValidator.MAX_STAGE_JSON_BYTES) {
                throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, "Cached stage.json exceeds 512 KB limit");
            }
            long sigSize = Files.size(sigFile);
            if (sigSize > StageAssetValidator.MAX_STAGE_SIG_BYTES) {
                throw new RpcException(RpcErrorCode.SIGNATURE_INVALID, "Cached stage.json.sig exceeds 1 KB limit");
            }
            rawStageBytes = Files.readAllBytes(stageFile);
            rawSigBytes = Files.readAllBytes(sigFile);
        } catch (IOException e) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Failed to read cached stage files: " + e.getMessage(), e);
        }

        String actualSha256 = HashUtil.sha256Hex(rawStageBytes);
        String sigText = new String(rawSigBytes, StandardCharsets.UTF_8).trim();

        // Always re-verify Ed25519 signature over cached raw bytes first
        StageManifestParser.VerifiedStageManifest verified = StageManifestParser.verifyAndParse(
                rawStageBytes,
                sigText,
                pinnedKey,
                expectedPackId
        );

        // Also enforce SHA-256 consistency against meta.json
        if (meta.manifestSha256() != null && !HashUtil.constantTimeEqualsHex(meta.manifestSha256(), actualSha256)) {
            throw new RpcException(
                    RpcErrorCode.SIGNATURE_INVALID,
                    "Cached stage.json SHA-256 does not match meta.json (possible local tampering)"
            );
        }

        StageManifest manifest = verified.manifest();
        Path assetsDir = resolveContainedSubdir(stageDir, DIR_ASSETS);
        List<AssetNeed> needs = collectUniqueAssetNeeds(manifest);
        Map<String, ResolvedAsset> existingResolved = new LinkedHashMap<>();
        List<AssetNeed> missingAssets = new ArrayList<>();

        for (AssetNeed need : needs) {
            CachedAssetMeta cam = meta.assets().get(need.ref().url());
            Path expectedFile = null;
            String expectedSha = need.ref().sha256();
            if (cam != null) {
                if (expectedSha != null && !HashUtil.constantTimeEqualsHex(expectedSha, cam.sha256())) {
                    throw new RpcException(
                            RpcErrorCode.STAGE_ASSET_HASH_MISMATCH,
                            "Cached metadata SHA-256 mismatch for " + need.label()
                    );
                }
                expectedSha = cam.sha256();
                expectedFile = resolveContainedFile(assetsDir, cam.sha256() + "." + cam.format());
            } else if (expectedSha != null) {
                for (StageAssetValidator.ImageFormat fmt : StageAssetValidator.ImageFormat.values()) {
                    Path probe = resolveContainedFile(assetsDir, expectedSha + "." + fmt.extension());
                    if (Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
                        expectedFile = probe;
                        break;
                    }
                }
            }

            if (expectedFile == null || !Files.exists(expectedFile, LinkOption.NOFOLLOW_LINKS)) {
                missingAssets.add(need);
                continue;
            }

            // Local file exists: strictly re-verify size, SHA-256, magic bytes, and dimensions!
            StageAssetValidator.ValidatedImage validated = StageAssetValidator.validateExistingFile(
                    expectedFile,
                    need.maxBytes(),
                    expectedSha,
                    need.label()
            );
            CachedAssetMeta verifiedMeta = new CachedAssetMeta(
                    need.ref().url(),
                    validated.sha256(),
                    validated.format().extension(),
                    validated.width(),
                    validated.height(),
                    validated.sizeBytes(),
                    cam != null ? cam.etag() : null,
                    cam != null ? cam.lastModified() : null
            );
            existingResolved.put(need.dedupKey(), toResolvedAsset(verifiedMeta, expectedFile));
        }

        return new LocalManifestCheck(manifest, actualSha256, existingResolved, missingAssets);
    }

    private static List<AssetNeed> collectUniqueAssetNeeds(StageManifest manifest) {
        Map<String, AssetNeed> map = new LinkedHashMap<>();
        if (manifest.logo() != null) {
            String key = assetDedupKey(manifest.logo(), StageAssetValidator.MAX_LOGO_BYTES);
            map.putIfAbsent(key, new AssetNeed(key, manifest.logo(), StageAssetValidator.MAX_LOGO_BYTES, "logo"));
        }
        List<StageManifest.AssetRef> bgs = manifest.backgrounds();
        for (int i = 0; i < bgs.size(); i++) {
            StageManifest.AssetRef bg = bgs.get(i);
            String key = assetDedupKey(bg, StageAssetValidator.MAX_BACKGROUND_BYTES);
            map.putIfAbsent(key, new AssetNeed(key, bg, StageAssetValidator.MAX_BACKGROUND_BYTES, "backgrounds[" + i + "]"));
        }
        return new ArrayList<>(map.values());
    }

    private static String assetDedupKey(StageManifest.AssetRef ref, long maxBytes) {
        return maxBytes + "|" + ref.url() + "|" + (ref.sha256() == null ? "" : ref.sha256());
    }

    private record HttpFetchBytesResult(
            int statusCode,
            byte[] bytes,
            String etag,
            String lastModified
    ) {
    }

    private static HttpFetchBytesResult fetchBytesWithRedirects(
            HttpClient client,
            URI initialUri,
            int maxBytes,
            RpcErrorCode tooLargeError,
            String label,
            int timeoutMs,
            String ifNoneMatch,
            String ifModifiedSince,
            boolean allow304And404,
            boolean treatNotFoundAsSignatureInvalid
    ) {
        URI currentUri = initialUri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(currentUri)
                    .GET()
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("User-Agent", USER_AGENT);
            if (ifNoneMatch != null && !ifNoneMatch.isBlank()) {
                reqBuilder.header("If-None-Match", ifNoneMatch);
            }
            if (ifModifiedSince != null && !ifModifiedSince.isBlank()) {
                reqBuilder.header("If-Modified-Since", ifModifiedSince);
            }
            if ((ifNoneMatch == null || ifNoneMatch.isBlank())
                    && (ifModifiedSince == null || ifModifiedSince.isBlank())) {
                reqBuilder.header("Cache-Control", "no-cache");
            }

            HttpResponse<InputStream> response = sendHttp(client, reqBuilder.build(), currentUri, label);
            int status = response.statusCode();

            if (isRedirectStatus(status)) {
                currentUri = resolveNextRedirectUri(currentUri, response, hop, label);
                continue;
            }

            String respEtag = response.headers().firstValue("ETag").orElse(null);
            String respLastMod = response.headers().firstValue("Last-Modified").orElse(null);

            if (allow304And404 && (status == 304 || status == 404)) {
                closeQuietly(response.body());
                return new HttpFetchBytesResult(status, null, respEtag, respLastMod);
            }

            if (treatNotFoundAsSignatureInvalid && (status == 404 || status == 410)) {
                closeQuietly(response.body());
                throw new RpcException(
                        RpcErrorCode.SIGNATURE_INVALID,
                        "Missing signature file " + label + " (HTTP " + status + ") at " + currentUri
                );
            }

            if (status < 200 || status >= 300) {
                closeQuietly(response.body());
                JsonObject details = new JsonObject();
                details.addProperty("http_status", status);
                details.addProperty("url", currentUri.toASCIIString());
                throw new RpcException(
                        RpcErrorCode.NETWORK_ERROR,
                        "HTTP " + status + " while fetching " + label + " from " + currentUri,
                        details
                );
            }

            try (InputStream in = response.body()) {
                byte[] payload = StageAssetValidator.readBoundedBytes(in, maxBytes, tooLargeError, label);
                return new HttpFetchBytesResult(status, payload, respEtag, respLastMod);
            } catch (IOException e) {
                throw new RpcException(
                        RpcErrorCode.NETWORK_ERROR,
                        "Error reading " + label + " from " + currentUri + ": " + e.getMessage(),
                        e
                );
            }
        }
        throw new RpcException(RpcErrorCode.NETWORK_ERROR, "Redirect loop aborted while fetching " + label);
    }

    private record AssetFetchResult(
            boolean notModified304,
            StagedAsset staged,
            String etag,
            String lastModified
    ) {
    }

    private static StagedAsset fetchAssetFresh(
            HttpClient client,
            AssetNeed need,
            int timeoutMs,
            Path dlTempDir
    ) {
        AssetFetchResult res = fetchAssetWithRedirects(client, need, timeoutMs, dlTempDir, null, null);
        if (res.notModified304() || res.staged() == null) {
            throw new RpcException(
                    RpcErrorCode.NETWORK_ERROR,
                    "Unexpected HTTP 304 when backfilling missing asset " + need.label()
            );
        }
        return res.staged();
    }

    private static AssetFetchResult fetchAssetWithRedirects(
            HttpClient client,
            AssetNeed need,
            int timeoutMs,
            Path dlTempDir,
            String ifNoneMatch,
            String ifModifiedSince
    ) {
        URI currentUri = need.ref().uri();
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(currentUri)
                    .GET()
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("User-Agent", USER_AGENT);
            if (ifNoneMatch != null && !ifNoneMatch.isBlank()) {
                reqBuilder.header("If-None-Match", ifNoneMatch);
            }
            if (ifModifiedSince != null && !ifModifiedSince.isBlank()) {
                reqBuilder.header("If-Modified-Since", ifModifiedSince);
            }

            HttpResponse<InputStream> response = sendHttp(client, reqBuilder.build(), currentUri, need.label());
            int status = response.statusCode();

            if (isRedirectStatus(status)) {
                currentUri = resolveNextRedirectUri(currentUri, response, hop, need.label());
                continue;
            }

            String respEtag = response.headers().firstValue("ETag").orElse(null);
            String respLastMod = response.headers().firstValue("Last-Modified").orElse(null);

            if (status == 304 && ((ifNoneMatch != null && !ifNoneMatch.isBlank())
                    || (ifModifiedSince != null && !ifModifiedSince.isBlank()))) {
                closeQuietly(response.body());
                return new AssetFetchResult(true, null, respEtag, respLastMod);
            }

            if (status < 200 || status >= 300) {
                closeQuietly(response.body());
                JsonObject details = new JsonObject();
                details.addProperty("http_status", status);
                details.addProperty("url", currentUri.toASCIIString());
                throw new RpcException(
                        RpcErrorCode.NETWORK_ERROR,
                        "HTTP " + status + " while fetching " + need.label() + " from " + currentUri,
                        details
                );
            }

            Path tempDest = dlTempDir.resolve("asset-" + UUID.randomUUID() + ".tmp");
            try (InputStream in = response.body()) {
                StageAssetValidator.ValidatedImage validated = StageAssetValidator.streamAndValidateToFile(
                        in,
                        tempDest,
                        need.maxBytes(),
                        need.ref().sha256(),
                        need.label()
                );
                StagedAsset staged = new StagedAsset(need.ref().url(), tempDest, validated, respEtag, respLastMod);
                return new AssetFetchResult(false, staged, respEtag, respLastMod);
            } catch (IOException e) {
                throw new RpcException(
                        RpcErrorCode.NETWORK_ERROR,
                        "Error reading " + need.label() + " from " + currentUri + ": " + e.getMessage(),
                        e
                );
            }
        }
        throw new RpcException(RpcErrorCode.NETWORK_ERROR, "Redirect loop aborted while fetching " + need.label());
    }

    private static HttpResponse<InputStream> sendHttp(
            HttpClient client,
            HttpRequest request,
            URI currentUri,
            String label
    ) {
        try {
            return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RpcException(
                    RpcErrorCode.NETWORK_ERROR,
                    "Interrupted while fetching " + label + " from " + currentUri,
                    e
            );
        } catch (IOException e) {
            throw new RpcException(
                    RpcErrorCode.NETWORK_ERROR,
                    "Network error fetching " + label + " from " + currentUri + ": " + e.getMessage(),
                    e
            );
        }
    }

    private static boolean isRedirectStatus(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static URI resolveNextRedirectUri(
            URI currentUri,
            HttpResponse<InputStream> response,
            int hop,
            String label
    ) {
        String location = response.headers().firstValue("Location").orElse(null);
        closeQuietly(response.body());
        if (location == null || location.isBlank()) {
            throw new RpcException(
                    RpcErrorCode.NETWORK_ERROR,
                    "HTTP " + response.statusCode() + " redirect missing Location header while fetching " + label
            );
        }
        if (hop >= MAX_REDIRECTS) {
            throw new RpcException(
                    RpcErrorCode.NETWORK_ERROR,
                    "Too many redirects (>" + MAX_REDIRECTS + ") while fetching " + label
            );
        }
        URI nextUri;
        try {
            nextUri = PackUrlEncoder.resolveRedirectLocation(currentUri, location);
            UrlValidator.rejectHttpsToHttpDowngrade(currentUri, nextUri);
        } catch (IllegalArgumentException | SecurityPolicyException e) {
            throw new RpcException(
                    RpcErrorCode.INVALID_URL,
                    "Redirect target rejected for " + label + ": " + e.getMessage(),
                    e
            );
        }
        return SourceValidators.validateSourceUrl(nextUri.toASCIIString(), label);
    }

    private CacheMeta loadOrInvalidateMetaForKey(String stageId, SourceRecord record) {
        return store.withReadLock(() -> {
            Path stageDir = resolveStageCacheDir(stageId);
            CacheMeta meta = readMetaQuietly(stageDir);
            if (meta == null) {
                return null;
            }
            if (!HashUtil.constantTimeEqualsHex(record.publicKeyFingerprint(), meta.publicKeyFingerprint())) {
                // Key fingerprint changed: invalidate old cache, ETag, and last_revision watermark
                deleteStagePresentationFilesOnly(stageDir);
                return null;
            }
            return meta;
        });
    }

    private static void deleteStagePresentationFilesOnly(Path stageDir) {
        try {
            Files.deleteIfExists(resolveContainedFile(stageDir, FILE_META));
            Files.deleteIfExists(resolveContainedFile(stageDir, FILE_STAGE_JSON));
            Files.deleteIfExists(resolveContainedFile(stageDir, FILE_STAGE_SIG));
            Path assetsDir = resolveContainedSubdir(stageDir, DIR_ASSETS);
            if (Files.isDirectory(assetsDir) && !Files.isSymbolicLink(assetsDir)) {
                sweepOrphanAssets(assetsDir, Set.of());
                Files.deleteIfExists(assetsDir);
            }
        } catch (IOException ignored) {
        }
    }

    private static void sweepOrphanAssets(Path assetsDir, Set<String> keepFileNames) {
        if (!Files.isDirectory(assetsDir) || Files.isSymbolicLink(assetsDir)) {
            return;
        }
        try (var stream = Files.list(assetsDir)) {
            for (Path entry : stream.toList()) {
                Path normalized = entry.toAbsolutePath().normalize();
                if (!normalized.startsWith(assetsDir) || normalized.equals(assetsDir)) {
                    continue;
                }
                String name = normalized.getFileName().toString();
                if (!keepFileNames.contains(name)) {
                    try {
                        Files.deleteIfExists(normalized);
                    } catch (IOException ignored) {
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private record ResolvedAsset(
            String url,
            String sha256,
            String format,
            int width,
            int height,
            long sizeBytes,
            String localPath
    ) {
        JsonObject toJsonObject() {
            JsonObject obj = new JsonObject();
            obj.addProperty("url", url);
            obj.addProperty("sha256", sha256);
            obj.addProperty("format", format);
            obj.addProperty("width", width);
            obj.addProperty("height", height);
            obj.addProperty("size_bytes", sizeBytes);
            obj.addProperty("local_path", localPath);
            return obj;
        }
    }

    private static ResolvedAsset toResolvedAsset(CachedAssetMeta meta, Path localFile) {
        return new ResolvedAsset(
                meta.url(),
                meta.sha256(),
                meta.format(),
                meta.width(),
                meta.height(),
                meta.sizeBytes(),
                localFile.toAbsolutePath().normalize().toString()
        );
    }

    private static JsonObject buildActiveResponse(
            String stageId,
            SourceRecord record,
            URI stageUri,
            String status,
            boolean stale,
            JsonObject refreshError,
            StageManifest manifest,
            String manifestSha256,
            String etag,
            String fetchedAt,
            ResolvedAsset logo,
            List<ResolvedAsset> backgrounds,
            FallbackChangelog fallbackChangelog
    ) {
        JsonObject result = new JsonObject();
        result.addProperty("stage_id", stageId);
        result.addProperty("status", status);
        result.addProperty("stale", stale);
        result.add("refresh_error", refreshError == null ? JsonNull.INSTANCE : refreshError);
        result.addProperty("stage_url", stageUri.toASCIIString());
        result.addProperty("revision", manifest.revision());
        result.addProperty("manifest_sha256", manifestSha256);
        addNullableString(result, "etag", etag);
        addNullableString(result, "fetched_at", fetchedAt);
        result.addProperty("display_name", manifest.displayName() != null ? manifest.displayName() : record.displayName());
        addNullableString(result, "updated_at", manifest.updatedAt());
        addNullableString(result, "server_address", manifest.serverAddress());
        addNullableString(result, "status_url", manifest.statusUrl());
        addNullableString(result, "quick_play_address", manifest.quickPlayAddress());

        String announcementsSource;
        JsonArray announcementsArr = new JsonArray();
        if (!manifest.announcements().isEmpty()) {
            announcementsSource = ANNOUNCEMENTS_SOURCE_STAGE;
            for (StageManifest.Announcement ann : manifest.announcements()) {
                JsonObject ao = new JsonObject();
                ao.addProperty("id", ann.id());
                ao.addProperty("title", ann.title());
                ao.addProperty("body_markdown", ann.bodyMarkdown());
                addNullableString(ao, "date", ann.date());
                ao.addProperty("pinned", ann.pinned());
                announcementsArr.add(ao);
            }
        } else if (fallbackChangelog != null) {
            announcementsSource = ANNOUNCEMENTS_SOURCE_RELEASE_CHANGELOG;
            announcementsArr.add(toSyntheticAnnouncementJson(fallbackChangelog));
        } else {
            announcementsSource = ANNOUNCEMENTS_SOURCE_NONE;
        }
        result.addProperty("announcements_source", announcementsSource);

        JsonObject presentation = new JsonObject();
        addNullableString(presentation, "theme_color", manifest.themeColor());
        presentation.add("logo", logo == null ? JsonNull.INSTANCE : logo.toJsonObject());
        JsonArray bgArr = new JsonArray();
        for (ResolvedAsset bg : backgrounds) {
            bgArr.add(bg.toJsonObject());
        }
        presentation.add("backgrounds", bgArr);
        presentation.addProperty("background_interval_ms", manifest.backgroundIntervalMs());
        presentation.add("announcements", announcementsArr);
        JsonArray linksArr = new JsonArray();
        for (StageManifest.Link link : manifest.links()) {
            JsonObject lo = new JsonObject();
            lo.addProperty("label", link.label());
            lo.addProperty("url", link.url());
            lo.addProperty("icon", link.icon());
            linksArr.add(lo);
        }
        presentation.add("links", linksArr);
        result.add("presentation", presentation);
        return result;
    }

    private static JsonObject buildNotFoundResponse(
            String stageId,
            SourceRecord record,
            URI stageUri,
            String fetchedAt,
            FallbackChangelog fallbackChangelog
    ) {
        JsonObject result = new JsonObject();
        result.addProperty("stage_id", stageId);
        result.addProperty("status", STATUS_NOT_FOUND);
        result.addProperty("stale", false);
        result.add("refresh_error", JsonNull.INSTANCE);
        result.addProperty("stage_url", stageUri.toASCIIString());
        result.add("revision", JsonNull.INSTANCE);
        result.add("manifest_sha256", JsonNull.INSTANCE);
        result.add("etag", JsonNull.INSTANCE);
        addNullableString(result, "fetched_at", fetchedAt);
        result.addProperty("display_name", record.displayName());
        result.add("updated_at", JsonNull.INSTANCE);
        result.add("server_address", JsonNull.INSTANCE);
        result.add("status_url", JsonNull.INSTANCE);
        result.add("quick_play_address", JsonNull.INSTANCE);

        String announcementsSource;
        JsonArray announcementsArr = new JsonArray();
        if (fallbackChangelog != null) {
            announcementsSource = ANNOUNCEMENTS_SOURCE_RELEASE_CHANGELOG;
            announcementsArr.add(toSyntheticAnnouncementJson(fallbackChangelog));
        } else {
            announcementsSource = ANNOUNCEMENTS_SOURCE_NONE;
        }
        result.addProperty("announcements_source", announcementsSource);

        JsonObject presentation = new JsonObject();
        presentation.add("theme_color", JsonNull.INSTANCE);
        presentation.add("logo", JsonNull.INSTANCE);
        presentation.add("backgrounds", new JsonArray());
        presentation.addProperty("background_interval_ms", StageManifestParser.DEFAULT_BACKGROUND_INTERVAL_MS);
        presentation.add("announcements", announcementsArr);
        presentation.add("links", new JsonArray());
        result.add("presentation", presentation);
        return result;
    }

    private static JsonObject toSyntheticAnnouncementJson(FallbackChangelog fallback) {
        JsonObject ao = new JsonObject();
        ao.addProperty("id", "release-changelog-" + fallback.version());
        ao.addProperty("title", fallback.title() != null && !fallback.title().isBlank()
                ? fallback.title()
                : "Release " + fallback.version());
        ao.addProperty("body_markdown", fallback.bodyMarkdown());
        addNullableString(ao, "date", fallback.publishedAt());
        ao.addProperty("pinned", false);
        return ao;
    }

    private static FallbackChangelog extractFallbackChangelog(ReleaseManifest manifest, String updatedAt) {
        Optional<AnnouncementContent> annOpt = manifest.announcement();
        if (annOpt.isEmpty()) {
            return null;
        }
        AnnouncementContent ann = annOpt.get();
        String title = ann.titleFor("zh_cn").filter(s -> !s.isBlank()).orElse(null);
        String body = ann.bodyFor("zh_cn").filter(s -> !s.isBlank()).orElse(null);
        if (body == null && title == null) {
            return null;
        }
        String effectiveBody = body != null ? body : title;
        String effectiveTitle = title != null ? title : ("Release " + manifest.version());
        return new FallbackChangelog(
                FALLBACK_CHANGELOG_SCHEMA_VERSION,
                manifest.version(),
                effectiveTitle,
                effectiveBody,
                manifest.publishedRaw(),
                updatedAt
        );
    }

    private record FallbackChangelog(
            int schemaVersion,
            String version,
            String title,
            String bodyMarkdown,
            String publishedAt,
            String updatedAt
    ) {
    }

    private static byte[] serializeFallbackChangelog(FallbackChangelog fc) {
        JsonObject obj = new JsonObject();
        obj.addProperty("schema_version", fc.schemaVersion());
        obj.addProperty("version", fc.version());
        addNullableString(obj, "title", fc.title());
        obj.addProperty("body_markdown", fc.bodyMarkdown());
        addNullableString(obj, "published_at", fc.publishedAt());
        addNullableString(obj, "updated_at", fc.updatedAt());
        return (PRETTY_GSON.toJson(obj) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static FallbackChangelog readFallbackChangelogQuietly(Path stageDir) {
        Path file = resolveContainedFile(stageDir, FILE_FALLBACK_CHANGELOG);
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
            return null;
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            return parseFallbackChangelogQuietly(bytes);
        } catch (IOException e) {
            return null;
        }
    }

    private static FallbackChangelog parseFallbackChangelogQuietly(byte[] bytes) {
        try {
            JsonElement el = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8));
            if (!el.isJsonObject()) {
                return null;
            }
            JsonObject obj = el.getAsJsonObject();
            int sv = obj.has("schema_version") && obj.get("schema_version").isJsonPrimitive()
                    ? obj.get("schema_version").getAsInt()
                    : -1;
            if (sv != FALLBACK_CHANGELOG_SCHEMA_VERSION) {
                return null;
            }
            String version = getNullableString(obj, "version");
            String title = getNullableString(obj, "title");
            String body = getNullableString(obj, "body_markdown");
            String publishedAt = getNullableString(obj, "published_at");
            String updatedAt = getNullableString(obj, "updated_at");
            if (version == null || version.isBlank() || body == null || body.isBlank()) {
                return null;
            }
            return new FallbackChangelog(sv, version, title, body, publishedAt, updatedAt);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private record CachedAssetMeta(
            String url,
            String sha256,
            String format,
            int width,
            int height,
            long sizeBytes,
            String etag,
            String lastModified
    ) {
    }

    private record CacheMeta(
            int schemaVersion,
            String stageId,
            String packId,
            String publicKeyFingerprint,
            String stageUrl,
            String status,
            Long lastRevision,
            String lastManifestSha256,
            Long activeRevision,
            String manifestSha256,
            String themeColor,
            String etag,
            String lastModified,
            String fetchedAt,
            Map<String, CachedAssetMeta> assets
    ) {
    }

    private static byte[] serializeMeta(CacheMeta meta) {
        JsonObject root = new JsonObject();
        root.addProperty("schema_version", meta.schemaVersion());
        root.addProperty("stage_id", meta.stageId());
        root.addProperty("pack_id", meta.packId());
        root.addProperty("public_key_fingerprint", meta.publicKeyFingerprint());
        addNullableString(root, "stage_url", meta.stageUrl());
        root.addProperty("status", meta.status());
        addNullableLong(root, "last_revision", meta.lastRevision());
        addNullableString(root, "last_manifest_sha256", meta.lastManifestSha256());
        addNullableLong(root, "active_revision", meta.activeRevision());
        addNullableString(root, "manifest_sha256", meta.manifestSha256());
        addNullableString(root, "theme_color", meta.themeColor());
        addNullableString(root, "etag", meta.etag());
        addNullableString(root, "last_modified", meta.lastModified());
        addNullableString(root, "fetched_at", meta.fetchedAt());

        JsonObject assetsObj = new JsonObject();
        for (Map.Entry<String, CachedAssetMeta> entry : meta.assets().entrySet()) {
            CachedAssetMeta cam = entry.getValue();
            if (cam == null) {
                continue;
            }
            JsonObject ao = new JsonObject();
            ao.addProperty("url", cam.url());
            ao.addProperty("sha256", cam.sha256());
            ao.addProperty("format", cam.format());
            ao.addProperty("width", cam.width());
            ao.addProperty("height", cam.height());
            ao.addProperty("size_bytes", cam.sizeBytes());
            addNullableString(ao, "etag", cam.etag());
            addNullableString(ao, "last_modified", cam.lastModified());
            assetsObj.add(entry.getKey(), ao);
        }
        root.add("assets", assetsObj);
        return (PRETTY_GSON.toJson(root) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static CacheMeta readMetaQuietly(Path stageDir) {
        Path metaFile = resolveContainedFile(stageDir, FILE_META);
        if (!Files.isRegularFile(metaFile) || Files.isSymbolicLink(metaFile)) {
            return null;
        }
        try {
            String raw = Files.readString(metaFile, StandardCharsets.UTF_8);
            JsonElement parsed = JsonParser.parseString(raw);
            if (!parsed.isJsonObject()) {
                return null;
            }
            JsonObject obj = parsed.getAsJsonObject();
            int sv = obj.has("schema_version") && obj.get("schema_version").isJsonPrimitive()
                    ? obj.get("schema_version").getAsInt()
                    : -1;
            if (sv != META_SCHEMA_VERSION) {
                return null;
            }
            String stageId = getNullableString(obj, "stage_id");
            String packId = getNullableString(obj, "pack_id");
            String pubFp = getNullableString(obj, "public_key_fingerprint");
            String stageUrl = getNullableString(obj, "stage_url");
            String status = getNullableString(obj, "status");
            if (stageId == null || packId == null || pubFp == null || !HashUtil.isValidSha256Hex(pubFp) || status == null) {
                return null;
            }
            Long lastRev = getNullableLong(obj, "last_revision");
            String lastSha = getNullableString(obj, "last_manifest_sha256");
            Long activeRev = getNullableLong(obj, "active_revision");
            String manifestSha = getNullableString(obj, "manifest_sha256");
            String themeColor = getNullableString(obj, "theme_color");
            String etag = getNullableString(obj, "etag");
            String lastMod = getNullableString(obj, "last_modified");
            String fetchedAt = getNullableString(obj, "fetched_at");

            Map<String, CachedAssetMeta> assets = new LinkedHashMap<>();
            JsonElement assetsEl = obj.get("assets");
            if (assetsEl != null && assetsEl.isJsonObject()) {
                for (Map.Entry<String, JsonElement> e : assetsEl.getAsJsonObject().entrySet()) {
                    if (!e.getValue().isJsonObject()) {
                        continue;
                    }
                    JsonObject ao = e.getValue().getAsJsonObject();
                    String url = getNullableString(ao, "url");
                    String sha = getNullableString(ao, "sha256");
                    String fmt = getNullableString(ao, "format");
                    Long w = getNullableLong(ao, "width");
                    Long h = getNullableLong(ao, "height");
                    Long sz = getNullableLong(ao, "size_bytes");
                    if (url != null && sha != null && HashUtil.isValidSha256Hex(sha)
                            && StageAssetValidator.ImageFormat.fromExtension(fmt) != null
                            && w != null && h != null && sz != null) {
                        assets.put(e.getKey(), new CachedAssetMeta(
                                url,
                                HashUtil.normalizeSha256Hex(sha),
                                fmt.toLowerCase(),
                                w.intValue(),
                                h.intValue(),
                                sz,
                                getNullableString(ao, "etag"),
                                getNullableString(ao, "last_modified")
                        ));
                    }
                }
            }
            return new CacheMeta(
                    sv,
                    stageId,
                    packId,
                    HashUtil.normalizeSha256Hex(pubFp),
                    stageUrl,
                    status,
                    lastRev,
                    lastSha,
                    activeRev,
                    manifestSha,
                    themeColor,
                    etag,
                    lastMod,
                    fetchedAt,
                    assets
            );
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private Path resolveStageCacheDir(String stageId) {
        Path stagesRoot = store.dataDir().resolve("cache").resolve("stages").toAbsolutePath().normalize();
        return SourceValidators.resolveContainedChildDir(stagesRoot, stageId);
    }

    private static Path resolveContainedSubdir(Path parentDir, String childName) {
        Path normalizedParent = parentDir.toAbsolutePath().normalize();
        Path child = normalizedParent.resolve(childName).toAbsolutePath().normalize();
        if (!child.startsWith(normalizedParent) || !normalizedParent.equals(child.getParent())) {
            throw new RpcException(RpcErrorCode.INVALID_STAGE_ID, "Path escapes stage cache root: " + childName);
        }
        if (Files.isSymbolicLink(child)) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Refusing to use symbolic link inside stage cache: " + child);
        }
        return child;
    }

    private static Path resolveContainedFile(Path parentDir, String fileName) {
        if (fileName == null || fileName.isBlank()
                || fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")) {
            throw new RpcException(RpcErrorCode.INVALID_STAGE_ID, "Illegal cache file name: " + fileName);
        }
        Path normalizedParent = parentDir.toAbsolutePath().normalize();
        Path file = normalizedParent.resolve(fileName).toAbsolutePath().normalize();
        if (!file.startsWith(normalizedParent) || !normalizedParent.equals(file.getParent())) {
            throw new RpcException(RpcErrorCode.INVALID_STAGE_ID, "Cache file escapes managed root: " + fileName);
        }
        return file;
    }

    private static void writeBytesAtomically(Path dir, Path target, byte[] bytes) throws IOException {
        Path tmp = resolveContainedFile(dir, target.getFileName().toString() + "." + UUID.randomUUID() + ".tmp");
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            moveAtomically(tmp, target);
            tmp = null;
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void copyFileAtomically(Path destDir, Path sourceFile, Path targetFile) throws IOException {
        Path tmp = resolveContainedFile(destDir, targetFile.getFileName().toString() + "." + UUID.randomUUID() + ".tmp");
        try {
            Files.copy(sourceFile, tmp, StandardCopyOption.REPLACE_EXISTING);
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                ch.force(true);
            }
            moveAtomically(tmp, targetFile);
            tmp = null;
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Path createTempDownloadDir(String stageId) {
        try {
            return Files.createTempDirectory("chiffon-stage-" + stageId + "-");
        } catch (IOException e) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Failed to create temp download directory: " + e.getMessage(), e);
        }
    }

    private static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
            for (Path p : paths) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
    }

    public static URI resolveStageUri(SourceRecord record) {
        if (record.stageUrl() != null && !record.stageUrl().isBlank()) {
            return SourceValidators.validateSourceUrl(record.stageUrl(), "stage_url");
        }
        URI releaseUri = SourceValidators.validateSourceUrl(record.releaseUrl(), "release_url");
        URI parentDir = PackUrlEncoder.parentDirectoryUri(releaseUri);
        URI sibling = PackUrlEncoder.resolveRelative(parentDir, FILE_STAGE_JSON);
        return SourceValidators.validateSourceUrl(sibling.toASCIIString(), "stage_url");
    }

    private static URI deriveSignatureUri(URI stageUri) {
        String raw = stageUri.toASCIIString();
        int q = raw.indexOf('?');
        String sigRaw = q >= 0 ? raw.substring(0, q) + ".sig" + raw.substring(q) : raw + ".sig";
        return SourceValidators.validateSourceUrl(sigRaw, "stage_signature_url");
    }

    private SourceRecord requireSourceRecord(String stageId) {
        return store.findByStageId(stageId).orElseThrow(() -> stageNotFoundException(stageId));
    }

    private static RpcException stageNotFoundException(String stageId) {
        JsonObject details = new JsonObject();
        details.addProperty("stage_id", stageId);
        return new RpcException(RpcErrorCode.STAGE_NOT_FOUND, "Stage not found: '" + stageId + "'", details);
    }

    private static PublicKey decodePinnedPublicKey(String rawPublicKey) {
        try {
            return Ed25519Keys.decodePublicKeyAnyFormat(rawPublicKey);
        } catch (IllegalArgumentException e) {
            throw new RpcException(RpcErrorCode.IO_ERROR, "Stored public_key in sources.json is invalid: " + e.getMessage(), e);
        }
    }

    private static String validatePolicy(String rawPolicy) {
        if (rawPolicy == null || rawPolicy.isBlank()) {
            return POLICY_CONDITIONAL;
        }
        String trimmed = rawPolicy.trim();
        if (POLICY_CONDITIONAL.equals(trimmed)
                || POLICY_FORCE.equals(trimmed)
                || POLICY_CACHE_ONLY.equals(trimmed)) {
            return trimmed;
        }
        throw new RpcException(
                RpcErrorCode.INVALID_PARAMS,
                "Parameter 'policy' must be one of 'conditional', 'force', or 'cache_only', got '" + rawPolicy + "'"
        );
    }

    private static void validateTimeout(int timeoutMs) {
        if (timeoutMs <= 0 || timeoutMs > MAX_TIMEOUT_MS) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'timeout_ms' must be between 1 and " + MAX_TIMEOUT_MS + ", got " + timeoutMs
            );
        }
    }

    private static JsonObject buildErrorObject(RpcException ex) {
        JsonObject err = new JsonObject();
        err.addProperty("code", ex.errorCode().appCode());
        err.addProperty("message", ex.getMessage());
        err.addProperty("retryable", ex.errorCode().retryable());
        JsonObject details = ex.details();
        err.add("details", details == null ? JsonNull.INSTANCE : details);
        return err;
    }

    private static String getNullableString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            return null;
        }
        return el.getAsString();
    }

    private static Long getNullableLong(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            return null;
        }
        try {
            return el.getAsLong();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void addNullableString(JsonObject obj, String key, String value) {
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

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }
}
