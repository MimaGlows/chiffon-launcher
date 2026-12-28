package dev.chiffon.launcher.runtime;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Inspects and validates a Java runtime directory or executable.
 *
 * <p>Validations:
 * <ul>
 *   <li>Resolves Java home and executable (Windows {@code bin/java.exe}; macOS/Unix {@code bin/java}
 *       and {@code Contents/Home/bin/java}).</li>
 *   <li>Parses the OpenJDK {@code release} file when present ({@code JAVA_VERSION}, {@code OS_ARCH},
 *       {@code IMPLEMENTOR}).</li>
 *   <li>Executes {@code <java_bin> -version} with a strict 5-second timeout and cleared
 *       {@code JAVA_TOOL_OPTIONS}, {@code _JAVA_OPTIONS}, and {@code JDK_JAVA_OPTIONS}.</li>
 *   <li>Verifies major version and CPU architecture match the expected target.</li>
 * </ul>
 */
public final class JavaRuntimeInspector {
    public static final long DEFAULT_TIMEOUT_MS = 5_000L;
    private static final int MAX_OUTPUT_BYTES = 64 * 1024;
    private static final Pattern VERSION_QUOTE_PATTERN = Pattern.compile("(?i)(?:openjdk|java)\\s+version\\s+\"([^\"]+)\"");
    private static final Pattern FALLBACK_VERSION_PATTERN = Pattern.compile("(?i)(?:openjdk|java)\\s+([0-9][0-9._+-]*)");
    private static final Pattern LEADING_INT_PATTERN = Pattern.compile("^([0-9]+)");

    public record JavaRuntimeInfo(
            int major,
            String version,
            String arch,
            String vendor,
            Path homeDir,
            Path executable,
            String source
    ) {
        public JavaRuntimeInfo withSource(String newSource) {
            return new JavaRuntimeInfo(major, version, arch, vendor, homeDir, executable, newSource);
        }

        public JsonObject toJsonObject() {
            JsonObject obj = new JsonObject();
            obj.addProperty("major", major);
            obj.addProperty("version", version);
            obj.addProperty("arch", arch);
            if (vendor == null) {
                obj.add("vendor", JsonNull.INSTANCE);
            } else {
                obj.addProperty("vendor", vendor);
            }
            obj.addProperty("home_dir", homeDir.toString());
            obj.addProperty("executable", executable.toString());
            if (source == null) {
                obj.add("source", JsonNull.INSTANCE);
            } else {
                obj.addProperty("source", source);
            }
            return obj;
        }
    }

    @FunctionalInterface
    public interface ProcessLauncher {
        ProcessBuilder create(Path javaExecutable);
    }

    private final RuntimePlatform platform;
    private final long timeoutMs;
    private final ProcessLauncher processLauncher;

    public JavaRuntimeInspector() {
        this(RuntimePlatform.detectCurrent(), DEFAULT_TIMEOUT_MS, defaultLauncher());
    }

    public JavaRuntimeInspector(RuntimePlatform platform) {
        this(platform, DEFAULT_TIMEOUT_MS, defaultLauncher());
    }

    public JavaRuntimeInspector(RuntimePlatform platform, long timeoutMs, ProcessLauncher processLauncher) {
        this.platform = Objects.requireNonNull(platform, "platform");
        if (timeoutMs <= 0L) {
            throw new IllegalArgumentException("timeoutMs must be positive: " + timeoutMs);
        }
        this.timeoutMs = timeoutMs;
        this.processLauncher = Objects.requireNonNull(processLauncher, "processLauncher");
    }

    private static ProcessLauncher defaultLauncher() {
        return javaExecutable -> new ProcessBuilder(javaExecutable.toString(), "-version");
    }

    public RuntimePlatform platform() {
        return platform;
    }

