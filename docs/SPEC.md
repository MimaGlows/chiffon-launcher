# Chiffon Launcher — MVP Technical Specification

**Status:** Locked (MVP Baseline v1 — Ready for Scaffolding)  
**Last Updated:** December 22, 2026  
**Target Release:** v0.1.0 (MVP)  
**License:** GNU AGPL-3.0-or-later  
**Companion Project:** [Chiffon Updater](https://github.com/MimaGlows/chiffon-updater)  
**Privacy Policy:** [PRIVACY.md](../PRIVACY.md)

## 1. Overview & Goals

**Chiffon Launcher** is a cross-platform desktop launcher for *Minecraft: Java Edition* (Windows and macOS). It provides a **server-centric, multi-source stage** inspired by modern game launchers, allowing players to subscribe to independent community servers, switch between them cleanly, and launch the exact modpack environment required without manually installing Java or dragging mod folders.

### Primary Design Goals

- **Offline-ready, zero-install launch:** Players download, extract, and launch immediately without pre-installing a JDK/JRE or running an installer.
- **Balanced distribution without Chromium:** Reuse OS-native WebViews so an offline all-in-one archive stays around **55–65 MB** (including a full JRE 21), while keeping future incremental shell/sidecar updates around **10–15 MB**.
- **Single source of truth for sync:** Reuse the battle-tested, zero-dependency Java `:core` from `Chiffon Updater` instead of rewriting Ed25519 verification and atomic transaction recovery.
- **Strict security isolation:** Remote server presentation is purely declarative and signed; untrusted sources can never execute scripts or access authentication tokens.

## 2. Scope & Explicit Non-Goals (MVP)

| In Scope (MVP) | Out of Scope (Non-Goals for MVP) |
| :--- | :--- |
| Windows (portable ZIP) and macOS (separate ARM64 / x64 archives) | **Linux support** (deferred to Post-MVP due to WebKitGTK 4.1, AppImage size, and `glibc`/Wayland variance) |
| Subscribe to, switch between, and remove **Chiffon update sources** with isolated instance directories | General-purpose mod browser or cross-platform catalog search (e.g., Modrinth/CurseForge) |
| **Bounded multi-source concurrent downloads** with shared resource pool deduplication | Custom button layouts, arbitrary themes, or remote HTML/CSS/JS execution inside the launcher shell |
| Bundled full **JRE 21** + on-demand download of **Java 25** (for *Minecraft* 26.x) | Near-term **GraalVM Native Image** packaging or `jlink`-stripped JREs |
| Automatic download of required *Minecraft* versions, mod loaders (Fabric / NeoForge), and signed modpack files | `EntryPoint` wrapper to hide child process CLI arguments (deferred to Post-MVP) |
| Official Microsoft OAuth 2.0 authentication (Auth Code + PKCE, Device Code fallback) with multi-account switching | Offline/cracked authentication bypasses, embedded webview password entry, hardcoded Client Secrets, or telemetry |
| **5-slot declarative stage** UI driven by independent, signed `stage.json` + live server status display | SVG or video backgrounds, forced onboarding tutorials, or bloated instance editors |
| Zero mandatory UI changes to `chiffon-server` | Modifying the in-game `Chiffon Updater` mod version matrix (remains focused on 1.21.1, 26.1.2, and 26.3) |

## 3. High-Level Architecture & Distribution Strategy

Chiffon Launcher uses a **two-process architecture**: a thin **Tauri v2** desktop shell supervising a long-lived **headless Java sidecar**.

### 3.1 Bundled Runtime & Packaging (Offline All-in-One)

- **Bundled Full JRE 21:** Every release bundles a **complete, unstripped JRE 21** (Eclipse Temurin or Microsoft Build of OpenJDK) inside a dedicated read-only subdirectory (e.g., `runtime/jre-21/`). `jlink` stripping is intentionally avoided so arbitrary *Minecraft* mods and `HMCLCore` never hit missing-module errors.
- **Process Isolation:** The sidecar and any Java 21 *Minecraft* client share the same immutable JRE 21 directory, but always execute as **separate JVM processes** with independent memory limits and arguments.
- **On-Demand Java 25:** Java 25 (required for *Minecraft* 26.x) is **not** pre-bundled. When a user launches or installs a 26.x source, the Java sidecar downloads, verifies, and extracts a managed Java 25 runtime into the shared runtime pool.
- **Decoupled Updates:** Because `runtime/jre-21/` is stored separately from the shell executable and sidecar JAR, future launcher updates only need to replace the shell/sidecar (~10–15 MB) whenever the JRE version is unchanged.
- **No Single-File Self-Extractor:** Extracting an entire JRE on every cold start slows launch and triggers antivirus false positives. Archives are distributed as standard extract-and-run folders/bundles.

### 3.2 Platform Matrix & Data Directories

| Platform | Package Format & Target Size | WebView Runtime | Mutable Data Directory | Credential Storage |
| :--- | :--- | :--- | :--- | :--- |
| **Windows** | Portable `.zip` (~55–65 MB; x64) | System **WebView2 Evergreen** (not bundled; prompt with official installer link if absent) | Portable `./data/` when directory is writable; fallback to `%LOCALAPPDATA%\ChiffonLauncher` (or prompt) if read-only | **Windows DPAPI / Credential Manager** (never plaintext in `./data/`) |
| **macOS** | Separate **ARM64** & **x64** `.dmg` / `.zip` (~55–65 MB each; no Universal binary) | Built-in **WKWebView** (macOS 10.15+) | `~/Library/Application Support/ChiffonLauncher/` (`.app` stays strictly read-only) | **macOS Keychain** |

- **Portable Credential Safety (Windows):** Because OAuth tokens are bound to the local OS user via DPAPI rather than written into `./data/`, sharing or copying the portable launcher folder never leaks accounts.
- **macOS Gatekeeper:** Until an Apple Developer signing certificate is obtained for notarization, documentation instructs users on the standard first-launch macOS security approval step.
- **Dynamic Protocol Registration (`chiffon://`):** Without a Windows installer, the launcher registers `HKCU\Software\Classes\chiffon` (no administrator privileges required) on first run or from settings, and refreshes the path if the portable folder is moved.

## 4. Responsibility Boundaries

| Layer | Owns | Must NOT Do |
| :--- | :--- | :--- |
| **Tauri v2 Shell (Rust)** | Window lifecycle, single-instance lock, ephemeral `127.0.0.1:0` PKCE callback listener, OS-level secure credential storage (DPAPI / Keychain), sidecar process supervision, local IPC framing, safe external URL opening (system browser), dynamic `chiffon://` registration, launcher updates | Re-implement Ed25519 manifest verification, atomic modpack rollback, or *Minecraft* download protocols |
| **Frontend UI (WebView)** | Rendering the multi-source switcher, 5-slot declarative stage, trust confirmation dialogs, global multi-task drawer, and settings | Execute remote HTML/JS/CSS, read raw tokens directly, use `dangerouslySetInnerHTML`, or hold authoritative cross-module sync state |
| **Java Sidecar** | `chiffon-core` sync engine (verification, trust state, sharded bundles, atomic commit/rollback), `HMCLCore` thin adapter, bounded multi-source task scheduler, shared resource pool single-flight locking, on-demand Java 25 download, optional SLP server status queries | Open any listening TCP/UDP port, write plaintext OAuth tokens to disk, log credentials, print to raw `stdout`, or render UI |

## 5. Core Reuse & `HMCLCore` Thin Adapter

### 5.1 Shared Sync Core (`chiffon-core`)

`Chiffon Launcher` consumes the pure Java 21, zero-dependency `:core` module directly from `Chiffon Updater` (via Gradle Composite Build during development, pinned releases/artifacts for production). All manifest verification, `SourceTrustEvaluator` checks, folder-level optional content selections, and crash-recoverable commits remain identical across the in-game mod and desktop launcher.

Before enabling multi-source concurrency, `chiffon-core` usage must be verified to hold **no shared mutable static state**, with strictly isolated `.chiffon-staging` directories and lock files per stage instance.

### 5.2 `HMCLCore` Isolation Layer (Plan A — Headless Submodule Integration)

Because the entire Chiffon suite is licensed under **GNU AGPL-3.0-or-later**, `HMCLCore` is integrated for mature *Minecraft* execution primitives (Piston-meta parsing, official library/asset downloads, Fabric/NeoForge/Forge installers, and launch command assembly) in accordance with GPL-3.0 / AGPL-3.0 Section 13 compatibility.

- **Pinned Submodule & Composite Build:** Upstream HMCL is pinned as a Git submodule at `third_party/HMCL` locked strictly to commit `95fefc26d3038ed7e90b73b4f8def42c3c10a352`. The Java sidecar (`sidecar/`) consumes `:HMCLCore` via Gradle `includeBuild("../third_party/HMCL")` with an **explicit `dependencySubstitution`** mapping `module("org.jackhuang:HMCLCore")` to `project(":HMCLCore")`.
- **License & Attribution (`GPL-3.0-or-later WITH AdditionRef-HMCL`):** Upstream `HMCLCore` is licensed under **`GPL-3.0-or-later WITH AdditionRef-HMCL`** (including the HMCL Section 7(b)/(c) Additional Terms). Original copyright headers on `HMCLCore` files must be preserved untouched; any local modifications must carry dated GPL-3.0 Section 5(a) modification notices; and both `THIRD-PARTY-NOTICES.md` and the launcher's "About / Open Source Licenses" UI must include the complete upstream `LICENSE`, HMCL Additional Terms, and original copyright notices. The combined launcher is distributed under **AGPL-3.0-or-later**.
- **Headless Patch Strategy:** Headless scheduler adaptations are maintained exclusively as tracked patch files in the main repository under `patches/hmcl/0001-headless-scheduler.patch` (never as untracked local edits inside `third_party/HMCL`), applied and checked via `scripts/hmcl-patch.ps1` / `scripts/hmcl-patch.sh` (`--check` / `--apply`) and a Gradle verification task. The Java sidecar **must** always be launched with **`-Dhmcl.headless=true`**, ensuring `Schedulers.runOnFxThreadAndWait`, `Schedulers.javafx()`, and `JAVAFX_EXECUTOR` never load `javafx.application.Platform` and never suffer single-thread re-entrant deadlocks.
- **Runtime Dependencies & Thin Distribution:**
  - The sidecar runtime classpath includes **only `javafx-base`** with an explicit platform Maven classifier (`win`, `mac`, or `mac-aarch64`). **`javafx-graphics` and `javafx-controls` are strictly prohibited** from entering the final `lib/` directory (enforced by a Gradle build assertion).
  - Distribution output uses the Gradle `application` plugin thin layout (`sidecar.jar + lib/`), preserving `HMCLCore.jar` intact with its embedded `assets/game/HMCLTransformerDiscoveryService-1.0.jar` and `assets/game/HMCLMultiMCBootstrap-1.0.jar` (verified by Gradle build assertions).
- **Sidecar `main()` Initialization Order:**
  1. As the **very first line of `main()`**, capture raw `FileDescriptor.out` for the dedicated NDJSON JSON-RPC writer and immediately redirect `System.out` to `System.err`.
  2. Verify `-Dhmcl.headless=true` is active.
  3. **Before any other `HMCLCore` call**, execute `CacheRepository.setInstance(new DefaultCacheRepository(<managed-cache-dir>))` pointing at the launcher's managed cache directory so `HMCLCore` never writes to unmanaged default cache locations.
- **Strict Adapter Isolation & 3 Hard Boundaries:** `HMCLCore` types, `Task` schedulers, and exceptions must never leak into the IPC layer or frontend. All interactions pass through three narrow internal interfaces under `sidecar/` enforcing three non-negotiable boundaries:
  1. **`AuthProviderAdapter`** — Implemented directly in **pure Java `HttpClient`** for OAuth exchange (`Microsoft → Xbox Live → XSTS → Minecraft Services`) using official endpoints and an independent Client ID. It **must NOT reference `HMCLCore`'s `MicrosoftAccount`** (or `Account` / JavaFX-bound account classes) and only passes an immutable `AuthInfo` value object to the launcher.
  2. **`GameLaunchAdapter`** — Resolves the target JVM, constructs launch arguments, spawns the detached game process, and tracks lifecycle events. It is **strictly forbidden from using HMCL's `QuickPlayOption`**; for Minecraft 1.20+, the adapter constructs and appends `--quickPlayMultiplayer <address>` directly.
  3. **`GameInstallAdapter` (Repository Concurrency Guard)** — Resolves and installs official *Minecraft* versions and mod loaders. Under multi-source concurrency, it is **strictly forbidden to execute `refresh()` concurrently on the same `DefaultGameRepository` instance** (all refreshes/draft mutations on a shared repository must be serialized, or isolated per stage repository).
- **Official Sources & Independent ID:** Official game files are fetched from official Mojang/Microsoft endpoints by default. The OAuth `Client ID` is **never hardcoded** in source control; release builds inject it at build time via CI environment variables (e.g., GitHub Actions Repository Variables). Unconfigured local builds gracefully disable Microsoft sign-in.

## 6. Frontend & UI Stack

- **Host:** **Tauri v2** (fine-grained `Capabilities`, `plugin-deep-link`, and `Channel` streaming where appropriate).
- **Framework:** **React 19** (target) + **TypeScript** + **Vite**, managed with **`pnpm`**.
- **Styling:** **Tailwind CSS** + CSS custom properties. A validated `theme_color` (checked for `#RRGGBB` format and contrast bounds) is mapped to root CSS variables (e.g., `--stage-accent`).
- **State Management:** **Zustand**, acting strictly as a read-only projection of backend snapshots with fine-grained subscriptions per `stage_id` and `task_id` to prevent unnecessary re-renders during active downloads.
- **Motion & Transitions:** **`motion`** (formerly Framer Motion). Animate primarily `transform` and `opacity` for GPU compositing.
- **Frameless Window & Cross-Platform Chrome:**
  - **Windows:** Custom minimize/maximize/close controls in the top-right corner with strictly isolated `data-tauri-drag-region` boundaries to prevent misaligned hitboxes.
  - **macOS:** Use the `overlay` titlebar style to retain **native macOS traffic lights**; do not draw fake traffic lights.
  - **Rendering Restraint:** Avoid OS-level Mica / Acrylic / Vibrancy translucency. Keep `backdrop-filter` blur restrained over large backgrounds and verify rendering in macOS `WKWebView`.
- **Safe Markdown Rendering:** Announcements are rendered via `react-markdown` + `rehype-sanitize` (strict whitelist: headings, lists, bold/italic, inline code, `https://` links; raw HTML and scripts stripped). All `<a>` clicks are intercepted and forwarded to a Rust command that validates `https://` before opening in the system browser.

## 7. Unified Stage Model & Independent `stage.json`

Each sidebar entry is modeled as a **Stage** (`stage_id`). MVP supports `type: "chiffon"` while keeping the local record schema extensible for future `type: "local"` modpacks.

### 7.1 Decoupling `stage.json` from `release.json`

`release.json` remains strictly a **per-loader, per-version file synchronization manifest**. High-frequency presentation metadata lives in an **independent `stage.json`** so server administrators can edit announcements, swap seasonal backgrounds, or update social links without bumping modpack versions or disrupting players who only use the in-game `Chiffon Updater` mod.

- **Discovery & Fallback:** A local subscription record may specify an optional `stage_url`. If omitted, the launcher probes `stage.json` as a sibling of `release_url` (e.g., `.../pack/release.json` → `.../pack/stage.json`). An HTTP `404` silently falls back to the launcher's default theme and pack name.
- **Announcements vs. Changelogs:** `stage.json` `announcements` carry operational notices (maintenance, events, rules). `release.json` changelogs carry version/file changes. If `announcements` is empty or `stage.json` is absent, the UI automatically falls back to displaying the latest `release.json` changelog.
- **Server-Side Impact:** MVP requires **no immediate UI changes** to `chiffon-server`; admins may host signed `stage.json` files alongside static pack assets (a lightweight CLI signing command and WebUI editor/preview follow post-MVP).

### 7.2 Signature & Anti-Replay

To prevent man-in-the-middle or compromised CDNs from substituting phishing links or fake notices, `stage.json` **must be signed** using the same Ed25519 private key and signature envelope format as `release.json` (requiring no second trust prompt).

- **`revision`:** A monotonically increasing integer. The launcher persists the highest accepted `revision` per source and rejects any response with a lower value to prevent replay attacks.

### 7.3 `stage.json` Minimal Schema

```json
{
  "schema_version": 1,
  "revision": 3,
  "updated_at": "2026-12-22T02:00:00Z",
  "display_name": "Example SMP",
  "presentation": {
    "logo": {
      "url": "https://pack.example.com/assets/logo.png",
      "sha256": "<optional-hex>"
    },
    "theme_color": "#4F8EF7",
    "background": {
      "mode": "slideshow",
      "interval_seconds": 8,
      "images": [
        {
          "url": "https://pack.example.com/assets/bg-1.webp",
          "sha256": "<optional-hex>"
        }
      ]
    },
    "announcements": [
      {
        "id": "maint-2026-12-22",
        "date": "2026-12-22",
        "title": "Scheduled Maintenance",
        "body_markdown": "Routine backup from 23:00–23:30. **No modpack update required.**"
      }
    ],
    "social_links": [
      { "label": "Wiki", "url": "https://wiki.example.com" }
    ]
  }
}
```

### 7.4 Fixed 5-Slot Contract & Asset Rules

Server administrators may customize **only** the five slots inside `presentation` (button positions, layout geometry, and trust/warning dialogs are immutable; non-visual metadata such as `display_name`, `status_url`, or `quick_play_address` stays at the top level):

1. **`logo`** — Static raster image (`png` / `jpg` / `webp`), max **2 MB**.
2. **`theme_color`** — Validated `#RRGGBB` hex string with contrast guardrails; invalid values fall back to default.
3. **`background`** — Single raster image or slideshow (`png` / `jpg` / `webp`), max **10 MB** per image, max **6 images** per slideshow.
4. **`announcements`** — Restricted, sanitized Markdown only.
5. **`social_links`** — Capped list of labeled external links validated strictly to `https://`.

**Asset Loading Rules:**
- **No SVG or video** in MVP.
- URLs must be `https://` (local development honors the existing loopback HTTP allowance).
- Image `sha256` is **optional in the schema** and populated **by default by official generation tools**; when present, it is strictly verified before caching/display.
- Fetch `stage.json` with `ETag` / `If-None-Match` (`304 Not Modified`). Cache verified assets locally under `cache/stages/<stage_id>/` for offline resilience.

## 8. Process Lifecycle, Concurrency & IPC Protocol

### 8.1 Process Lifecycle & Isolation

- **Detached Game Processes:** When the Java sidecar spawns *Minecraft*, the game process is detached from the sidecar's process group (Windows: `CREATE_BREAKAWAY_FROM_JOB` / outside the sidecar's kill-on-close job; macOS: detached session). Closing the launcher or a sidecar crash **never terminates a running game**.
- **Orphan Sidecar Prevention:** Rust is the sole supervisor. On Windows, the sidecar itself is assigned to a Job Object configured with `KILL_ON_JOB_CLOSE`. On both Windows and macOS, the sidecar monitors `stdin` for EOF and exits immediately if the pipe closes.
- **Crash Recovery:** If the sidecar exits unexpectedly, Rust fails all in-flight RPC requests with `SIDECAR_CRASHED` (`retryable: true`) and restarts the sidecar with bounded exponential backoff (max **3 retries**). Any previously running game degrades to a detached status without being killed.
- **Graceful Shutdown:** Closing the window while a game is running is allowed (or optionally minimizes to tray). Closing while sync/download tasks are active prompts the user; upon confirmation, Rust cancels active tasks, invokes `system.shutdown`, waits 2–3 seconds, and force-kills if still alive.

