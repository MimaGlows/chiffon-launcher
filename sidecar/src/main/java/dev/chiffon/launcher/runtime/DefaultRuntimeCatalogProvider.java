package dev.chiffon.launcher.runtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffon.launcher.source.SourceValidators;
import dev.chiffonupdater.core.crypto.HashUtil;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Default {@link RuntimeCatalogProvider} supporting dual official OpenJDK providers with automatic fallback:
 * <ol>
 *   <li>Eclipse Adoptium Temurin (API v3)</li>
 *   <li>Microsoft Build of OpenJDK (aka.ms official archive + official {@code .sha256sum.txt})</li>
 * </ol>
 *
 * <p>If the optional {@code CHIFFON_RUNTIME_MIRROR_URL} environment variable is configured, mirror candidates
 * are prepended for download acceleration while STRICTLY retaining the official SHA-256 checksum obtained
 * from Adoptium / Microsoft metadata.
 */
public final class DefaultRuntimeCatalogProvider implements RuntimeCatalogProvider {
    public static final String ENV_MIRROR_URL = "CHIFFON_RUNTIME_MIRROR_URL";
    private static final String DEFAULT_ADOPTIUM_API_BASE = "https://api.adoptium.net";
    private static final String DEFAULT_MICROSOFT_BASE = "https://aka.ms/download-jdk";
    private static final String USER_AGENT = "ChiffonLauncher-Sidecar/0.1.0 (Java 21)";
    private static final Duration METADATA_TIMEOUT = Duration.ofSeconds(15);
    private static final Pattern SHA256_LINE_PATTERN = Pattern.compile("(?i)\\b([0-9a-f]{64})\\b");

    private final HttpClient httpClient;
    private final String adoptiumApiBase;
    private final String microsoftBase;
    private final String mirrorUrlOverride;

    public DefaultRuntimeCatalogProvider() {
        this(
                HttpClient.newBuilder()
                        .connectTimeout(METADATA_TIMEOUT)
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build(),
                DEFAULT_ADOPTIUM_API_BASE,
                DEFAULT_MICROSOFT_BASE,
                System.getenv(ENV_MIRROR_URL)
        );
    }

    public DefaultRuntimeCatalogProvider(
            HttpClient httpClient,
            String adoptiumApiBase,
            String microsoftBase,
            String mirrorUrlOverride
    ) {
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
        this.adoptiumApiBase = stripTrailingSlash(Objects.requireNonNull(adoptiumApiBase, "adoptiumApiBase"));
        this.microsoftBase = stripTrailingSlash(Objects.requireNonNull(microsoftBase, "microsoftBase"));
        this.mirrorUrlOverride = (mirrorUrlOverride == null || mirrorUrlOverride.isBlank()) ? null : mirrorUrlOverride.trim();
    }

