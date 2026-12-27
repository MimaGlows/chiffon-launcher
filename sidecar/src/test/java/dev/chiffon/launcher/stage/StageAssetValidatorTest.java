package dev.chiffon.launcher.stage;

import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffonupdater.core.crypto.HashUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StageAssetValidatorTest {

    @Test
    void acceptsValidPngJpegSof0Sof2AndWebpVp8Vp8lVp8x() {
        byte[] png = buildPng(320, 240);
        StageAssetValidator.ValidatedImage pngRes = StageAssetValidator.validateBytes(
                png, StageAssetValidator.MAX_LOGO_BYTES, HashUtil.sha256Hex(png), "logo.png"
        );
        assertEquals(StageAssetValidator.ImageFormat.PNG, pngRes.format());
        assertEquals(320, pngRes.width());
        assertEquals(240, pngRes.height());
        assertEquals(png.length, pngRes.sizeBytes());

        byte[] jpgSof0 = buildJpeg(1920, 1080, 0xC0);
        StageAssetValidator.ValidatedImage jpg0Res = StageAssetValidator.validateBytes(
                jpgSof0, StageAssetValidator.MAX_BACKGROUND_BYTES, null, "bg-sof0.jpg"
        );
        assertEquals(StageAssetValidator.ImageFormat.JPEG, jpg0Res.format());
        assertEquals(1920, jpg0Res.width());
        assertEquals(1080, jpg0Res.height());

        byte[] jpgSof2 = buildJpeg(8192, 1, 0xC2);
        StageAssetValidator.ValidatedImage jpg2Res = StageAssetValidator.validateBytes(
                jpgSof2, StageAssetValidator.MAX_BACKGROUND_BYTES, null, "bg-sof2.jpg"
        );
        assertEquals(StageAssetValidator.ImageFormat.JPEG, jpg2Res.format());
        assertEquals(8192, jpg2Res.width());
        assertEquals(1, jpg2Res.height());

        byte[] webpVp8 = buildWebpVp8(640, 480);
        StageAssetValidator.ValidatedImage vp8Res = StageAssetValidator.validateBytes(
                webpVp8, StageAssetValidator.MAX_LOGO_BYTES, null, "vp8.webp"
        );
        assertEquals(StageAssetValidator.ImageFormat.WEBP, vp8Res.format());
        assertEquals(640, vp8Res.width());
        assertEquals(480, vp8Res.height());

        byte[] webpVp8l = buildWebpVp8l(1280, 720);
        StageAssetValidator.ValidatedImage vp8lRes = StageAssetValidator.validateBytes(
                webpVp8l, StageAssetValidator.MAX_LOGO_BYTES, null, "vp8l.webp"
        );
        assertEquals(StageAssetValidator.ImageFormat.WEBP, vp8lRes.format());
        assertEquals(1280, vp8lRes.width());
        assertEquals(720, vp8lRes.height());

        byte[] webpVp8x = buildWebpVp8x(2560, 1440, 0x10);
        StageAssetValidator.ValidatedImage vp8xRes = StageAssetValidator.validateBytes(
                webpVp8x, StageAssetValidator.MAX_BACKGROUND_BYTES, null, "vp8x.webp"
        );
        assertEquals(StageAssetValidator.ImageFormat.WEBP, vp8xRes.format());
        assertEquals(2560, vp8xRes.width());
        assertEquals(1440, vp8xRes.height());
    }

    @Test
    void rejectsSvgGifHtmlAnimatedWebpAndOversizedDimensions() {
        byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"100\" height=\"100\"><script>alert(1)</script></svg>"
                .getBytes(StandardCharsets.UTF_8);
        assertError(RpcErrorCode.STAGE_ASSET_INVALID, () ->
                StageAssetValidator.validateBytes(svg, StageAssetValidator.MAX_LOGO_BYTES, null, "evil.png"));

        byte[] gif = "GIF89a\u0001\u0000\u0001\u0000\u0080\u0000\u0000\u0000\u0000\u0000\u00FF\u00FF\u00FF!".getBytes(StandardCharsets.ISO_8859_1);
        assertError(RpcErrorCode.STAGE_ASSET_INVALID, () ->
                StageAssetValidator.validateBytes(gif, StageAssetValidator.MAX_LOGO_BYTES, null, "anim.gif"));

        byte[] html = "<!DOCTYPE html><html><body>not an image</body></html>".getBytes(StandardCharsets.UTF_8);
        assertError(RpcErrorCode.STAGE_ASSET_INVALID, () ->
                StageAssetValidator.validateBytes(html, StageAssetValidator.MAX_LOGO_BYTES, null, "page.webp"));

        // Animated WebP (VP8X ANIM flag = 0x02) must be rejected
        byte[] animWebp = buildWebpVp8x(200, 200, 0x02);
        assertError(RpcErrorCode.STAGE_ASSET_INVALID, () ->
                StageAssetValidator.validateBytes(animWebp, StageAssetValidator.MAX_LOGO_BYTES, null, "anim.webp"));

        // Forged decompression-bomb PNG IHDR (9000x10)
        byte[] bombPng = buildPng(9000, 10);
        assertError(RpcErrorCode.STAGE_ASSET_INVALID, () ->
                StageAssetValidator.validateBytes(bombPng, StageAssetValidator.MAX_LOGO_BYTES, null, "bomb.png"));

        // Zero width PNG
        byte[] zeroPng = buildPng(0, 100);
        assertError(RpcErrorCode.STAGE_ASSET_INVALID, () ->
                StageAssetValidator.validateBytes(zeroPng, StageAssetValidator.MAX_LOGO_BYTES, null, "zero.png"));

        // Oversized JPEG (8193x100)
        byte[] bigJpg = buildJpeg(8193, 100, 0xC0);
        assertError(RpcErrorCode.STAGE_ASSET_INVALID, () ->
                StageAssetValidator.validateBytes(bigJpg, StageAssetValidator.MAX_BACKGROUND_BYTES, null, "big.jpg"));

        // Oversized WebP VP8X (9000x10)
        byte[] bigWebp = buildWebpVp8x(9000, 10, 0x00);
        assertError(RpcErrorCode.STAGE_ASSET_INVALID, () ->
                StageAssetValidator.validateBytes(bigWebp, StageAssetValidator.MAX_BACKGROUND_BYTES, null, "big.webp"));
    }

    @Test
    void streamingEnforcesLogo2MbAndBackground10MbCapsAndDeletesTempOnFailure(@TempDir Path tempDir) {
        // Logo exceeding 2 MB by 1 byte
        Path logoTmp = tempDir.resolve("logo.tmp");
        InputStream logoOver = repeatedPngStream(StageAssetValidator.MAX_LOGO_BYTES + 1);
        assertError(RpcErrorCode.STAGE_ASSET_TOO_LARGE, () ->
                StageAssetValidator.streamAndValidateToFile(
                        logoOver, logoTmp, StageAssetValidator.MAX_LOGO_BYTES, null, "logo"
                ));
        assertFalse(Files.exists(logoTmp), "Failed oversized stream must clean up temp file");

        // Background exceeding 10 MB by 1 byte
        Path bgTmp = tempDir.resolve("bg.tmp");
        InputStream bgOver = repeatedPngStream(StageAssetValidator.MAX_BACKGROUND_BYTES + 1);
        assertError(RpcErrorCode.STAGE_ASSET_TOO_LARGE, () ->
                StageAssetValidator.streamAndValidateToFile(
                        bgOver, bgTmp, StageAssetValidator.MAX_BACKGROUND_BYTES, null, "backgrounds[0]"
                ));
        assertFalse(Files.exists(bgTmp), "Failed oversized stream must clean up temp file");

        // SHA-256 mismatch
        byte[] png = buildPng(64, 64);
        Path hashTmp = tempDir.resolve("hash.tmp");
        assertError(RpcErrorCode.STAGE_ASSET_HASH_MISMATCH, () ->
                StageAssetValidator.streamAndValidateToFile(
                        new ByteArrayInputStream(png),
                        hashTmp,
                        StageAssetValidator.MAX_LOGO_BYTES,
                        "0".repeat(64),
                        "logo"
                ));
        assertFalse(Files.exists(hashTmp), "Failed hash check must clean up temp file");
    }

    @Test
    void validatorHasZeroAwtImageIoOrJavafxImageDependencies() throws Exception {
        Path sourceFile = Path.of("src/main/java/dev/chiffon/launcher/stage/StageAssetValidator.java");
        assertTrue(Files.isRegularFile(sourceFile), "Expected StageAssetValidator.java at " + sourceFile.toAbsolutePath());
        String src = Files.readString(sourceFile, StandardCharsets.UTF_8);
        assertFalse(src.contains("import java.awt"), "StageAssetValidator must not import java.awt");
        assertFalse(src.contains("import javax.imageio"), "StageAssetValidator must not import javax.imageio");
        assertFalse(src.contains("import javafx.scene.image"), "StageAssetValidator must not import javafx.scene.image");
    }

    static byte[] buildPng(int width, int height) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // 8-byte PNG signature
        out.writeBytes(new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
        // IHDR length = 13
        writeUint32BE(out, 13);
        out.writeBytes(new byte[] {'I', 'H', 'D', 'R'});
        writeUint32BE(out, width);
        writeUint32BE(out, height);
        out.write(8); // bit depth
        out.write(6); // color type RGBA
        out.write(0); // compression
        out.write(0); // filter
        out.write(0); // interlace
        writeUint32BE(out, 0); // dummy CRC
        // IEND
        writeUint32BE(out, 0);
        out.writeBytes(new byte[] {'I', 'E', 'N', 'D'});
        writeUint32BE(out, 0);
        return out.toByteArray();
    }

    static byte[] buildJpeg(int width, int height, int sofMarker) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // SOI
        out.write(0xFF);
        out.write(0xD8);
        // APP0 segment (length = 16)
        out.write(0xFF);
        out.write(0xE0);
        out.write(0x00);
        out.write(0x10);
        out.writeBytes(new byte[14]);
        // SOF0 / SOF2 segment (length = 11)
        out.write(0xFF);
        out.write(sofMarker);
        out.write(0x00);
        out.write(0x0B);
        out.write(8); // precision
        out.write((height >>> 8) & 0xFF);
        out.write(height & 0xFF);
        out.write((width >>> 8) & 0xFF);
        out.write(width & 0xFF);
        out.write(1); // 1 component
        out.write(1);
        out.write(0x11);
        out.write(0);
        // EOI
        out.write(0xFF);
        out.write(0xD9);
        return out.toByteArray();
    }

    static byte[] buildWebpVp8(int width, int height) {
        byte[] payload = new byte[10];
        payload[0] = 0x00; // keyframe (bit 0 == 0)
        payload[1] = 0x00;
        payload[2] = 0x00;
        payload[3] = (byte) 0x9D;
        payload[4] = 0x01;
        payload[5] = 0x2A;
        payload[6] = (byte) (width & 0xFF);
        payload[7] = (byte) ((width >>> 8) & 0x3F);
        payload[8] = (byte) (height & 0xFF);
        payload[9] = (byte) ((height >>> 8) & 0x3F);
        return wrapRiffWebp("VP8 ", payload);
    }

    static byte[] buildWebpVp8l(int width, int height) {
        int bits = ((width - 1) & 0x3FFF) | (((height - 1) & 0x3FFF) << 14);
        byte[] payload = new byte[5];
        payload[0] = 0x2F;
        payload[1] = (byte) (bits & 0xFF);
        payload[2] = (byte) ((bits >>> 8) & 0xFF);
        payload[3] = (byte) ((bits >>> 16) & 0xFF);
        payload[4] = (byte) ((bits >>> 24) & 0xFF);
        return wrapRiffWebp("VP8L", payload);
    }

    static byte[] buildWebpVp8x(int width, int height, int flags) {
        int wMinus1 = width - 1;
        int hMinus1 = height - 1;
        byte[] payload = new byte[10];
        payload[0] = (byte) (flags & 0xFF);
        payload[4] = (byte) (wMinus1 & 0xFF);
        payload[5] = (byte) ((wMinus1 >>> 8) & 0xFF);
        payload[6] = (byte) ((wMinus1 >>> 16) & 0xFF);
        payload[7] = (byte) (hMinus1 & 0xFF);
        payload[8] = (byte) ((hMinus1 >>> 8) & 0xFF);
        payload[9] = (byte) ((hMinus1 >>> 16) & 0xFF);
        return wrapRiffWebp("VP8X", payload);
    }

    private static byte[] wrapRiffWebp(String fourCc, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int riffSize = 4 + 8 + payload.length;
        out.writeBytes(new byte[] {'R', 'I', 'F', 'F'});
        writeUint32LE(out, riffSize);
        out.writeBytes(new byte[] {'W', 'E', 'B', 'P'});
        out.writeBytes(fourCc.getBytes(StandardCharsets.US_ASCII));
        writeUint32LE(out, payload.length);
        out.writeBytes(payload);
        return out.toByteArray();
    }

    private static InputStream repeatedPngStream(long totalBytes) {
        byte[] header = buildPng(16, 16);
        return new InputStream() {
            private long pos = 0;

            @Override
            public int read() {
                if (pos >= totalBytes) {
                    return -1;
                }
                int b = pos < header.length ? (header[(int) pos] & 0xFF) : 0;
                pos++;
                return b;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= totalBytes) {
                    return -1;
                }
                int toCopy = (int) Math.min(len, totalBytes - pos);
                for (int i = 0; i < toCopy; i++) {
                    b[off + i] = pos < header.length ? header[(int) pos] : 0;
                    pos++;
                }
                return toCopy;
            }
        };
    }

    private static void writeUint32BE(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeUint32LE(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void assertError(RpcErrorCode expected, ThrowingRunnable action) {
        RpcException ex = assertThrows(RpcException.class, action::run);
        assertEquals(expected, ex.errorCode(), "Unexpected error: " + ex.getMessage());
        assertFalse(ex.errorCode().retryable());
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
