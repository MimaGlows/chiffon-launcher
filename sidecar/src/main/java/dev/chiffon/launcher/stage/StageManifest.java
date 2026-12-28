package dev.chiffon.launcher.stage;

import java.net.URI;
import java.util.List;
import java.util.Objects;

/**
 * Immutable, schema-validated representation of a signed {@code stage.json} manifest (schema v1).
 */
public record StageManifest(
        int schemaVersion,
        String packId,
        long revision,
        String keyId,
        String updatedAt,
        String displayName,
        String serverAddress,
        String statusUrl,
        String quickPlayAddress,
        String themeColor,
        AssetRef logo,
        List<AssetRef> backgrounds,
        int backgroundIntervalMs,
        List<Announcement> announcements,
        List<Link> links
) {
    public StageManifest {
        Objects.requireNonNull(packId, "packId");
        backgrounds = List.copyOf(Objects.requireNonNull(backgrounds, "backgrounds"));
        announcements = List.copyOf(Objects.requireNonNull(announcements, "announcements"));
        links = List.copyOf(Objects.requireNonNull(links, "links"));
    }

    public record AssetRef(
            String url,
            URI uri,
            String sha256
    ) {
        public AssetRef {
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(uri, "uri");
        }
    }

    public record Announcement(
            String id,
            String title,
            String bodyMarkdown,
            String date,
            boolean pinned
    ) {
        public Announcement {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(bodyMarkdown, "bodyMarkdown");
        }
    }

    public record Link(
            String label,
            String url,
            String icon
    ) {
        public Link {
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(icon, "icon");
        }
    }
}
