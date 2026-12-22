# Privacy Policy — Chiffon Launcher

**Effective Date:** December 22, 2026  
**Repository:** [https://github.com/MimaGlows/chiffon-launcher](https://github.com/MimaGlows/chiffon-launcher)  
**License:** GNU AGPL-3.0-or-later

## 1. Overview

**Chiffon Launcher** is a free, open-source, strictly non-commercial desktop launcher for *Minecraft: Java Edition*. It is designed with a **local-first, zero-telemetry** architecture. The project maintainer does not operate a central user-account server, analytics backend, or crash-reporting service for this launcher.

## 2. Information We Do Not Collect

Chiffon Launcher does **not** collect, transmit, store, or sell:

- Usage analytics, session metrics, or behavioral telemetry.
- Automated crash dumps or hardware fingerprinting data.
- Microsoft account passwords, security codes, or payment information.
- Lists of your installed servers, modpacks, or *Minecraft* world saves.
- Personal identifiers sent to the developer (such as IP addresses, email addresses, or usernames).

## 3. Authentication & Microsoft Account Data

To launch *Minecraft: Java Edition* with an official account, Chiffon Launcher implements Microsoft's official OAuth 2.0 public client flows (Device Code Flow and/or Authorization Code Flow with PKCE):

- **No password handling:** Sign-in takes place solely in your system web browser or on Microsoft's official verification page. No embedded webview is used to capture credentials, and no OAuth Client Secret is stored or distributed.
- **Minimal scopes:** The launcher requests only `XboxLive.signin` and `offline_access`.
- **Token exchange:** Your authentication token is exchanged directly with Microsoft, Xbox Live, XSTS, and *Minecraft* Services (`login_with_xbox`) to verify genuine game ownership, fetch your player profile (username and UUID), and pass a valid session to the local game client.
- **No third-party credential sharing:** Authentication tokens, refresh tokens, and session credentials are never sent to the developer or to any third-party update source you subscribe to.

## 4. Local-Only Storage

All data generated or managed by Chiffon Launcher remains strictly on your local device:

- **Credentials:** OAuth and refresh tokens are stored using operating-system-provided secure storage (Windows DPAPI or macOS Keychain), not in plaintext configuration files.
- **Launcher & Instance Data:** Subscribed source manifests, trust records (public key fingerprints), user preferences, downloaded game files, and modpacks are stored in local application directories.
- **Diagnostic Logs:** Local log files are written solely for troubleshooting. Tokens and sensitive session credentials are excluded from logs and never automatically uploaded.

## 5. Outbound Network Connections

Chiffon Launcher communicates only with the endpoints required to operate:

| Destination | Purpose | Data Sent |
| :--- | :--- | :--- |
| **Microsoft / Xbox Live / Mojang APIs** | Official OAuth sign-in, ownership verification, and downloading official *Minecraft* game files and assets | Standard authentication requests (to official endpoints only) and anonymous file download requests |
| **Mod Loader & Java Runtime Providers** | Downloading required mod loader metadata/libraries (e.g., Fabric, NeoForge) and managed Java runtimes | Standard HTTP/HTTPS download requests |
| **User-Configured Chiffon Update Sources** | Checking signed manifests, downloading modpack files, fetching declarative stage metadata (logo, theme color, background, announcements, social links), and reading server status | Standard HTTP/HTTPS requests only; **never** Microsoft or *Minecraft* session tokens |

### Independent Update Sources & External Links

Community server update sources are operated by independent third parties. Before downloading files from a new source, Chiffon Launcher requires explicit user consent and displays the source's Ed25519 public key fingerprint. Your network requests to a third-party update source (such as your IP address and requested file paths) are subject to that operator's own privacy practices.

Server social links configured in the launcher are restricted to `https://` URLs and open strictly in your external system browser.

## 6. Data Retention & Deletion

Because no data is collected by the developer, you have full control over your local data:

- **Sign out:** Removing an account in the launcher deletes its stored tokens from Windows DPAPI or macOS Keychain.
- **Revoke access:** You may revoke Chiffon Launcher's access at any time from your Microsoft Account permissions page ([https://account.live.com/consent/Manage](https://account.live.com/consent/Manage)).
- **Remove all data:** Uninstalling the launcher and deleting its local data directory removes all saved sources, preferences, caches, and logs.

## 7. Transparency & Source Code

Chiffon Launcher is licensed under **GNU AGPL-3.0-or-later**. All network, authentication, and storage behaviors can be independently audited in the public repository.

## 8. Changes to This Policy

If the launcher's data-handling practices change, this document will be updated in the repository along with its effective date.

## 9. Contact

For privacy questions or security concerns, please open an issue at [https://github.com/MimaGlows/chiffon-launcher/issues](https://github.com/MimaGlows/chiffon-launcher/issues). *(For sensitive security disclosures, please refer to the repository's security contact policy once published rather than posting secrets publicly.)*

---

*NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.*
