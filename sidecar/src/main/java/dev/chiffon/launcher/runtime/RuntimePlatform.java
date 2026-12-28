package dev.chiffon.launcher.runtime;

import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;

/**
 * OS/architecture normalization, Minecraft-to-Java major mapping, and canonical shared runtime keys/paths.
 */
public final class RuntimePlatform {
    public static final String OS_WINDOWS = "windows";
    public static final String OS_MACOS = "macos";
    public static final String OS_LINUX = "linux";

    public static final String ARCH_X64 = "x64";
    public static final String ARCH_ARM64 = "arm64";

    public static final int JAVA_21 = 21;
    public static final int JAVA_25 = 25;

    private final String os;
    private final String arch;

    public RuntimePlatform(String os, String arch) {
        this.os = normalizeOs(os);
        this.arch = normalizeArch(arch);
    }

    public static RuntimePlatform detectCurrent() {
        return new RuntimePlatform(
                System.getProperty("os.name", ""),
                System.getProperty("os.arch", "")
        );
    }

    public String os() {
        return os;
    }

    public String arch() {
        return arch;
    }

    public boolean isWindows() {
        return OS_WINDOWS.equals(os);
    }

    public boolean isMacOs() {
        return OS_MACOS.equals(os);
    }

    public String defaultArchiveType() {
        return isWindows() ? "zip" : "tar.gz";
    }

    public static String normalizeOs(String rawOs) {
        if (rawOs == null || rawOs.isBlank()) {
            return OS_LINUX;
        }
        String lower = rawOs.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("win")) {
            return OS_WINDOWS;
        }
        if (lower.contains("mac") || lower.contains("darwin") || lower.contains("osx")) {
            return OS_MACOS;
        }
        return OS_LINUX;
    }

    public static String normalizeArch(String rawArch) {
        if (rawArch == null || rawArch.isBlank()) {
            return "unknown";
        }
        String lower = rawArch.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "x86_64", "amd64", "x64" -> ARCH_X64;
            case "aarch64", "arm64" -> ARCH_ARM64;
            case "x86", "i386", "i586", "i686" -> "x86";
            default -> lower;
        };
    }

    public static int validateSupportedMajor(int major) {
        if (major != JAVA_21 && major != JAVA_25) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_UNSUPPORTED_VERSION,
                    "Unsupported Java major version: " + major + " (supported: 21, 25)"
            );
        }
        return major;
    }

    /**
     * Maps a Minecraft version string to its required Java major version.
     * <ul>
     *   <li>{@code 1.21} / {@code 1.21.x} -&gt; Java {@code 21}</li>
     *   <li>{@code 26.x} -&gt; Java {@code 25}</li>
     * </ul>
     */
    public static int mapMcVersionToMajor(String rawMcVersion) {
        if (rawMcVersion == null || rawMcVersion.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "mc_version must not be blank");
        }
        String mc = rawMcVersion.trim();
        if (mc.equals("1.21") || mc.startsWith("1.21.") || mc.startsWith("1.21-")) {
            return JAVA_21;
        }
        if (mc.equals("26") || mc.startsWith("26.") || mc.startsWith("26-")) {
            return JAVA_25;
        }
        throw new RpcException(
                RpcErrorCode.RUNTIME_UNSUPPORTED_VERSION,
                "Unsupported Minecraft version for automatic Java resolution: '" + mc + "' (supported: 1.21.x -> Java 21, 26.x -> Java 25)"
        );
    }

    public String resourceKey(int major) {
        validateSupportedMajor(major);
        return "runtime:java:" + major + ":" + os + ":" + arch;
    }

    public Path managedRuntimeDir(Path dataDir, int major) {
        Objects.requireNonNull(dataDir, "dataDir");
        validateSupportedMajor(major);
        return dataDir.toAbsolutePath().normalize()
                .resolve("shared")
                .resolve("runtimes")
                .resolve("java-" + major + "-" + os + "-" + arch);
    }

    public static Path runtimesRootDir(Path dataDir) {
        Objects.requireNonNull(dataDir, "dataDir");
        return dataDir.toAbsolutePath().normalize()
                .resolve("shared")
                .resolve("runtimes");
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof RuntimePlatform that)) return false;
        return os.equals(that.os) && arch.equals(that.arch);
    }

    @Override
    public int hashCode() {
        return Objects.hash(os, arch);
    }

    @Override
    public String toString() {
        return os + "-" + arch;
    }
}
