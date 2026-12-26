package com.ecommerce.service.v2;

import com.ecommerce.exception.V2ApiException;

/**
 * 业务 Outcome：服务方法在事务内提交 INVALIDATED/REJECTED 等状态后正常返回，
 * 由控制器映射 HTTP 状态。这样拒绝原因和状态一起提交，不会因抛出异常整单回滚。
 */
public record V2Outcome<T>(T value, int status, String errorCode, String message) {

    public static <T> V2Outcome<T> ok(T value) {
        return new V2Outcome<>(value, 200, null, null);
    }

    public static <T> V2Outcome<T> rejected(int status, String errorCode, String message) {
        return new V2Outcome<>(null, status, errorCode, message);
    }

    public boolean failed() {
        return errorCode != null;
    }

    /** 事务已提交后再映射 HTTP；写请求一律 retryable=false。 */
    public T require() {
        if (failed()) {
            throw new V2ApiException(status, errorCode, false, message);
        }
        return value;
    }
}
