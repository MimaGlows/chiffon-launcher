package dev.chiffon.launcher.sidecar;

import com.google.gson.JsonObject;

import java.util.Objects;

/**
 * Structured exception mapped directly to the uniform JSON-RPC 2.0 error envelope.
 */
public final class RpcException extends RuntimeException {
    private final RpcErrorCode errorCode;
    private final JsonObject details;

    public RpcException(RpcErrorCode errorCode, String message) {
        this(errorCode, message, null, null);
    }

    public RpcException(RpcErrorCode errorCode, String message, Throwable cause) {
        this(errorCode, message, null, cause);
    }

    public RpcException(RpcErrorCode errorCode, String message, JsonObject details) {
        this(errorCode, message, details, null);
    }

    public RpcException(RpcErrorCode errorCode, String message, JsonObject details, Throwable cause) {
        super(Objects.requireNonNull(message, "message"), cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
        this.details = details == null ? null : details.deepCopy();
    }

    public RpcErrorCode errorCode() {
        return errorCode;
    }

    public JsonObject details() {
        return details == null ? null : details.deepCopy();
    }
}
