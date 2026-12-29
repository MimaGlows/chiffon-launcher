package dev.chiffon.launcher.source;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffonupdater.core.config.TrustedSourceRecord;
import dev.chiffonupdater.core.config.UserPreferences;
import dev.chiffonupdater.core.crypto.Ed25519Keys;
import dev.chiffonupdater.core.crypto.Ed25519Verifier;
import dev.chiffonupdater.core.crypto.HashUtil;
import dev.chiffonupdater.core.crypto.TrustedKey;
import dev.chiffonupdater.core.crypto.TrustedKeyRing;
import dev.chiffonupdater.core.download.UrlValidator;
import dev.chiffonupdater.core.env.EnvironmentSpec;
import dev.chiffonupdater.core.env.LoaderSpec;
import dev.chiffonupdater.core.json.JsonParseException;
import dev.chiffonupdater.core.json.JsonValue;
import dev.chiffonupdater.core.json.StrictJsonParser;
import dev.chiffonupdater.core.manifest.ReleaseManifest;
import dev.chiffonupdater.core.manifest.SignatureChainException;
import dev.chiffonupdater.core.manifest.SignatureChainVerifier;
import dev.chiffonupdater.core.manifest.VerifiedRelease;
import dev.chiffonupdater.core.packwiz.PackUrlEncoder;
import dev.chiffonupdater.core.security.HostPolicy;
import dev.chiffonupdater.core.security.SecurityPolicyException;
import dev.chiffonupdater.core.security.SignedHttpOrigin;
import dev.chiffonupdater.core.trust.SourceTrustEvaluator;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Implements {@code source.inspect}, {@code source.trust}, {@code source.list}, and {@code source.remove}
 * by delegating Ed25519 key decoding, fingerprint calculation, raw-byte signature verification, manifest
 * parsing, and trust status evaluation directly to {@code :chiffon-core}.
 */
public final class SourceService {
    public static final int DEFAULT_TIMEOUT_MS = 15_000;
    public static final int MAX_TIMEOUT_MS = 120_000;
    private static final int MAX_RELEASE_JSON_BYTES = 2 * 1024 * 1024;
    private static final int MAX_SIGNATURE_BYTES = 4 * 1024;
    private static final int MAX_REDIRECTS = 3;
    private static final String USER_AGENT = "ChiffonLauncher-Sidecar/0.1.0 (Java 21)";

    private static final String TRUST_NEW = "NEW";
    private static final String TRUST_TRUSTED = "TRUSTED";
    private static final String TRUST_KEY_ROTATED = "KEY_ROTATED";

    private final SourceStore store;
    private final SignatureChainVerifier chainVerifier;
    private final Clock clock;
    private final Predicate<String> stageBusyChecker;
    private final Consumer<String> onStageTrusted;
    private final Consumer<String> onStageRemoved;
    private final Consumer<String> onKeyRotated;
    private final BiConsumer<String, ReleaseManifest> onReleaseVerified;

    public SourceService(SourceStore store) {
        this(store, new SignatureChainVerifier(), Clock.systemUTC(), stageId -> false, stageId -> {}, stageId -> {}, stageId -> {}, (stageId, manifest) -> {});
    }

    public SourceService(SourceStore store, SignatureChainVerifier chainVerifier, Clock clock) {
        this(store, chainVerifier, clock, stageId -> false, stageId -> {}, stageId -> {}, stageId -> {}, (stageId, manifest) -> {});
    }

    public SourceService(
            SourceStore store,
            SignatureChainVerifier chainVerifier,
            Clock clock,
            Predicate<String> stageBusyChecker,
            Consumer<String> onStageTrusted,
            Consumer<String> onStageRemoved
    ) {
        this(store, chainVerifier, clock, stageBusyChecker, onStageTrusted, onStageRemoved, stageId -> {}, (stageId, manifest) -> {});
    }

