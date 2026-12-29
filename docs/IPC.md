# Chiffon Launcher — Sidecar JSON-RPC 2.0 IPC Contract (M1.2 / M1.3 / M1.4 / M2.1 / M2.3 / M3.1 / M3.2 / M3.3)

Transport: private OS `stdin` / `stdout` pipes carrying newline-delimited JSON (**NDJSON**) conforming to **JSON-RPC 2.0**. All logs go strictly to `stderr`.

---

## 1. Portable `<data_dir>` Resolution & Layout

### Resolution Precedence

| Priority | Source | `data_dir_mode` |
| :--- | :--- | :--- |
| 1 | CLI `--data-dir <path>` (or `--data-dir=<path>`) | `"explicit"` |
| 2 | Environment variable `CHIFFON_DATA_DIR` | `"explicit"` |
| 3 | **Windows default**: probe `<app_root>/data/` with create+delete temp file → writable uses `<app_root>/data`, else falls back to `%LOCALAPPDATA%\ChiffonLauncher` | `"portable"` / `"appdata"` |
| 4 | **macOS default**: `~/Library/Application Support/ChiffonLauncher` | `"app_support"` |

- `HMCLCore` `CacheRepository` defaults to `<data_dir>/cache/hmcl` unless explicitly overridden via `--cache-dir`, `-Dchiffon.cache.dir`, or `CHIFFON_CACHE_DIR`.

### Directory Layout

```text
<data_dir>/
├── sources.json                  # Subscribed sources registry (schema_version = 1, atomic write)
├── config.json                   # Minimal launcher settings (schema_version = 1, java_overrides, atomic write)
├── accounts.json                 # Rust-managed non-sensitive account metadata (schema_version = 1, zero tokens)
├── credentials/                  # Windows DPAPI encrypted refresh tokens (msa-<uuid>.dpapi; Rust-managed)
├── cache/
│   ├── hmcl/                     # Default HMCLCore CacheRepository root
│   └── stages/<stage_id>/        # Cached stage assets (cleaned by source.remove by default)
├── shared/
│   ├── runtimes/
│   │   └── java-<major>-<os>-<arch>/   # Managed Java runtime (.chiffon-runtime.json marker)
│   ├── versions/
│   │   └── <version_id>/         # Shared Minecraft version (<version_id>.json + .chiffon-installed.json)
│   ├── libraries/                # Shared Minecraft & mod loader libraries
│   └── assets/                   # Shared Minecraft assets
└── instances/
    └── <stage_id>/               # Isolated per-stage game directory (preserved by source.remove by default)
```

### Security Invariants

- **`stage_id`**: must match `^[a-z0-9][a-z0-9_-]{0,63}$` and must not be a Windows reserved device name (`con`, `prn`, `aux`, `nul`, `com1`–`com9`, `lpt1`–`lpt9`, case-insensitive). Every derived path is verified against `normalize().startsWith(root)`.
- **`release_url` / `stage_url`**: only `https://` and loopback `http://127.0.0.1`, `http://localhost`, `http://[::1]` are permitted; `file://`, non-loopback `http://`, and `userinfo@` are rejected.
- **Ed25519 Key & Fingerprint**: `public_key` is decoded via `:chiffon-core`'s `Ed25519Keys.decodePublicKeyAnyFormat` (44-byte SPKI Base64, 32-byte raw Base64, or 43-char Base64URL), stored canonically as 44-byte X.509 SPKI Base64 (`Ed25519Keys.encodePublicKeyBase64`), and fingerprinted as 64-char lowercase SHA-256 hex (`Ed25519Keys.fingerprint`).

---

## 2. Unified Error Envelope & Error Codes

```json
{
  "jsonrpc": "2.0",
  "id": "req-1",
  "error": {
    "code": -32022,
    "message": "Ed25519 signature verification failed ...",
    "data": {
      "code": "SIGNATURE_INVALID",
      "retryable": false,
      "details": {}
    }
  }
}
```

| `data.code` | `error.code` | `retryable` | Description |
| :--- | ---: | :--- | :--- |
| `PARSE_ERROR` | `-32700` | `false` | Malformed JSON line |
| `INVALID_REQUEST` | `-32600` | `false` | Invalid JSON-RPC 2.0 envelope |
| `METHOD_NOT_FOUND` | `-32601` | `false` | Unknown RPC method |
| `INVALID_PARAMS` | `-32602` | `false` | Missing or invalid parameter type/value (`public_key`, fingerprint, `timeout_ms`, etc.) |
| `INTERNAL_ERROR` | `-32603` | `false` | Unhandled sidecar error |
| `INVALID_URL` | `-32010` | `false` | Disallowed scheme, non-loopback HTTP, `userinfo@`, or malformed URL |
| `INVALID_STAGE_ID` | `-32011` | `false` | Invalid `stage_id` syntax, reserved device name, or path boundary violation |
| `NETWORK_ERROR` | `-32020` | `true` | Connection/timeout/HTTP error fetching `release.json` or `.sig` |
| `MANIFEST_INVALID` | `-32021` | `false` | Invalid `release.json` JSON/schema or missing required `pack_id` |
| `SIGNATURE_INVALID` | `-32022` | `false` | Missing `.sig` (HTTP 404/410) or Ed25519 signature verification failed |
| `TRUST_FINGERPRINT_MISMATCH` | `-32030` | `false` | Verified key fingerprint does not match `expected_public_key_fingerprint` |
| `KEY_ROTATION_REQUIRES_CONFIRM` | `-32031` | `false` | `pack_id` key rotated and `allow_key_rotation` is not `true` |
| `STAGE_ALREADY_EXISTS` | `-32032` | `false` | Requested `stage_id` is already occupied by another `pack_id` |
| `STAGE_NOT_FOUND` | `-32033` | `false` | Target `stage_id` does not exist in `sources.json` |
| `IO_ERROR` | `-32040` | `false` | Corrupt `sources.json`, unsupported `schema_version`, or filesystem I/O error |
| `TASK_NOT_FOUND` | `-32050` | `false` | `task_id` is not present in `active_tasks` |
| `STAGE_BUSY` | `-32051` | `true` | Target `stage_id` has an active sync task (`QUEUED`, `RUNNING`, or `CANCELLING`) or an active game launch/process (`LAUNCHING` or `RUNNING`); blocks duplicate `sync.apply`, `sync.setOptionalSelections`, `source.trust`, `source.remove`, and `launch.prepare` (while syncing) |
| `SYNC_CONCURRENCY_LIMIT` | `-32052` | `true` | Global sync FIFO queue cap reached (`32` queued tasks while all concurrent slots are busy) |
| `PLAN_STALE` | `-32053` | `true` | Remote `release.json` version differs from `expected_version` supplied to `sync.apply` |
| `OPTIONAL_SELECTION_REQUIRED` | `-32054` | `false` | `allow_optional_prompt` is `true` and manifest declares unanswered optional groups (`details.group_ids`) |
| `INVALID_OPTIONAL_SELECTION` | `-32055` | `false` | Invalid or blank optional group ID in `sync.setOptionalSelections` |
| `SYNC_FAILED` | `-32056` | `true` | Download verification, staging, commit, or circuit-breaker failure during sync |
| `PACK_ID_MISMATCH` | `-32057` | `false` | Remote signed `release.json` or `stage.json` `pack_id` does not match the trusted `pack_id` pinned in `sources.json` |
| `SHUTTING_DOWN` | `-32058` | `false` | Sidecar is shutting down (`system.shutdown` or `stdin` EOF); new `sync.plan`, `sync.apply`, `source.refreshStage`, and `status.queryServer` requests are rejected |
| `STAGE_MANIFEST_INVALID` | `-32060` | `false` | Invalid `stage.json` JSON, unsupported `schema_version`, invalid `revision`, invalid `server_address`, size > 512 KB, or 5-slot presentation constraint violation |
| `STAGE_REPLAY_DETECTED` | `-32061` | `false` | Incoming `stage.json` has `revision < last_revision`, or equal `revision` with a different `manifest_sha256` |
| `STAGE_ASSET_INVALID` | `-32062` | `false` | Unsupported/disallowed bitmap magic bytes (non-PNG/JPEG/WebP, SVG, GIF, HTML, animated WebP), corrupted header, missing cached asset in `cache_only`, or pixel dimensions outside `1..8192` |
| `STAGE_ASSET_TOO_LARGE` | `-32063` | `false` | Streaming byte count exceeded limit (`logo > 2 MB`, `background > 10 MB`) |
| `STAGE_ASSET_HASH_MISMATCH` | `-32064` | `false` | Asset SHA-256 digest does not match declared `AssetRef.sha256` or cached metadata (including local cache tampering) |
| `RATE_LIMITED` | `-32070` | `true` | `status.queryServer` with `force: true` exceeded the 5-second per-stage refresh cooldown (`details.retry_after_ms`) |
| `INVALID_SERVER_ADDRESS` | `-32071` | `false` | Server address failed syntax/length/port/unspecified-address validation |
| `RUNTIME_UNSUPPORTED_VERSION` | `-32080` | `false` | Unsupported Java major version (only `21` and `25` are supported) or unmapped `mc_version` |
| `RUNTIME_NOT_FOUND` | `-32081` | `false` | Target Java runtime directory or executable (`bin/java.exe` / `bin/java` / `Contents/Home/bin/java`) does not exist |
| `RUNTIME_INVALID` | `-32082` | `false` | Java runtime failed `release` / `-version` inspection, timed out (> 5 s), or major version / CPU architecture did not match |
| `RUNTIME_DOWNLOAD_FAILED` | `-32083` | `true` | Metadata fetch, HTTP download, or archive size cap (> 512 MB) failed across all runtime download candidates |
| `RUNTIME_HASH_MISMATCH` | `-32084` | `false` | Downloaded Java archive SHA-256 did not match official provider SHA-256 (temp files are cleaned up) |
| `RUNTIME_EXTRACT_FAILED` | `-32085` | `false` | Archive extraction failed or was rejected by Zip Slip / Tar Slip / out-of-bounds symlink / size-bomb guards |
| `UNSUPPORTED_LOADER` | `-32086` | `false` | Requested mod loader is not one of `vanilla`, `fabric`, or `neoforge` |
| `INSTALL_FAILED` | `-32087` | `false` | `HMCLCore` game or mod-loader installation failed to complete or verify |
| `GAME_NOT_INSTALLED` | `-32090` | `false` | Required Minecraft version/loader is not installed (`.chiffon-installed.json` or `<version_id>.json` missing/invalid) |
| `RUNTIME_NOT_READY` | `-32091` | `false` | Required Java major runtime (`21` for 1.21.x, `25` for 26.x) is not ready |
| `GAME_ALREADY_RUNNING` | `-32092` | `false` | Target `stage_id` already has a launching or running game process |
| `GAME_NOT_RUNNING` | `-32093` | `false` | Target `stage_id` does not have an active running game process |
| `LAUNCH_PREPARE_FAILED` | `-32094` | `false` | Failed to extract natives or assemble `LaunchSpec` via `HMCLCore` |
| `LAUNCH_SPAWN_FAILED` | `-32095` | `false` | Rust shell failed to spawn detached game process from `LaunchSpec` |
| `AUTH_NOT_CONFIGURED` | `-32100` | `false` | Microsoft OAuth `client_id` is not configured (`CHIFFON_MSA_CLIENT_ID` missing or invalid GUID) |
| `AUTH_NOT_LOGGED_IN` | `-32101` | `false` | Operation requires an authenticated Microsoft account |
| `AUTH_IN_PROGRESS` | `-32102` | `false` | Another interactive Microsoft sign-in flow is already in progress |
| `AUTH_CANCELLED` | `-32103` | `false` | Microsoft sign-in flow was cancelled by the user or interrupted |
| `AUTH_TIMEOUT` | `-32104` | `true` | Loopback callback listener, device code grant, or upstream auth HTTP request timed out |
| `AUTH_STATE_MISMATCH` | `-32105` | `false` | OAuth callback `state` parameter did not match the generated anti-CSRF value |
| `AUTH_XSTS_ERROR` | `-32106` | `false` | Xbox Live XSTS rejected authorization (`details.xerr` and `details.xsts_reason`) |
| `AUTH_NO_MINECRAFT_PROFILE` | `-32107` | `false` | Minecraft Services `/minecraft/profile` returned HTTP 404 (account does not own Java Edition) |
| `AUTH_TOKEN_REFRESH_FAILED` | `-32108` | `false` | Refresh token rejected or revoked by Microsoft OAuth; interactive re-login required |
| `AUTH_VAULT_ERROR` | `-32109` | `false` | OS credential vault (Windows DPAPI / macOS Keychain) failed to read, write, or delete secret |
| `AUTH_PROVIDER_ERROR` | `-32110` | `true` | Upstream Microsoft OAuth / Xbox Live / Minecraft Services returned an unexpected error or malformed response |

