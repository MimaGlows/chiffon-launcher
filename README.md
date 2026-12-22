# Chiffon Launcher

> **Status: Early Development** — This repository is currently in the initial design and setup phase. Source code and pre-release builds will be published here as milestones are completed.

**Chiffon Launcher** is a free, open-source, strictly non-commercial desktop launcher for *Minecraft: Java Edition* (Windows and macOS). It is the companion desktop application to [**Chiffon Updater**](https://github.com/MimaGlows/chiffon-updater), designed around a clean, server-centric multi-source experience for private and community servers.

## Planned Scope

- **Multi-Source Server Switching:** Subscribe to and switch between multiple community server update sources from a single launcher, with isolated instance directories.
- **Declarative Server Presentation:** Each source can configure a fixed set of visual and informational slots (logo, theme color, background image, release announcements, and social links) using strictly declarative data—no remote HTML or arbitrary scripts are executed inside the launcher shell.
- **Automated Signed Sync:** Reuses the shared, zero-dependency Java core from Chiffon Updater to verify Ed25519-signed manifests and synchronize required modpack files, alongside downloading the matching Minecraft version, mod loader (Fabric / NeoForge), and managed Java runtime.
- **Official Account Support:** Authenticates genuine *Minecraft: Java Edition* accounts through official Microsoft OAuth 2.0 flows.

## Authentication & Security

- **Public client only:** Uses official Microsoft OAuth 2.0 public client flows (Device Code Flow and/or Authorization Code Flow with PKCE) via the user's system browser or Microsoft's official verification page.
- **No password scraping & no embedded secrets:** No embedded webview handles user passwords, and no OAuth Client Secret is stored or distributed.
- **Minimal scopes:** Requests only `XboxLive.signin` and `offline_access` to exchange tokens through Xbox Live, XSTS, and Minecraft Services (`login_with_xbox`) to verify game ownership, fetch the player profile, and launch the local client.
- **Ownership compliance:** Does not bypass *Minecraft* ownership checks or redistribute proprietary game assets. Official game files are fetched directly from official Mojang/Microsoft endpoints.

## Privacy & Security

- **Zero telemetry:** Chiffon Launcher does not collect analytics, usage metrics, crash telemetry, or personal data.
- **Local-only credential storage:** Authentication and refresh tokens are stored exclusively on the user's local device using OS-provided secure storage (Windows DPAPI / macOS Keychain). Credentials are never sent to any developer server or third-party update source.
- **Network boundaries:** Outbound connections are limited to official Microsoft, Mojang, and mod-loader endpoints, plus the update sources explicitly added by the user.

## Related Project

- **Chiffon Updater:** [https://github.com/MimaGlows/chiffon-updater](https://github.com/MimaGlows/chiffon-updater) (AGPL-3.0-or-later, releases and source code available on [GitHub Releases](https://github.com/MimaGlows/chiffon-updater/releases))

*(Once the Modrinth page for Chiffon Updater is approved and public, its link will also be added here.)*

## License

Licensed under the **GNU Affero General Public License v3.0 or later (AGPL-3.0-or-later)**. See the [LICENSE](LICENSE) file for details.

---

*NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.*

**Documents:** [Privacy Policy](PRIVACY.md) · [MVP Technical Specification](docs/SPEC.md)
