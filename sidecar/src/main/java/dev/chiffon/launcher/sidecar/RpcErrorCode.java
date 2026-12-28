package dev.chiffon.launcher.sidecar;

/**
 * Unified JSON-RPC 2.0 and Chiffon Launcher application error codes.
 */
public enum RpcErrorCode {
    PARSE_ERROR(-32700, "PARSE_ERROR", false),
    INVALID_REQUEST(-32600, "INVALID_REQUEST", false),
    METHOD_NOT_FOUND(-32601, "METHOD_NOT_FOUND", false),
    INVALID_PARAMS(-32602, "INVALID_PARAMS", false),
    INTERNAL_ERROR(-32603, "INTERNAL_ERROR", false),

    INVALID_URL(-32010, "INVALID_URL", false),
    INVALID_STAGE_ID(-32011, "INVALID_STAGE_ID", false),
    NETWORK_ERROR(-32020, "NETWORK_ERROR", true),
    MANIFEST_INVALID(-32021, "MANIFEST_INVALID", false),
    SIGNATURE_INVALID(-32022, "SIGNATURE_INVALID", false),
    TRUST_FINGERPRINT_MISMATCH(-32030, "TRUST_FINGERPRINT_MISMATCH", false),
    KEY_ROTATION_REQUIRES_CONFIRM(-32031, "KEY_ROTATION_REQUIRES_CONFIRM", false),
    STAGE_ALREADY_EXISTS(-32032, "STAGE_ALREADY_EXISTS", false),
    STAGE_NOT_FOUND(-32033, "STAGE_NOT_FOUND", false),
    IO_ERROR(-32040, "IO_ERROR", false),

    TASK_NOT_FOUND(-32050, "TASK_NOT_FOUND", false),
    STAGE_BUSY(-32051, "STAGE_BUSY", true),
    SYNC_CONCURRENCY_LIMIT(-32052, "SYNC_CONCURRENCY_LIMIT", true),
    PLAN_STALE(-32053, "PLAN_STALE", true),
    OPTIONAL_SELECTION_REQUIRED(-32054, "OPTIONAL_SELECTION_REQUIRED", false),
    INVALID_OPTIONAL_SELECTION(-32055, "INVALID_OPTIONAL_SELECTION", false),
    SYNC_FAILED(-32056, "SYNC_FAILED", true),
    PACK_ID_MISMATCH(-32057, "PACK_ID_MISMATCH", false),
    SHUTTING_DOWN(-32058, "SHUTTING_DOWN", false),

    STAGE_MANIFEST_INVALID(-32060, "STAGE_MANIFEST_INVALID", false),
    STAGE_REPLAY_DETECTED(-32061, "STAGE_REPLAY_DETECTED", false),
    STAGE_ASSET_INVALID(-32062, "STAGE_ASSET_INVALID", false),
    STAGE_ASSET_TOO_LARGE(-32063, "STAGE_ASSET_TOO_LARGE", false),
    STAGE_ASSET_HASH_MISMATCH(-32064, "STAGE_ASSET_HASH_MISMATCH", false),

    RATE_LIMITED(-32070, "RATE_LIMITED", true),
    INVALID_SERVER_ADDRESS(-32071, "INVALID_SERVER_ADDRESS", false),

    RUNTIME_UNSUPPORTED_VERSION(-32080, "RUNTIME_UNSUPPORTED_VERSION", false),
    RUNTIME_NOT_FOUND(-32081, "RUNTIME_NOT_FOUND", false),
    RUNTIME_INVALID(-32082, "RUNTIME_INVALID", false),
    RUNTIME_DOWNLOAD_FAILED(-32083, "RUNTIME_DOWNLOAD_FAILED", true),
    RUNTIME_HASH_MISMATCH(-32084, "RUNTIME_HASH_MISMATCH", false),
    RUNTIME_EXTRACT_FAILED(-32085, "RUNTIME_EXTRACT_FAILED", false),
    UNSUPPORTED_LOADER(-32086, "UNSUPPORTED_LOADER", false),
    INSTALL_FAILED(-32087, "INSTALL_FAILED", false);

    private final int rpcCode;
    private final String appCode;
    private final boolean retryable;

    RpcErrorCode(int rpcCode, String appCode, boolean retryable) {
        this.rpcCode = rpcCode;
        this.appCode = appCode;
        this.retryable = retryable;
    }

    public int rpcCode() {
        return rpcCode;
    }

    public String appCode() {
        return appCode;
    }

    public boolean retryable() {
        return retryable;
    }
}