---

## 3. Methods (M1.2)

### 3.1 `source.inspect`

Fetches `release.json` and `release.json.sig`, verifies the raw-byte Ed25519 signature via `:chiffon-core`, and evaluates trust status against `sources.json` by `pack_id`. **Strictly zero writes to `<data_dir>`.**

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-1",
  "method": "source.inspect",
  "params": {
    "release_url": "https://pack.example.com/pack/release.json",
    "public_key": "MCowBQYDK2VwAyEA11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=",
    "stage_url": "https://pack.example.com/pack/stage.json",
    "timeout_ms": 15000
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-1",
  "result": {
    "trust_status": "NEW",
    "existing_stage_id": null,
    "previous_fingerprint": null,
    "suggested_stage_id": "example-smp",
    "release_url": "https://pack.example.com/pack/release.json",
    "stage_url": "https://pack.example.com/pack/stage.json",
    "pack_id": "example-smp",
    "display_name": "example-smp",
    "version": "1.0.0",
    "channel": "stable",
    "published": "2026-12-26T09:00:00Z",
    "key_id": "key-a-1",
    "public_key": "MCowBQYDK2VwAyEA11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=",
    "public_key_fingerprint": "06e3fd8fda29bb60ab59557de61edb0aecdb231134be30e75b455f8e1b792fa9",
    "mc_version": "1.21.1",
    "loader": "neoforge",
    "loader_version": "21.1.264"
  }
}
```

### 3.2 `source.trust`

Re-fetches and re-verifies `release.json` + `.sig`, checks `expected_public_key_fingerprint`, enforces key-rotation confirmation (`allow_key_rotation`), atomically updates `<data_dir>/sources.json`, and creates empty `<data_dir>/instances/<stage_id>/`. Does not download mod or game files.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-2",
  "method": "source.trust",
  "params": {
    "release_url": "https://pack.example.com/pack/release.json",
    "public_key": "MCowBQYDK2VwAyEA11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=",
    "expected_public_key_fingerprint": "06e3fd8fda29bb60ab59557de61edb0aecdb231134be30e75b455f8e1b792fa9",
    "stage_url": "https://pack.example.com/pack/stage.json",
    "stage_id": "example-smp",
    "display_name": "Example SMP",
    "allow_key_rotation": false,
    "timeout_ms": 15000
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-2",
  "result": {
    "trust_status": "NEW",
    "stage": {
      "stage_id": "example-smp",
      "type": "chiffon",
      "state": "IDLE",
      "last_error": null,
      "stage_revision": null,
      "stage_theme_color": null,
      "display_name": "Example SMP",
      "pack_id": "example-smp",
      "release_url": "https://pack.example.com/pack/release.json",
      "stage_url": "https://pack.example.com/pack/stage.json",
      "public_key": "MCowBQYDK2VwAyEA11qYAYKxCrfVS/7TyWQHOg7hcvPapiMlrwIaaPcHURo=",
      "public_key_fingerprint": "06e3fd8fda29bb60ab59557de61edb0aecdb231134be30e75b455f8e1b792fa9",
      "mc_version": "1.21.1",
      "loader": "neoforge",
      "loader_version": "21.1.264",
      "last_known_version": "1.0.0",
      "last_synced_version": null,
      "added_at": "2026-12-26T09:05:00Z",
      "updated_at": "2026-12-26T09:05:00Z"
    }
  }
}
```

### 3.3 `source.list`

Returns all persisted stages (missing `sources.json` returns an empty array without writing to disk).

**Request:**
```json
{"jsonrpc":"2.0","id":"req-3","method":"source.list","params":{}}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-3",
  "result": {
    "stages": []
  }
}
```

### 3.4 `source.remove`