### 8.2 Game Launch Arguments & Managed Hook

- **Direct Argument Passing (MVP):** Reuse `HMCLCore`'s standard launch command assembly without an intermediate `EntryPoint` wrapper JAR.
- **Managed Environment Hook:** Inject `CHIFFON_LAUNCHER_MANAGED=1` into the spawned game's environment so future versions of the in-game `Chiffon Updater` mod can detect launcher management and suppress redundant update checks or restart prompts.

### 8.3 Multi-Source Concurrency & Resource Pool Locking

The sidecar supports **bounded multi-source concurrent downloads/installs** while protecting shared directories and bandwidth:

- **Per-Stage Mutex:** At most **1** active write task per `stage_id`.
- **Bounded Cross-Stage Concurrency:** Default maximum of **2–3** concurrent `stage_id` write tasks (user-configurable). Additional requests enter `QUEUED`. Browsing other stages, refreshing `stage.json`, querying server status, and running games are never blocked.
- **Global Download Semaphore:** A shared worker pool caps total concurrent HTTP downloads (e.g., **16–32** total, with per-host limits) to prevent exhausting connections or overloading small community CDNs.
- **Shared Pool Single-Flight & Keyed Locks:** Shared directories (`runtimes`, `versions/<id>`, `libraries`, `assets`) are guarded by keyed locks and request coalescing (single-flight). If Stage B needs a resource already being downloaded/installed by Stage A (e.g., `JRE 25` or *Minecraft* `1.21.1`), Stage B attaches and enters `WAITING_SHARED_RESOURCE`.
- **Installer Mutex & Atomic Writes:** `GameInstallAdapter` serializes concurrent installations sharing the same `mc_version + loader_version` key. All shared files are written via **temp file → hash verify → atomic rename**.
- **Independent Cancellation & Reference Counting:** `sync.cancel` always targets a specific `task_id`. Shared tasks (such as `JRE 25` download) use reference counting: cancelling Stage A detaches Stage A without aborting the download until all waiting stages have detached.
- **UI Presentation:** A minimal global task drawer/badge displays all active and queued tasks with per-task cancel buttons, keeping the 5-slot stage uncluttered.

