package dev.chiffon.launcher.runtime;

import dev.chiffon.launcher.shared.SharedResourceCoordinator;
import dev.chiffon.launcher.sidecar.RpcErrorCode;
import dev.chiffon.launcher.sidecar.RpcException;
import kala.compress.archivers.tar.TarArchiveEntry;
import kala.compress.archivers.tar.TarArchiveReader;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Safe archive extractor for Java runtimes supporting {@code .zip} and {@code .tar.gz} / {@code .tgz}.
 *
 * <p>Uses standard JDK {@link ZipFile} for ZIP archives and {@code kala.compress.archivers.tar.TarArchiveReader}
 * (already transitively bundled via {@code HMCLCore}, zero new Gradle dependencies) + {@link GZIPInputStream}
 * for {@code .tar.gz} archives.
 *
 * <p>Security invariants:
 * <ul>
 *   <li>Strictly blocks Zip Slip and Tar Slip: rejects absolute paths, Windows drive prefixes,
 *       UNC paths, NUL bytes, {@code ..} segments, and any resolved path failing
 *       {@code normalize().startsWith(targetDir)}.</li>
 *   <li>Strictly rejects symbolic links and hard links whose resolved target escapes {@code targetDir},
 *       and refuses to traverse through any symlink parent directory inside {@code targetDir}.</li>
 *   <li>Enforces a cumulative decompressed byte cap to defeat zip/gzip bombs.</li>
 *   <li>Restores POSIX executable bits on macOS/Unix for {@code .tar.gz} entries.</li>
 * </ul>
 */
public final class RuntimeArchiveExtractor {
    public static final long DEFAULT_MAX_EXTRACTED_BYTES = 2L * 1024L * 1024L * 1024L; // 2 GiB
    private static final int COPY_BUFFER_SIZE = 32 * 1024;

    private final long maxExtractedBytes;

    public RuntimeArchiveExtractor() {
        this(DEFAULT_MAX_EXTRACTED_BYTES);
    }

    public RuntimeArchiveExtractor(long maxExtractedBytes) {
        if (maxExtractedBytes <= 0L) {
            throw new IllegalArgumentException("maxExtractedBytes must be positive: " + maxExtractedBytes);
        }
        this.maxExtractedBytes = maxExtractedBytes;
    }