Atomically removes `stage_id` from `sources.json` first, then cleans `<data_dir>/cache/stages/<stage_id>` (when `delete_stage_cache` is `true`, default) and `<data_dir>/instances/<stage_id>` (only when `delete_instance_files` is `true`, default `false`).

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-4",
  "method": "source.remove",
  "params": {
    "stage_id": "example-smp",
    "delete_instance_files": false,
    "delete_stage_cache": true
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-4",
  "result": {
    "removed": true,
    "stage_id": "example-smp",
    "deleted_instance_files": false,
    "deleted_stage_cache": true
  }
}
```

### 3.5 `system.getState`

Returns the authoritative full backend snapshot. `stages[].state` reflects live runtime state (`"IDLE"`, `"SYNCING"` for `QUEUED` / `RUNNING` / `CANCELLING` sync tasks, `"LAUNCHING"` / `"RUNNING"` when a game process is active for the stage, or `"ERROR"`), `stages[].last_error` holds the in-memory failure object (cleared on the next `sync.apply` or successful `source.trust`), `active_tasks` lists all in-flight `sync`, `runtime`, and `install` tasks, and `running_games` lists all active launching/running game processes tracked in `RunningGameRegistry`.

**Request:**
```json
{"jsonrpc":"2.0","id":"req-5","method":"system.getState","params":{}}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-5",
  "result": {
    "schema_version": 1,
    "data_dir": "C:\\ChiffonLauncher\\data",
    "data_dir_mode": "portable",
    "stages": [
      {
        "stage_id": "example-smp",
        "type": "chiffon",
        "state": "IDLE",
        "last_error": null,
        "stage_revision": 3,
        "stage_theme_color": "#4F8EF7",
        "display_name": "Example SMP",
        "pack_id": "example-smp",
        "release_url": "https://pack.example.com/pack/release.json",
        "stage_url": null,
        "public_key": "MCowBQYDK2VwAyEA...",
        "public_key_fingerprint": "06e3...",
        "mc_version": "1.21.1",
        "loader": "neoforge",
        "loader_version": "21.1.264",
        "last_known_version": "1.0.0",
        "last_synced_version": "1.0.0",
        "added_at": "2026-12-26T09:05:00Z",
        "updated_at": "2026-12-26T09:10:00Z"
      }
    ],
    "active_tasks": [],
    "running_games": []
  }
}
```

### 3.6 `system.info`

Returns sidecar runtime and integration diagnostics, including `data_dir` and `data_dir_mode` alongside existing M1.1 fields.

**Request:**
```json
{"jsonrpc":"2.0","id":"req-6","method":"system.info","params":{}}
```

**Response (excerpt):**
```json
{
  "jsonrpc": "2.0",
  "id": "req-6",
  "result": {
    "name": "chiffon-sidecar",
    "version": "0.1.0-SNAPSHOT",
    "protocol": "jsonrpc-2.0",
    "hmcl_headless": true,
    "data_dir": "C:\\ChiffonLauncher\\data",
    "data_dir_mode": "portable",
    "cache_dir": "C:\\ChiffonLauncher\\data\\cache\\hmcl",
    "cache_repository_initialized": true,
    "chiffon_core_present": true,
    "chiffon_core_version": "0.3.5-rc.2",
    "max_concurrent_syncs": 2,
    "max_queued_syncs": 32,
    "per_task_download_concurrency": 8
  }
}
```

### 3.7 `system.shutdown` & `stdin` EOF

Marks `shuttingDown = true` (rejecting subsequent `sync.plan` and `sync.apply` calls with `SHUTTING_DOWN` / `-32058`), **first immediately drains and cancels all `QUEUED` tasks** (releasing their per-stage locks, restoring `IDLE`, and emitting `event.taskFinished` with `status: "CANCELLED"` and `duration_ms: 0`), then requests cancellation for all running in-flight sync tasks while strictly respecting `COMMITTING` (never interrupting an active `TransactionCommitter`), and waits up to **3 seconds** for active tasks to finish rollback or commit before flushing `stdout` and exiting with code `0`. Closing `stdin` (EOF) executes the exact same graceful shutdown path.

---

## 4. Multi-Source Sync Methods & Bounded Concurrency (M1.3 / M1.4)

All `sync.*` methods accept only `stage_id` (or `task_id` for `sync.cancel`) and read the trusted `release_url`, canonical 44-byte SPKI Base64 `public_key`, and `pack_id` from `sources.json`. Each `sync.plan` / `sync.apply` instantiates an isolated `:chiffon-core` `DownloadEngine` closed idempotently in `finally`; queued tasks do **not** instantiate `DownloadEngine` or fetch any manifest until dequeued into `PREPARING`.

### Concurrency, FIFO Queue & Download Budget (M1.4)

- **Cross-source concurrency limit**: defaults to **`2`**, configurable via CLI `--max-concurrent-syncs <n>` (or `--max-concurrent-syncs=<n>`) or environment variable `CHIFFON_MAX_CONCURRENT_SYNCS`, clamped to **`1..4`** (CLI > env > default `2`; no `config.json` yet).
- **Per-stage mutex**: unchanged — while a `stage_id` has any in-flight task (`QUEUED`, `RUNNING`, or `CANCELLING`), duplicate `sync.apply`, `sync.setOptionalSelections`, `source.trust`, and `source.remove` return `STAGE_BUSY` (`-32051`).
- **FIFO `QUEUED` queue**: when different stages exceed `max_concurrent_syncs`, excess tasks enter a FIFO queue (max **`32`**; exceeding `32` returns `SYNC_CONCURRENCY_LIMIT` / `-32052`). While queued, `stages[].state` is `"SYNCING"`. When any running task reaches a terminal state and releases its slot, the head of the FIFO queue is immediately dequeued into `RUNNING` / `PREPARING`, and an immediate `event.progress` (`status: "RUNNING"`, `phase: "PREPARING"`, `cancellable: true`) is emitted.
- **Per-task download concurrency budget**: `:chiffon-core`'s `DownloadConfig` exposes per-task `concurrency` (`1..8`, bounded by `UpdaterConfig.MAX_CONCURRENCY = 8`), while `DownloadEngine` owns a private fixed `ExecutorService` and does not expose an injectable shared executor/semaphore (and `DownloadRuntimeControl` cannot be shared across tasks because `switchPreferredMirror` is used for per-task cancellation abort). Accordingly, `SyncService` budgets per-task download concurrency as `min(8, max(4, floor(24 / max_concurrent_syncs)))`:
  - `max_concurrent_syncs = 1` → `8` per task (max 8 total)
  - `max_concurrent_syncs = 2` → `8` per task (max 16 total)
  - `max_concurrent_syncs = 3` → `8` per task (max 24 total)
  - `max_concurrent_syncs = 4` → `6` per task (max 24 total)

### 4.1 `sync.plan`

Synchronous read-only dry run. Verifies the full signature chain (`release.json` + `.sig` → `pack.toml` → `index.toml` → `.pw.toml`), enforces pinned `pack_id` (`PACK_ID_MISMATCH` on mismatch) and Ed25519 signature (`SIGNATURE_INVALID` on failure), and computes the incremental diff without writing any file under `<data_dir>` (only transient temp files in `java.io.tmpdir`).

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-10",
  "method": "sync.plan",
  "params": {
    "stage_id": "example-smp",
    "timeout_ms": 15000
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-10",
  "result": {
    "stage_id": "example-smp",
    "current_version": null,
    "target_version": "1.0.0",
    "up_to_date": false,
    "changelog": "Initial release",
    "summary": {
      "add_count": 3,
      "update_count": 0,
      "remove_count": 0,
      "download_count": 3,
      "download_bytes": 123456
    },
    "optional_groups": [
      {
        "id": "shaders",
        "name": "Shaders",
        "description": "Optional shader packs",
        "default_enabled": false,
        "enabled": false,
        "answered": false,
        "file_count": 1,
        "total_bytes": 4096,
        "requires": [],
        "conflicts": []
      }
    ],
    "unanswered_optional_group_ids": ["shaders"],
    "planned_at": "2026-12-26T12:00:00Z"
  }
}
```

### 4.2 `sync.setOptionalSelections`

Synchronously persists optional group selections via `:chiffon-core`'s `OptionalGroupStore` into `<data_dir>/instances/<stage_id>/.chiffon-options.json`.

- `replace_all: false` (default): merges `selections` into existing enabled groups (`true` adds, `false` removes, omitted keys preserved).
- `replace_all: true`: replaces all enabled groups with keys mapped to `true` in `selections`.
- Returns `STAGE_BUSY` while the target stage is syncing.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-11",
  "method": "sync.setOptionalSelections",
  "params": {
    "stage_id": "example-smp",
    "selections": {
      "shaders": true,
      "minimap": false
    },
    "replace_all": false
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-11",
  "result": {
    "stage_id": "example-smp",
    "enabled_groups": ["shaders"],
    "replace_all": false,
    "updated_at": "2026-12-26T12:00:05Z"
  }
}
```

### 4.3 `sync.apply`

Starts an asynchronous single-source synchronization task and returns immediately. Progress and terminal status are streamed via `event.progress` and `event.taskFinished`.

- If `expected_version` is provided and differs from the verified remote `release.json` version, the task aborts before downloading and terminates with `FAILED` (`PLAN_STALE`).
- Never blocks waiting for interactive input: if `allow_optional_prompt: true` and unanswered optional groups exist, the task aborts in `SyncEngine.PreDownloadHook` and terminates with `FAILED` (`OPTIONAL_SELECTION_REQUIRED`, `details.group_ids`). When `allow_optional_prompt: false` (default), existing selections and manifest defaults are applied directly.
- Persists `last_known_version`, `last_synced_version`, `mc_version`, `loader`, `loader_version`, and `updated_at` back to `sources.json` **only** when finishing with `COMPLETED`.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-12",
  "method": "sync.apply",
  "params": {
    "stage_id": "example-smp",
    "expected_version": "1.0.0",
    "allow_optional_prompt": false,
    "timeout_ms": 15000
  }
}
```