    public SourceService(
            SourceStore store,
            SignatureChainVerifier chainVerifier,
            Clock clock,
            Predicate<String> stageBusyChecker,
            Consumer<String> onStageTrusted,
            Consumer<String> onStageRemoved,
            Consumer<String> onKeyRotated,
            BiConsumer<String, ReleaseManifest> onReleaseVerified
    ) {
        this.store = Objects.requireNonNull(store, "store");
        this.chainVerifier = Objects.requireNonNull(chainVerifier, "chainVerifier");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.stageBusyChecker = stageBusyChecker != null ? stageBusyChecker : stageId -> false;
        this.onStageTrusted = onStageTrusted != null ? onStageTrusted : stageId -> {};
        this.onStageRemoved = onStageRemoved != null ? onStageRemoved : stageId -> {};
        this.onKeyRotated = onKeyRotated != null ? onKeyRotated : stageId -> {};
        this.onReleaseVerified = onReleaseVerified != null ? onReleaseVerified : (stageId, manifest) -> {};
    }

    public SourceStore store() {
        return store;
    }

    public record InspectRequest(
            String releaseUrl,
            String publicKey,
            String stageUrl,
            int timeoutMs
    ) {
    }

    public record TrustRequest(
            String releaseUrl,
            String publicKey,
            String expectedPublicKeyFingerprint,
            boolean stageUrlProvided,
            String stageUrl,
            String stageId,
            String displayName,
            boolean allowKeyRotation,
            int timeoutMs
    ) {
    }

    public record RemoveRequest(
            String stageId,
            boolean deleteInstanceFiles,
            boolean deleteStageCache
    ) {
    }

    /**
     * Fetches and verifies {@code release.json} + {@code release.json.sig} via {@code :chiffon-core}
     * and evaluates trust status against {@link SourceStore} without writing anything to {@code <data_dir>}.
     */
    public JsonObject inspect(InspectRequest request) {
        Objects.requireNonNull(request, "request");
        URI releaseUri = SourceValidators.validateSourceUrl(request.releaseUrl(), "release_url");
        PublicKey publicKey = decodeRequiredPublicKey(request.publicKey());
        URI stageUri = request.stageUrl() != null
                ? SourceValidators.validateSourceUrl(request.stageUrl(), "stage_url")
                : null;
        validateTimeout(request.timeoutMs());

        List<SourceRecord> existingRecords = store.loadAll();
        VerifiedManifestBundle bundle = fetchAndVerifyRelease(releaseUri, publicKey, request.timeoutMs());

        Optional<SourceRecord> existingByPack = findByPackId(existingRecords, bundle.packId());
        TrustEvaluationOutcome trustOutcome = evaluateTrustWithCore(bundle.verifiedRelease(), releaseUri, existingByPack.orElse(null));

        Set<String> occupiedStageIds = collectStageIds(existingRecords);
        String suggestedStageId = existingByPack
                .map(SourceRecord::stageId)
                .orElseGet(() -> SourceValidators.suggestStageId(bundle.packId(), occupiedStageIds));
        String displayName = existingByPack
                .map(SourceRecord::displayName)
                .orElse(bundle.packId());

        ReleaseManifest manifest = bundle.verifiedRelease().manifest();
        TrustedKey signingKey = bundle.verifiedRelease().signingKey();

        JsonObject result = new JsonObject();
        result.addProperty("trust_status", trustOutcome.trustStatus());
        addNullableString(result, "existing_stage_id", existingByPack.map(SourceRecord::stageId).orElse(null));
        addNullableString(result, "previous_fingerprint", trustOutcome.previousFingerprint());
        result.addProperty("suggested_stage_id", suggestedStageId);
        result.addProperty("release_url", releaseUri.toASCIIString());
        addNullableString(result, "stage_url", stageUri != null ? stageUri.toASCIIString() : null);
        result.addProperty("pack_id", bundle.packId());
        result.addProperty("display_name", displayName);
        result.addProperty("version", manifest.version());
        result.addProperty("channel", manifest.channel());
        result.addProperty("published", manifest.publishedRaw());
        result.addProperty("key_id", manifest.keyId());
        result.addProperty("public_key", signingKey.publicKeyBase64());
        result.addProperty("public_key_fingerprint", signingKey.fingerprint());
        addNullableString(result, "mc_version", bundle.mcVersion());
        addNullableString(result, "loader", bundle.loader());
        addNullableString(result, "loader_version", bundle.loaderVersion());
        return result;
    }

