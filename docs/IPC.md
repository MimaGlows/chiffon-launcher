# Chiffon Launcher — Sidecar JSON-RPC 2.0 IPC Contract (M1.2 / M1.3 / M1.4)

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
├── cache/
│   ├── hmcl/                     # Default HMCLCore CacheRepository root
│   └── stages/<stage_id>/        # Cached stage assets (cleaned by source.remove by default)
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
| `STAGE_BUSY` | `-32051` | `true` | Target `stage_id` has an active sync task (`QUEUED`, `RUNNING`, or `CANCELLING`); blocks duplicate `sync.apply`, `sync.setOptionalSelections`, `source.trust`, and `source.remove` |
| `SYNC_CONCURRENCY_LIMIT` | `-32052` | `true` | Global sync FIFO queue cap reached (`32` queued tasks while all concurrent slots are busy) |
| `PLAN_STALE` | `-32053` | `true` | Remote `release.json` version differs from `expected_version` supplied to `sync.apply` |
| `OPTIONAL_SELECTION_REQUIRED` | `-32054` | `false` | `allow_optional_prompt` is `true` and manifest declares unanswered optional groups (`details.group_ids`) |
| `INVALID_OPTIONAL_SELECTION` | `-32055` | `false` | Invalid or blank optional group ID in `sync.setOptionalSelections` |
| `SYNC_FAILED` | `-32056` | `true` | Download verification, staging, commit, or circuit-breaker failure during sync |
| `PACK_ID_MISMATCH` | `-32057` | `false` | Remote signed `release.json` `pack_id` does not match the trusted `pack_id` pinned in `sources.json` |
| `SHUTTING_DOWN` | `-32058` | `false` | Sidecar is shutting down (`system.shutdown` or `stdin` EOF); new `sync.plan` / `sync.apply` requests are rejected |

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

Returns the authoritative full backend snapshot. `stages[].state` reflects live runtime state (`"IDLE"`, `"SYNCING"` for `QUEUED` / `RUNNING` / `CANCELLING`, or `"ERROR"`), `stages[].last_error` holds the in-memory failure object (cleared on the next `sync.apply` or successful `source.trust`), and `active_tasks` lists all in-flight tasks ordered with `RUNNING` / `CANCELLING` tasks first (sorted by `started_at` ascending) followed by `QUEUED` tasks (sorted by `queue_position` ascending, 1-based).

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
    "active_tasks": []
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
- `phase`: `"PREPARING"` | `"DOWNLOADING"` | `"VERIFYING"` | `"COMMITTING"`.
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