    @Override
    public List<RuntimeDownloadCandidate> resolveCandidates(int major, RuntimePlatform platform) {
        RuntimePlatform.validateSupportedMajor(major);
        Objects.requireNonNull(platform, "platform");

        List<RuntimeDownloadCandidate> officialCandidates = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        try {
            fetchAdoptiumCandidate(major, platform).ifPresent(officialCandidates::add);
        } catch (Exception e) {
            errors.add("adoptium: " + e.getMessage());
        }

        try {
            fetchMicrosoftCandidate(major, platform).ifPresent(officialCandidates::add);
        } catch (Exception e) {
            errors.add("microsoft: " + e.getMessage());
        }

        if (officialCandidates.isEmpty()) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_DOWNLOAD_FAILED,
                    "Failed to resolve official Java " + major + " download metadata for " + platform
                            + (errors.isEmpty() ? "" : " (" + String.join("; ", errors) + ")")
            );
        }

        if (mirrorUrlOverride == null) {
            return List.copyOf(officialCandidates);
        }

        // Validate mirror URL and pair ONLY with official SHA-256 from official metadata
        URI validatedMirror = SourceValidators.validateSourceUrl(mirrorUrlOverride, ENV_MIRROR_URL);
        List<RuntimeDownloadCandidate> withMirror = new ArrayList<>(officialCandidates.size() * 2);
        for (RuntimeDownloadCandidate official : officialCandidates) {
            URI mirrorUri = buildMirrorUri(validatedMirror, official);
            withMirror.add(new RuntimeDownloadCandidate(
                    "mirror:" + official.providerName(),
                    official.major(),
                    official.version(),
                    official.os(),
                    official.arch(),
                    official.archiveType(),
                    mirrorUri,
                    official.sha256(),
                    official.sizeBytes()
            ));
            withMirror.add(official);
        }
        return List.copyOf(withMirror);
    }

    private Optional<RuntimeDownloadCandidate> fetchAdoptiumCandidate(int major, RuntimePlatform platform)
            throws IOException, InterruptedException {
        String adoptiumOs = switch (platform.os()) {
            case RuntimePlatform.OS_WINDOWS -> "windows";
            case RuntimePlatform.OS_MACOS -> "mac";
            default -> "linux";
        };
        String adoptiumArch = switch (platform.arch()) {
            case RuntimePlatform.ARCH_X64 -> "x64";
            case RuntimePlatform.ARCH_ARM64 -> "aarch64";
            default -> throw new IllegalArgumentException("Unsupported architecture for Adoptium: " + platform.arch());
        };

        // Prefer JRE first, fall back to JDK if JRE asset is not published for this major/platform
        for (String imageType : List.of("jre", "jdk")) {
            String url = adoptiumApiBase + "/v3/assets/latest/" + major + "/hotspot"
                    + "?architecture=" + adoptiumArch
                    + "&image_type=" + imageType
                    + "&os=" + adoptiumOs
                    + "&vendor=eclipse";
            HttpResponse<String> response = getText(URI.create(url));
            if (response.statusCode() == 404) {
                continue;
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IOException("Adoptium API returned HTTP " + response.statusCode());
            }
            JsonElement rootEl = JsonParser.parseString(response.body());
            if (!rootEl.isJsonArray()) {
                continue;
            }
            JsonArray arr = rootEl.getAsJsonArray();
            for (JsonElement itemEl : arr) {
                if (!itemEl.isJsonObject()) {
                    continue;
                }
                JsonObject item = itemEl.getAsJsonObject();
                JsonObject binary = item.has("binary") && item.get("binary").isJsonObject()
                        ? item.getAsJsonObject("binary") : null;
                if (binary == null || !binary.has("package") || !binary.get("package").isJsonObject()) {
                    continue;
                }
                JsonObject pkg = binary.getAsJsonObject("package");
                String link = getString(pkg, "link");
                String checksum = getString(pkg, "checksum");
                Long size = pkg.has("size") && pkg.get("size").isJsonPrimitive() ? pkg.get("size").getAsLong() : null;
                if (link == null || checksum == null || !HashUtil.isValidSha256Hex(checksum)) {
                    continue;
                }
                String archiveType = detectArchiveType(link, platform);
                if (archiveType == null) {
                    continue;
                }
                String version = null;
                if (item.has("version") && item.get("version").isJsonObject()) {
                    version = getString(item.getAsJsonObject("version"), "semver");
                }
                if (version == null) {
                    version = getString(item, "release_name");
                }
                if (version == null) {
                    version = Integer.toString(major);
                }
                URI downloadUri = SourceValidators.validateSourceUrl(link, "adoptium.package.link");
                return Optional.of(new RuntimeDownloadCandidate(
                        "adoptium",
                        major,
                        version,
                        platform.os(),
                        platform.arch(),
                        archiveType,
                        downloadUri,
                        HashUtil.normalizeSha256Hex(checksum),
                        size
                ));
            }
        }
        return Optional.empty();
    }

    private Optional<RuntimeDownloadCandidate> fetchMicrosoftCandidate(int major, RuntimePlatform platform)
            throws IOException, InterruptedException {
        String fileName;
        String archiveType;
        if (platform.isWindows()) {
            String msArch = RuntimePlatform.ARCH_ARM64.equals(platform.arch()) ? "aarch64" : "x64";
            fileName = "microsoft-jdk-" + major + "-windows-" + msArch + ".zip";
            archiveType = "zip";
        } else if (platform.isMacOs()) {
            String msArch = RuntimePlatform.ARCH_ARM64.equals(platform.arch()) ? "aarch64" : "x64";
            fileName = "microsoft-jdk-" + major + "-macOS-" + msArch + ".tar.gz";
            archiveType = "tar.gz";
        } else {
            String msArch = RuntimePlatform.ARCH_ARM64.equals(platform.arch()) ? "aarch64" : "x64";
            fileName = "microsoft-jdk-" + major + "-linux-" + msArch + ".tar.gz";
            archiveType = "tar.gz";
        }

        URI archiveUri = SourceValidators.validateSourceUrl(microsoftBase + "/" + fileName, "microsoft.download_url");
        URI shaUri = SourceValidators.validateSourceUrl(microsoftBase + "/" + fileName + ".sha256sum.txt", "microsoft.sha256_url");
        HttpResponse<String> shaResp = getText(shaUri);
        if (shaResp.statusCode() < 200 || shaResp.statusCode() >= 300) {
            throw new IOException("Microsoft SHA-256 endpoint returned HTTP " + shaResp.statusCode());
        }
        Matcher matcher = SHA256_LINE_PATTERN.matcher(shaResp.body());
        if (!matcher.find()) {
            throw new IOException("Microsoft SHA-256 response did not contain a valid 64-hex digest");
        }
        String sha256 = HashUtil.normalizeSha256Hex(matcher.group(1));
        return Optional.of(new RuntimeDownloadCandidate(
                "microsoft",
                major,
                Integer.toString(major),
                platform.os(),
                platform.arch(),
                archiveType,
                archiveUri,
                sha256,
                null
        ));
    }

    private HttpResponse<String> getText(URI uri) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .GET()
                .timeout(METADATA_TIMEOUT)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json, text/plain;q=0.9, */*;q=0.5")
                .build();
        return httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static URI buildMirrorUri(URI mirrorBase, RuntimeDownloadCandidate official) {
        String raw = mirrorBase.toString();
        String path = official.downloadUrl().getPath();
        String fileName = (path != null && path.contains("/"))
                ? path.substring(path.lastIndexOf('/') + 1)
                : ("java-" + official.major() + "-" + official.os() + "-" + official.arch() + "." + official.archiveType());
        if (raw.contains("{filename}") || raw.contains("{major}") || raw.contains("{os}") || raw.contains("{arch}") || raw.contains("{ext}")) {
            String expanded = raw
                    .replace("{filename}", fileName)
                    .replace("{major}", Integer.toString(official.major()))
                    .replace("{os}", official.os())
                    .replace("{arch}", official.arch())
                    .replace("{ext}", official.archiveType());
            return SourceValidators.validateSourceUrl(expanded, ENV_MIRROR_URL);
        }
        String joined = raw.endsWith("/") ? raw + fileName : raw + "/" + fileName;
        return SourceValidators.validateSourceUrl(joined, ENV_MIRROR_URL);
    }

    private static String detectArchiveType(String link, RuntimePlatform platform) {
        String lower = link.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".zip")) {
            return "zip";
        }
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
            return "tar.gz";
        }
        return platform.defaultArchiveType();
    }

    private static String getString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            return null;
        }
        String s = el.getAsString();
        return s.isBlank() ? null : s;
    }

    private static String stripTrailingSlash(String s) {
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }
}