    /**
     * Re-fetches and re-verifies {@code release.json} + {@code release.json.sig}, enforces TOCTOU fingerprint
     * equality and key-rotation confirmation, atomically persists {@code sources.json}, and creates the empty
     * {@code <data_dir>/instances/<stage_id>/} directory.
     */
    public JsonObject trust(TrustRequest request) {
        Objects.requireNonNull(request, "request");
        URI releaseUri = SourceValidators.validateSourceUrl(request.releaseUrl(), "release_url");
        PublicKey publicKey = decodeRequiredPublicKey(request.publicKey());
        String expectedFp = normalizeRequiredFingerprint(request.expectedPublicKeyFingerprint());
        URI stageUri = request.stageUrl() != null
                ? SourceValidators.validateSourceUrl(request.stageUrl(), "stage_url")
                : null;
        String requestedStageId = request.stageId() != null
                ? SourceValidators.validateStageId(request.stageId())
                : null;
        validateTimeout(request.timeoutMs());

        if (requestedStageId != null && stageBusyChecker.test(requestedStageId)) {
            throw stageBusyException(requestedStageId);
        }

        // Always re-fetch and re-verify before trusting (prevents stale inspection data)
        VerifiedManifestBundle bundle = fetchAndVerifyRelease(releaseUri, publicKey, request.timeoutMs());
        TrustedKey signingKey = bundle.verifiedRelease().signingKey();

        if (!HashUtil.constantTimeEqualsHex(expectedFp, signingKey.fingerprint())) {
            JsonObject details = new JsonObject();
            details.addProperty("expected_fingerprint", expectedFp);
            details.addProperty("actual_fingerprint", signingKey.fingerprint());
            throw new RpcException(
                    RpcErrorCode.TRUST_FINGERPRINT_MISMATCH,
                    "Verified public key fingerprint does not match expected_public_key_fingerprint",
                    details
            );
        }

        record TrustPersistResult(SourceRecord record, String trustStatus) {
        }

        TrustPersistResult persisted = store.withWriteLock(() -> {
            List<SourceRecord> existingRecords = store.loadAll();
            Optional<SourceRecord> existingByPackOpt = findByPackId(existingRecords, bundle.packId());
            SourceRecord existing = existingByPackOpt.orElse(null);

            if (existing != null && stageBusyChecker.test(existing.stageId())) {
                throw stageBusyException(existing.stageId());
            }

            TrustEvaluationOutcome trustOutcome = evaluateTrustWithCore(bundle.verifiedRelease(), releaseUri, existing);
            String trustStatus = trustOutcome.trustStatus();

            if (TRUST_KEY_ROTATED.equals(trustStatus) && !request.allowKeyRotation()) {
                JsonObject details = new JsonObject();
                details.addProperty("stage_id", existing.stageId());
                details.addProperty("pack_id", bundle.packId());
                details.addProperty("previous_fingerprint", trustOutcome.previousFingerprint());
                details.addProperty("current_fingerprint", signingKey.fingerprint());
                throw new RpcException(
                        RpcErrorCode.KEY_ROTATION_REQUIRES_CONFIRM,
                        "Signing key for pack '" + bundle.packId() + "' rotated; pass allow_key_rotation=true to confirm",
                        details
                );
            }

            Set<String> occupiedStageIds = collectStageIds(existingRecords);
            String nowIso = Instant.now(clock).toString();
            ReleaseManifest manifest = bundle.verifiedRelease().manifest();
            SourceRecord persistedRecord;

            if (existing == null) {
                String targetStageId = requestedStageId != null
                        ? requestedStageId
                        : SourceValidators.suggestStageId(bundle.packId(), occupiedStageIds);
                if (stageBusyChecker.test(targetStageId)) {
                    throw stageBusyException(targetStageId);
                }
                if (occupiedStageIds.contains(targetStageId)) {
                    JsonObject details = new JsonObject();
                    details.addProperty("stage_id", targetStageId);
                    throw new RpcException(
                            RpcErrorCode.STAGE_ALREADY_EXISTS,
                            "stage_id '" + targetStageId + "' is already used by another pack",
                            details
                    );
                }

                String displayName = (request.displayName() != null && !request.displayName().isBlank())
                        ? request.displayName().trim()
                        : bundle.packId();

                persistedRecord = new SourceRecord(
                        targetStageId,
                        SourceRecord.TYPE_CHIFFON,
                        displayName,
                        bundle.packId(),
                        releaseUri.toASCIIString(),
                        stageUri != null ? stageUri.toASCIIString() : null,
                        signingKey.publicKeyBase64(),
                        signingKey.fingerprint(),
                        bundle.mcVersion(),
                        bundle.loader(),
                        bundle.loaderVersion(),
                        manifest.version(),
                        null,
                        nowIso,
                        nowIso
                );

                List<SourceRecord> updated = new ArrayList<>(existingRecords.size() + 1);
                updated.addAll(existingRecords);
                updated.add(persistedRecord);
                store.saveAll(updated);
            } else {
                if (requestedStageId != null && !requestedStageId.equals(existing.stageId())) {
                    if (occupiedStageIds.contains(requestedStageId)) {
                        JsonObject details = new JsonObject();
                        details.addProperty("stage_id", requestedStageId);
                        throw new RpcException(
                                RpcErrorCode.STAGE_ALREADY_EXISTS,
                                "stage_id '" + requestedStageId + "' is already used by another pack",
                                details
                        );
                    }
                    throw new RpcException(
                            RpcErrorCode.INVALID_PARAMS,
                            "Cannot change stage_id of existing pack '" + bundle.packId()
                                    + "' from '" + existing.stageId() + "' to '" + requestedStageId + "'"
                    );
                }

                String displayName = (request.displayName() != null && !request.displayName().isBlank())
                        ? request.displayName().trim()
                        : existing.displayName();
                String effectiveStageUrl = request.stageUrlProvided()
                        ? (stageUri != null ? stageUri.toASCIIString() : null)
                        : existing.stageUrl();

                persistedRecord = new SourceRecord(
                        existing.stageId(),
                        SourceRecord.TYPE_CHIFFON,
                        displayName,
                        bundle.packId(),
                        releaseUri.toASCIIString(),
                        effectiveStageUrl,
                        signingKey.publicKeyBase64(),
                        signingKey.fingerprint(),
                        bundle.mcVersion(),
                        bundle.loader(),
                        bundle.loaderVersion(),
                        manifest.version(),
                        existing.lastSyncedVersion(),
                        existing.addedAt(),
                        nowIso
                );

                List<SourceRecord> updated = new ArrayList<>(existingRecords.size());
                for (SourceRecord rec : existingRecords) {
                    updated.add(rec.stageId().equals(existing.stageId()) ? persistedRecord : rec);
                }
                store.saveAll(updated);
                if (TRUST_KEY_ROTATED.equals(trustStatus)) {
                    onKeyRotated.accept(persistedRecord.stageId());
                }
            }

            // Create empty instances/<stage_id>/ directory (path boundary validated)
            Path instancesRoot = store.dataDir().resolve("instances").toAbsolutePath().normalize();
            Path instanceDir = SourceValidators.resolveContainedChildDir(instancesRoot, persistedRecord.stageId());
            try {
                Files.createDirectories(instanceDir);
            } catch (IOException e) {
                throw new RpcException(
                        RpcErrorCode.IO_ERROR,
                        "Failed to create instance directory for stage '" + persistedRecord.stageId() + "': " + e.getMessage(),
                        e
                );
            }
            return new TrustPersistResult(persistedRecord, trustStatus);
        });

        onStageTrusted.accept(persisted.record().stageId());
        onReleaseVerified.accept(persisted.record().stageId(), bundle.verifiedRelease().manifest());

        JsonObject result = new JsonObject();
        result.addProperty("trust_status", persisted.trustStatus());
        result.add("stage", persisted.record().toJsonObject(true));
        return result;
    }

