package dev.chiffon.launcher.adapter;

import dev.chiffon.launcher.runtime.JavaRuntimeInspector;
import dev.chiffon.launcher.runtime.RuntimePlatform;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import org.jackhuang.hmcl.download.DefaultCacheRepository;
import org.jackhuang.hmcl.util.CacheRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HmclGameLaunchAdapterTest {

    @Test
    void preparesCommandAndEnvViaHmclCoreWithoutSpawningProcess(@TempDir Path tempDir) throws Exception {
        System.setProperty("hmcl.headless", "true");
        Path cacheDir = tempDir.resolve("cache/hmcl");
        CacheRepository.setInstance(new DefaultCacheRepository(cacheDir));

        Path sharedRoot = tempDir.resolve("shared");
        Path instanceDir = tempDir.resolve("instances/example-smp");
        String versionId = "1.21.1";

        // Seed minimal synthetic Minecraft 1.21.1 manifest, jar, and asset index under sharedRoot
        Path versionDir = Files.createDirectories(sharedRoot.resolve("versions").resolve(versionId));
        Path clientJar = versionDir.resolve(versionId + ".jar");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(clientJar))) {
            zos.putNextEntry(new ZipEntry("version.json"));
            zos.write("{\"id\":\"1.21.1\",\"name\":\"1.21.1\"}".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        Path assetIndexesDir = Files.createDirectories(sharedRoot.resolve("assets/indexes"));
        Files.writeString(assetIndexesDir.resolve("17.json"), "{\"objects\":{}}", StandardCharsets.UTF_8);

        String versionJson = """
                {
                  "id": "1.21.1",
                  "type": "release",
                  "mainClass": "net.minecraft.client.main.Main",
                  "assetIndex": {
                    "id": "17",
                    "sha1": "0000000000000000000000000000000000000000",
                    "size": 14,
                    "totalSize": 0,
                    "url": "https://example.invalid/17.json"
                  },
                  "assets": "17",
                  "arguments": {
                    "jvm": [
                      "-Djava.library.path=${natives_directory}",
                      "-Dminecraft.launcher.brand=${launcher_name}",
                      "-Dminecraft.launcher.version=${launcher_version}",
                      "-cp",
                      "${classpath}"
                    ],
                    "game": [
                      "--username", "${auth_player_name}",
                      "--version", "${version_name}",
                      "--gameDir", "${game_directory}",
                      "--assetsDir", "${assets_root}",
                      "--assetIndex", "${assets_index_name}",
                      "--uuid", "${auth_uuid}",
                      "--accessToken", "${auth_access_token}",
                      "--userType", "${user_type}"
                    ]
                  },
                  "libraries": []
                }
                """;
        Files.writeString(versionDir.resolve(versionId + ".json"), versionJson, StandardCharsets.UTF_8);

        Path javaHome = Files.createDirectories(tempDir.resolve("fake-jdk"));
        Path javaBin = Files.createDirectories(javaHome.resolve("bin"))
                .resolve(RuntimePlatform.detectCurrent().isWindows() ? "java.exe" : "java");
        Files.writeString(javaBin, "not-executed", StandardCharsets.UTF_8);

        JavaRuntimeInspector.JavaRuntimeInfo javaRuntime = new JavaRuntimeInspector.JavaRuntimeInfo(
                21,
                "21.0.5",
                RuntimePlatform.detectCurrent().arch(),
                "Eclipse Adoptium",
                javaHome,
                javaBin,
                "MANAGED"
        );

        String secretToken = "eyJ_real_test_secret_token";
        UUID playerUuid = UUID.fromString("069a79f4-44e9-4726-a5be-fca90e38aaf5");
        GameLaunchAdapter.LaunchAuth auth = new GameLaunchAdapter.LaunchAuth(
                GameLaunchAdapter.AUTH_MODE_MSA,
                "Steve",
                playerUuid,
                secretToken,
                "msa"
        );

        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-29T09:00:00Z"), ZoneOffset.UTC);
        HmclGameLaunchAdapter adapter = new HmclGameLaunchAdapter(sharedRoot, "0.1.0-test", fixedClock);

        GameLaunchAdapter.LaunchRequest req = new GameLaunchAdapter.LaunchRequest(
                "example-smp",
                versionId,
                "1.21.1",
                instanceDir,
                javaRuntime,
                auth,
                "Play.Example.COM:25565",
                512,
                2048,
                1280,
                720,
                false,
                List.of(),
                List.of()
        );

        GameLaunchAdapter.LaunchSpec spec = adapter.prepare(req);

        assertEquals(javaBin.toAbsolutePath().normalize().toString(), spec.executable());
        assertEquals(instanceDir.toAbsolutePath().normalize(), spec.workingDir());
        assertEquals("1", spec.env().get(GameLaunchAdapter.CHIFFON_LAUNCHER_MANAGED_ENV));
        assertEquals(instanceDir.toAbsolutePath().normalize().toString(), spec.env().get("INST_MC_DIR"));
        assertEquals("play.example.com:25565", spec.quickPlayAddress());

        List<String> args = spec.args();
        assertTrue(args.contains("-Xmx2048m"));
        assertTrue(args.contains("-Xms512m"));
        assertTrue(args.contains("-Dminecraft.launcher.brand=ChiffonLauncher"));
        assertTrue(args.contains("-Dminecraft.launcher.version=0.1.0-test"));
        assertTrue(args.contains("net.minecraft.client.main.Main"));

        // --gameDir resolves to isolated instance directory, not sharedRoot
        int gameDirIdx = args.indexOf("--gameDir");
        assertTrue(gameDirIdx >= 0 && gameDirIdx + 1 < args.size());
        assertEquals(instanceDir.toAbsolutePath().normalize().toString(), args.get(gameDirIdx + 1));

        // --quickPlayMultiplayer appended manually as last two independent elements
        assertEquals("--quickPlayMultiplayer", args.get(args.size() - 2));
        assertEquals("play.example.com:25565", args.get(args.size() - 1));
        assertEquals(1, args.stream().filter("--quickPlayMultiplayer"::equals).count());

        // Access token is passed to game args but redacted in LaunchSpec.toString()
        int tokenIdx = args.indexOf("--accessToken");
        assertTrue(tokenIdx >= 0 && tokenIdx + 1 < args.size());
        assertEquals(secretToken, args.get(tokenIdx + 1));
        assertFalse(spec.toString().contains(secretToken));
        assertTrue(spec.toString().contains("[REDACTED]"));

        // Invalid quickPlayAddress is rejected before preparing
        GameLaunchAdapter.LaunchRequest badReq = new GameLaunchAdapter.LaunchRequest(
                "example-smp", versionId, "1.21.1", instanceDir, javaRuntime, auth,
                "play.example.com --demo", null, null, null, null, false, List.of(), List.of()
        );
        RpcException badEx = assertThrows(RpcException.class, () -> adapter.prepare(badReq));
        assertEquals(RpcErrorCode.INVALID_SERVER_ADDRESS, badEx.errorCode());
    }
}