**Response (started immediately):**
```json
{
  "jsonrpc": "2.0",
  "id": "req-12",
  "result": {
    "task_id": "sync-550e8400-e29b-41d4-a716-446655440000",
    "type": "sync",
    "stage_id": "example-smp",
    "status": "RUNNING",
    "phase": "PREPARING",
    "cancellable": true,
    "queue_position": null,
    "queued_at": "2026-12-26T12:00:10Z",
    "started_at": "2026-12-26T12:00:10Z"
  }
}
```

**Response (enqueued when all concurrent slots are busy):**
```json
{
  "jsonrpc": "2.0",
  "id": "req-12b",
  "result": {
    "task_id": "sync-660e8400-e29b-41d4-a716-446655440001",
    "type": "sync",
    "stage_id": "third-smp",
    "status": "QUEUED",
    "phase": "QUEUED",
    "cancellable": true,
    "queue_position": 1,
    "queued_at": "2026-12-26T12:00:11Z",
    "started_at": null
  }
}
```

### 4.4 `sync.cancel`

Requests cancellation of an active sync task by `task_id` and immediately returns the acceptance decision.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-13",
  "method": "sync.cancel",
  "params": {
    "task_id": "sync-550e8400-e29b-41d4-a716-446655440000"
  }
}
```

**Responses:**
- Accepted for a `QUEUED` task (immediately removed from queue, releases per-stage lock, stage returns to `IDLE`, and emits `event.taskFinished` with `status: "CANCELLED"`, `duration_ms: 0`):
  ```json
  {"jsonrpc":"2.0","id":"req-13","result":{"task_id":"sync-...","accepted":true,"already_cancelling":false,"status":"CANCELLED","phase":"QUEUED"}}
  ```
- Accepted during `PREPARING` / `DOWNLOADING` / `VERIFYING`:
  ```json
  {"jsonrpc":"2.0","id":"req-13","result":{"task_id":"sync-...","accepted":true,"already_cancelling":false,"phase":"DOWNLOADING"}}
  ```
- Repeated call while already `CANCELLING` (idempotent):
  ```json
  {"jsonrpc":"2.0","id":"req-13","result":{"task_id":"sync-...","accepted":true,"already_cancelling":true,"phase":"DOWNLOADING"}}
  ```
- Rejected during `COMMITTING` (never interrupts or closes `DownloadEngine`):
  ```json
  {"jsonrpc":"2.0","id":"req-13","result":{"task_id":"sync-...","accepted":false,"already_cancelling":false,"reason":"COMMITTING_IN_PROGRESS","phase":"COMMITTING"}}
  ```
- Unknown or already-finished `task_id`: returns JSON-RPC error `TASK_NOT_FOUND` (`-32050`).

---

## 5. Notifications, Three-Stage Cancellation & Progress Throttling

All RPC responses and asynchronous `event.*` notifications share a single `outputLock` mutex wrapping raw `FileDescriptor.out` so every NDJSON line is written and flushed atomically with zero interleaving.

### 5.1 `event.progress`

```json
{
  "jsonrpc": "2.0",
  "method": "event.progress",
  "params": {
    "task_id": "sync-550e8400-e29b-41d4-a716-446655440000",
    "stage_id": "example-smp",
    "sequence": 1,
    "status": "RUNNING",
    "phase": "DOWNLOADING",
    "cancellable": true,
    "completed": 1,
    "total": 4,
    "bytes_done": 65536,
    "bytes_total": 262144,
    "speed_bps": 131072,
    "eta_seconds": 2,
    "current_item": "mods/example.jar"
  }
}
```

- `sequence`: per-task monotonically increasing counter starting at `1`.
- `status`: `"RUNNING"` or `"CANCELLING"`.
- `phase`: `"PREPARING"` | `"WAITING_SHARED_RESOURCE"` | `"DOWNLOADING"` | `"VERIFYING"` | `"COMMITTING"`.
- `WAITING_SHARED_RESOURCE`: emitted for subsequent callers coalesced onto an in-flight shared resource (`runtime:java:<major>:<os>:<arch>` or `game:<mc_version>:<loader>[:<loader_version>]`), carrying the latest underlying progress counters (`completed`, `total`, `bytes_done`, `bytes_total`, `speed_bps`, `eta_seconds`, `current_item`).
- `cancellable`: `true` while `status == "RUNNING"` and `phase != "COMMITTING"`, else `false`.

### 5.2 `event.taskFinished`

```json
{
  "jsonrpc": "2.0",
  "method": "event.taskFinished",
  "params": {
    "task_id": "sync-550e8400-e29b-41d4-a716-446655440000",
    "stage_id": "example-smp",
    "type": "sync",
    "status": "COMPLETED",
    "stage_state": "IDLE",
    "finished_at": "2026-12-26T12:00:15Z",
    "duration_ms": 5000,
    "result": {
      "version": "1.0.0",
      "up_to_date": false,
      "files_added": 3,
      "files_updated": 0,
      "files_removed": 0
    },
    "error": null
  }
}
```

- `status`: `"COMPLETED"`, `"CANCELLED"`, or `"FAILED"`.
- `stage_state`: `"IDLE"` on `COMPLETED`/`CANCELLED`, `"ERROR"` on `FAILED`.
- `error` (non-null only on `FAILED`): `{ "code", "message", "retryable", "details" }`.

### 5.3 Three-Stage Cancellation State Machine

Each task guards `(phase, status, cancellable)` transitions with a private `stateLock`, and executes `Thread.interrupt()` and `DownloadEngine.close()` strictly outside `stateLock`:

1. **`PREPARING`**: transitions to `CANCELLING` (`cancellable = false`), interrupts the worker thread, closes any active `DownloadEngine`, and returns `Optional.empty()` from `SyncEngine.PreDownloadHook`.
2. **`DOWNLOADING` / `VERIFYING`**: transitions to `CANCELLING` (`cancellable = false`), interrupts the worker thread, aborts active HTTP streams, and closes `DownloadEngine`. Any `:chiffon-core` exception thrown while `CANCELLING` is classified as `CANCELLED` (never `FAILED`), uncommitted `.chiffon-staging` artifacts are cleaned, and `last_synced_version` remains untouched.
3. **`COMMITTING`**: `TransactionCommitter` emits `SyncPhase.COMMITTING` strictly before mutating any live target file. Once entered, `cancellable` becomes `false` and `sync.cancel` returns `{ accepted: false, reason: "COMMITTING_IN_PROGRESS" }`, letting the atomic commit finish naturally.

### 5.4 `ProgressThrottler` & Anti-Reordering Guarantee

- Default **150 ms** throttle window per task with trailing coalescing flush so burst updates never lose the latest progress snapshot.
- The first event and any transition in `phase`, `status`, or `cancellable` pass through immediately and cancel any pending trailing timer.
- Task completion strictly follows: **unsubscribe `ProgressTracker` → close `ProgressThrottler` → close `DownloadEngine` / clean uncommitted staging / persist `sources.json` version on `COMPLETED` → remove from `active_tasks` / update stage state / release locks → emit `event.taskFinished`**, guaranteeing zero late `event.progress` notifications after `event.taskFinished`.

---

## 6. Independent `stage.json` Protocol, Asset Cache & `source.refreshStage` (M2.1)

### 6.1 Discovery, Detached Signature & Anti-Replay

- **URL Discovery**: Uses `SourceRecord.stage_url` if explicitly configured; otherwise probes sibling `stage.json` in the same directory as `SourceRecord.release_url` (e.g. `.../pack/release.json` → `.../pack/stage.json`). Only `https://` and loopback `http://` are allowed, and `https:// → http://` redirects are rejected (`INVALID_URL`).
- **Detached Ed25519 Signature**: Reuses `:chiffon-core`'s detached raw-byte signature scheme (`stage.json` + `stage.json.sig`, 64-byte Base64 Ed25519 signature over untouched raw wire bytes), verified strictly against `SourceRecord.public_key` (`TrustedKeyRing.verifyWithKeyId` when `key_id` is present; `TrustedKeyRing.verifyAny` on the single pinned key when `key_id` is omitted). `stage.json` returning HTTP `200` while `.sig` returns `404`/`410` returns `SIGNATURE_INVALID`.
- **Schema & Anti-Replay Constraints**:
  - `schema_version == 1`
  - `pack_id == SourceRecord.pack_id` (else `PACK_ID_MISMATCH`)
  - `revision >= 1`; if `revision < cached last_revision` or `(revision == last_revision && manifest_sha256 != cached last_manifest_sha256)` → `STAGE_REPLAY_DETECTED`. If `revision == last_revision` and `manifest_sha256` matches an active cache → `status: "NOT_MODIFIED"`.
  - HTTP `404` silently falls back to default empty 5 slots (`status: "NOT_FOUND"`) while **preserving `last_revision` and `last_manifest_sha256` in `meta.json`** to prevent replay after a 404 window.
  - Key rotation (`source.trust` with `KEY_ROTATED` or `meta.public_key_fingerprint != SourceRecord.public_key_fingerprint`) automatically invalidates old cached files, old ETag, and old `last_revision` watermark.