    public List<SourceRecord> listStages() {
        return store.loadAll();
    }

    /**
     * Atomically removes the source entry from {@code sources.json} first, then cleans optional
     * stage cache ({@code cache/stages/<stage_id>}) and instance directory ({@code instances/<stage_id>}).
     */
    public JsonObject remove(RemoveRequest request) {
        Objects.requireNonNull(request, "request");
        String stageId = SourceValidators.validateStageId(request.stageId());

        JsonObject result = store.withWriteLock(() -> {
            if (stageBusyChecker.test(stageId)) {
                throw stageBusyException(stageId);
            }
            List<SourceRecord> existingRecords = store.loadAll();
            boolean found = false;
            List<SourceRecord> remaining = new ArrayList<>(existingRecords.size());
            for (SourceRecord record : existingRecords) {
                if (stageId.equals(record.stageId())) {
                    found = true;
                } else {
                    remaining.add(record);
                }
            }
            if (!found) {
                JsonObject details = new JsonObject();
                details.addProperty("stage_id", stageId);
                throw new RpcException(
                        RpcErrorCode.STAGE_NOT_FOUND,
                        "Stage not found: '" + stageId + "'",
                        details
                );
            }

            // Step 1: atomically remove record from sources.json first
            store.saveAll(remaining);

            // Step 2: clean optional cache / instance directories after validating path containment
            boolean deletedStageCache = false;
            if (request.deleteStageCache()) {
                Path stageCacheRoot = store.dataDir().resolve("cache").resolve("stages").toAbsolutePath().normalize();
                Path stageCacheDir = SourceValidators.resolveContainedChildDir(stageCacheRoot, stageId);
                deletedStageCache = deleteDirectoryRecursivelyIfPresent(stageCacheRoot, stageCacheDir);
            }

            boolean deletedInstanceFiles = false;
            if (request.deleteInstanceFiles()) {
                Path instancesRoot = store.dataDir().resolve("instances").toAbsolutePath().normalize();
                Path instanceDir = SourceValidators.resolveContainedChildDir(instancesRoot, stageId);
                deletedInstanceFiles = deleteDirectoryRecursivelyIfPresent(instancesRoot, instanceDir);
            }

            JsonObject out = new JsonObject();
            out.addProperty("removed", true);
            out.addProperty("stage_id", stageId);
            out.addProperty("deleted_instance_files", deletedInstanceFiles);
            out.addProperty("deleted_stage_cache", deletedStageCache);
            return out;
        });

        onStageRemoved.accept(stageId);
        return result;
    }

