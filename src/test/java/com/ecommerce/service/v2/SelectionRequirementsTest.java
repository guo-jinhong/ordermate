package com.ecommerce.service.v2;

import com.ecommerce.exception.V2ApiException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SelectionRequirementsTest {

    private static final String PHONE = "11111111-1111-4111-8111-111111111111";
    private static final String HEADPHONES = "22222222-2222-4222-8222-222222222222";

    @Test
    void parsesCompleteRequirements() {
        SelectionRequirements.Model model = SelectionRequirements.parse(twoItems("PRICE_ASC"));
        assertThat(model.items()).hasSize(2);
        assertThat(model.isComplete()).isTrue();
        assertThat(model.toMap()).containsKeys("schemaVersion", "items", "compatibilityRules", "ranking");
    }

    @Test
    void draftItemsStayIncomplete() {
        Map<String, Object> draft = Map.of("schemaVersion", 1, "ranking", "PRICE_ASC",
                "items", List.of(Map.of(
                        "requirementId", PHONE,
                        "query", "想买个能拍照的手机",
                        "constraints", List.of(),
                        "preferences", List.of())),
                "compatibilityRules", List.of());
        SelectionRequirements.Model model = SelectionRequirements.parse(draft);
        assertThat(model.isComplete()).isFalse();
        assertThat(model.items().get(0).query()).isEqualTo("想买个能拍照的手机");
    }

    @Test
    void rejectsTooManyItems() {
        List<Map<String, Object>> items = List.of(
                item(PHONE, "smartphone", 1), item(HEADPHONES, "headphones", 1),
                item("33333333-3333-4333-8333-333333333333", "charger", 1),
                item("44444444-4444-4444-8444-444444444444", "charger", 1),
                item("55555555-5555-4555-8555-555555555555", "charger", 1));
        assertThatThrownBy(() -> SelectionRequirements.parse(Map.of("schemaVersion", 1, "items", items,
                "compatibilityRules", List.of(), "ranking", "PRICE_ASC")))
                .isInstanceOf(V2ApiException.class)
                .hasMessageContaining("最多 4 个需求项");
    }

    @Test
    void rejectsDuplicateRequirementId() {
        List<Map<String, Object>> items = List.of(
                item(PHONE, "smartphone", 1), item(PHONE, "headphones", 1));
        assertThatThrownBy(() -> SelectionRequirements.parse(Map.of("schemaVersion", 1, "items", items,
                "compatibilityRules", List.of(), "ranking", "PRICE_ASC")))
                .isInstanceOf(V2ApiException.class)
                .hasMessageContaining("不能重复");
    }

    @Test
    void rejectsUnsupportedOperator() {
        List<Map<String, Object>> items = List.of(Map.of(
                "requirementId", PHONE, "categoryId", 1, "productType", "smartphone", "quantity", 1,
                "constraints", List.of(Map.of("attribute", "wireless", "operator", "contains", "value", true)),
                "preferences", List.of()));
        assertThatThrownBy(() -> SelectionRequirements.parse(Map.of("schemaVersion", 1, "items", items,
                "compatibilityRules", List.of(), "ranking", "PRICE_ASC")))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode())
                        .isEqualTo("UNSUPPORTED_CONSTRAINT"));
    }

    @Test
    void rejectsRuleReferencingMissingItem() {
        assertThatThrownBy(() -> SelectionRequirements.parse(Map.of("schemaVersion", 1,
                "items", List.of(item(PHONE, "smartphone", 1)),
                "compatibilityRules", List.of(Map.of("type", "CHARGING_CONNECTOR_MATCH",
                        "deviceRequirementId", PHONE, "accessoryRequirementId", HEADPHONES)),
                "ranking", "PRICE_ASC")))
                .isInstanceOf(V2ApiException.class)
                .hasMessageContaining("不存在的需求项");
    }

    @Test
    void canonicalHashIgnoresConstraintOrder() {
        Map<String, Object> forward = twoItemsWithConstraints(List.of(
                Map.of("attribute", "brand", "operator", "eq", "value", "Nova"),
                Map.of("attribute", "storage_gb", "operator", "gte", "value", 128)));
        Map<String, Object> reversed = twoItemsWithConstraints(List.of(
                Map.of("attribute", "storage_gb", "operator", "gte", "value", 128),
                Map.of("attribute", "brand", "operator", "eq", "value", "Nova")));
        SelectionRequirements.Model left = SelectionRequirements.parse(forward);
        SelectionRequirements.Model right = SelectionRequirements.parse(reversed);
        BigDecimal budget = new BigDecimal("4000.00");
        assertThat(SelectionRequirements.canonical(left, budget))
                .isEqualTo(SelectionRequirements.canonical(right, budget));
        assertThat(SelectionRequirements.canonical(left, budget)).contains("\"budget\":\"4000.00\"");
    }

    @Test
    void canonicalHashChangesWithBudget() {
        SelectionRequirements.Model model = SelectionRequirements.parse(twoItems("PRICE_ASC"));
        assertThat(SelectionRequirements.canonical(model, new BigDecimal("4000.00")))
                .isNotEqualTo(SelectionRequirements.canonical(model, new BigDecimal("4001.00")));
    }

    private Map<String, Object> twoItems(String ranking) {
        return Map.of("schemaVersion", 1,
                "items", List.of(item(PHONE, "smartphone", 1), item(HEADPHONES, "headphones", 1)),
                "compatibilityRules", List.of(),
                "ranking", ranking);
    }

    private Map<String, Object> twoItemsWithConstraints(List<Map<String, Object>> constraints) {
        return Map.of("schemaVersion", 1, "ranking", "PRICE_ASC", "compatibilityRules", List.of(),
                "items", List.of(Map.of("requirementId", PHONE, "categoryId", 1,
                        "productType", "smartphone", "quantity", 1,
                        "constraints", constraints, "preferences", List.of())));
    }

    private Map<String, Object> item(String requirementId, String productType, int quantity) {
        return Map.of("requirementId", requirementId, "categoryId", 1, "productType", productType,
                "quantity", quantity, "constraints", List.of(), "preferences", List.of());
    }

    @Test
    void requirementIdsAreUnique() {
        SelectionRequirements.Model model = SelectionRequirements.parse(twoItems("PRICE_ASC"));
        assertThat(model.requirementIds()).containsExactlyInAnyOrder(
                UUID.fromString(PHONE), UUID.fromString(HEADPHONES));
    }

    @Test
    void omittedOptionalRulesAndRankingRemainPersistable() {
        var model = SelectionRequirements.parse(Map.of("schemaVersion", 1,
                "items", List.of(item(PHONE, "smartphone", 1))));
        assertThat(model.toMap()).containsEntry("ranking", "PRICE_ASC")
                .containsEntry("compatibilityRules", List.of());
    }

    @Test
    void nullItemsAreInvalidArguments() {
        assertThatThrownBy(() -> SelectionRequirements.parse(Map.of("schemaVersion", 1,
                "items", java.util.Arrays.asList((Object) null))))
                .isInstanceOf(V2ApiException.class);
    }
}
