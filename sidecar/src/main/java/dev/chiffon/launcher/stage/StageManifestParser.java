package dev.chiffon.launcher.stage;

import com.google.gson.JsonObject;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffon.launcher.source.SourceValidators;
import dev.chiffon.launcher.status.ServerAddressParser;
import dev.chiffonupdater.core.crypto.Ed25519Verifier;
import dev.chiffonupdater.core.crypto.HashUtil;
import dev.chiffonupdater.core.crypto.SignatureVerificationResult;
import dev.chiffonupdater.core.crypto.TrustedKey;
import dev.chiffonupdater.core.crypto.TrustedKeyRing;
import dev.chiffonupdater.core.json.JsonParseException;
import dev.chiffonupdater.core.json.JsonValue;
import dev.chiffonupdater.core.json.StrictJsonParser;
import dev.chiffonupdater.core.security.HostPolicy;
import dev.chiffonupdater.core.security.SecurityPolicyException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Verifies detached Ed25519 signatures over exact untouched wire bytes of {@code stage.json}
 * (reusing {@code :chiffon-core}'s {@link TrustedKeyRing}, {@link Ed25519Verifier}, and {@link StrictJsonParser})
 * and validates all schema v1 &amp; 5-slot presentation constraints.
 *
 * <p>Supports both the {@code SPEC.md §7.3} nested {@code presentation} layout
 * ({@code background.images}, {@code background.interval_seconds}, {@code social_links})
 * and the flat M2.1 shorthand layout ({@code backgrounds}, {@code background_interval_ms}, {@code links}),
 * rejecting ambiguous mixes.
 */
public final class StageManifestParser {
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_BACKGROUNDS = 6;
    public static final int DEFAULT_BACKGROUND_INTERVAL_MS = 8_000;
    public static final int MIN_BACKGROUND_INTERVAL_MS = 3_000;
    public static final int MAX_BACKGROUND_INTERVAL_MS = 60_000;
    public static final int MAX_ANNOUNCEMENTS = 20;
    public static final int MAX_ANNOUNCEMENT_BODY_BYTES = 16 * 1024;
    public static final int MAX_ANNOUNCEMENTS_TOTAL_BYTES = 128 * 1024;
    public static final int MAX_LINKS = 8;
    public static final String DEFAULT_LINK_ICON = "other";

    private static final Pattern THEME_COLOR_PATTERN = Pattern.compile("^#[0-9A-Fa-f]{6}$");
    private static final Set<String> ALLOWED_LINK_ICONS = Set.of(
            "website", "discord", "qq", "github", "wiki", "bilibili", "forum", "other"
    );
    private static final Set<String> FLAT_SLOT_KEYS = Set.of(
            "theme_color", "logo", "background", "backgrounds",
            "background_interval_ms", "announcements", "links", "social_links"
    );

    private StageManifestParser() {
    }

    public record VerifiedStageManifest(
            StageManifest manifest,
            String manifestSha256,
            byte[] rawBytes
    ) {
    }

    /**
     * Verifies the detached Ed25519 signature over {@code rawStageBytes} using ONLY {@code pinnedKey}
     * before trusting any JSON content, then validates schema v1, {@code pack_id}, {@code revision},
     * and all 5-slot presentation constraints.
     */
    public static VerifiedStageManifest verifyAndParse(
            byte[] rawStageBytes,
            String signatureBase64,
            PublicKey pinnedKey,
            String expectedPackId
    ) {
        Objects.requireNonNull(rawStageBytes, "rawStageBytes");
        Objects.requireNonNull(pinnedKey, "pinnedKey");
        Objects.requireNonNull(expectedPackId, "expectedPackId");

        JsonValue.JsonObject root;
        try {
            root = StrictJsonParser.parseObject(rawStageBytes);
        } catch (JsonParseException e) {
            // Check raw-byte signature first so tampered/unsigned payloads still report SIGNATURE_INVALID.
            if (!Ed25519Verifier.verifyBase64(rawStageBytes, signatureBase64, pinnedKey)) {
                throw new RpcException(
                        RpcErrorCode.SIGNATURE_INVALID,
                        "Ed25519 signature verification failed for stage.json"
                );
            }
            throw new RpcException(
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    "stage.json is not valid JSON: " + e.getMessage(),
                    e
            );
        }

        // Read-only extraction of optional key_id before raw-byte verification via :chiffon-core TrustedKeyRing
        String keyId = null;
        JsonValue keyIdVal = root.get("key_id");
        if (keyIdVal != null && !(keyIdVal instanceof JsonValue.JsonNull)) {
            if (keyIdVal instanceof JsonValue.JsonString s && !s.value().isBlank()) {
                keyId = s.value();
            } else {
                // Verify signature first before flagging schema error on malformed key_id
                if (!Ed25519Verifier.verifyBase64(rawStageBytes, signatureBase64, pinnedKey)) {
                    throw new RpcException(
                            RpcErrorCode.SIGNATURE_INVALID,
                            "Ed25519 signature verification failed for stage.json"
                    );
                }
                throw new RpcException(
                        RpcErrorCode.STAGE_MANIFEST_INVALID,
                        "stage.json field 'key_id' must be a non-blank string when present"
                );
            }
        }

        SignatureVerificationResult audit;
        if (keyId != null) {
            TrustedKeyRing keyRing = new TrustedKeyRing(List.of(TrustedKey.of(keyId, pinnedKey)));
            audit = keyRing.verifyWithKeyId(keyId, rawStageBytes, signatureBase64);
        } else {
            TrustedKeyRing keyRing = new TrustedKeyRing(List.of(TrustedKey.of("stage-pinned", pinnedKey)));
            audit = keyRing.verifyAny(rawStageBytes, signatureBase64);
        }

        if (!audit.valid()) {
            throw new RpcException(
                    RpcErrorCode.SIGNATURE_INVALID,
                    "Ed25519 signature verification failed for stage.json: " + audit.detail()
            );
        }

        StageManifest manifest = parseValidatedManifest(root, keyId, expectedPackId);
        return new VerifiedStageManifest(manifest, audit.payloadSha256(), rawStageBytes);
    }

    private static StageManifest parseValidatedManifest(
            JsonValue.JsonObject root,
            String keyId,
            String expectedPackId
    ) {
        int schemaVersion = requireInt(root, "schema_version", "stage.json");
        if (schemaVersion != SCHEMA_VERSION) {
            throw new RpcException(
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    "Unsupported stage.json schema_version: " + schemaVersion + " (expected " + SCHEMA_VERSION + ")"
            );
        }

        String packId = requireNonBlankString(root, "pack_id", "stage.json");
        if (!expectedPackId.equals(packId)) {
            JsonObject details = new JsonObject();
            details.addProperty("expected_pack_id", expectedPackId);
            details.addProperty("actual_pack_id", packId);
            throw new RpcException(
                    RpcErrorCode.PACK_ID_MISMATCH,
                    "stage.json pack_id '" + packId + "' does not match trusted pack_id '" + expectedPackId + "'",
                    details
            );
        }

        long revision = requireLong(root, "revision", "stage.json");
        if (revision < 1L) {
            throw new RpcException(
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    "stage.json revision must be >= 1, got " + revision
            );
        }

        String updatedAt = optionalNullableString(root, "updated_at", "stage.json");
        String displayName = optionalNullableString(root, "display_name", "stage.json");
        if (displayName != null && displayName.isBlank()) {
            displayName = null;
        } else if (displayName != null) {
            displayName = displayName.trim();
        }
        String serverAddress = optionalNullableString(root, "server_address", "stage.json");
        if (serverAddress != null) {
            try {
                serverAddress = ServerAddressParser.parse(serverAddress).normalized();
            } catch (RpcException e) {
                throw new RpcException(
                        RpcErrorCode.STAGE_MANIFEST_INVALID,
                        "Invalid stage.json server_address: " + e.getMessage(),
                        e
                );
            }
        }
        String statusUrl = optionalNullableString(root, "status_url", "stage.json");
        if (statusUrl != null && !statusUrl.isBlank()) {
            try {
                statusUrl = SourceValidators.validateSourceUrl(statusUrl, "status_url").toASCIIString();
            } catch (RpcException e) {
                throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, "Invalid stage.json status_url: " + e.getMessage(), e);
            }
        } else {
            statusUrl = null;
        }
        String quickPlayAddress = optionalNullableString(root, "quick_play_address", "stage.json");
        if (quickPlayAddress != null && quickPlayAddress.isBlank()) {
            quickPlayAddress = null;
        }

        // Resolve 5-slot container: canonical SPEC.md §7.3 'presentation' object OR flat top-level fields
        JsonValue presentationVal = root.get("presentation");
        boolean hasFlatSlotKey = false;
        for (String key : FLAT_SLOT_KEYS) {
            if (root.get(key) != null) {
                hasFlatSlotKey = true;
                break;
            }
        }

        JsonValue.JsonObject slotObj;
        String slotContext;
        if (presentationVal != null && !(presentationVal instanceof JsonValue.JsonNull)) {
            if (!(presentationVal instanceof JsonValue.JsonObject presObj)) {
                throw new RpcException(
                        RpcErrorCode.STAGE_MANIFEST_INVALID,
                        "stage.json 'presentation' must be a JSON object"
                );
            }
            if (hasFlatSlotKey) {
                throw new RpcException(
                        RpcErrorCode.STAGE_MANIFEST_INVALID,
                        "stage.json must not mix nested 'presentation' with top-level slot fields"
                );
            }
            slotObj = presObj;
            slotContext = "stage.json.presentation";
        } else {
            slotObj = root;
            slotContext = "stage.json";
        }

        // Slot 1: theme_color
        String themeColor = parseThemeColor(slotObj, slotContext);

        // Slot 2: logo (max 1)
        StageManifest.AssetRef logo = parseOptionalAssetRef(slotObj.get("logo"), slotContext + ".logo");

        // Slot 3: backgrounds / background (max 6, interval 3000..60000 ms, default 8000)
        ParsedBackgrounds parsedBg = parseBackgrounds(slotObj, slotContext);

        // Slot 4: announcements (max 20, single body <= 16 KB, total <= 128 KB)
        List<StageManifest.Announcement> announcements = parseAnnouncements(slotObj.get("announcements"), slotContext);

        // Slot 5: links / social_links (max 8, strictly https://, icon whitelist)
        List<StageManifest.Link> links = parseLinks(slotObj, slotContext);

        return new StageManifest(
                schemaVersion,
                packId,
                revision,
                keyId,
                updatedAt,
                displayName,
                serverAddress,
                statusUrl,
                quickPlayAddress,
                themeColor,
                logo,
                parsedBg.backgrounds(),
                parsedBg.intervalMs(),
                announcements,
                links
        );
    }

    private static String parseThemeColor(JsonValue.JsonObject obj, String ctx) {
        String raw = optionalNullableString(obj, "theme_color", ctx);
        if (raw == null) {
            return null;
        }
        if (!THEME_COLOR_PATTERN.matcher(raw).matches()) {
            throw new RpcException(
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    ctx + ".theme_color must match ^#[0-9A-Fa-f]{6}$, got '" + raw + "'"
            );
        }
        return raw.toUpperCase(Locale.ROOT);
    }

    private static StageManifest.AssetRef parseOptionalAssetRef(JsonValue val, String fieldPath) {
        if (val == null || val instanceof JsonValue.JsonNull) {
            return null;
        }
        return parseAssetRef(val, fieldPath);
    }

    private static StageManifest.AssetRef parseAssetRef(JsonValue val, String fieldPath) {
        if (!(val instanceof JsonValue.JsonObject obj)) {
            throw new RpcException(
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    fieldPath + " must be a JSON object with 'url' and optional 'sha256'"
            );
        }
        String rawUrl = requireNonBlankString(obj, "url", fieldPath);
        URI validatedUri;
        try {
            validatedUri = SourceValidators.validateSourceUrl(rawUrl, fieldPath + ".url");
        } catch (RpcException e) {
            throw new RpcException(
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    "Invalid asset URL at " + fieldPath + ".url: " + e.getMessage(),
                    e
            );
        }
        String sha256 = optionalNullableString(obj, "sha256", fieldPath);
        if (sha256 != null) {
            if (sha256.isBlank()) {
                sha256 = null;
            } else if (!HashUtil.isValidSha256Hex(sha256)) {
                throw new RpcException(
                        RpcErrorCode.STAGE_MANIFEST_INVALID,
                        fieldPath + ".sha256 must be a valid 64-character hex digest"
                );
            } else {
                sha256 = HashUtil.normalizeSha256Hex(sha256);
            }
        }
        return new StageManifest.AssetRef(validatedUri.toASCIIString(), validatedUri, sha256);
    }

    private record ParsedBackgrounds(List<StageManifest.AssetRef> backgrounds, int intervalMs) {
    }

    private static ParsedBackgrounds parseBackgrounds(JsonValue.JsonObject slotObj, String ctx) {
        JsonValue bgObjVal = slotObj.get("background");
        JsonValue bgsArrVal = slotObj.get("backgrounds");
        boolean hasBgObj = bgObjVal != null && !(bgObjVal instanceof JsonValue.JsonNull);
        boolean hasBgsArr = bgsArrVal != null && !(bgsArrVal instanceof JsonValue.JsonNull);
        if (hasBgObj && hasBgsArr) {
            throw new RpcException(
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    ctx + " must not define both 'background' and 'backgrounds'"
            );
        }

        if (hasBgObj) {
            if (!(bgObjVal instanceof JsonValue.JsonObject bgObj)) {
                throw new RpcException(
                        RpcErrorCode.STAGE_MANIFEST_INVALID,
                        ctx + ".background must be a JSON object"
                );
            }
            String mode = optionalNullableString(bgObj, "mode", ctx + ".background");
            if (mode != null && !"single".equals(mode) && !"slideshow".equals(mode)) {
                throw new RpcException(
                        RpcErrorCode.STAGE_MANIFEST_INVALID,
                        ctx + ".background.mode must be 'single' or 'slideshow', got '" + mode + "'"
                );
            }
            int intervalMs = DEFAULT_BACKGROUND_INTERVAL_MS;
            JsonValue intervalMsVal = bgObj.get("interval_ms");
            JsonValue intervalSecVal = bgObj.get("interval_seconds");
            if (intervalMsVal != null && !(intervalMsVal instanceof JsonValue.JsonNull)) {
                intervalMs = parseValidatedIntervalMs(intervalMsVal, ctx + ".background.interval_ms");
            } else if (intervalSecVal != null && !(intervalSecVal instanceof JsonValue.JsonNull)) {
                int seconds = parseExactInt(intervalSecVal, ctx + ".background.interval_seconds");
                long ms = (long) seconds * 1000L;
                if (ms < MIN_BACKGROUND_INTERVAL_MS || ms > MAX_BACKGROUND_INTERVAL_MS) {
                    throw new RpcException(
                            RpcErrorCode.STAGE_MANIFEST_INVALID,
                            ctx + ".background.interval_seconds must be in 3..60, got " + seconds
                    );
                }
                intervalMs = (int) ms;
            }
            List<StageManifest.AssetRef> images = parseAssetRefList(
                    bgObj.get("images"),
                    MAX_BACKGROUNDS,
                    ctx + ".background.images"
            );
            return new ParsedBackgrounds(images, intervalMs);
        }

        int intervalMs = DEFAULT_BACKGROUND_INTERVAL_MS;
        JsonValue flatIntervalVal = slotObj.get("background_interval_ms");
        if (flatIntervalVal != null && !(flatIntervalVal instanceof JsonValue.JsonNull)) {
            intervalMs = parseValidatedIntervalMs(flatIntervalVal, ctx + ".background_interval_ms");
        }
        List<StageManifest.AssetRef> backgrounds = parseAssetRefList(
                bgsArrVal,
                MAX_BACKGROUNDS,
                ctx + ".backgrounds"
        );
        return new ParsedBackgrounds(backgrounds, intervalMs);
    }

    private static int parseValidatedIntervalMs(JsonValue val, String fieldPath) {
        int ms = parseExactInt(val, fieldPath);
        if (ms < MIN_BACKGROUND_INTERVAL_MS || ms > MAX_BACKGROUND_INTERVAL_MS) {
            throw new RpcException(
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    fieldPath + " must be in " + MIN_BACKGROUND_INTERVAL_MS + ".." + MAX_BACKGROUND_INTERVAL_MS + ", got " + ms
            );
        }
        return ms;
    }

    private static List<StageManifest.AssetRef> parseAssetRefList(JsonValue val, int maxCount, String fieldPath) {
        if (val == null || val instanceof JsonValue.JsonNull) {
            return List.of();
        }
        if (!(val instanceof JsonValue.JsonArray arr)) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, fieldPath + " must be a JSON array");
        }
        if (arr.size() > maxCount) {
            throw new RpcException(
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    fieldPath + " exceeds maximum count of " + maxCount + " (got " + arr.size() + ")"
            );
        }
        List<StageManifest.AssetRef> list = new ArrayList<>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            list.add(parseAssetRef(arr.get(i), fieldPath + "[" + i + "]"));
        }
        return list;
    }

    private static List<StageManifest.Announcement> parseAnnouncements(JsonValue val, String ctx) {
        if (val == null || val instanceof JsonValue.JsonNull) {
            return List.of();
        }
        if (!(val instanceof JsonValue.JsonArray arr)) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, ctx + ".announcements must be a JSON array");
        }
        if (arr.size() > MAX_ANNOUNCEMENTS) {
            throw new RpcException(
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    ctx + ".announcements exceeds maximum count of " + MAX_ANNOUNCEMENTS + " (got " + arr.size() + ")"
            );
        }
        List<StageManifest.Announcement> list = new ArrayList<>(arr.size());
        int totalBodyBytes = 0;
        for (int i = 0; i < arr.size(); i++) {
            String itemPath = ctx + ".announcements[" + i + "]";
            JsonValue itemVal = arr.get(i);
            if (!(itemVal instanceof JsonValue.JsonObject itemObj)) {
                throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, itemPath + " must be a JSON object");
            }
            String id = requireNonBlankString(itemObj, "id", itemPath);
            String title = requireNonBlankString(itemObj, "title", itemPath);
            String bodyMarkdown = requireString(itemObj, "body_markdown", itemPath);
            int bodyBytes = bodyMarkdown.getBytes(StandardCharsets.UTF_8).length;
            if (bodyBytes > MAX_ANNOUNCEMENT_BODY_BYTES) {
                throw new RpcException(
                        RpcErrorCode.STAGE_MANIFEST_INVALID,
                        itemPath + ".body_markdown exceeds maximum size of " + MAX_ANNOUNCEMENT_BODY_BYTES + " bytes"
                );
            }
            totalBodyBytes += bodyBytes;
            if (totalBodyBytes > MAX_ANNOUNCEMENTS_TOTAL_BYTES) {
                throw new RpcException(
                        RpcErrorCode.STAGE_MANIFEST_INVALID,
                        ctx + ".announcements total body_markdown size exceeds " + MAX_ANNOUNCEMENTS_TOTAL_BYTES + " bytes"
                );
            }
            String date = optionalNullableString(itemObj, "date", itemPath);
            if (date == null) {
                date = optionalNullableString(itemObj, "published_at", itemPath);
            }
            boolean pinned = optionalBoolean(itemObj, "pinned", false, itemPath);
            list.add(new StageManifest.Announcement(id, title, bodyMarkdown, date, pinned));
        }
        return list;
    }

    private static List<StageManifest.Link> parseLinks(JsonValue.JsonObject slotObj, String ctx) {
        JsonValue linksVal = slotObj.get("links");
        JsonValue socialLinksVal = slotObj.get("social_links");
        boolean hasLinks = linksVal != null && !(linksVal instanceof JsonValue.JsonNull);
        boolean hasSocialLinks = socialLinksVal != null && !(socialLinksVal instanceof JsonValue.JsonNull);
        if (hasLinks && hasSocialLinks) {
            throw new RpcException(
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    ctx + " must not define both 'links' and 'social_links'"
            );
        }
        JsonValue activeVal = hasLinks ? linksVal : socialLinksVal;
        String fieldPath = ctx + (hasLinks ? ".links" : ".social_links");
        if (activeVal == null || activeVal instanceof JsonValue.JsonNull) {
            return List.of();
        }
        if (!(activeVal instanceof JsonValue.JsonArray arr)) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, fieldPath + " must be a JSON array");
        }
        if (arr.size() > MAX_LINKS) {
            throw new RpcException(
                    RpcErrorCode.STAGE_MANIFEST_INVALID,
                    fieldPath + " exceeds maximum count of " + MAX_LINKS + " (got " + arr.size() + ")"
            );
        }
        List<StageManifest.Link> list = new ArrayList<>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            String itemPath = fieldPath + "[" + i + "]";
            JsonValue itemVal = arr.get(i);
            if (!(itemVal instanceof JsonValue.JsonObject itemObj)) {
                throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, itemPath + " must be a JSON object");
            }
            String label = requireNonBlankString(itemObj, "label", itemPath);
            String rawUrl = requireNonBlankString(itemObj, "url", itemPath);
            URI httpsUri;
            try {
                // External social/community links are STRICTLY https:// only (no http://, no javascript:, no loopback http)
                httpsUri = HostPolicy.validateHttpsUrl(rawUrl);
            } catch (SecurityPolicyException e) {
                throw new RpcException(
                        RpcErrorCode.STAGE_MANIFEST_INVALID,
                        itemPath + ".url must be a valid https:// URL: " + e.getMessage(),
                        e
                );
            }
            String rawIcon = optionalNullableString(itemObj, "icon", itemPath);
            String icon;
            if (rawIcon == null || rawIcon.isBlank()) {
                icon = DEFAULT_LINK_ICON;
            } else {
                String normalizedIcon = rawIcon.trim().toLowerCase(Locale.ROOT);
                if (!ALLOWED_LINK_ICONS.contains(normalizedIcon)) {
                    throw new RpcException(
                            RpcErrorCode.STAGE_MANIFEST_INVALID,
                            itemPath + ".icon '" + rawIcon + "' is not in allowed icon whitelist " + ALLOWED_LINK_ICONS
                    );
                }
                icon = normalizedIcon;
            }
            list.add(new StageManifest.Link(label.trim(), httpsUri.toASCIIString(), icon));
        }
        return list;
    }

    private static int requireInt(JsonValue.JsonObject obj, String key, String ctx) {
        JsonValue val = obj.get(key);
        if (val == null || val instanceof JsonValue.JsonNull) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, ctx + " is missing required integer field '" + key + "'");
        }
        return parseExactInt(val, ctx + "." + key);
    }

    private static int parseExactInt(JsonValue val, String fieldPath) {
        if (!(val instanceof JsonValue.JsonNumber num)) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, fieldPath + " must be an integer");
        }
        try {
            return num.asIntExact();
        } catch (IllegalArgumentException e) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, fieldPath + " must be an integer: " + e.getMessage(), e);
        }
    }

    private static long requireLong(JsonValue.JsonObject obj, String key, String ctx) {
        JsonValue val = obj.get(key);
        if (val == null || val instanceof JsonValue.JsonNull) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, ctx + " is missing required integer field '" + key + "'");
        }
        if (!(val instanceof JsonValue.JsonNumber num)) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, ctx + "." + key + " must be an integer");
        }
        try {
            return num.asLongExact();
        } catch (IllegalArgumentException e) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, ctx + "." + key + " must be an integer: " + e.getMessage(), e);
        }
    }

    private static String requireString(JsonValue.JsonObject obj, String key, String ctx) {
        JsonValue val = obj.get(key);
        if (!(val instanceof JsonValue.JsonString s)) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, ctx + " is missing required string field '" + key + "'");
        }
        return s.value();
    }

    private static String requireNonBlankString(JsonValue.JsonObject obj, String key, String ctx) {
        String s = requireString(obj, key, ctx);
        if (s.isBlank()) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, ctx + "." + key + " must not be blank");
        }
        return s;
    }

    private static String optionalNullableString(JsonValue.JsonObject obj, String key, String ctx) {
        JsonValue val = obj.get(key);
        if (val == null || val instanceof JsonValue.JsonNull) {
            return null;
        }
        if (!(val instanceof JsonValue.JsonString s)) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, ctx + "." + key + " must be a string or null");
        }
        return s.value();
    }

    private static boolean optionalBoolean(JsonValue.JsonObject obj, String key, boolean defaultValue, String ctx) {
        JsonValue val = obj.get(key);
        if (val == null || val instanceof JsonValue.JsonNull) {
            return defaultValue;
        }
        if (!(val instanceof JsonValue.JsonBoolean b)) {
            throw new RpcException(RpcErrorCode.STAGE_MANIFEST_INVALID, ctx + "." + key + " must be a boolean");
        }
        return b.value();
    }
}