    private static RpcException stageBusyException(String stageId) {
        JsonObject details = new JsonObject();
        details.addProperty("stage_id", stageId);
        return new RpcException(
                RpcErrorCode.STAGE_BUSY,
                "Stage '" + stageId + "' is currently busy (syncing or game running)",
                details
        );
    }

    private record VerifiedManifestBundle(
            VerifiedRelease verifiedRelease,
            String packId,
            String mcVersion,
            String loader,
            String loaderVersion
    ) {
    }

    private record TrustEvaluationOutcome(
            String trustStatus,
            String previousFingerprint
    ) {
    }

    private VerifiedManifestBundle fetchAndVerifyRelease(URI releaseUri, PublicKey publicKey, int timeoutMs) {
        URI sigUri = deriveSignatureUri(releaseUri);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        byte[] rawReleaseBytes = fetchBoundedBytes(client, releaseUri, MAX_RELEASE_JSON_BYTES, "release.json", timeoutMs, false);
        byte[] rawSigBytes = fetchBoundedBytes(client, sigUri, MAX_SIGNATURE_BYTES, "release.json.sig", timeoutMs, true);
        String sigText = new String(rawSigBytes, StandardCharsets.UTF_8).trim();

        JsonValue.JsonObject parsedRoot;
        try {
            parsedRoot = StrictJsonParser.parseObject(rawReleaseBytes);
        } catch (JsonParseException e) {
            throw new RpcException(
                    RpcErrorCode.MANIFEST_INVALID,
                    "release.json is not valid JSON: " + e.getMessage(),
                    e
            );
        }

        String keyId = null;
        JsonValue keyIdVal = parsedRoot.get("key_id");
        if (keyIdVal instanceof JsonValue.JsonString s && !s.value().isBlank()) {
            keyId = s.value();
        }
        if (keyId == null) {
            if (!Ed25519Verifier.verifyBase64(rawReleaseBytes, sigText, publicKey)) {
                throw new RpcException(
                        RpcErrorCode.SIGNATURE_INVALID,
                        "Ed25519 signature verification failed for release.json"
                );
            }
            throw new RpcException(
                    RpcErrorCode.MANIFEST_INVALID,
                    "release.json is missing required string field 'key_id'"
            );
        }

        TrustedKey trustedKey = TrustedKey.of(keyId, publicKey);
        TrustedKeyRing keyRing = new TrustedKeyRing(List.of(trustedKey));
        UrlValidator manifestUrlValidator = buildManifestUrlValidator(releaseUri);

        VerifiedRelease verified;
        try {
            verified = chainVerifier.verifyRelease(rawReleaseBytes, sigText, keyRing, manifestUrlValidator, null, null);
        } catch (SignatureChainException e) {
            if (e.getErrorCode() == SignatureChainException.ErrorCode.SIGNATURE_VERIFICATION_FAILED) {
                throw new RpcException(RpcErrorCode.SIGNATURE_INVALID, e.getMessage(), e);
            }
            throw new RpcException(RpcErrorCode.MANIFEST_INVALID, e.getMessage(), e);
        }

        ReleaseManifest manifest = verified.manifest();
        String packId = manifest.packId()
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .orElseThrow(() -> new RpcException(
                        RpcErrorCode.MANIFEST_INVALID,
                        "release.json is missing required field 'pack_id'"
                ));

        Optional<EnvironmentSpec> env = manifest.environment();
        String mcVersion = env.flatMap(EnvironmentSpec::minecraftVersion).orElse(null);
        String loader = env.flatMap(EnvironmentSpec::loader)
                .map(l -> l.type().jsonValue())
                .orElse(null);
        String loaderVersion = env.flatMap(EnvironmentSpec::loader)
                .map(LoaderSpec::version)
                .filter(v -> !v.isBlank())
                .orElse(null);

        return new VerifiedManifestBundle(verified, packId, mcVersion, loader, loaderVersion);
    }