### 6.2 `stage.json` Schema (v1) & 5-Slot Constraints

Both the canonical `SPEC.md §7.3` nested `presentation` layout (`background.images`, `background.interval_seconds`, `social_links`) and the flat M2.1 shorthand layout (`backgrounds`, `background_interval_ms`, `links`) are accepted (mixing both in the same document is rejected with `STAGE_MANIFEST_INVALID`):

```json
{
  "schema_version": 1,
  "pack_id": "example-smp",
  "revision": 3,
  "key_id": "key-a-1",
  "updated_at": "2026-12-22T02:00:00Z",
  "display_name": "Example SMP",
  "server_address": "play.example.com",
  "presentation": {
    "theme_color": "#4F8EF7",
    "logo": { "url": "https://pack.example.com/assets/logo.png", "sha256": "<optional-64-hex>" },
    "background": {
      "mode": "slideshow",
      "interval_seconds": 8,
      "images": [
        { "url": "https://pack.example.com/assets/bg-1.webp", "sha256": "<optional-64-hex>" }
      ]
    },
    "announcements": [
      {
        "id": "maint-2026-12-22",
        "date": "2026-12-22",
        "title": "Scheduled Maintenance",
        "body_markdown": "Routine backup. **No modpack update required.**",
        "pinned": false
      }
    ],
    "social_links": [
      { "label": "Wiki", "url": "https://wiki.example.com", "icon": "wiki" }
    ]
  }
}
```

- **5-Slot Limits**:
  - `theme_color`: optional nullable `#RRGGBB` (`^#[0-9A-Fa-f]{6}$`, normalized uppercase; invalid → `STAGE_MANIFEST_INVALID`).
  - `logo`: at most 1 raster image, streaming cap **2 MB**.
  - `backgrounds`: at most **6** raster images, streaming cap **10 MB** each; `background_interval_ms` defaults to `8000`, valid range `3000..60000`.
  - `announcements`: at most **20** entries; each `body_markdown` ≤ **16 KB** UTF-8, cumulative `body_markdown` ≤ **128 KB** UTF-8.
  - `links` / `social_links`: at most **8** entries; `url` is **strictly `https://` only** (rejects `http://`, `javascript:`, etc.); `icon` defaults to `"other"` and must be in `{website, discord, qq, github, wiki, bilibili, forum, other}`.
- **Pure-Byte Raster Asset Validation (Zero `java.awt` / `javax.imageio` / `javafx.scene.image`)**:
  - Only **PNG** (`89 50 4E 47 0D 0A 1A 0A` + `IHDR`), **JPEG** (`FF D8 FF` + `SOF0/SOF2`), and static **WebP** (`RIFF....WEBP` + `VP8 /VP8L/VP8X`, rejecting animated `ANIM` flag) are accepted, ignoring `Content-Type` and file extension. SVG, GIF, HTML, and video are rejected (`STAGE_ASSET_INVALID`).
  - Pixel width and height must both be in `1..8192` (`STAGE_ASSET_INVALID`).
  - Streaming byte caps (ignoring `Content-Length`): `stage.json` ≤ `512 KB`, `stage.json.sig` ≤ `1 KB`, `logo` ≤ `2 MB`, each background ≤ `10 MB`.
  - When `AssetRef.sha256` is present, strictly verified with `HashUtil.constantTimeEqualsHex` (`STAGE_ASSET_HASH_MISMATCH`).

### 6.3 Content-Addressed Cache, ETag & Empty Announcement Fallback

```text
<data_dir>/cache/stages/<stage_id>/
├── meta.json                   # ETag, Last-Modified, public_key_fingerprint, last_revision, active asset metadata
├── stage.json                  # Exact raw verified wire bytes
├── stage.json.sig              # Exact raw verified detached signature
├── fallback-changelog.json     # Atomically written on verified release.json (source.trust / sync.plan / sync.apply)
└── assets/
    └── <sha256>.<ext>          # Content-addressed verified raster assets (png / jpg / webp)
```

- **Atomic Commit & Orphan Sweep**: Downloads stream to an isolated temporary directory first. Only after the manifest and **all** referenced assets pass validation—and `SourceStore` confirms `stage_id` was not concurrently removed by `source.remove`—are assets, `stage.json`, `stage.json.sig`, and `meta.json` atomically replaced and unreferenced orphan files / `.tmp` files swept from `assets/`. Any failure leaves the previous valid cache intact.
- **Policies**:
  - `"conditional"` (default): sends `If-None-Match` / `If-Modified-Since` for `stage.json` and for assets lacking `sha256`; assets with matching `sha256` on disk are re-verified and reused with zero network requests. On HTTP `304`, local `stage.json` SHA-256, Ed25519 signature, and local assets are strictly re-verified; missing local asset files are automatically backfilled.
  - `"force"`: bypasses manifest/asset ETag headers (still reuses already-verified `sha256`-pinned local assets).
  - `"cache_only"`: strictly zero network requests; re-verifies local `stage.json`, `.sig`, and all referenced assets.
- **Offline Fallback**: On `NETWORK_ERROR`, if a valid cached stage exists and passes strict SHA-256 + Ed25519 + asset re-verification, `source.refreshStage` returns RPC **success** with `status: "STALE_OFFLINE"`, `stale: true`, and `refresh_error`. Without valid cache it returns `NETWORK_ERROR`. All security/integrity errors always return JSON-RPC `error`.
- **Empty Announcement Fallback**: `source.trust`, `sync.plan`, and `sync.apply` atomically record `fallback-changelog.json` upon verifying `release.json` (`source.inspect` remains strictly zero-write). When `stage.json` has empty `announcements` or returns `404`, `source.refreshStage` synthesizes a single announcement with `announcements_source: "RELEASE_CHANGELOG"` (or `"NONE"` when no changelog exists).
- **Non-Blocking Dispatch & StageSummary**: `JsonRpcServer` dispatches `source.refreshStage` onto a dedicated 4-thread daemon pool (writing responses atomically under `outputLock`) so slow downloads never stall `system.ping` or `sync.cancel`, and uses a per-stage cache lock independent of `SyncService` (never blocked by `STAGE_BUSY`). `system.getState`, `source.list`, and `source.trust` include lightweight `stage_revision` and `stage_theme_color` (both nullable) in every `StageSummary`.

### 6.4 `source.refreshStage`

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-20",
  "method": "source.refreshStage",
  "params": {
    "stage_id": "example-smp",
    "policy": "conditional",
    "timeout_ms": 15000
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-20",
  "result": {
    "stage_id": "example-smp",
    "status": "UPDATED",
    "stale": false,
    "refresh_error": null,
    "stage_url": "https://pack.example.com/pack/stage.json",
    "revision": 3,
    "manifest_sha256": "<64-char-hex>",
    "etag": "\"rev-3\"",
    "fetched_at": "2026-12-27T13:00:00Z",
    "display_name": "Example SMP",
    "updated_at": "2026-12-22T02:00:00Z",
    "server_address": "play.example.com",
    "status_url": null,
    "quick_play_address": null,
    "announcements_source": "STAGE",
    "presentation": {
      "theme_color": "#4F8EF7",
      "logo": {
        "url": "https://pack.example.com/assets/logo.png",
        "sha256": "<64-char-hex>",
        "format": "png",
        "width": 256,
        "height": 256,
        "size_bytes": 12345,
        "local_path": "C:\\ChiffonLauncher\\data\\cache\\stages\\example-smp\\assets\\<sha256>.png"
      },
      "backgrounds": [],
      "background_interval_ms": 8000,
      "announcements": [
        {
          "id": "maint-2026-12-22",
          "title": "Scheduled Maintenance",
          "body_markdown": "Routine backup. **No modpack update required.**",
          "date": "2026-12-22",
          "pinned": false
        }
      ],
      "links": [
        { "label": "Wiki", "url": "https://wiki.example.com", "icon": "wiki" }
      ]
    }
  }
}
```

- `status`: `"UPDATED"` | `"NOT_MODIFIED"` | `"NOT_FOUND"` | `"STALE_OFFLINE"`.
- `announcements_source`: `"STAGE"` | `"RELEASE_CHANGELOG"` | `"NONE"`.
- `server_address`: optional nullable top-level `stage.json` field (`host[:port]` or `[ipv6][:port]`, max 259 chars, backward-compatible with `schema_version: 1`; invalid values fail manifest parsing with `STAGE_MANIFEST_INVALID`).
- Asset `local_path` is an absolute filesystem path pointing to `<data_dir>/cache/stages/<stage_id>/assets/<sha256>.<ext>` (never a `file://` URL).

---

## 7. Optional Minecraft SLP Server Status Query (`status.queryServer`, M2.3)

### 7.1 `status.queryServer`

