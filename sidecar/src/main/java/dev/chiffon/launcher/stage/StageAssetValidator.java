package dev.chiffon.launcher.stage;

import com.google.gson.JsonObject;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import dev.chiffonupdater.core.crypto.HashAlgorithm;
import dev.chiffonupdater.core.crypto.HashUtil;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Objects;

/**
 * Pure-byte raster bitmap validator for {@code stage.json} assets.
 *
 * <p>Deliberately uses ZERO {@code java.awt}, {@code javax.imageio}, or {@code javafx.scene.image} APIs.
 * Validates exact magic bytes and parses pixel dimensions directly from binary headers:
 * <ul>
 *   <li>PNG: {@code 89 50 4E 47 0D 0A 1A 0A} + {@code IHDR} width/height</li>
 *   <li>JPEG: {@code FF D8 FF} + {@code SOF0 (0xFFC0)} / {@code SOF2 (0xFFC2)} height/width</li>
 *   <li>WebP: {@code RIFF....WEBP} + {@code VP8 } / {@code VP8L} / {@code VP8X} width/height</li>
 * </ul>
 * Rejects SVG, GIF, HTML, video, truncated files, decompression-bomb dimensions outside {@code 1..8192},
 * oversized streams (without trusting {@code Content-Length}), and SHA-256 mismatches.
 */
public final class StageAssetValidator {
    public static final int MAX_STAGE_JSON_BYTES = 512 * 1024;
    public static final int MAX_STAGE_SIG_BYTES = 1024;
    public static final long MAX_LOGO_BYTES = 2L * 1024 * 1024;
    public static final long MAX_BACKGROUND_BYTES = 10L * 1024 * 1024;
    public static final int MIN_DIMENSION = 1;
    public static final int MAX_DIMENSION = 8192;

    private static final int IO_BUFFER_SIZE = 8192;

    private static final byte[] PNG_MAGIC = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    private StageAssetValidator() {
    }

    public enum ImageFormat {
        PNG("png"),
        JPEG("jpg"),
        WEBP("webp");

        private final String extension;

        ImageFormat(String extension) {
            this.extension = extension;
        }

        public String extension() {
            return extension;
        }

        public static ImageFormat fromExtension(String ext) {
            if (ext == null) {
                return null;
            }
            return switch (ext.toLowerCase()) {
                case "png" -> PNG;
                case "jpg", "jpeg" -> JPEG;
                case "webp" -> WEBP;
                default -> null;
            };
        }
    }

    public record ValidatedImage(
            ImageFormat format,
            int width,
            int height,
            long sizeBytes,
            String sha256
    ) {
        public ValidatedImage {
            Objects.requireNonNull(format, "format");
            Objects.requireNonNull(sha256, "sha256");
        }
    }