    /**
     * Bridges {@link SourceStore} into {@code :chiffon-core}'s {@link SourceTrustEvaluator#evaluate}
     * purely in memory so fingerprint comparison and trust status transitions reuse core logic verbatim
     * without writing {@code config/chiffon-updater-user.json}.
     */
    private TrustEvaluationOutcome evaluateTrustWithCore(
            VerifiedRelease verifiedRelease,
            URI releaseUri,
            SourceRecord existingByPack
    ) {
        UserPreferences syntheticPrefs = UserPreferences.defaults();
        if (existingByPack != null) {
            String sourceId = SourceTrustEvaluator.normalizeSourceId(
                    releaseUri,
                    verifiedRelease.manifest().packId()
            );
            TrustedSourceRecord.TransportMode transportMode = "http".equalsIgnoreCase(releaseUri.getScheme())
                    ? TrustedSourceRecord.TransportMode.SIGNED_HTTP
                    : TrustedSourceRecord.TransportMode.HTTPS;
            TrustedSourceRecord record = TrustedSourceRecord.of(
                    existingByPack.publicKeyFingerprint(),
                    SourceTrustEvaluator.normalizeOrigin(releaseUri),
                    transportMode,
                    Instant.now(clock)
            );
            syntheticPrefs = syntheticPrefs.withTrustedSource(sourceId, record);
        }

        SourceTrustEvaluator.TrustEvaluationResult eval = SourceTrustEvaluator.evaluate(
                verifiedRelease,
                releaseUri,
                List.of(),
                syntheticPrefs
        );

        return switch (eval.status()) {
            case NEEDS_FIRST_TIME_CONFIRMATION -> new TrustEvaluationOutcome(TRUST_NEW, null);
            case TRUSTED -> new TrustEvaluationOutcome(TRUST_TRUSTED, null);
            case NEEDS_RECONFIRMATION_KEY_CHANGED -> new TrustEvaluationOutcome(TRUST_KEY_ROTATED, eval.previousKeyAFingerprint());
        };
    }

    private static UrlValidator buildManifestUrlValidator(URI releaseUri) {
        if ("http".equalsIgnoreCase(releaseUri.getScheme())) {
            SignedHttpOrigin loopbackOrigin = SignedHttpOrigin.fromHttpUri(releaseUri);
            return rawUrl -> HostPolicy.validateHttpOrHttpsUrl(rawUrl, loopbackOrigin);
        }
        return HostPolicy::validateHttpsUrl;
    }

    private static URI deriveSignatureUri(URI releaseUri) {
        String raw = releaseUri.toASCIIString();
        int q = raw.indexOf('?');
        String sigRaw = q >= 0 ? raw.substring(0, q) + ".sig" + raw.substring(q) : raw + ".sig";
        return SourceValidators.validateSourceUrl(sigRaw, "release_signature_url");
    }

