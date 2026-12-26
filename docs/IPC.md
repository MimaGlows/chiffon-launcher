# Chiffon Launcher — Sidecar JSON-RPC 2.0 IPC Contract (M1.2)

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

Returns the authoritative full backend snapshot (`stages[].state` is `"IDLE"` and `active_tasks` is `[]` in M1.2).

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
    "stages": [],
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
    "chiffon_core_version": "0.3.5-rc.2"
  }
}
```