### 8.4 Transport, Framing & Hard Invariants

- **Channel:** Private OS `stdin` / `stdout` pipes carrying **newline-delimited JSON (NDJSON)** conforming to **JSON-RPC 2.0**. Java `stderr` is reserved strictly for structured log lines collected by Rust.
- **Invariant 1 — Hijack `System.out`:** As the very first line of `main()`, the Java sidecar must save the raw `FileDescriptor.out` for its dedicated JSON-RPC writer and immediately redirect `System.out` to `System.err`, preventing third-party library logs from corrupting the NDJSON stream.
- **Invariant 2 — Per-Task Progress Throttling:** Emit `event.progress` at most once every **150–200 ms per `task_id`**, plus immediate emission on phase transitions and terminal states.
- **Invariant 3 — Single Source of Truth & Full Snapshot:** Authoritative stage states (`IDLE`, `CHECKING`, `NEEDS_TRUST`, `SYNCING`, `LAUNCHING`, `RUNNING`, `ERROR`) and `active_tasks` live strictly in the backend. On startup, UI reload, or sidecar restart, Rust/UI calls `system.getState` for a full snapshot rather than reconstructing state from incremental events. Every error includes a deterministic `code`, `message`, and `retryable` boolean.

### 8.5 Method Namespaces & Example Messages

