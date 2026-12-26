package com.ecommerce.service.v2;

import com.ecommerce.exception.V2ApiException;
import com.ecommerce.util.V2Hashes;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/** 规范化序列化与摘要：固定字段顺序、数组顺序已在调用处排序，UTF-8 JSON 做 SHA-256。 */
final class SelectionCanonical {

    private static final ObjectMapper CANONICAL = new ObjectMapper()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .disable(SerializationFeature.INDENT_OUTPUT);

    private static final ObjectMapper MULTI = new ObjectMapper()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    static String multiHash(Object value) {
        try { return V2Hashes.sha256Hex(MULTI.writeValueAsString(value)); }
        catch (JsonProcessingException e) { throw V2ApiException.internal("请求摘要计算失败"); }
    }

    private SelectionCanonical() {
    }

    static String toJson(Object value) {
        try {
            return CANONICAL.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw V2ApiException.internal("请求摘要计算失败");
        }
    }

    static String hash(Object value) {
        return V2Hashes.sha256Hex(toJson(value));
    }
}