Queries live *Minecraft: Java Edition* 1.7+ modern Server List Ping (SLP) status over raw `java.net.Socket` (zero Netty dependencies) for the `server_address` declared in the stage's cryptographically verified cached `stage.json`.

- **Address Policy (`ServerAddressParser`)**: accepts domain hostnames, IPv4 literals, and bracketed IPv6 literals (`[::1]:25565`) up to 259 characters; explicitly permits `127.0.0.1`, `::1`, `localhost`, and private LAN IPs while rejecting whitespace, control characters, URL schemes (`://`), `/`, `\`, `?`, `#`, `userinfo@`, ports outside `1..65535`, and unspecified addresses (`0.0.0.0`, `::`, `::ffff:0.0.0.0`).
- **DNS SRV Resolution**: queries `_minecraft._tcp.<host>` (JNDI DNS `timeout.initial = 1000`, `retries = 1`) **only** when no explicit port is provided and the host is a domain name (not an IP literal). Falls back to direct `host:25565` on failure/timeout. Handshake (`0x00`, state `1`) always transmits the original `host` and `port` for proxy compatibility.
- **Bounds & Sanitization**:
  - Strict VarInt decoding (max 5 bytes; rejects negative values and 32-bit overflow).
  - Pre-allocation response cap: `packetLength` and `jsonLength` are checked `<= 524,288` bytes (512 KB) before allocating any byte array (`OFFLINE`, `reason: "RESPONSE_TOO_LARGE"`).
  - Total deadline enforced via `System.nanoTime()`, dynamically updating `Socket.setSoTimeout` before every read to defeat slow-drip responses (`OFFLINE`, `reason: "TIMEOUT"`).
  - Explicitly discards `favicon`, `players.sample`, `forgeData`, and `modinfo`. Flattens string or JSON Chat Component `description` (max depth 16, max 256 nodes), strips `§[0-9a-fk-orA-FK-OR]` and control characters, and caps `motd_plain` to 256 chars and `version_name` to 64 chars.
  - Optional Ping/Pong (`0x01`) computes `latency_ms`; if Ping/Pong fails or times out after a valid Status Response, still returns `status: "ONLINE"` with `latency_ms: null`.
- **Anti-Abuse & Thread Isolation**:
  - `timeout_ms` defaults to `3000`, rejects `<= 0` with `INVALID_PARAMS`, and clamps positive values to `500..5000`.
  - 15-second in-memory TTL cache keyed by `(stage_id, normalized_address)` for both `ONLINE` and `OFFLINE` results (evicted on `source.remove` and key rotation).
  - Single-flight coalescing shares one in-flight `CompletableFuture` across concurrent calls for the same `(stage_id, address)`.
  - `force: true` enforces a 5-second per-`stage_id` cooldown (`RATE_LIMITED` / `-32070` with `details.retry_after_ms`).
  - Dispatched on a dedicated 4-thread daemon pool independent of `StageService` and `SyncService`; `system.shutdown` calls `shutdownNow()`.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-30",
  "method": "status.queryServer",
  "params": {
    "stage_id": "example-smp",
    "force": false,
    "timeout_ms": 3000
  }
}
```

**Response (`ONLINE`):**
```json
{
  "jsonrpc": "2.0",
  "id": "req-30",
  "result": {
    "stage_id": "example-smp",
    "status": "ONLINE",
    "address": "play.example.com",
    "resolved_host": "mc-node-1.example.com",
    "resolved_port": 25566,
    "srv_resolved": true,
    "online_players": 18,
    "max_players": 100,
    "version_name": "Paper 1.21.1",
    "protocol_version": 767,
    "motd_plain": "Welcome to Example SMP!",
    "latency_ms": 34,
    "reason": null,
    "checked_at": "2026-12-28T07:30:00Z",
    "cached": false
  }
}
```

**Response (`OFFLINE` / `NOT_CONFIGURED`):**
- `status`: `"ONLINE"` | `"OFFLINE"` | `"NOT_CONFIGURED"`.
- When `status == "OFFLINE"`, `reason` is one of `"TIMEOUT"`, `"CONNECTION_REFUSED"`, `"DNS_FAILED"`, `"RESPONSE_TOO_LARGE"`, `"INVALID_RESPONSE"`, or `"NETWORK_ERROR"`.
- When `status == "NOT_CONFIGURED"`, `address` and all probe fields are `null` and `cached` is `false`.

---

## 8. Shared Resource Pool, Java Runtime Management & Game Installation (M3.1)

### 8.1 `<data_dir>/config.json` & `<data_dir>/shared/` Layout

- **`<data_dir>/config.json`** (`schema_version = 1`):
  ```json
  {
    "schema_version": 1,
    "java_overrides": {
      "21": "C:\\Program Files\\Eclipse Adoptium\\jdk-21",
      "25": "C:\\Program Files\\Eclipse Adoptium\\jdk-25"
    }
  }
  ```
  - Missing `config.json` is treated as an empty configuration without writing to disk.
  - Corrupt JSON, unsupported `schema_version`, or invalid entries return `IO_ERROR` (`-32040`) and are never silently overwritten.
  - Writes are atomic (same-directory temp file → `FileChannel.force(true)` → `ATOMIC_MOVE + REPLACE_EXISTING`).

- **`<data_dir>/shared/`**:
  - `shared/runtimes/java-<major>-<os>-<arch>/`: managed Java runtimes containing an atomic `.chiffon-runtime.json` completion marker (`schema_version: 1`, `major`, `version`, `os`, `arch`, `provider`, `sha256`, `installed_at`).
  - `shared/versions/<version_id>/`: deterministic `version_id` (`<mc_version>` for `vanilla`; `<mc_version>-<loader>-<loader_version>` for `fabric`/`neoforge`, restricted to `[A-Za-z0-9._-]`) containing `<version_id>.json` and atomic `.chiffon-installed.json` completion marker written only after full installation and completion checks pass.
  - `shared/libraries/` and `shared/assets/`: shared Minecraft and mod-loader artifacts managed by `HmclGameInstallAdapter` (`HMCLCore` `CacheRepository` remains bound to `<data_dir>/cache/hmcl`).

### 8.2 Single-Flight Coalescing & Reference-Counted Cancellation

- Canonical shared resource keys:
  - Java runtime: `runtime:java:<major>:<os>:<arch>` (e.g. `runtime:java:25:windows:x64`)
  - Game install: `game:<mc_version>:vanilla` or `game:<mc_version>:<loader>:<loader_version>` (e.g. `game:1.21.1:neoforge:21.1.268`)
- Concurrent requests for the same key share one underlying execution. Subsequent callers receive `phase: "WAITING_SHARED_RESOURCE"` via `event.progress` along with underlying progress snapshots.
- Cancelling a single waiter (`task.cancel`) immediately emits `event.taskFinished` (`status: "CANCELLED"`) for that `task_id` without interrupting the underlying work while `refCount > 0`. Only when the last waiter detaches (`refCount == 0`) is the underlying download / `HMCLCore` `Task` cancelled and temporary files cleaned up.
- On underlying failure, the in-flight key is immediately evicted and the error is broadcast to all attached waiters so retries start fresh.
- Different `version_id` game installations are additionally serialized by a dedicated `Semaphore(1)` to avoid concurrent `HMCLCore` writes to shared `libraries/` and `assets/` without blocking `sync.apply`.
- `system.getState` includes active `sync`, `runtime`, and `install` tasks in `active_tasks`. `system.shutdown` / `stdin` EOF cancels all in-flight `runtime` and `install` tasks within the graceful shutdown window.

### 8.3 `runtime.detectJava`

Detects available Java runtimes using lookup precedence: `CUSTOM` (`config.json`) → `MANAGED` (`shared/runtimes/java-<major>-<os>-<arch>` with `.chiffon-runtime.json`) → `BUNDLED_OR_HOST` (current sidecar JVM, strictly for `major == 21`). Accepts optional `major`, `mc_version` (`1.21.x` → `21`, `26.x` → `25`), or `stage_id`.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-40",
  "method": "runtime.detectJava",
  "params": {
    "mc_version": "26.1.2"
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-40",
  "result": {
    "os": "windows",
    "arch": "x64",
    "target_major": 25,
    "mc_version": "26.1.2",
    "found": true,
    "selected": {
      "major": 25,
      "version": "25.0.1",
      "arch": "x64",
      "vendor": "Eclipse Adoptium",
      "home_dir": "C:\\ChiffonLauncher\\data\\shared\\runtimes\\java-25-windows-x64",
      "executable": "C:\\ChiffonLauncher\\data\\shared\\runtimes\\java-25-windows-x64\\bin\\java.exe",
      "source": "MANAGED"
    },
    "custom_override_path": null,
    "custom_override_error": null,
    "candidates": [],
    "managed_runtimes": [],
    "java_overrides": {}
  }
}
```

### 8.4 `runtime.setCustomJava`

