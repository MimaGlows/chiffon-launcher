package dev.chiffon.launcher.storage;

import dev.chiffon.launcher.sidecar.SidecarMain;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DataDirectoryResolverTest {

    @Test
    void cliDataDirOverridesEnvAndOsDefaults(@TempDir Path tempDir) {
        Path cliDir = tempDir.resolve("from-cli");
        Path envDir = tempDir.resolve("from-env");
        Path appRoot = tempDir.resolve("app");
        Path userHome = tempDir.resolve("home");

        DataDirectoryResolver.Resolution res = DataDirectoryResolver.resolve(
                new String[] {"--data-dir", cliDir.toString()},
                Map.of("CHIFFON_DATA_DIR", envDir.toString()),
                "Windows 11",
                appRoot,
                userHome
        );

        assertEquals(cliDir.toAbsolutePath().normalize(), res.dataDir());
        assertEquals(DataDirectoryResolver.MODE_EXPLICIT, res.mode());
        assertFalse(Files.exists(cliDir), "resolve() must not create files or directories");
    }

    @Test
    void cliEqualsSyntaxIsSupported(@TempDir Path tempDir) {
        Path cliDir = tempDir.resolve("from-cli-equals");
        DataDirectoryResolver.Resolution res = DataDirectoryResolver.resolve(
                new String[] {"--data-dir=" + cliDir},
                Map.of(),
                "Mac OS X",
                tempDir.resolve("app"),
                tempDir.resolve("home")
        );

        assertEquals(cliDir.toAbsolutePath().normalize(), res.dataDir());
        assertEquals(DataDirectoryResolver.MODE_EXPLICIT, res.mode());
    }

    @Test
    void envDataDirOverridesOsDefaults(@TempDir Path tempDir) {
        Path envDir = tempDir.resolve("from-env");
        DataDirectoryResolver.Resolution res = DataDirectoryResolver.resolve(
                new String[0],
                Map.of("CHIFFON_DATA_DIR", envDir.toString()),
                "Windows 11",
                tempDir.resolve("app"),
                tempDir.resolve("home")
        );

        assertEquals(envDir.toAbsolutePath().normalize(), res.dataDir());
        assertEquals(DataDirectoryResolver.MODE_EXPLICIT, res.mode());
    }

    @Test
    void windowsDefaultUsesPortableWhenProbeSucceedsAndLeavesNoResidue(@TempDir Path tempDir) throws Exception {
        Path appRoot = tempDir.resolve("portable-app");
        Path portableData = appRoot.resolve("data");
        Files.createDirectories(portableData);

        DataDirectoryResolver.Resolution res = DataDirectoryResolver.resolve(
                new String[0],
                Map.of("LOCALAPPDATA", tempDir.resolve("localappdata").toString()),
                "Windows 11",
                appRoot,
                tempDir.resolve("home")
        );

        assertEquals(portableData.toAbsolutePath().normalize(), res.dataDir());
        assertEquals(DataDirectoryResolver.MODE_PORTABLE, res.mode());
        try (var stream = Files.list(portableData)) {
            assertEquals(0, stream.count(), "Write probe must clean up temporary probe file");
        }
    }

    @Test
    void windowsDefaultFallsBackToLocalAppDataWhenPortableDirIsNotWritable(@TempDir Path tempDir) throws Exception {
        Path appRoot = tempDir.resolve("readonly-app");
        Files.createDirectories(appRoot);
        // Simulate read-only/unusable ./data via injected probe failure AND via blocking regular file
        Path localAppData = tempDir.resolve("LocalAppData");

        DataDirectoryResolver.Resolution viaInjectedProbe = DataDirectoryResolver.resolve(
                new String[0],
                Map.of("LOCALAPPDATA", localAppData.toString()),
                "Windows 11",
                appRoot,
                tempDir.resolve("home"),
                dir -> false
        );
        assertEquals(localAppData.resolve("ChiffonLauncher").toAbsolutePath().normalize(), viaInjectedProbe.dataDir());
        assertEquals(DataDirectoryResolver.MODE_APPDATA, viaInjectedProbe.mode());

        // Real probe failure when ./data exists as a non-directory file
        Files.writeString(appRoot.resolve("data"), "blocking-file");
        assertFalse(DataDirectoryResolver.probeDirectoryWritable(appRoot.resolve("data")));

        DataDirectoryResolver.Resolution viaRealProbe = DataDirectoryResolver.resolve(
                new String[0],
                Map.of("LOCALAPPDATA", localAppData.toString()),
                "Windows 11",
                appRoot,
                tempDir.resolve("home")
        );
        assertEquals(localAppData.resolve("ChiffonLauncher").toAbsolutePath().normalize(), viaRealProbe.dataDir());
        assertEquals(DataDirectoryResolver.MODE_APPDATA, viaRealProbe.mode());
    }

    @Test
    void macOsDefaultUsesApplicationSupport(@TempDir Path tempDir) {
        Path userHome = tempDir.resolve("mac-home");
        DataDirectoryResolver.Resolution res = DataDirectoryResolver.resolve(
                new String[0],
                Map.of(),
                "Mac OS X",
                tempDir.resolve("app"),
                userHome
        );

        Path expected = userHome.resolve("Library").resolve("Application Support").resolve("ChiffonLauncher")
                .toAbsolutePath().normalize();
        assertEquals(expected, res.dataDir());
        assertEquals(DataDirectoryResolver.MODE_APP_SUPPORT, res.mode());
    }

    @Test
    void cacheDirectoryDefaultsUnderDataDirAndPreservesExplicitOverride(@TempDir Path tempDir) {
        Path dataDir = tempDir.resolve("data");
        Path explicitCache = tempDir.resolve("custom-cache");

        Path defaultCache = SidecarMain.resolveCacheDirectory(new String[0], dataDir);
        assertEquals(dataDir.resolve("cache").resolve("hmcl").toAbsolutePath().normalize(), defaultCache);

        Path overridden = SidecarMain.resolveCacheDirectory(
                new String[] {"--cache-dir", explicitCache.toString()},
                dataDir
        );
        assertEquals(explicitCache.toAbsolutePath().normalize(), overridden);
        assertTrue(defaultCache.startsWith(dataDir.toAbsolutePath().normalize()));
    }
}
