package com.ecommerce.exception;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * v2 通道的专用异常：携带 HTTP 状态、程序判定用的 errorCode 与 retryable。
 * 只在 com.ecommerce.controller.v2 范围内由专用 ControllerAdvice 处理，
 * 不改变旧接口与 GlobalExceptionHandler 的既有行为。
 */
public class V2ApiException extends RuntimeException {

    private final int status;
    private final String errorCode;
    private final boolean retryable;
    private final Map<String, Object> extra;

    public V2ApiException(int status, String errorCode, boolean retryable, String message) {
        this(status, errorCode, retryable, message, Map.of());
    }

    public V2ApiException(int status, String errorCode, boolean retryable, String message,
                          Map<String, Object> extra) {
        super(message);
        this.status = status;
        this.errorCode = errorCode;
        this.retryable = retryable;
        this.extra = extra == null ? Map.of() : new LinkedHashMap<>(extra);
    }

    public int getStatus() {
        return status;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public Map<String, Object> getExtra() {
        return extra;
    }

    public static V2ApiException invalidArgument(String message) {
        return new V2ApiException(400, "INVALID_ARGUMENT", false, message);
    }

    public static V2ApiException notFound(String message) {
        return new V2ApiException(404, "RESOURCE_NOT_FOUND", false, message);
    }

    public static V2ApiException conflict(String errorCode, String message) {
        return new V2ApiException(409, errorCode, false, message);
    }

    public static V2ApiException forbidden(String errorCode, String message) {
        return new V2ApiException(403, errorCode, false, message);
    }

    public static V2ApiException resourceLimit(String message) {
        return new V2ApiException(429, "RESOURCE_LIMIT", false, message);
    }

    public static V2ApiException serviceUnavailable(String errorCode, String message) {
        return new V2ApiException(503, errorCode, false, message);
    }

    public static V2ApiException internal(String message) {
        return new V2ApiException(500, "INTERNAL_ERROR", false, message);
    }
}
