package dev.chiffon.launcher.runtime;

import java.net.URI;
import java.util.List;
import java.util.Objects;

/**
 * Resolves official Java runtime download candidates (with official SHA-256 checksums) for on-demand installation.
 */
public interface RuntimeCatalogProvider {
    record RuntimeDownloadCandidate(
            String providerName,
            int major,
            String version,
            String os,
            String arch,
            String archiveType,
            URI downloadUrl,
            String sha256,
            Long sizeBytes
    ) {
        public RuntimeDownloadCandidate {
            Objects.requireNonNull(providerName, "providerName");
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(os, "os");
            Objects.requireNonNull(arch, "arch");
            Objects.requireNonNull(archiveType, "archiveType");
            Objects.requireNonNull(downloadUrl, "downloadUrl");
            Objects.requireNonNull(sha256, "sha256");
        }
    }

    /**
     * Returns an ordered list of download candidates (primary first, fallback sources after).
     * Every candidate MUST include an official 64-char hex SHA-256 checksum.
     */
    List<RuntimeDownloadCandidate> resolveCandidates(int major, RuntimePlatform platform);
}
