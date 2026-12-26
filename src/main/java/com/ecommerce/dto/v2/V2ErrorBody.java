package com.ecommerce.dto.v2;

import java.util.LinkedHashMap;
import java.util.Map;

/** v2 错误体：data 中放程序判定字段，message 保持消费者话术。 */
public final class V2ErrorBody {

    private V2ErrorBody() {
    }

    public static Map<String, Object> data(String errorCode, boolean retryable, String traceId,
                                           Map<String, Object> extra) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("errorCode", errorCode);
        data.put("retryable", retryable);
        if (extra != null && !extra.isEmpty()) {
            data.putAll(extra);
        }
        if (traceId != null) {
            data.put("traceId", traceId);
        }
        return data;
    }
}