    /**
     * Inspects {@code candidatePath} and validates that it matches {@code expectedMajor} (if non-null)
     * and the current host CPU architecture.
     */
    public JavaRuntimeInfo inspect(Path candidatePath, Integer expectedMajor, String sourceLabel) {
        if (candidatePath == null) {
            throw new RpcException(RpcErrorCode.RUNTIME_NOT_FOUND, "Java runtime path must not be null");
        }
        Path normalized = candidatePath.toAbsolutePath().normalize();
        if (!Files.exists(normalized)) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_NOT_FOUND,
                    "Java runtime path does not exist: " + normalized
            );
        }

        ResolvedLayout layout = resolveLayout(normalized);
        Map<String, String> releaseProps = readReleaseFile(layout.homeDir());

        String releaseArchRaw = releaseProps.get("OS_ARCH");
        String releaseArch = (releaseArchRaw != null && !releaseArchRaw.isBlank())
                ? RuntimePlatform.normalizeArch(releaseArchRaw)
                : null;
        if (releaseArch != null && !releaseArch.equals(platform.arch())) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_INVALID,
                    "Java runtime architecture mismatch in release file: expected '" + platform.arch()
                            + "', found '" + releaseArch + "' (raw='" + releaseArchRaw + "')"
            );
        }

        String versionOutput = executeJavaVersion(layout.executable());
        String parsedVersion = parseVersionString(versionOutput);
        if (parsedVersion == null) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_INVALID,
                    "Unable to parse Java version from '" + layout.executable() + " -version' output"
            );
        }
        int detectedMajor = parseMajorVersion(parsedVersion);
        if (detectedMajor <= 0) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_INVALID,
                    "Unable to determine Java major version from '" + parsedVersion + "'"
            );
        }

        String releaseVersion = releaseProps.get("JAVA_VERSION");
        if (releaseVersion != null && !releaseVersion.isBlank()) {
            int releaseMajor = parseMajorVersion(releaseVersion);
            if (releaseMajor > 0 && releaseMajor != detectedMajor) {
                throw new RpcException(
                        RpcErrorCode.RUNTIME_INVALID,
                        "Java release file version (" + releaseVersion + ") does not match -version output (" + parsedVersion + ")"
                );
            }
        }

        String detectedArch = detectArchFromOutput(versionOutput, releaseArch);
        if (detectedArch != null && !detectedArch.equals(platform.arch())) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_INVALID,
                    "Java runtime architecture mismatch: expected '" + platform.arch() + "', found '" + detectedArch + "'"
            );
        }
        String effectiveArch = detectedArch != null ? detectedArch : platform.arch();

        if (expectedMajor != null && detectedMajor != expectedMajor) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_INVALID,
                    "Java major version mismatch: expected " + expectedMajor + ", found " + detectedMajor
                            + " (" + parsedVersion + ")"
            );
        }

        String vendor = releaseProps.get("IMPLEMENTOR");
        if (vendor == null || vendor.isBlank()) {
            vendor = extractVendorFromOutput(versionOutput);
        }

        return new JavaRuntimeInfo(
                detectedMajor,
                parsedVersion,
                effectiveArch,
                vendor,
                layout.homeDir(),
                layout.executable(),
                sourceLabel
        );
    }

    private record ResolvedLayout(Path homeDir, Path executable) {
    }

    private ResolvedLayout resolveLayout(Path input) {
        String exeName = platform.isWindows() ? "java.exe" : "java";

        if (Files.isRegularFile(input)) {
            String fileName = input.getFileName() != null ? input.getFileName().toString() : "";
            boolean matchesName = platform.isWindows()
                    ? fileName.equalsIgnoreCase("java.exe")
                    : fileName.equals("java");
            if (!matchesName) {
                throw new RpcException(
                        RpcErrorCode.RUNTIME_INVALID,
                        "Expected Java home directory or '" + exeName + "' executable: " + input
                );
            }
            Path binDir = input.getParent();
            Path homeDir = (binDir != null && binDir.getParent() != null) ? binDir.getParent() : binDir;
            if (homeDir == null) {
                throw new RpcException(RpcErrorCode.RUNTIME_INVALID, "Cannot resolve Java home from executable: " + input);
            }
            verifyExecutableAccessible(input);
            return new ResolvedLayout(homeDir.toAbsolutePath().normalize(), input.toAbsolutePath().normalize());
        }

        if (!Files.isDirectory(input)) {
            throw new RpcException(RpcErrorCode.RUNTIME_INVALID, "Java runtime path is neither a directory nor executable: " + input);
        }

        List<ResolvedLayout> candidates = platform.isWindows()
                ? List.of(new ResolvedLayout(input, input.resolve("bin").resolve("java.exe")))
                : List.of(
                        new ResolvedLayout(input, input.resolve("bin").resolve("java")),
                        new ResolvedLayout(input.resolve("Contents").resolve("Home"),
                                input.resolve("Contents").resolve("Home").resolve("bin").resolve("java"))
                );

        for (ResolvedLayout candidate : candidates) {
            if (Files.isRegularFile(candidate.executable())) {
                verifyExecutableAccessible(candidate.executable());
                return new ResolvedLayout(
                        candidate.homeDir().toAbsolutePath().normalize(),
                        candidate.executable().toAbsolutePath().normalize()
                );
            }
        }

        throw new RpcException(
                RpcErrorCode.RUNTIME_NOT_FOUND,
                "Java executable '" + exeName + "' not found under: " + input
        );
    }

    private void verifyExecutableAccessible(Path executable) {
        if (!platform.isWindows() && !Files.isExecutable(executable)) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_INVALID,
                    "Java binary is not executable: " + executable
            );
        }
    }

    static Map<String, String> readReleaseFile(Path homeDir) {
        Map<String, String> result = new LinkedHashMap<>();
        Path releaseFile = homeDir.resolve("release");
        if (!Files.isRegularFile(releaseFile)) {
            return result;
        }
        try {
            List<String> lines = Files.readAllLines(releaseFile, StandardCharsets.UTF_8);
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = trimmed.substring(0, eq).trim();
                String val = trimmed.substring(eq + 1).trim();
                if (val.length() >= 2 && val.startsWith("\"") && val.endsWith("\"")) {
                    val = val.substring(1, val.length() - 1);
                }
                result.put(key, val);
            }
        } catch (IOException ignored) {
            // Fall back to -version validation if release cannot be read
        }
        return result;
    }

    private String executeJavaVersion(Path javaExecutable) {
        ProcessBuilder pb = processLauncher.create(javaExecutable);
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.remove("JAVA_TOOL_OPTIONS");
        env.remove("_JAVA_OPTIONS");
        env.remove("JDK_JAVA_OPTIONS");

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_INVALID,
                    "Failed to execute '" + javaExecutable + " -version': " + e.getMessage(),
                    e
            );
        }

        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Thread drainThread = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] buf = new byte[4096];
                int read;
                int total = 0;
                while ((read = in.read(buf)) != -1) {
                    int remaining = MAX_OUTPUT_BYTES - total;
                    if (remaining > 0) {
                        int toWrite = Math.min(read, remaining);
                        captured.write(buf, 0, toWrite);
                        total += toWrite;
                    }
                }
            } catch (IOException ignored) {
            }
        }, "chiffon-java-inspect-drain");
        drainThread.setDaemon(true);
        drainThread.start();

        boolean finished;
        try {
            finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new RpcException(RpcErrorCode.RUNTIME_INVALID, "Interrupted while inspecting Java runtime", e);
        }

        if (!finished) {
            process.destroyForcibly();
            try {
                process.waitFor(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            throw new RpcException(
                    RpcErrorCode.RUNTIME_INVALID,
                    "Java runtime inspection timed out after " + timeoutMs + "ms: " + javaExecutable
            );
        }

        try {
            drainThread.join(1_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        int exitCode = process.exitValue();
        String output = captured.toString(StandardCharsets.UTF_8);
        if (exitCode != 0) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_INVALID,
                    "Java runtime exited with code " + exitCode + " during -version inspection"
            );
        }
        return output;
    }

    public static String parseVersionString(String output) {
        if (output == null || output.isBlank()) {
            return null;
        }
        Matcher m = VERSION_QUOTE_PATTERN.matcher(output);
        if (m.find()) {
            return m.group(1).trim();
        }
        Matcher fallback = FALLBACK_VERSION_PATTERN.matcher(output);
        if (fallback.find()) {
            return fallback.group(1).trim();
        }
        return null;
    }

    public static int parseMajorVersion(String version) {
        if (version == null || version.isBlank()) {
            return -1;
        }
        String v = version.trim();
        if (v.startsWith("1.") && v.length() > 2) {
            String rest = v.substring(2);
            Matcher m = LEADING_INT_PATTERN.matcher(rest);
            if (m.find()) {
                return Integer.parseInt(m.group(1));
            }
        }
        Matcher m = LEADING_INT_PATTERN.matcher(v);
        if (m.find()) {
            return Integer.parseInt(m.group(1));
        }
        return -1;
    }

    private static String detectArchFromOutput(String output, String releaseArch) {
        String lower = output == null ? "" : output.toLowerCase(Locale.ROOT);
        if (lower.contains("32-bit") || lower.contains("client vm (build") && !lower.contains("64-bit")) {
            return "x86";
        }
        if (lower.contains("aarch64") || lower.contains("arm64")) {
            return RuntimePlatform.ARCH_ARM64;
        }
        if (lower.contains("amd64") || lower.contains("x86_64") || lower.contains("x64")) {
            return RuntimePlatform.ARCH_X64;
        }
        return releaseArch;
    }

    private static String extractVendorFromOutput(String output) {
        if (output == null) {
            return null;
        }
        String lower = output.toLowerCase(Locale.ROOT);
        if (lower.contains("temurin") || lower.contains("adoptium")) {
            return "Eclipse Adoptium";
        }
        if (lower.contains("microsoft")) {
            return "Microsoft";
        }
        if (lower.contains("zulu") || lower.contains("azul")) {
            return "Azul";
        }
        if (lower.contains("corretto")) {
            return "Amazon Corretto";
        }
        if (lower.contains("openjdk")) {
            return "OpenJDK";
        }
        return null;
    }
}
