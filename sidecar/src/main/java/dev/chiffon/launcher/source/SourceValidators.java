package dev.chiffon.launcher.source;

import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffonupdater.core.security.HostPolicy;
import dev.chiffonupdater.core.security.SecurityPolicyException;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Security validators for {@code stage_id}, derived filesystem paths, and source URLs.
 */
public final class SourceValidators {
    public static final int MAX_STAGE_ID_LENGTH = 64;
    private static final Pattern STAGE_ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    private static final Set<String> WINDOWS_RESERVED_DEVICE_NAMES = Set.of(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    );

    private SourceValidators() {
    }

    public static String validateStageId(String rawStageId) {
        if (rawStageId == null || rawStageId.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_STAGE_ID, "stage_id must not be blank");
        }
        if (!STAGE_ID_PATTERN.matcher(rawStageId).matches()) {
            throw new RpcException(
                    RpcErrorCode.INVALID_STAGE_ID,
                    "stage_id must match ^[a-z0-9][a-z0-9_-]{0,63}$: '" + rawStageId + "'"
            );
        }
        if (isWindowsReservedDeviceName(rawStageId)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_STAGE_ID,
                    "stage_id must not be a reserved Windows device name: '" + rawStageId + "'"
            );
        }
        return rawStageId;
    }

    public static boolean isWindowsReservedDeviceName(String value) {
        if (value == null) {
            return false;
        }
        return WINDOWS_RESERVED_DEVICE_NAMES.contains(value.toLowerCase(Locale.ROOT));
    }

    /**
     * Resolves {@code <root>/<stageId>} after validating {@code stageId} and asserting strict path containment
     * ({@code normalize().startsWith(root)}) and non-symlink boundary.
     */
    public static Path resolveContainedChildDir(Path rootDir, String stageId) {
        Objects.requireNonNull(rootDir, "rootDir");
        String validated = validateStageId(stageId);
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        Path resolved = normalizedRoot.resolve(validated).toAbsolutePath().normalize();
        if (!resolved.startsWith(normalizedRoot)
                || resolved.equals(normalizedRoot)
                || !normalizedRoot.equals(resolved.getParent())) {
            throw new RpcException(
                    RpcErrorCode.INVALID_STAGE_ID,
                    "Derived directory escapes managed root for stage_id '" + validated + "'"
            );
        }
        if (Files.isSymbolicLink(resolved)) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Refusing to operate on symbolic link at managed stage path: " + resolved
            );
        }
        return resolved;
    }

    /**
     * Validates a {@code release_url} or {@code stage_url} reusing {@code :chiffon-core}'s {@link HostPolicy}.
     * Permits strictly {@code https://} and loopback {@code http://} ({@code 127.0.0.1}, {@code localhost}, {@code [::1]}).
     * Rejects {@code file://}, non-loopback {@code http://}, {@code userinfo@}, backslashes, and control characters.
     */
    public static URI validateSourceUrl(String rawUrl, String fieldName) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_URL, fieldName + " must not be blank");
        }
        try {
            URI structured = HostPolicy.validateUrlStructure(rawUrl);
            if ("https".equalsIgnoreCase(structured.getScheme())) {
                return HostPolicy.validateHttpsUrl(rawUrl);
            }
            if ("http".equalsIgnoreCase(structured.getScheme())) {
                return HostPolicy.validateLoopbackHttpUrl(rawUrl);
            }
            throw new RpcException(
                    RpcErrorCode.INVALID_URL,
                    fieldName + " uses unsupported scheme '" + structured.getScheme() + "'"
            );
        } catch (SecurityPolicyException e) {
            throw new RpcException(
                    RpcErrorCode.INVALID_URL,
                    "Invalid " + fieldName + ": " + e.getMessage(),
                    e
            );
        }
    }

    /**
     * Derives a valid, unique {@code suggested_stage_id} from {@code packId}.
     */
    public static String suggestStageId(String packId, Set<String> occupiedStageIds) {
        String base = sanitizeStageIdBase(packId);
        if (occupiedStageIds == null || !occupiedStageIds.contains(base)) {
            return base;
        }
        for (int suffix = 2; suffix < 10_000; suffix++) {
            String suffixStr = "-" + suffix;
            int maxBaseLen = MAX_STAGE_ID_LENGTH - suffixStr.length();
            String prefix = base.length() > maxBaseLen ? base.substring(0, maxBaseLen) : base;
            String candidate = prefix + suffixStr;
            if (!occupiedStageIds.contains(candidate) && !isWindowsReservedDeviceName(candidate)) {
                return candidate;
            }
        }
        throw new RpcException(RpcErrorCode.STAGE_ALREADY_EXISTS, "Unable to allocate unique stage_id for pack_id '" + packId + "'");
    }

    private static String sanitizeStageIdBase(String packId) {
        String lower = packId == null ? "" : packId.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(Math.min(lower.length(), MAX_STAGE_ID_LENGTH));
        boolean lastWasDash = false;
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            boolean alnum = (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9');
            if (alnum) {
                sb.append(ch);
                lastWasDash = false;
            } else if (ch == '_' || ch == '-') {
                if (sb.length() > 0 && !(ch == '-' && lastWasDash)) {
                    sb.append(ch);
                    lastWasDash = (ch == '-');
                }
            } else {
                if (sb.length() > 0 && !lastWasDash) {
                    sb.append('-');
                    lastWasDash = true;
                }
            }
        }
        while (sb.length() > 0 && (sb.charAt(sb.length() - 1) == '-' || sb.charAt(sb.length() - 1) == '_')) {
            sb.deleteCharAt(sb.length() - 1);
        }
        String candidate = sb.toString();
        if (candidate.isEmpty() || !STAGE_ID_PATTERN.matcher(candidate).matches()) {
            candidate = "pack-source";
        }
        if (isWindowsReservedDeviceName(candidate)) {
            candidate = "pack-" + candidate;
        }
        if (candidate.length() > MAX_STAGE_ID_LENGTH) {
            candidate = candidate.substring(0, MAX_STAGE_ID_LENGTH);
        }
        return candidate;
    }
}
