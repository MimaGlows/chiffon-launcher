package dev.chiffon.launcher.source;

import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceValidatorsTest {

    @ParameterizedTest
    @ValueSource(strings = {"a", "example-smp", "pack_01", "server-2026_v2"})
    void acceptsValidStageIds(String stageId) {
        assertEquals(stageId, SourceValidators.validateStageId(stageId));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            " ",
            "../escape",
            "..\\escape",
            "nested/dir",
            "nested\\dir",
            ".hidden",
            "-leading-dash",
            "_leading_underscore",
            "UpperCase",
            "has space",
            "con",
            "CON",
            "prn",
            "aux",
            "nul",
            "com1",
            "com9",
            "lpt1",
            "lpt9"
    })
    void rejectsTraversalMalformedAndWindowsReservedStageIds(String badStageId) {
        RpcException ex = assertThrows(RpcException.class, () -> SourceValidators.validateStageId(badStageId));
        assertEquals(RpcErrorCode.INVALID_STAGE_ID, ex.errorCode());
    }

    @Test
    void rejectsOverlongStageId() {
        String sixtyFive = "a".repeat(65);
        RpcException ex = assertThrows(RpcException.class, () -> SourceValidators.validateStageId(sixtyFive));
        assertEquals(RpcErrorCode.INVALID_STAGE_ID, ex.errorCode());

        String sixtyFour = "a".repeat(64);
        assertEquals(sixtyFour, SourceValidators.validateStageId(sixtyFour));
    }

    @Test
    void resolveContainedChildDirEnforcesRootContainment(@TempDir Path tempDir) {
        Path resolved = SourceValidators.resolveContainedChildDir(tempDir, "valid-stage");
        assertTrue(resolved.startsWith(tempDir.toAbsolutePath().normalize()));
        assertEquals(tempDir.toAbsolutePath().normalize(), resolved.getParent());

        RpcException ex = assertThrows(RpcException.class,
                () -> SourceValidators.resolveContainedChildDir(tempDir, "../outside"));
        assertEquals(RpcErrorCode.INVALID_STAGE_ID, ex.errorCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://pack.example.com/pack/release.json",
            "https://pack.example.com:8443/pack/release.json?v=1",
            "http://127.0.0.1:8080/pack/release.json",
            "http://localhost:8080/pack/release.json",
            "http://[::1]:8080/pack/release.json"
    })
    void acceptsHttpsAndLoopbackHttpUrls(String validUrl) {
        URI uri = SourceValidators.validateSourceUrl(validUrl, "release_url");
        assertEquals(validUrl, uri.toASCIIString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "http://example.com/pack/release.json",
            "http://192.168.1.10/pack/release.json",
            "file:///C:/Windows/win.ini",
            "file:///etc/passwd",
            "https://user:pass@pack.example.com/pack/release.json",
            "https://user@127.0.0.1:8080/pack/release.json",
            "ftp://pack.example.com/pack/release.json",
            "https://pack.example.com/pack\\release.json"
    })
    void rejectsInsecureNonLoopbackFileAndUserinfoUrls(String invalidUrl) {
        RpcException ex = assertThrows(RpcException.class,
                () -> SourceValidators.validateSourceUrl(invalidUrl, "release_url"));
        assertEquals(RpcErrorCode.INVALID_URL, ex.errorCode());
    }
}