Validates a local JDK/JRE directory (or `java`/`java.exe` binary) via `JavaRuntimeInspector` (`release` file + `<java_bin> -version` with 5-second timeout and cleared `JAVA_TOOL_OPTIONS` / `_JAVA_OPTIONS`, checking major version and CPU architecture) and atomically persists it into `<data_dir>/config.json`. Passing `"path": null` clears the override for `major`.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-41",
  "method": "runtime.setCustomJava",
  "params": {
    "major": 25,
    "path": "C:\\Program Files\\Eclipse Adoptium\\jdk-25"
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-41",
  "result": {
    "major": 25,
    "cleared": false,
    "path": "C:\\Program Files\\Eclipse Adoptium\\jdk-25",
    "runtime": {
      "major": 25,
      "version": "25.0.1",
      "arch": "x64",
      "vendor": "Eclipse Adoptium",
      "home_dir": "C:\\Program Files\\Eclipse Adoptium\\jdk-25",
      "executable": "C:\\Program Files\\Eclipse Adoptium\\jdk-25\\bin\\java.exe",
      "source": "CUSTOM"
    }
  }
}
```

### 8.5 `runtime.ensureJava`

Ensures the required Java runtime (`major`, `mc_version`, or `stage_id`) is ready. Returns synchronously with `already_ready: true` when an inspected runtime is already available (and `force` is `false`); otherwise starts or joins a Single-Flight download/extract task (Adoptium Temurin API v3 with Microsoft Build of OpenJDK fallback; optional `CHIFFON_RUNTIME_MIRROR_URL` always verified against official SHA-256; 512 MB cap; Zip Slip / Tar Slip protection; atomic directory publish).

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-42",
  "method": "runtime.ensureJava",
  "params": {
    "mc_version": "26.1.2",
    "force": false
  }
}
```

**Response (`already_ready: false`):**
```json
{
  "jsonrpc": "2.0",
  "id": "req-42",
  "result": {
    "already_ready": false,
    "task_id": "runtime-550e8400-e29b-41d4-a716-446655440000",
    "type": "runtime",
    "stage_id": null,
    "major": 25,
    "shared_key": "runtime:java:25:windows:x64",
    "status": "RUNNING",
    "phase": "PREPARING",
    "cancellable": true,
    "started_at": "2026-12-28T08:00:00Z"
  }
}
```

### 8.6 `install.ensure`

Ensures the shared Minecraft client and mod loader (`vanilla`, `fabric`, or `neoforge`) are installed under `<data_dir>/shared/` via `GameInstallAdapter`. Accepts either `stage_id` or explicit `mc_version` / `loader` / `loader_version`. Returns synchronously with `already_installed: true` when `.chiffon-installed.json` and `<version_id>.json` are valid and `force` is `false`; otherwise starts or joins a Single-Flight install task.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-43",
  "method": "install.ensure",
  "params": {
    "mc_version": "1.21.1",
    "loader": "neoforge",
    "loader_version": "21.1.268",
    "force": false
  }
}
```

**Response (`already_installed: false`):**
```json
{
  "jsonrpc": "2.0",
  "id": "req-43",
  "result": {
    "already_installed": false,
    "task_id": "install-550e8400-e29b-41d4-a716-446655440001",
    "type": "install",
    "stage_id": null,
    "version_id": "1.21.1-neoforge-21.1.268",
    "mc_version": "1.21.1",
    "loader": "neoforge",
    "loader_version": "21.1.268",
    "shared_key": "game:1.21.1:neoforge:21.1.268",
    "status": "RUNNING",
    "phase": "PREPARING",
    "cancellable": true,
    "started_at": "2026-12-28T08:00:05Z"
  }
}
```

### 8.7 `task.cancel`

Unified cancellation entry point routing `task_id` across active `sync`, `runtime`, and `install` tasks (`sync.cancel` remains fully supported for backward compatibility). Returns `TASK_NOT_FOUND` (`-32050`) if `task_id` is unknown or already finished.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-44",
  "method": "task.cancel",
  "params": {
    "task_id": "runtime-550e8400-e29b-41d4-a716-446655440000"
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-44",
  "result": {
    "task_id": "runtime-550e8400-e29b-41d4-a716-446655440000",
    "type": "runtime",
    "accepted": true,
    "already_cancelling": false,
    "status": "CANCELLED",
    "phase": "DOWNLOADING"
  }
}
```

---

## 9. Game Launch Preparation, Process Detach & Running-State Mutex (M3.2)

### 9.1 Responsibility Split & Security Boundary

- **Java sidecar (`GameLaunchAdapter` / `LaunchService`)**: validates stage state, installation marker (`.chiffon-installed.json`), Java runtime readiness, auth parameters, and quick-play server address; extracts natives via `HMCLCore` and returns a `LaunchSpec` (`executable`, `args`, `env`, `working_dir`, `log_file`). **The Java sidecar NEVER calls `ProcessBuilder.start()` to spawn the game process.**
- **Rust shell (`GameProcessManager`)**: solely responsible for spawning detached OS processes (Windows `CREATE_BREAKAWAY_FROM_JOB | CREATE_NO_WINDOW` with automatic fallback to `CREATE_NO_WINDOW` on `ERROR_ACCESS_DENIED`; Unix/macOS `CommandExt::process_group(0)`), redirecting `stdout`/`stderr` directly to `log_file` with `stdin(Stdio::null())` (zero pipes), monitoring exit on a background thread, and replaying active games via `launch.syncRunning` whenever the sidecar restarts.
- **Frontend isolation**: `launch.prepare`, `launch.reportState`, and `launch.syncRunning` are **strictly excluded** from Rust's `ALLOWED_FRONTEND_RPC_METHODS`. Frontend callers invoke dedicated Tauri commands (`game_launch`, `game_terminate`, `game_list_running`); `game_launch` returns only a sanitized summary (`stage_id`, `version_id`, `pid`, `state`, `started_at`, `log_file`) and never exposes `args` or `env` to the WebView.
- **QuickPlay & Managed Environment Rules**:
  - `HMCLCore`'s built-in `QuickPlayOption` is explicitly disabled (`setQuickPlayOption(null)`).
  - When `join_server` is `true`, the target address is resolved from explicit `quick_play_address` or else from cryptographically verified cached `stage.json` (`quick_play_address` → `server_address`), strictly validated via `ServerAddressParser` (`INVALID_SERVER_ADDRESS` / `-32071` on whitespace, flags, control chars, or invalid syntax), and appended as two separate trailing argument elements: `["--quickPlayMultiplayer", "<normalized_address>"]`.
  - `CHIFFON_LAUNCHER_MANAGED=1` is unconditionally injected into `LaunchSpec.env`.
- **Token Redaction**: every log line, `toString()`, and exception message in the launch path redacts `access_token` (including the element following `--accessToken`, inline `--accessToken=...`, and JSON `"access_token": "..."`) to `[REDACTED]`.
- **Running-State Mutex**: while a `stage_id` is in `LAUNCHING` or `RUNNING` in `RunningGameRegistry` (or preparing), `sync.apply`, `sync.setOptionalSelections`, `source.remove`, and `source.trust` all fail immediately with `STAGE_BUSY` (`-32051`), and duplicate `launch.prepare` fails with `GAME_ALREADY_RUNNING` (`-32092`). Conversely, while a stage is syncing, `launch.prepare` fails with `STAGE_BUSY` (`-32051`). Reporting `EXITED` or `FAILED` releases the mutex.

### 9.2 `launch.prepare` (Internal Rust → Java Only)

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-50",
  "method": "launch.prepare",
  "params": {
    "stage_id": "example-smp",
    "auth": {
      "mode": "offline_dev",
      "username": "Steve",
      "uuid": "069a79f4-44e9-4726-a5be-fca90e38aaf5",
      "access_token": "0"
    },
    "join_server": true,
    "quick_play_address": null,
    "min_memory_mb": 1024,
    "max_memory_mb": 4096,
    "width": 1280,
    "height": 720,
    "fullscreen": false,
    "extra_jvm_args": [],
    "extra_game_args": []
  }
}
```

- `auth.mode`: `"offline_dev"` (M3.2 local/offline testing; `access_token` optional, defaults to `"0"`) or `"msa"` (M3.3 Microsoft auth; non-blank `access_token` required).
- `auth.username`: must match `^[A-Za-z0-9_]{1,16}$`.
- `auth.uuid`: canonical dashed UUID or 32-char compact hex UUID.

**Response (`LaunchSpec`):**
```json
{
  "jsonrpc": "2.0",
  "id": "req-50",
  "result": {
    "stage_id": "example-smp",
    "version_id": "1.21.1-neoforge-21.1.268",
    "mc_version": "1.21.1",
    "executable": "C:\\ChiffonLauncher\\runtime\\jre-21\\bin\\java.exe",
    "args": [
      "-Xmx4096m",
      "...",
      "--accessToken",
      "<redacted-in-logs-only>",
      "--quickPlayMultiplayer",
      "play.example.com"
    ],
    "env": {
      "CHIFFON_LAUNCHER_MANAGED": "1"
    },
    "working_dir": "C:\\ChiffonLauncher\\data\\instances\\example-smp",
    "log_file": "C:\\ChiffonLauncher\\data\\instances\\example-smp\\logs\\chiffon-launch-20261229-090000.log",
    "quick_play_address": "play.example.com"
  }
}
```

### 9.3 `launch.reportState` (Internal Rust → Java Only)

Updates `RunningGameRegistry` for `stage_id` (`"LAUNCHING"`, `"RUNNING"`, `"EXITED"`, or `"FAILED"`) and emits `event.gameStateChanged`.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-51",
  "method": "launch.reportState",
  "params": {
    "stage_id": "example-smp",
    "version_id": "1.21.1-neoforge-21.1.268",
    "state": "RUNNING",
    "pid": 24680,
    "exit_code": null,
    "crashed": false,
    "started_at": "2026-12-29T09:00:01Z",
    "log_file": "C:\\ChiffonLauncher\\data\\instances\\example-smp\\logs\\chiffon-launch-20261229-090000.log"
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-51",
  "result": {
    "stage_id": "example-smp",
    "version_id": "1.21.1-neoforge-21.1.268",
    "state": "RUNNING",
    "pid": 24680,
    "exit_code": null,
    "crashed": false,
    "log_file": "C:\\ChiffonLauncher\\data\\instances\\example-smp\\logs\\chiffon-launch-20261229-090000.log",
    "timestamp": "2026-12-29T09:00:01Z"
  }
}
```

