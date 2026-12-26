package com.ecommerce.service.v2;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.exception.V2ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class V2ValidationTest {

    private final AgentProperties properties = new AgentProperties();
    private final AgentProperties.Limits limits = properties.getLimits();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void rejectsMalformedUuid() {
        assertThatThrownBy(() -> V2Validation.requireUuid("not-a-uuid", "conversationId"))
                .isInstanceOf(V2ApiException.class)
                .extracting(e -> ((V2ApiException) e).getErrorCode())
                .isEqualTo("INVALID_ARGUMENT");
    }

    @Test
    void normalizesUuidToLowerCase() {
        assertThat(V2Validation.requireUuid("11111111-1111-4111-8111-111111111111", "id"))
                .isEqualTo("11111111-1111-4111-8111-111111111111");
    }

    @Test
    void pageSizeDefaultsAndCaps() {
        assertThat(V2Validation.pageSize(null, limits)).isEqualTo(50);
        assertThat(V2Validation.pageSize(500, limits)).isEqualTo(100);
        assertThatThrownBy(() -> V2Validation.pageSize(0, limits)).isInstanceOf(V2ApiException.class);
    }

    @Test
    void rejectsOverlongUserText() {
        String tooLong = "a".repeat(limits.getMaxUserTextLength() + 1);
        assertThatThrownBy(() -> V2Validation.requireUserText(tooLong, limits))
                .isInstanceOf(V2ApiException.class);
        assertThat(V2Validation.requireUserText("买手机", limits)).isEqualTo("买手机");
    }

    @Test
    void cardPayloadRejectsUnknownRootKey() {
        Map<String, Object> payload = Map.of("schemaVersion", 1, "token", "om2_x");
        assertThatThrownBy(() -> V2Validation.cardPayload(payload, limits, objectMapper))
                .isInstanceOf(V2ApiException.class);
    }

    @Test
    void cardPayloadRejectsUnknownCardType() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("schemaVersion", 1);
        payload.put("cards", List.of(Map.of("type", "unknown_card")));
        assertThatThrownBy(() -> V2Validation.cardPayload(payload, limits, objectMapper))
                .isInstanceOf(V2ApiException.class);
    }

    @Test
    void cardPayloadRejectsTooManyCards() {
        List<Map<String, Object>> cards = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            cards.add(Map.of("type", "product"));
        }
        Map<String, Object> payload = new HashMap<>();
        payload.put("schemaVersion", 1);
        payload.put("cards", cards);
        assertThatThrownBy(() -> V2Validation.cardPayload(payload, limits, objectMapper))
                .isInstanceOf(V2ApiException.class);
    }

    @Test
    void cardPayloadAcceptsDocumentedShape() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("schemaVersion", 1);
        payload.put("cards", List.of(Map.of("type", "product")));
        payload.put("toolCalls", List.of());
        payload.put("reference", null);
        assertThat(V2Validation.cardPayload(payload, limits, objectMapper)).isSameAs(payload);
    }

    @Test
    void cardPayloadRejectsCredentialsInsideEveryCardType() {
        for (String type : List.of("product", "cart", "order", "selection_plan", "confirmation", "operation_result")) {
            assertThatThrownBy(() -> V2Validation.cardPayload(Map.of("schemaVersion", 1,
                    "cards", List.of(Map.of("type", type, "token", "must-not-persist"))), limits, objectMapper))
                    .as(type).isInstanceOf(V2ApiException.class);
        }
    }

    @Test
    void cardPayloadRejectsRawToolArgumentsAndInvalidReference() {
        assertThatThrownBy(() -> V2Validation.cardPayload(Map.of("schemaVersion", 1,
                "toolCalls", List.of(Map.of("name", "create_order", "arguments", Map.of("address", "private")))),
                limits, objectMapper)).isInstanceOf(V2ApiException.class);
        assertThatThrownBy(() -> V2Validation.cardPayload(Map.of("schemaVersion", 1,
                "reference", Map.of("type", "order", "token", "private")), limits, objectMapper))
                .isInstanceOf(V2ApiException.class);
    }

    @Test
    void cardPayloadRejectsMissingVersionAndWrongFieldTypes() {
        for (Map<String, Object> payload : List.<Map<String, Object>>of(
                Map.of("cards", List.of()),
                Map.of("schemaVersion", 1, "toolCalls", "raw text"),
                Map.of("schemaVersion", 1, "reference", List.of()),
                Map.of("schemaVersion", 1, "cards", List.of(Map.of("type", "product", "name", 123))),
                Map.of("schemaVersion", 1, "cards", List.of(Map.of("type", "cart", "quantity", "2"))))) {
            assertThatThrownBy(() -> V2Validation.cardPayload(payload, limits, objectMapper))
                    .isInstanceOf(V2ApiException.class);
        }
    }

    @Test
    void cardPayloadAcceptsSafeDisplaySnapshots() {
        Map<String, Object> payload = Map.of("schemaVersion", 1,
                "cards", List.of(
                        Map.of("type", "product", "productId", 1, "name", "耳机", "price", "799.00"),
                        Map.of("type", "cart", "productId", 1, "quantity", 2, "unitPrice", "799.00"),
                        Map.of("type", "order", "orderId", 3, "status", "PENDING_PAYMENT"),
                        Map.of("type", "selection_plan", "taskId", "11111111-1111-4111-8111-111111111111", "totalAmount", "3798.00"),
                        Map.of("type", "confirmation", "description", "请确认本次购买"),
                        Map.of("type", "operation_result", "orderId", 3, "message", "请查询订单状态")),
                "toolCalls", List.of(Map.of("name", "search_products", "outcome", "success", "summary", "找到两个商品")),
                "reference", Map.of("type", "product", "value", "1", "source", "context"));
        assertThat(V2Validation.cardPayload(payload, limits, objectMapper)).isEqualTo(payload);
    }
}