> Detailed per-method JSON-RPC 2.0 schemas, `<data_dir>` rules, and error codes are maintained in [IPC.md](IPC.md).

| Namespace | Direction | Examples |
| :--- | :--- | :--- |
| `system.*` | Rust → Java | `system.ping`, `system.info`, `system.getState`, `system.shutdown` |
| `auth.*` | Rust → Java | `auth.exchangeCode`, `auth.beginDeviceCode`, `auth.completeDeviceCode`, `auth.refresh` |
| `source.*` | Rust → Java | `source.inspect`, `source.trust`, `source.refreshStage`, `source.list`, `source.remove` |
| `sync.*` | Rust → Java | `sync.plan`, `sync.apply`, `sync.cancel`, `sync.setOptionalSelections` |
| `runtime.*` | Rust → Java | `runtime.detect`, `runtime.ensureJava`, `runtime.listManaged` |
| `launch.*` | Rust → Java | `launch.start`, `launch.kill`, `launch.status` |
| `status.*` | Rust → Java | `status.queryServer` |
| `event.*` | Java → Rust | `event.authDeviceCode`, `event.progress`, `event.taskFinished`, `event.gameStateChanged`, `event.log` |

**Request (Rust → Java):**

```json
{"jsonrpc":"2.0","id":"req-42","method":"sync.apply","params":{"stage_id":"example-community-smp","allow_optional_prompt":true}}
```