    /**
     * Reads a bounded byte payload from {@code in} without trusting {@code Content-Length}.
     * Throws {@link RpcException} with {@code tooLargeError} immediately once {@code maxBytes} is exceeded.
     */
    public static byte[] readBoundedBytes(
            InputStream in,
            int maxBytes,
            RpcErrorCode tooLargeError,
            String label
    ) throws IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(tooLargeError, "tooLargeError");
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(maxBytes, 16384));
        byte[] buf = new byte[IO_BUFFER_SIZE];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                JsonObject details = new JsonObject();
                details.addProperty("max_bytes", maxBytes);
                details.addProperty("label", label);
                throw new RpcException(
                        tooLargeError,
                        label + " exceeds maximum allowed size of " + maxBytes + " bytes",
                        details
                );
            }
            out.write(buf, 0, read);
        }
        return out.toByteArray();
    }

    /**
     * Streams an asset from {@code in} into {@code destFile} while enforcing {@code maxBytes}
     * (without trusting {@code Content-Length}), computing SHA-256, verifying optional {@code expectedSha256},
     * and performing pure-byte raster format &amp; dimension validation.
     *
     * <p>On any error, {@code destFile} is deleted on a best-effort basis before throwing.
     */
    public static ValidatedImage streamAndValidateToFile(
            InputStream in,
            Path destFile,
            long maxBytes,
            String expectedSha256,
            String label
    ) throws IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(destFile, "destFile");
        MessageDigest md = HashUtil.newDigest(HashAlgorithm.SHA256);
        long total = 0L;
        byte[] buf = new byte[IO_BUFFER_SIZE];
        boolean succeeded = false;
        try {
            try (OutputStream out = Files.newOutputStream(
                    destFile,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE
            )) {
                int read;
                while ((read = in.read(buf)) != -1) {
                    total += read;
                    if (total > maxBytes) {
                        JsonObject details = new JsonObject();
                        details.addProperty("max_bytes", maxBytes);
                        details.addProperty("label", label);
                        throw new RpcException(
                                RpcErrorCode.STAGE_ASSET_TOO_LARGE,
                                label + " exceeds maximum allowed size of " + maxBytes + " bytes",
                                details
                        );
                    }
                    md.update(buf, 0, read);
                    out.write(buf, 0, read);
                }
            }

            if (total == 0L) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + " is empty (0 bytes)");
            }

            String actualSha256 = HashUtil.formatHex(md.digest());
            verifyExpectedHashIfPresent(expectedSha256, actualSha256, label);

            ParsedHeader header = inspectFileHeader(destFile, total, label);
            succeeded = true;
            return new ValidatedImage(header.format(), header.width(), header.height(), total, actualSha256);
        } finally {
            if (!succeeded) {
                try {
                    Files.deleteIfExists(destFile);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * Validates an in-memory image buffer against size limit, optional SHA-256, magic bytes, and pixel bounds.
     */
    public static ValidatedImage validateBytes(
            byte[] data,
            long maxBytes,
            String expectedSha256,
            String label
    ) {
        Objects.requireNonNull(data, "data");
        if (data.length > maxBytes) {
            JsonObject details = new JsonObject();
            details.addProperty("max_bytes", maxBytes);
            details.addProperty("actual_bytes", data.length);
            details.addProperty("label", label);
            throw new RpcException(
                    RpcErrorCode.STAGE_ASSET_TOO_LARGE,
                    label + " exceeds maximum allowed size of " + maxBytes + " bytes",
                    details
            );
        }
        if (data.length == 0) {
            throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + " is empty (0 bytes)");
        }
        String actualSha256 = HashUtil.sha256Hex(data);
        verifyExpectedHashIfPresent(expectedSha256, actualSha256, label);

        ParsedHeader header = inspectByteArrayHeader(data, label);
        return new ValidatedImage(header.format(), header.width(), header.height(), data.length, actualSha256);
    }

    /**
     * Re-validates an existing local file on disk (size limit, SHA-256, magic bytes, and pixel dimensions).
     */
    public static ValidatedImage validateExistingFile(
            Path file,
            long maxBytes,
            String expectedSha256,
            String label
    ) {
        Objects.requireNonNull(file, "file");
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
            throw new RpcException(
                    RpcErrorCode.STAGE_ASSET_INVALID,
                    "Cached asset is missing or not a regular file: " + label
            );
        }
        long size;
        try {
            size = Files.size(file);
        } catch (IOException e) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Failed to stat cached asset " + label + ": " + e.getMessage(),
                    e
            );
        }
        if (size > maxBytes) {
            JsonObject details = new JsonObject();
            details.addProperty("max_bytes", maxBytes);
            details.addProperty("actual_bytes", size);
            details.addProperty("label", label);
            throw new RpcException(
                    RpcErrorCode.STAGE_ASSET_TOO_LARGE,
                    label + " exceeds maximum allowed size of " + maxBytes + " bytes",
                    details
            );
        }
        if (size == 0L) {
            throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + " is empty (0 bytes)");
        }

        String actualSha256;
        try {
            actualSha256 = HashUtil.sha256Hex(file);
        } catch (IOException e) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Failed to hash cached asset " + label + ": " + e.getMessage(),
                    e
            );
        }
        verifyExpectedHashIfPresent(expectedSha256, actualSha256, label);

        try {
            ParsedHeader header = inspectFileHeader(file, size, label);
            return new ValidatedImage(header.format(), header.width(), header.height(), size, actualSha256);
        } catch (IOException e) {
            throw new RpcException(
                    RpcErrorCode.IO_ERROR,
                    "Failed to read cached asset header for " + label + ": " + e.getMessage(),
                    e
            );
        }
    }

    private static void verifyExpectedHashIfPresent(String expectedSha256, String actualSha256, String label) {
        if (expectedSha256 != null && !expectedSha256.isBlank()) {
            if (!HashUtil.constantTimeEqualsHex(expectedSha256, actualSha256)) {
                JsonObject details = new JsonObject();
                details.addProperty("expected_sha256", expectedSha256.toLowerCase());
                details.addProperty("actual_sha256", actualSha256);
                details.addProperty("label", label);
                throw new RpcException(
                        RpcErrorCode.STAGE_ASSET_HASH_MISMATCH,
                        "SHA-256 mismatch for " + label + ": expected " + expectedSha256 + " but got " + actualSha256,
                        details
                );
            }
        }
    }

    private record ParsedHeader(ImageFormat format, int width, int height) {
    }

    private static ParsedHeader inspectFileHeader(Path file, long fileSize, String label) throws IOException {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file), IO_BUFFER_SIZE)) {
            return inspectStreamHeader(in, fileSize, label);
        }
    }

    private static ParsedHeader inspectByteArrayHeader(byte[] data, String label) {
        try (InputStream in = new java.io.ByteArrayInputStream(data)) {
            return inspectStreamHeader(in, data.length, label);
        } catch (IOException e) {
            throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, "Failed to inspect " + label + ": " + e.getMessage(), e);
        }
    }

    private static ParsedHeader inspectStreamHeader(InputStream in, long totalSize, String label) throws IOException {
        byte[] prefix = new byte[33];
        int prefixRead = readUpTo(in, prefix, prefix.length);
        if (prefixRead < 12) {
            throw new RpcException(
                    RpcErrorCode.STAGE_ASSET_INVALID,
                    label + " is too short to be a valid PNG, JPEG, or WebP image (" + prefixRead + " bytes)"
            );
        }

        if (matchesPngMagic(prefix, prefixRead)) {
            return parsePngHeader(prefix, prefixRead, label);
        }
        if (matchesWebpMagic(prefix, prefixRead)) {
            return parseWebpHeader(prefix, prefixRead, totalSize, label);
        }
        if (matchesJpegMagic(prefix, prefixRead)) {
            return parseJpegHeader(prefix, prefixRead, in, label);
        }

        throw new RpcException(
                RpcErrorCode.STAGE_ASSET_INVALID,
                label + " has unsupported or disallowed image magic bytes (only PNG, JPEG, and WebP are permitted)"
        );
    }

    private static boolean matchesPngMagic(byte[] buf, int len) {
        if (len < PNG_MAGIC.length) {
            return false;
        }
        for (int i = 0; i < PNG_MAGIC.length; i++) {
            if (buf[i] != PNG_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    private static ParsedHeader parsePngHeader(byte[] buf, int len, String label) {
        // 8-byte signature + 4-byte length + 4-byte "IHDR" + 13-byte IHDR data + 4-byte CRC = 33 bytes
        if (len < 33) {
            throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": truncated PNG IHDR chunk");
        }
        long ihdrLength = readUint32BE(buf, 8);
        if (ihdrLength != 13L
                || buf[12] != 'I' || buf[13] != 'H' || buf[14] != 'D' || buf[15] != 'R') {
            throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": invalid PNG IHDR chunk header");
        }
        long width = readUint32BE(buf, 16);
        long height = readUint32BE(buf, 20);
        validateDimensions(width, height, ImageFormat.PNG, label);
        return new ParsedHeader(ImageFormat.PNG, (int) width, (int) height);
    }

    private static boolean matchesWebpMagic(byte[] buf, int len) {
        return len >= 12
                && buf[0] == 'R' && buf[1] == 'I' && buf[2] == 'F' && buf[3] == 'F'
                && buf[8] == 'W' && buf[9] == 'E' && buf[10] == 'B' && buf[11] == 'P';
    }

    private static ParsedHeader parseWebpHeader(byte[] buf, int len, long totalSize, String label) {
        if (len < 20) {
            throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": truncated WebP chunk header");
        }
        long riffSize = readUint32LE(buf, 4);
        if (riffSize < 12L || totalSize < 20L) {
            throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": invalid WebP RIFF container size");
        }

        // First chunk FourCC at bytes 12..15, payload size at 16..19
        long chunkSize = readUint32LE(buf, 16);
        if (buf[12] == 'V' && buf[13] == 'P' && buf[14] == '8' && buf[15] == ' ') {
            // Lossy VP8 bitstream
            if (len < 30 || chunkSize < 10L) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": truncated WebP VP8 header");
            }
            int frameTag0 = buf[20] & 0xFF;
            if ((frameTag0 & 0x01) != 0) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": WebP VP8 frame is not a keyframe");
            }
            if ((buf[23] & 0xFF) != 0x9D || (buf[24] & 0xFF) != 0x01 || (buf[25] & 0xFF) != 0x2A) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": invalid WebP VP8 start code");
            }
            int width = readUint16LE(buf, 26) & 0x3FFF;
            int height = readUint16LE(buf, 28) & 0x3FFF;
            validateDimensions(width, height, ImageFormat.WEBP, label);
            return new ParsedHeader(ImageFormat.WEBP, width, height);
        }

        if (buf[12] == 'V' && buf[13] == 'P' && buf[14] == '8' && buf[15] == 'L') {
            // Lossless VP8L bitstream
            if (len < 25 || chunkSize < 5L) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": truncated WebP VP8L header");
            }
            if ((buf[20] & 0xFF) != 0x2F) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": invalid WebP VP8L signature byte");
            }
            long bits = readUint32LE(buf, 21);
            int width = (int) (bits & 0x3FFFL) + 1;
            int height = (int) ((bits >>> 14) & 0x3FFFL) + 1;
            validateDimensions(width, height, ImageFormat.WEBP, label);
            return new ParsedHeader(ImageFormat.WEBP, width, height);
        }

        if (buf[12] == 'V' && buf[13] == 'P' && buf[14] == '8' && buf[15] == 'X') {
            // Extended WebP VP8X header
            if (len < 30 || chunkSize < 10L) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": truncated WebP VP8X header");
            }
            int flags = buf[20] & 0xFF;
            if ((flags & 0x02) != 0) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": animated WebP is not permitted");
            }
            long width = readUint24LE(buf, 24) + 1L;
            long height = readUint24LE(buf, 27) + 1L;
            validateDimensions(width, height, ImageFormat.WEBP, label);
            return new ParsedHeader(ImageFormat.WEBP, (int) width, (int) height);
        }

        throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": unsupported WebP chunk type");
    }

    private static boolean matchesJpegMagic(byte[] buf, int len) {
        return len >= 3
                && (buf[0] & 0xFF) == 0xFF
                && (buf[1] & 0xFF) == 0xD8
                && (buf[2] & 0xFF) == 0xFF;
    }

    private static ParsedHeader parseJpegHeader(byte[] prefix, int prefixLen, InputStream rest, String label) throws IOException {
        ByteCursor cursor = new ByteCursor(prefix, 2, prefixLen, rest);
        while (true) {
            int b = cursor.readByte();
            if (b < 0) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": JPEG ended before SOF0/SOF2 marker");
            }
            if (b != 0xFF) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": malformed JPEG marker alignment");
            }
            int marker;
            do {
                marker = cursor.readByte();
                if (marker < 0) {
                    throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": truncated JPEG marker");
                }
            } while (marker == 0xFF);

            if (marker == 0x00) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": invalid JPEG marker 0xFF00");
            }
            // Standalone markers without length
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                continue;
            }
            // End of image or start of scan before finding SOF0/SOF2
            if (marker == 0xD9 || marker == 0xDA) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": JPEG missing SOF0/SOF2 frame header");
            }

            int lenHi = cursor.readByte();
            int lenLo = cursor.readByte();
            if (lenHi < 0 || lenLo < 0) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": truncated JPEG segment length");
            }
            int segmentLen = (lenHi << 8) | lenLo;
            if (segmentLen < 2) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": invalid JPEG segment length " + segmentLen);
            }
            int payloadLen = segmentLen - 2;

            // SOF0 (0xC0 baseline DCT) or SOF2 (0xC2 progressive DCT)
            if (marker == 0xC0 || marker == 0xC2) {
                if (payloadLen < 6) {
                    throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": truncated JPEG SOF segment");
                }
                int precision = cursor.readByte();
                int hHi = cursor.readByte();
                int hLo = cursor.readByte();
                int wHi = cursor.readByte();
                int wLo = cursor.readByte();
                int components = cursor.readByte();
                if (precision < 0 || hHi < 0 || hLo < 0 || wHi < 0 || wLo < 0 || components < 0) {
                    throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": unexpected EOF in JPEG SOF segment");
                }
                int height = (hHi << 8) | hLo;
                int width = (wHi << 8) | wLo;
                validateDimensions(width, height, ImageFormat.JPEG, label);
                return new ParsedHeader(ImageFormat.JPEG, width, height);
            }

            if (!cursor.skipFully(payloadLen)) {
                throw new RpcException(RpcErrorCode.STAGE_ASSET_INVALID, label + ": truncated JPEG segment payload");
            }
        }
    }

    private static void validateDimensions(long width, long height, ImageFormat format, String label) {
        if (width < MIN_DIMENSION || width > MAX_DIMENSION || height < MIN_DIMENSION || height > MAX_DIMENSION) {
            JsonObject details = new JsonObject();
            details.addProperty("format", format.extension());
            details.addProperty("width", width);
            details.addProperty("height", height);
            details.addProperty("max_dimension", MAX_DIMENSION);
            throw new RpcException(
                    RpcErrorCode.STAGE_ASSET_INVALID,
                    label + " dimensions " + width + "x" + height
                            + " outside allowed range " + MIN_DIMENSION + ".." + MAX_DIMENSION,
                    details
            );
        }
    }

    private static int readUpTo(InputStream in, byte[] dst, int maxLen) throws IOException {
        int off = 0;
        while (off < maxLen) {
            int n = in.read(dst, off, maxLen - off);
            if (n < 0) {
                break;
            }
            off += n;
        }
        return off;
    }

    private static long readUint32BE(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24)
                | ((long) (b[off + 1] & 0xFF) << 16)
                | ((long) (b[off + 2] & 0xFF) << 8)
                | ((long) (b[off + 3] & 0xFF));
    }

    private static long readUint32LE(byte[] b, int off) {
        return ((long) (b[off] & 0xFF))
                | ((long) (b[off + 1] & 0xFF) << 8)
                | ((long) (b[off + 2] & 0xFF) << 16)
                | ((long) (b[off + 3] & 0xFF) << 24);
    }

    private static long readUint24LE(byte[] b, int off) {
        return ((long) (b[off] & 0xFF))
                | ((long) (b[off + 1] & 0xFF) << 8)
                | ((long) (b[off + 2] & 0xFF) << 16);
    }

    private static int readUint16LE(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static final class ByteCursor {
        private final byte[] prefix;
        private int pos;
        private final int prefixEnd;
        private final InputStream rest;

        ByteCursor(byte[] prefix, int startPos, int prefixEnd, InputStream rest) {
            this.prefix = prefix;
            this.pos = startPos;
            this.prefixEnd = prefixEnd;
            this.rest = rest;
        }

        int readByte() throws IOException {
            if (pos < prefixEnd) {
                return prefix[pos++] & 0xFF;
            }
            return rest.read();
        }

        boolean skipFully(int count) throws IOException {
            int remaining = count;
            if (pos < prefixEnd) {
                int take = Math.min(remaining, prefixEnd - pos);
                pos += take;
                remaining -= take;
            }
            byte[] discard = remaining > 0 ? new byte[Math.min(remaining, 4096)] : null;
            while (remaining > 0) {
                int n = rest.read(discard, 0, Math.min(remaining, discard.length));
                if (n < 0) {
                    return false;
                }
                remaining -= n;
            }
            return true;
        }
    }
}