    /**
     * Extracts {@code archiveFile} into {@code extractRoot} and returns the effective runtime root directory
     * (unwrapping a single top-level wrapper directory if present, e.g. {@code jdk-25.0.1+8-jre/}).
     */
    public Path extract(
            Path archiveFile,
            String archiveType,
            Path extractRoot,
            SharedResourceCoordinator.CancellationToken cancellation
    ) {
        Objects.requireNonNull(archiveFile, "archiveFile");
        Objects.requireNonNull(archiveType, "archiveType");
        Objects.requireNonNull(extractRoot, "extractRoot");

        Path normalizedRoot = extractRoot.toAbsolutePath().normalize();
        try {
            Files.createDirectories(normalizedRoot);
            String type = archiveType.trim().toLowerCase(Locale.ROOT);
            if ("zip".equals(type)) {
                extractZip(archiveFile, normalizedRoot, cancellation);
            } else if ("tar.gz".equals(type) || "tgz".equals(type)) {
                extractTarGz(archiveFile, normalizedRoot, cancellation);
            } else {
                throw new RpcException(
                        RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                        "Unsupported runtime archive type: '" + archiveType + "'"
                );
            }
            return unwrapSingleTopLevelDirectory(normalizedRoot);
        } catch (RpcException e) {
            throw e;
        } catch (java.util.concurrent.CancellationException e) {
            throw e;
        } catch (Exception e) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                    "Failed to extract Java runtime archive: " + e.getMessage(),
                    e
            );
        }
    }

    private void extractZip(
            Path zipPath,
            Path extractRoot,
            SharedResourceCoordinator.CancellationToken cancellation
    ) throws IOException {
        long totalBytes = 0L;
        byte[] buffer = new byte[COPY_BUFFER_SIZE];

        try (ZipFile zipFile = new ZipFile(zipPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                checkCancelled(cancellation);
                ZipEntry entry = entries.nextElement();
                String rawName = entry.getName();
                Path target = resolveSafeEntryPath(extractRoot, rawName);
                if (target == null) {
                    continue;
                }

                if (entry.isDirectory()) {
                    ensureNoSymlinkAncestors(extractRoot, target);
                    Files.createDirectories(target);
                    continue;
                }

                Path parent = target.getParent();
                if (parent != null) {
                    ensureNoSymlinkAncestors(extractRoot, parent);
                    Files.createDirectories(parent);
                }
                if (Files.isSymbolicLink(target)) {
                    throw new RpcException(
                            RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                            "Refusing to overwrite symlink during ZIP extraction: " + rawName
                    );
                }

                try (InputStream in = zipFile.getInputStream(entry);
                     OutputStream out = Files.newOutputStream(
                             target,
                             StandardOpenOption.CREATE,
                             StandardOpenOption.TRUNCATE_EXISTING,
                             StandardOpenOption.WRITE
                     )) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        checkCancelled(cancellation);
                        totalBytes += read;
                        if (totalBytes > maxExtractedBytes) {
                            throw new RpcException(
                                    RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                                    "Extracted runtime archive exceeds maximum size limit (" + maxExtractedBytes + " bytes)"
                            );
                        }
                        out.write(buffer, 0, read);
                    }
                }
            }
        }
    }

    private void extractTarGz(
            Path tarGzPath,
            Path extractRoot,
            SharedResourceCoordinator.CancellationToken cancellation
    ) throws IOException {
        Path parentDir = extractRoot.getParent() != null ? extractRoot.getParent() : extractRoot;
        Path tempTar = parentDir.resolve(".tmp-untar-" + UUID.randomUUID() + ".tar");
        byte[] buffer = new byte[COPY_BUFFER_SIZE];
        try {
            // Bounded GZIP decompression to temp .tar (defends against gzip bombs)
            long tarBytes = 0L;
            try (GZIPInputStream gzipIn = new GZIPInputStream(Files.newInputStream(tarGzPath));
                 OutputStream tarOut = Files.newOutputStream(
                         tempTar,
                         StandardOpenOption.CREATE_NEW,
                         StandardOpenOption.WRITE
                 )) {
                int read;
                while ((read = gzipIn.read(buffer)) != -1) {
                    checkCancelled(cancellation);
                    tarBytes += read;
                    if (tarBytes > maxExtractedBytes) {
                        throw new RpcException(
                                RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                                "Decompressed tar stream exceeds maximum size limit (" + maxExtractedBytes + " bytes)"
                        );
                    }
                    tarOut.write(buffer, 0, read);
                }
            }

            long totalBytes = 0L;
            try (TarArchiveReader reader = new TarArchiveReader(tempTar)) {
                for (TarArchiveEntry entry : reader.getEntries()) {
                    checkCancelled(cancellation);
                    String rawName = entry.getName();
                    Path target = resolveSafeEntryPath(extractRoot, rawName);
                    if (target == null) {
                        continue;
                    }

                    if (entry.isDirectory()) {
                        ensureNoSymlinkAncestors(extractRoot, target);
                        Files.createDirectories(target);
                        continue;
                    }

                    if (entry.isSymbolicLink() || entry.isLink()) {
                        String linkName = entry.getLinkName();
                        validateSafeLinkTarget(extractRoot, target, rawName, linkName, entry.isSymbolicLink());
                        Path parent = target.getParent();
                        if (parent != null) {
                            ensureNoSymlinkAncestors(extractRoot, parent);
                            Files.createDirectories(parent);
                        }
                        if (entry.isSymbolicLink()) {
                            try {
                                Files.deleteIfExists(target);
                                Files.createSymbolicLink(target, Path.of(linkName));
                            } catch (UnsupportedOperationException | IOException e) {
                                // Windows without Developer Mode / elevated symlink privilege: skip benign in-bounds symlink
                                if (!isWindowsHost()) {
                                    throw new RpcException(
                                            RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                                            "Failed to create symlink '" + rawName + "' -> '" + linkName + "': " + e.getMessage(),
                                            e
                                    );
                                }
                            }
                        } else {
                            Path hardTarget = extractRoot.resolve(normalizeLinkRelative(linkName)).normalize();
                            if (Files.isRegularFile(hardTarget)) {
                                Files.copy(hardTarget, target);
                            }
                        }
                        continue;
                    }

                    if (!entry.isFile()) {
                        continue;
                    }

                    Path parent = target.getParent();
                    if (parent != null) {
                        ensureNoSymlinkAncestors(extractRoot, parent);
                        Files.createDirectories(parent);
                    }
                    if (Files.isSymbolicLink(target)) {
                        throw new RpcException(
                                RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                                "Refusing to overwrite symlink during TAR extraction: " + rawName
                        );
                    }

                    try (InputStream in = reader.getInputStream(entry);
                         OutputStream out = Files.newOutputStream(
                                 target,
                                 StandardOpenOption.CREATE,
                                 StandardOpenOption.TRUNCATE_EXISTING,
                                 StandardOpenOption.WRITE
                         )) {
                        int read;
                        while ((read = in.read(buffer)) != -1) {
                            checkCancelled(cancellation);
                            totalBytes += read;
                            if (totalBytes > maxExtractedBytes) {
                                throw new RpcException(
                                        RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                                        "Extracted runtime archive exceeds maximum size limit (" + maxExtractedBytes + " bytes)"
                                );
                            }
                            out.write(buffer, 0, read);
                        }
                    }

                    applyPosixExecutableBitIfNeeded(target, entry.getMode());
                }
            }
        } finally {
            try {
                Files.deleteIfExists(tempTar);
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Validates an archive entry path against Zip Slip / Tar Slip and returns the normalized path strictly inside
     * {@code extractRoot}. Returns {@code null} only for benign {@code "."} or {@code "./"} root directory entries.
     */
    static Path resolveSafeEntryPath(Path extractRoot, String rawName) {
        if (rawName == null || rawName.isEmpty()) {
            throw new RpcException(RpcErrorCode.RUNTIME_EXTRACT_FAILED, "Archive contains empty entry path");
        }
        if (rawName.indexOf('\0') >= 0) {
            throw new RpcException(RpcErrorCode.RUNTIME_EXTRACT_FAILED, "Archive entry contains NUL byte");
        }

        String normalizedSeparators = rawName.replace('\\', '/');
        if (normalizedSeparators.startsWith("/")
                || normalizedSeparators.startsWith("//")
                || hasWindowsDrivePrefix(normalizedSeparators)) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                    "Archive entry uses disallowed absolute path: '" + rawName + "'"
            );
        }

        // Strip trailing slashes for directory entries
        String trimmed = normalizedSeparators;
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty() || ".".equals(trimmed)) {
            return null;
        }

        String[] segments = trimmed.split("/");
        Path current = extractRoot;
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg) || hasWindowsDrivePrefix(seg)) {
                throw new RpcException(
                        RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                        "Archive entry attempts path traversal: '" + rawName + "'"
                );
            }
            current = current.resolve(seg);
        }

        Path resolved = current.toAbsolutePath().normalize();
        if (!resolved.startsWith(extractRoot) || resolved.equals(extractRoot)) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                    "Archive entry escapes target extraction directory: '" + rawName + "'"
            );
        }
        return resolved;
    }

    static void validateSafeLinkTarget(
            Path extractRoot,
            Path linkLocation,
            String entryName,
            String linkTarget,
            boolean isSymbolic
    ) {
        if (linkTarget == null || linkTarget.isBlank() || linkTarget.indexOf('\0') >= 0) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                    "Archive link entry has invalid target: '" + entryName + "'"
            );
        }
        String normalizedSep = linkTarget.replace('\\', '/');
        if (normalizedSep.startsWith("/") || hasWindowsDrivePrefix(normalizedSep)) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                    "Archive symlink/hardlink uses disallowed absolute target: '" + entryName + "' -> '" + linkTarget + "'"
            );
        }

        Path base = isSymbolic
                ? (linkLocation.getParent() != null ? linkLocation.getParent() : extractRoot)
                : extractRoot;
        Path resolved = base.resolve(normalizedSep).toAbsolutePath().normalize();
        if (!resolved.startsWith(extractRoot)) {
            throw new RpcException(
                    RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                    "Archive symlink/hardlink escapes extraction directory: '" + entryName + "' -> '" + linkTarget + "'"
            );
        }
    }

    private static void ensureNoSymlinkAncestors(Path extractRoot, Path pathInsideRoot) {
        Path current = pathInsideRoot.toAbsolutePath().normalize();
        while (current != null && !current.equals(extractRoot)) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw new RpcException(
                        RpcErrorCode.RUNTIME_EXTRACT_FAILED,
                        "Refusing to traverse symbolic link during archive extraction: " + current
                );
            }
            current = current.getParent();
        }
    }

    private static Path unwrapSingleTopLevelDirectory(Path extractRoot) throws IOException {
        List<Path> children;
        try (Stream<Path> stream = Files.list(extractRoot)) {
            children = stream.toList();
        }
        if (children.size() == 1 && Files.isDirectory(children.get(0), LinkOption.NOFOLLOW_LINKS)) {
            Path single = children.get(0);
            // Keep Contents/Home under macOS .jdk bundle structure intact; unwrap outer jdk-* wrapper folder
            if (Files.isDirectory(single.resolve("bin"))
                    || Files.isDirectory(single.resolve("Contents").resolve("Home").resolve("bin"))) {
                return single;
            }
        }
        return extractRoot;
    }

    private static void applyPosixExecutableBitIfNeeded(Path file, int mode) {
        if ((mode & 0111) == 0 || isWindowsHost()) {
            return;
        }
        try {
            Set<PosixFilePermission> current = EnumSet.copyOf(Files.getPosixFilePermissions(file));
            if ((mode & 0100) != 0) {
                current.add(PosixFilePermission.OWNER_EXECUTE);
            }
            if ((mode & 0010) != 0) {
                current.add(PosixFilePermission.GROUP_EXECUTE);
            }
            if ((mode & 0001) != 0) {
                current.add(PosixFilePermission.OTHERS_EXECUTE);
            }
            Files.setPosixFilePermissions(file, current);
        } catch (UnsupportedOperationException | IOException ignored) {
        }
    }

    private static String normalizeLinkRelative(String linkName) {
        return linkName.replace('\\', '/');
    }

    private static boolean hasWindowsDrivePrefix(String value) {
        return value.length() >= 2
                && Character.isLetter(value.charAt(0))
                && value.charAt(1) == ':';
    }

    private static boolean isWindowsHost() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static void checkCancelled(SharedResourceCoordinator.CancellationToken cancellation) {
        if (cancellation != null) {
            cancellation.throwIfCancelled();
        } else if (Thread.currentThread().isInterrupted()) {
            throw new java.util.concurrent.CancellationException("Extraction interrupted");
        }
    }
}