**Progress Notification (Java → Rust):**

```json
{"jsonrpc":"2.0","method":"event.progress","params":{"task_id":"task-108","stage_id":"example-community-smp","phase":"DOWNLOADING","completed":12,"total":20,"bytes_done":48234496,"bytes_total":79691776}}
```

*Valid task `phase` values: `QUEUED`, `WAITING_SHARED_RESOURCE`, `DOWNLOADING`, `VERIFYING`, `COMMITTING`.*

### 8.6 Authentication & Token Flow (4A)

1. **PKCE Callback (Rust):** Rust binds an ephemeral `127.0.0.1:0` loopback listener, opens Microsoft's authorization URL in the system browser, receives the authorization `code`, closes the listener immediately, brings the launcher window to focus, and sends `code` to Java via `auth.exchangeCode`.
2. **Device Code Fallback:** When loopback callbacks are blocked, `auth.beginDeviceCode` drives the standard Device Code Flow with zero listening ports.
3. **Persistence & Refresh:** Only Rust reads/writes DPAPI or Keychain. Plain JSON stores non-sensitive metadata only (`account_id`, username, `expires_at`). Before `launch.start`, if a token is near expiry, Rust reads `refresh_token`, calls `auth.refresh` over `stdin`, and atomically overwrites the updated tokens in OS secure storage.
4. **Launch Injection:** Rust sends the active `mc_access_token` solely inside the `launch.start` `stdin` payload. Java discards field references after spawning the process and never logs tokens or includes them in exception messages.