    private static byte[] fetchBoundedBytes(
            HttpClient client,
            URI initialUri,
            int maxBytes,
            String label,
            int timeoutMs,
            boolean treatNotFoundAsSignatureInvalid
    ) {
        URI currentUri = initialUri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpRequest request = HttpRequest.newBuilder(currentUri)
                    .GET()
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("User-Agent", USER_AGENT)
                    .header("Cache-Control", "no-cache")
                    .build();

            HttpResponse<InputStream> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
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

            int status = response.statusCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                String location = response.headers().firstValue("Location").orElse(null);
                closeQuietly(response.body());
                if (location == null || location.isBlank()) {
                    throw new RpcException(
                            RpcErrorCode.NETWORK_ERROR,
                            "HTTP " + status + " redirect missing Location header while fetching " + label
                    );
                }
                if (hop == MAX_REDIRECTS) {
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
                currentUri = SourceValidators.validateSourceUrl(nextUri.toASCIIString(), label);
                continue;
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
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int total = 0;
                int read;
                while ((read = in.read(buf)) != -1) {
                    total += read;
                    if (total > maxBytes) {
                        throw new RpcException(
                                treatNotFoundAsSignatureInvalid ? RpcErrorCode.SIGNATURE_INVALID : RpcErrorCode.MANIFEST_INVALID,
                                label + " exceeds maximum allowed size of " + maxBytes + " bytes"
                        );
                    }
                    out.write(buf, 0, read);
                }
                return out.toByteArray();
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

    private static PublicKey decodeRequiredPublicKey(String rawPublicKey) {
        if (rawPublicKey == null || rawPublicKey.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Required parameter 'public_key' must not be blank");
        }
        try {
            return Ed25519Keys.decodePublicKeyAnyFormat(rawPublicKey);
        } catch (IllegalArgumentException e) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Invalid Ed25519 'public_key': " + e.getMessage(),
                    e
            );
        }
    }

    private static String normalizeRequiredFingerprint(String rawFingerprint) {
        if (rawFingerprint == null || rawFingerprint.isBlank()) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Required parameter 'expected_public_key_fingerprint' must not be blank"
            );
        }
        if (!HashUtil.isValidSha256Hex(rawFingerprint)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'expected_public_key_fingerprint' must be a 64-character SHA-256 hex digest"
            );
        }
        return HashUtil.normalizeSha256Hex(rawFingerprint);
    }

    private static void validateTimeout(int timeoutMs) {
        if (timeoutMs <= 0 || timeoutMs > MAX_TIMEOUT_MS) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Parameter 'timeout_ms' must be between 1 and " + MAX_TIMEOUT_MS + ", got " + timeoutMs
            );
        }
    }

    private static Optional<SourceRecord> findByPackId(List<SourceRecord> records, String packId) {
        for (SourceRecord record : records) {
            if (packId.equals(record.packId())) {
                return Optional.of(record);
            }
        }
        return Optional.empty();
    }

    private static Set<String> collectStageIds(List<SourceRecord> records) {
        Set<String> ids = new LinkedHashSet<>(records.size());
        for (SourceRecord record : records) {
            ids.add(record.stageId());
        }
        return ids;
    }

    private static boolean deleteDirectoryRecursivelyIfPresent(Path rootDir, Path targetDir) {
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        Path normalizedTarget = targetDir.toAbsolutePath().normalize();
        if (!normalizedTarget.startsWith(normalizedRoot)
                || normalizedTarget.equals(normalizedRoot)
                || !normalizedRoot.equals(normalizedTarget.getParent())) {
            throw new RpcException(
                    RpcErrorCode.INVALID_STAGE_ID,
                    "Refusing to delete path outside managed root: " + normalizedTarget
            );
        }
        if (!Files.exists(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (Files.isSymbolicLink(normalizedTarget)) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Refusing to delete symbolic link: " + normalizedTarget
            );
        }
        try {
            Files.walkFileTree(normalizedTarget, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    assertContained(normalizedTarget, file);
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    if (exc != null) {
                        throw exc;
                    }
                    assertContained(normalizedTarget, dir);
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
            return true;
        } catch (IOException e) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Failed to delete directory " + normalizedTarget + ": " + e.getMessage(),
                    e
            );
        }
    }

    private static void assertContained(Path root, Path candidate) throws IOException {
        Path normalized = candidate.toAbsolutePath().normalize();
        if (!normalized.startsWith(root)) {
            throw new IOException("Path escapes deletion boundary: " + normalized);
        }
    }

    private static void addNullableString(JsonObject obj, String key, String value) {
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
                // Ignore close failure
            }
        }
    }
}