### 9.4 `launch.syncRunning` (Internal Rust → Java Only)

Atomically replaces `RunningGameRegistry` with the authoritative list of running games managed by Rust (replayed on every sidecar `READY` handshake after restart).

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-52",
  "method": "launch.syncRunning",
  "params": {
    "games": [
      {
        "stage_id": "example-smp",
        "version_id": "1.21.1-neoforge-21.1.268",
        "pid": 24680,
        "state": "RUNNING",
        "started_at": "2026-12-29T09:00:01Z",
        "log_file": "C:\\ChiffonLauncher\\data\\instances\\example-smp\\logs\\chiffon-launch-20261229-090000.log"
      }
    ]
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-52",
  "result": {
    "synced_count": 1,
    "running_games": [
      {
        "stage_id": "example-smp",
        "version_id": "1.21.1-neoforge-21.1.268",
        "pid": 24680,
        "started_at": "2026-12-29T09:00:01Z",
        "state": "RUNNING",
        "log_file": "C:\\ChiffonLauncher\\data\\instances\\example-smp\\logs\\chiffon-launch-20261229-090000.log"
      }
    ]
  }
}
```

### 9.5 `event.gameStateChanged` Notification

Emitted whenever `launch.reportState` updates a stage's game lifecycle state (forwarded by Rust to Tauri event `sidecar:game-state-changed`; if the sidecar is unavailable when a game exits, Rust emits `sidecar:game-state-changed` directly with the identical schema):

```json
{
  "jsonrpc": "2.0",
  "method": "event.gameStateChanged",
  "params": {
    "stage_id": "example-smp",
    "version_id": "1.21.1-neoforge-21.1.268",
    "state": "EXITED",
    "pid": 24680,
    "exit_code": 0,
    "crashed": false,
    "log_file": "C:\\ChiffonLauncher\\data\\instances\\example-smp\\logs\\chiffon-launch-20261229-090000.log",
    "timestamp": "2026-12-29T09:30:00Z"
  }
}
```

---

## 10. Stateless Microsoft Authentication & Zero-Disk-Persistence Contract (M3.3)

### 10.1 Security & Persistence Invariants

- **Stateless Java Sidecar (`MsaAuthProviderAdapter` / `AuthService`)**: executes the 5-hop chain using pure `java.net.http.HttpClient` (Microsoft OAuth2 `scope=XboxLive.signin offline_access` → Xbox Live Authenticate → XSTS Authorize → Minecraft Services `login_with_xbox` → `minecraft/profile`) with zero `HMCLCore` auth classes and zero `java.awt`/`javafx` dependencies. **The Java sidecar NEVER writes tokens to disk and NEVER caches tokens in memory.**
- **Internal Rust → Java Only**: `auth.exchangeCode`, `auth.deviceCode.start`, `auth.deviceCode.poll`, and `auth.refresh` are **strictly excluded** from Rust's `ALLOWED_FRONTEND_RPC_METHODS`. They are dispatched on a dedicated 4-thread daemon pool (`chiffon-auth-worker-*`) so upstream latency never stalls `stdin`.
- **OS Credential Vault (Rust Shell)**: `refresh_token` is persisted exclusively by Rust via Windows DPAPI (`CryptProtectData` with `CRYPTPROTECT_UI_FORBIDDEN`, per-user scope, stored in `<data_dir>/credentials/msa-<uuid>.dpapi`) or macOS Keychain (`security-framework`, service `dev.chiffon.launcher.msa`, account `<uuid>`). `<data_dir>/accounts.json` stores only non-sensitive metadata (`uuid`, `username`, `last_login_at`). `mc_access_token` exists only in Rust process memory and is never emitted to the WebView frontend.
- **Secret Redaction**: `LaunchLogRedactor` redacts `refresh_token`, `access_token`, `code`, `code_verifier`, `device_code`, `RpsTicket`, `identityToken`, `Authorization: Bearer ...`, and `XBL3.0 x=...` to `[REDACTED]` across logs and error messages.

### 10.2 `auth.exchangeCode` (Internal Rust → Java Only)

Exchanges a loopback PKCE authorization `code` + `code_verifier` through all 5 hops and returns canonical dashed 36-char `uuid`, `username`, `mc_access_token`, `mc_expires_in`, `mc_expires_at`, and `refresh_token`.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-60",
  "method": "auth.exchangeCode",
  "params": {
    "client_id": "00000000-0000-0000-0000-000000000000",
    "code": "<authorization-code>",
    "redirect_uri": "http://127.0.0.1:54321/callback",
    "code_verifier": "<pkce-code-verifier>",
    "timeout_ms": 15000
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-60",
  "result": {
    "uuid": "069a79f4-44e9-4726-a5be-fca90e38aaf5",
    "username": "Steve",
    "mc_access_token": "<minecraft-jwt>",
    "mc_expires_in": 86400,
    "mc_expires_at": "2026-12-30T10:00:00Z",
    "refresh_token": "<msa-refresh-token>"
  }
}
```

### 10.3 `auth.deviceCode.start` (Internal Rust → Java Only)

Initiates Microsoft OAuth 2.0 Device Code flow with `scope=XboxLive.signin offline_access`.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-61",
  "method": "auth.deviceCode.start",
  "params": {
    "client_id": "00000000-0000-0000-0000-000000000000",
    "timeout_ms": 15000
  }
}
```

**Response:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-61",
  "result": {
    "device_code": "<secret-device-code>",
    "user_code": "ABCD-EFGH",
    "verification_uri": "https://www.microsoft.com/link",
    "expires_in": 900,
    "interval": 5,
    "message": "To sign in, use a web browser to open the page https://www.microsoft.com/link and enter the code ABCD-EFGH to authenticate."
  }
}
```

### 10.4 `auth.deviceCode.poll` (Internal Rust → Java Only)

Performs a single poll against Microsoft OAuth token endpoint. Rust drives the polling interval loop (`interval`, incrementing by `+5s` on `SLOW_DOWN`) and cancellation.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-62",
  "method": "auth.deviceCode.poll",
  "params": {
    "client_id": "00000000-0000-0000-0000-000000000000",
    "device_code": "<secret-device-code>",
    "timeout_ms": 15000
  }
}
```

**Response:**
- `status`: `"PENDING"` | `"SLOW_DOWN"` | `"SUCCESS"` | `"EXPIRED"` | `"DECLINED"`.
- `account`: non-null session object (same shape as `auth.exchangeCode` result) **only** when `status == "SUCCESS"`, else `null`.

```json
{
  "jsonrpc": "2.0",
  "id": "req-62",
  "result": {
    "status": "PENDING",
    "account": null,
    "message": null
  }
}
```

### 10.5 `auth.refresh` (Internal Rust → Java Only)

Refreshes an existing `refresh_token` through hops 1–5 and returns a fresh `mc_access_token` plus the rotated `refresh_token` (or the existing one if Microsoft did not rotate it). Returns `AUTH_TOKEN_REFRESH_FAILED` (`-32108`) if Microsoft rejects the refresh token with a 4xx OAuth error.

**Request:**
```json
{
  "jsonrpc": "2.0",
  "id": "req-63",
  "method": "auth.refresh",
  "params": {
    "client_id": "00000000-0000-0000-0000-000000000000",
    "refresh_token": "<msa-refresh-token>",
    "timeout_ms": 15000
  }
}
```

**Response:**
Identical schema to `auth.exchangeCode`.
