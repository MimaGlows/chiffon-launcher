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
    IO_ERROR(-32040, "IO_ERROR", false);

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
