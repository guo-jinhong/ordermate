package com.ecommerce.service.v2;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.dto.v2.CardPayloadDtos;
import com.ecommerce.exception.V2ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** v2 入参校验与规范化，集中处理边界值，避免各服务各自实现。 */
final class V2Validation {

    private static final Set<String> CARD_PAYLOAD_KEYS = Set.of("schemaVersion", "cards", "toolCalls", "reference");
    private static final Set<String> CARD_TYPES = Set.of(
            "product", "cart", "order", "selection_plan", "confirmation", "operation_result");
    private static final int MAX_CARDS = 20;

    private V2Validation() {
    }

    static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    static String requireUuid(String value, String field) {
        if (value == null || value.isBlank()) {
            throw V2ApiException.invalidArgument(field + " 不能为空");
        }
        try {
            return UUID.fromString(value).toString();
        } catch (IllegalArgumentException e) {
            throw V2ApiException.invalidArgument(field + " 必须是 UUID");
        }
    }

    static int pageSize(Integer requested, AgentProperties.Limits limits) {
        if (requested == null) {
            return limits.getDefaultPageSize();
        }
        if (requested < 1) {
            throw V2ApiException.invalidArgument("limit 必须为正整数");
        }
        return Math.min(requested, limits.getMaxPageSize());
    }

    static String requireUserText(String text, AgentProperties.Limits limits) {
        if (text == null || text.isBlank()) {
            throw V2ApiException.invalidArgument("text 不能为空");
        }
        if (text.length() > limits.getMaxUserTextLength()) {
            throw V2ApiException.invalidArgument("text 超出长度上限");
        }
        return text;
    }

    static String assistantText(String text, AgentProperties.Limits limits) {
        String value = text == null ? "" : text;
        if (value.length() > limits.getMaxAssistantTextLength()) {
            throw V2ApiException.invalidArgument("助手文本超出长度上限");
        }
        return value;
    }

    static String requireSummary(String summary, AgentProperties.Limits limits) {
        if (summary == null || summary.isBlank()) {
            throw V2ApiException.invalidArgument("summary 不能为空");
        }
        if (summary.length() > limits.getMaxSummaryLength()) {
            throw V2ApiException.invalidArgument("summary 超出长度上限");
        }
        return summary;
    }

    static String title(String requested) {
        if (requested == null || requested.isBlank()) {
            return "新会话";
        }
        return requested.trim();
    }

    /**
     * 卡片快照白名单校验：根键、schemaVersion、卡片数量与类型。
     * 卡片内的业务成功状态由 Java 结果确定，这里只约束结构。
     */
    static Map<String, Object> cardPayload(Map<String, Object> payload, AgentProperties.Limits limits,
                                           ObjectMapper objectMapper) {
        if (payload == null) {
            return null;
        }
        byte[] bytes;
        try {
            bytes = objectMapper.writeValueAsBytes(payload);
        } catch (JsonProcessingException e) {
            throw V2ApiException.invalidArgument("cardPayload 不是合法 JSON");
        }
        if (bytes.length > limits.getMaxCardPayloadBytes()) {
            throw V2ApiException.invalidArgument("cardPayload 超出大小上限");
        }
        for (String key : payload.keySet()) {
            if (!CARD_PAYLOAD_KEYS.contains(key)) {
                throw V2ApiException.invalidArgument("cardPayload 含未定义字段: " + key);
            }
        }
        Object schemaVersion = payload.get("schemaVersion");
        if (!Integer.valueOf(1).equals(schemaVersion)) {
            throw V2ApiException.invalidArgument("cardPayload.schemaVersion 只支持 1");
        }
        // 使用独立严格 reader，避免影响旧接口的 Jackson 配置。
        ObjectMapper strict = objectMapper.copy()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
        strict.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        try {
            CardPayloadDtos.Payload typed = strict.readValue(bytes, CardPayloadDtos.Payload.class);
            if (typed.cards() != null && typed.cards().stream().anyMatch(java.util.Objects::isNull)
                    || typed.toolCalls() != null && typed.toolCalls().stream().anyMatch(java.util.Objects::isNull)) {
                throw V2ApiException.invalidArgument("卡片和工具记录不能包含空项");
            }
        } catch (java.io.IOException e) {
            throw V2ApiException.invalidArgument("cardPayload 字段或类型不符合展示快照契约");
        }
        Object cards = payload.get("cards");
        if (cards == null) {
            return payload;
        }
        if (!(cards instanceof List<?> list)) {
            throw V2ApiException.invalidArgument("cardPayload.cards 必须是数组");
        }
        if (list.size() > MAX_CARDS) {
            throw V2ApiException.invalidArgument("cardPayload.cards 最多 " + MAX_CARDS + " 项");
        }
        for (Object card : list) {
            if (!(card instanceof Map<?, ?> map)) {
                throw V2ApiException.invalidArgument("cardPayload.cards 每项必须是对象");
            }
            Object type = map.get("type");
            if (!(type instanceof String text) || !CARD_TYPES.contains(text)) {
                throw V2ApiException.invalidArgument("cardPayload.cards 含未定义卡片类型");
            }
        }
        return payload;
    }
}