## 9. Security Model

- **Public client only:** No Client Secret exists; authentication happens exclusively in the system browser or Microsoft's official verification page.
- **Ownership compliance:** Requires valid *Minecraft: Java Edition* ownership returned by official *Minecraft* Services.
- **Source isolation:** Each subscribed stage has an isolated instance directory, staging folder, and Ed25519 trust anchor (`pack_id` + public key).
- **Explicit consent:** Adding a new Chiffon source or rotating a signing key always displays the trust screen before writing or downloading pack files.
- **User data protection:** `saves/` directories and untracked user files are never silently deleted during sync.

## 10. Reserved Post-MVP Extensions & Engineering Guardrails

### Reserved Extensions

- **WebUI Live Preview:** Reuse the exact 5-slot `stage.json` schema so server admins can preview their stage in `chiffon-server` before publishing.
- **`chiffon://` Protocol Handoff:** Support companion-mod-triggered URI switching between stages/servers using `--quickPlayMultiplayer` with explicit user confirmation.
- **Local Modpack Stages:** Add `type: "local"` to the unified stage model for unmanaged personal instances.
- **Linux Support:** Provide `.deb` / `.rpm` (or Flatpak) first, with AppImage as an optional heavyweight fallback.
- **`EntryPoint` Wrapper & Runtime Evolution:** Optionally add a lightweight wrapper JAR to hide child-process CLI arguments; revisit GraalVM Native Image only if `HMCLCore` is later replaced.

### Engineering Guardrails

- **Explicit failure paths:** Every network, checksum, lock-contention, permission, and disk-space error must be handled and surfaced cleanly (no silent catch-and-ignore).
- **Avoid common launcher anti-patterns:** Never rely on fragile locale/timezone checks, hardcoded system `JAVA_HOME` paths, or overlapping/misaligned click hitboxes.
