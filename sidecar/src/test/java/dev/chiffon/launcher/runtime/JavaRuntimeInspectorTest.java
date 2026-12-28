package dev.chiffon.launcher.runtime;

import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaRuntimeInspectorTest {

    @Test
    void inspectsRealCurrentJdk21AndRejectsWrongMajorOrArch() {
        RuntimePlatform current = RuntimePlatform.detectCurrent();
        JavaRuntimeInspector inspector = new JavaRuntimeInspector(current);
        Path currentJavaHome = Path.of(System.getProperty("java.home"));

        JavaRuntimeInspector.JavaRuntimeInfo info = inspector.inspect(currentJavaHome, 21, RuntimeService.SOURCE_BUNDLED_OR_HOST);
        assertEquals(21, info.major());
        assertEquals(current.arch(), info.arch());
        assertNotNull(info.version());
        assertTrue(Files.isRegularFile(info.executable()));
        assertEquals(RuntimeService.SOURCE_BUNDLED_OR_HOST, info.source());

        // Asking for Java 25 against JDK 21 must fail with RUNTIME_INVALID
        RpcException majorMismatch = assertThrows(
                RpcException.class,
                () -> inspector.inspect(currentJavaHome, 25, RuntimeService.SOURCE_CUSTOM)
        );
        assertEquals(RpcErrorCode.RUNTIME_INVALID, majorMismatch.errorCode());

        // Asking for opposite CPU architecture must fail with RUNTIME_INVALID
        String oppositeArch = RuntimePlatform.ARCH_X64.equals(current.arch())
                ? RuntimePlatform.ARCH_ARM64
                : RuntimePlatform.ARCH_X64;
        JavaRuntimeInspector wrongArchInspector = new JavaRuntimeInspector(new RuntimePlatform(current.os(), oppositeArch));
        RpcException archMismatch = assertThrows(
                RpcException.class,
                () -> wrongArchInspector.inspect(currentJavaHome, 21, RuntimeService.SOURCE_CUSTOM)
        );
        assertEquals(RpcErrorCode.RUNTIME_INVALID, archMismatch.errorCode());
    }

    @Test
    void rejectsMissingDirectoryAndMissingExecutable(@TempDir Path tempDir) throws Exception {
        JavaRuntimeInspector inspector = new JavaRuntimeInspector();

        RpcException missingDir = assertThrows(
                RpcException.class,
                () -> inspector.inspect(tempDir.resolve("does-not-exist"), 21, RuntimeService.SOURCE_CUSTOM)
        );
        assertEquals(RpcErrorCode.RUNTIME_NOT_FOUND, missingDir.errorCode());

        Path emptyDir = Files.createDirectories(tempDir.resolve("empty-jdk"));
        RpcException missingExe = assertThrows(
                RpcException.class,
                () -> inspector.inspect(emptyDir, 21, RuntimeService.SOURCE_CUSTOM)
        );
        assertEquals(RpcErrorCode.RUNTIME_NOT_FOUND, missingExe.errorCode());
    }

    @Test
    void rejectsTimeoutAndStripsJavaToolOptionsEnv(@TempDir Path tempDir) throws Exception {
        RuntimePlatform current = RuntimePlatform.detectCurrent();
        Path fakeHome = Files.createDirectories(tempDir.resolve("fake-jdk-timeout"));
        Path fakeBin = Files.createDirectories(fakeHome.resolve("bin"));
        Path fakeExe = fakeBin.resolve(current.isWindows() ? "java.exe" : "java");
        Files.writeString(fakeExe, "placeholder");
        if (!current.isWindows()) {
            fakeExe.toFile().setExecutable(true);
        }

        // Launch a real sleeping process via the host shell / ping / sleep to prove strict timeout enforcement
        JavaRuntimeInspector timeoutInspector = new JavaRuntimeInspector(
                current,
                250L,
                ignored -> current.isWindows()
                        ? new ProcessBuilder("cmd.exe", "/c", "ping -n 6 127.0.0.1 >nul")
                        : new ProcessBuilder("/bin/sh", "-c", "sleep 5")
        );

        long startMs = System.currentTimeMillis();
        RpcException timeoutEx = assertThrows(
                RpcException.class,
                () -> timeoutInspector.inspect(fakeHome, 25, RuntimeService.SOURCE_CUSTOM)
        );
        long elapsedMs = System.currentTimeMillis() - startMs;
        assertEquals(RpcErrorCode.RUNTIME_INVALID, timeoutEx.errorCode());
        assertTrue(timeoutEx.getMessage().toLowerCase().contains("timed out"), "Expected timeout error: " + timeoutEx.getMessage());
        assertTrue(elapsedMs < 3_000L, "Timeout enforcement should abort promptly, took " + elapsedMs + "ms");

        // Verify JAVA_TOOL_OPTIONS and _JAVA_OPTIONS are stripped before process starts
        JavaRuntimeInspector envCheckingInspector = new JavaRuntimeInspector(
                current,
                3_000L,
                ignored -> {
                    ProcessBuilder pb = current.isWindows()
                            ? new ProcessBuilder("cmd.exe", "/c",
                                "if defined JAVA_TOOL_OPTIONS (exit /b 9) else if defined _JAVA_OPTIONS (exit /b 8) else (echo openjdk version \"25.0.1\")")
                            : new ProcessBuilder("/bin/sh", "-c",
                                "if [ -n \"$JAVA_TOOL_OPTIONS\" ] || [ -n \"$_JAVA_OPTIONS\" ]; then exit 9; fi; echo 'openjdk version \"25.0.1\"'");
                    pb.environment().put("JAVA_TOOL_OPTIONS", "-Xmx64m");
                    pb.environment().put("_JAVA_OPTIONS", "-Xmx64m");
                    return pb;
                }
        );
        Files.writeString(fakeHome.resolve("release"),
                "JAVA_VERSION=\"25.0.1\"\nOS_ARCH=\"" + current.arch() + "\"\nIMPLEMENTOR=\"Eclipse Adoptium\"\n");
        JavaRuntimeInspector.JavaRuntimeInfo ok = envCheckingInspector.inspect(fakeHome, 25, RuntimeService.SOURCE_CUSTOM);
        assertEquals(25, ok.major());
        assertEquals("25.0.1", ok.version());
        assertEquals("Eclipse Adoptium", ok.vendor());
    }

    @Test
    void supportsMacOsContentsHomeLayoutAndMcVersionMapping(@TempDir Path tempDir) throws Exception {
        assertEquals(21, RuntimePlatform.mapMcVersionToMajor("1.21.1"));
        assertEquals(21, RuntimePlatform.mapMcVersionToMajor("1.21"));
        assertEquals(25, RuntimePlatform.mapMcVersionToMajor("26.1.2"));
        assertEquals(25, RuntimePlatform.mapMcVersionToMajor("26.3"));
        assertEquals(RpcErrorCode.RUNTIME_UNSUPPORTED_VERSION,
                assertThrows(RpcException.class, () -> RuntimePlatform.mapMcVersionToMajor("1.20.4")).errorCode());
        assertEquals(RpcErrorCode.RUNTIME_UNSUPPORTED_VERSION,
                assertThrows(RpcException.class, () -> RuntimePlatform.validateSupportedMajor(17)).errorCode());

        // Simulate macOS .jdk bundle layout: <bundle>/Contents/Home/bin/java + release
        RuntimePlatform macPlatform = new RuntimePlatform("Mac OS X", "aarch64");
        Path bundleDir = Files.createDirectories(tempDir.resolve("temurin-25.jdk"));
        Path contentsHome = Files.createDirectories(bundleDir.resolve("Contents").resolve("Home"));
        Path javaBin = Files.createDirectories(contentsHome.resolve("bin")).resolve("java");
        Files.writeString(javaBin, "#!/bin/sh\n");
        javaBin.toFile().setExecutable(true);
        Files.writeString(contentsHome.resolve("release"),
                "JAVA_VERSION=\"25.0.2\"\nOS_ARCH=\"aarch64\"\nIMPLEMENTOR=\"Eclipse Adoptium\"\n");

        boolean isWinHost = RuntimePlatform.detectCurrent().isWindows();
        JavaRuntimeInspector macInspector = new JavaRuntimeInspector(
                macPlatform,
                3_000L,
                ignored -> isWinHost
                        ? new ProcessBuilder("cmd.exe", "/c", "echo openjdk version \"25.0.2\"")
                        : new ProcessBuilder("/bin/sh", "-c", "echo 'openjdk version \"25.0.2\"'")
        );
        JavaRuntimeInspector.JavaRuntimeInfo info = macInspector.inspect(bundleDir, 25, RuntimeService.SOURCE_MANAGED);
        assertEquals(25, info.major());
        assertEquals("arm64", info.arch());
        assertEquals(contentsHome.toAbsolutePath().normalize(), info.homeDir());
        assertEquals(javaBin.toAbsolutePath().normalize(), info.executable());
    }
}
