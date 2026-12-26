package com.ecommerce.service.v2;

import com.ecommerce.exception.V2ApiException;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AttributeSchemaSupportTest {

    private static final Map<String, Object> VALID_SCHEMA = Map.of(
            "productTypes", List.of("smartphone", "headphones", "charger"),
            "attributes", Map.of(
                    "product_type", Map.of("type", "enum",
                            "values", List.of("smartphone", "headphones", "charger")),
                    "brand", Map.of("type", "bounded_string", "maxLength", 40),
                    "wireless", Map.of("type", "boolean"),
                    "storage_gb", Map.of("type", "integer", "min", 32, "max", 4096),
                    "weight_kg", Map.of("type", "decimal", "maxScale", 1, "min", 0.5, "max", 50),
                    "charging_port", Map.of("type", "enum", "values", List.of("usb_c", "lightning")),
                    "connector_type", Map.of("type", "enum", "values", List.of("usb_c", "lightning"),
                            "productTypes", List.of("charger"))));

    @Test
    void acceptsValidSchema() {
        AttributeSchemaSupport.Schema schema = AttributeSchemaSupport.parseSubmitted(VALID_SCHEMA);
        AttributeSchemaSupport.validateSchema(schema);
        assertThat(AttributeSchemaSupport.declaredTypes(schema))
                .containsExactly("smartphone", "headphones", "charger");
        Map<String, Object> stored = AttributeSchemaSupport.toStorageMap(schema, 3);
        assertThat(stored).containsEntry("schemaVersion", 3);
    }

    @Test
    void rejectsSchemaWithoutProductType() {
        Map<String, Object> broken = Map.of("productTypes", List.of("phone"),
                "attributes", Map.of("brand", Map.of("type", "bounded_string", "maxLength", 40)));
        assertThatThrownBy(() -> AttributeSchemaSupport.validateSchema(
                AttributeSchemaSupport.parseSubmitted(broken)))
                .isInstanceOf(V2ApiException.class)
                .hasMessageContaining("product_type");
    }

    @Test
    void rejectsSchemaWhoseProductTypeValuesDisagree() {
        Map<String, Object> broken = Map.of("productTypes", List.of("phone", "tablet"),
                "attributes", Map.of("product_type", Map.of("type", "enum", "values", List.of("phone"))));
        assertThatThrownBy(() -> AttributeSchemaSupport.validateSchema(
                AttributeSchemaSupport.parseSubmitted(broken)))
                .isInstanceOf(V2ApiException.class)
                .hasMessageContaining("必须与 productTypes 一致");
    }

    @Test
    void rejectsTooManyFields() {
        Map<String, Object> attributes = new HashMap<>();
        attributes.put("product_type", Map.of("type", "enum", "values", List.of("phone")));
        for (int i = 0; i < 32; i++) {
            attributes.put("field_" + i, Map.of("type", "boolean"));
        }
        Map<String, Object> broken = Map.of("productTypes", List.of("phone"), "attributes", attributes);
        assertThatThrownBy(() -> AttributeSchemaSupport.validateSchema(
                AttributeSchemaSupport.parseSubmitted(broken)))
                .isInstanceOf(V2ApiException.class)
                .hasMessageContaining("最多 32 个");
    }

    @Test
    void rejectsUnknownAttributeInProduct() {
        AttributeSchemaSupport.Schema schema = AttributeSchemaSupport.parseSubmitted(VALID_SCHEMA);
        assertThatThrownBy(() -> AttributeSchemaSupport.validateProductAttributes(schema,
                Map.of("product_type", "smartphone", "unknown_attr", true)))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("ATTRIBUTE_UNKNOWN"));
    }

    @Test
    void rejectsTypeCoercionForDecimalAndBoolean() {
        AttributeSchemaSupport.Schema schema = AttributeSchemaSupport.parseSubmitted(VALID_SCHEMA);
        // decimal 只接受十进制字符串
        assertThatThrownBy(() -> AttributeSchemaSupport.validateProductAttributes(schema,
                Map.of("product_type", "smartphone", "weight_kg", 1.5)))
                .isInstanceOf(V2ApiException.class);
        // boolean 不接受字符串
        assertThatThrownBy(() -> AttributeSchemaSupport.validateProductAttributes(schema,
                Map.of("product_type", "headphones", "wireless", "true")))
                .isInstanceOf(V2ApiException.class);
        AttributeSchemaSupport.validateProductAttributes(schema,
                Map.of("product_type", "headphones", "wireless", true));
    }

    @Test
    void rejectsOutOfRangeNumbers() {
        AttributeSchemaSupport.Schema schema = AttributeSchemaSupport.parseSubmitted(VALID_SCHEMA);
        assertThatThrownBy(() -> AttributeSchemaSupport.validateProductAttributes(schema,
                Map.of("product_type", "smartphone", "storage_gb", 8192)))
                .isInstanceOf(V2ApiException.class);
        assertThatThrownBy(() -> AttributeSchemaSupport.validateProductAttributes(schema,
                Map.of("product_type", "smartphone", "weight_kg", "60.0")))
                .isInstanceOf(V2ApiException.class);
    }

    @Test
    void constraintValidationFollowsAttributeType() {
        AttributeSchemaSupport.Schema schema = AttributeSchemaSupport.parseSubmitted(VALID_SCHEMA);
        SelectionRequirements.Item booleanItem = item("wireless", "gte", true);
        assertThatThrownBy(() -> AttributeSchemaSupport.validateRequirement(booleanItem, schema))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode())
                        .isEqualTo("UNSUPPORTED_CONSTRAINT"));

        SelectionRequirements.Item unknown = item("not_exists", "eq", "x");
        assertThatThrownBy(() -> AttributeSchemaSupport.validateRequirement(unknown, schema))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("ATTRIBUTE_UNKNOWN"));

        SelectionRequirements.Item numeric = item("storage_gb", "gte", 128);
        AttributeSchemaSupport.validateRequirement(numeric, schema);
    }

    @Test
    void hardConstraintEvaluationChecksActualAttributes() {
        AttributeSchemaSupport.Schema schema = AttributeSchemaSupport.parseSubmitted(VALID_SCHEMA);
        SelectionRequirements.Item item = item("brand", "in", List.of("Nova", "Other"));
        List<Map<String, Object>> checks = AttributeSchemaSupport.evaluateHardConstraints(
                item, schema, Map.of("product_type", "smartphone", "brand", "Nova"), 2L);
        assertThat(checks).hasSize(1);
        assertThat(checks.get(0)).containsEntry("passed", true).containsEntry("productId", 2L);

        assertThatThrownBy(() -> AttributeSchemaSupport.evaluateHardConstraints(
                item, schema, Map.of("product_type", "smartphone", "brand", "Other2"), 2L))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode())
                        .isEqualTo("CONSTRAINT_VIOLATED"));
    }

    @Test
    void chargingConnectorRuleComparesPorts() {
        SelectionRequirements.Item device = item("charging_port", "eq", "usb_c");
        SelectionRequirements.Item accessory = item("connector_type", "eq", "usb_c");
        Map<String, Object> check = AttributeSchemaSupport.checkChargingConnector(
                device, Map.of("charging_port", "usb_c"),
                accessory, Map.of("connector_type", "usb_c"));
        assertThat(check).containsEntry("passed", true);

        assertThatThrownBy(() -> AttributeSchemaSupport.checkChargingConnector(
                device, Map.of("charging_port", "usb_c"),
                accessory, Map.of("connector_type", "lightning")))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode())
                        .isEqualTo("CONSTRAINT_VIOLATED"));
    }

    @Test
    void brandPreferenceOnlyForBrandRanking() {
        SelectionRequirements.Constraint brand = new SelectionRequirements.Constraint(
                "brand", "in", List.of("Nova"));
        AttributeSchemaSupport.validatePreferences("BRAND_THEN_PRICE", List.of(brand));
        assertThatThrownBy(() -> AttributeSchemaSupport.validatePreferences("PRICE_ASC", List.of(brand)))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode())
                        .isEqualTo("UNSUPPORTED_CONSTRAINT"));
    }

    private SelectionRequirements.Item item(String attribute, String operator, Object value) {
        return new SelectionRequirements.Item(java.util.UUID.randomUUID(), 1L, "smartphone", 1, null,
                List.of(new SelectionRequirements.Constraint(attribute, operator, value)), List.of());
    }
}
