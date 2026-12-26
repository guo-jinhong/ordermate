package com.ecommerce.service.v2;

import com.ecommerce.exception.V2ApiException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 分类属性 schema 的解析、校验与硬约束求值。
 * 首版支持 boolean、integer、decimal、enum、bounded_string 五种类型，
 * decimal 只接受十进制字符串，避免字符串与数字、布尔值之间的隐式转换。
 */
final class AttributeSchemaSupport {

    static final int MAX_FIELDS = 32;
    static final String PRODUCT_TYPE = "product_type";
    private static final Pattern NAME = Pattern.compile("^[a-z][a-z0-9_]{0,39}$");
    private static final Set<String> TYPES = Set.of("boolean", "integer", "decimal", "enum", "bounded_string");
    private static final ObjectMapper STRICT = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);

    private AttributeSchemaSupport() {
    }

    record Schema(int schemaVersion, List<String> productTypes, Map<String, Def> attributes) {

        Def def(String attribute) {
            return attributes == null ? null : attributes.get(attribute);
        }
    }

    static List<String> declaredTypes(Schema schema) {
        return schema == null || schema.productTypes() == null ? List.of() : schema.productTypes();
    }

    record Def(String type, String unit, BigDecimal min, BigDecimal max, List<String> values,
               Integer maxLength, Integer maxScale, List<String> productTypes) {

        boolean appliesTo(String productType) {
            return productTypes == null || productTypes.isEmpty() || productTypes.contains(productType);
        }
    }

    static Schema parseStored(Map<String, Object> raw) {
        if (raw == null) {
            return null;
        }
        return parse(raw, false);
    }

    static Schema parseSubmitted(Object raw) {
        if (raw == null) {
            throw V2ApiException.invalidArgument("attributeSchema 不能为空");
        }
        return parse(raw, true);
    }

    private static Schema parse(Object raw, boolean validate) {
        Schema schema;
        try {
            schema = STRICT.convertValue(raw, Schema.class);
        } catch (IllegalArgumentException e) {
            throw V2ApiException.invalidArgument("attributeSchema 结构不正确");
        }
        if (validate) {
            validateSchema(schema);
        }
        return schema;
    }

    static void validateSchema(Schema schema) {
        if (schema.productTypes() == null || schema.productTypes().isEmpty()) {
            throw V2ApiException.invalidArgument("attributeSchema.productTypes 不能为空");
        }
        if (schema.productTypes().size() > 10) {
            throw V2ApiException.invalidArgument("productTypes 最多 10 项");
        }
        Set<String> types = new java.util.HashSet<>();
        for (String productType : schema.productTypes()) {
            if (productType == null || !NAME.matcher(productType).matches()) {
                throw V2ApiException.invalidArgument("productTypes 只允许小写字母、数字和下划线");
            }
            if (!types.add(productType)) {
                throw V2ApiException.invalidArgument("productTypes 不能重复");
            }
        }
        if (schema.attributes() == null || schema.attributes().isEmpty()) {
            throw V2ApiException.invalidArgument("attributeSchema.attributes 不能为空");
        }
        if (schema.attributes().size() > MAX_FIELDS) {
            throw V2ApiException.invalidArgument("属性字段最多 " + MAX_FIELDS + " 个");
        }
        for (Map.Entry<String, Def> entry : schema.attributes().entrySet()) {
            if (!NAME.matcher(entry.getKey()).matches()) {
                throw V2ApiException.invalidArgument("属性名只允许小写字母、数字和下划线: " + entry.getKey());
            }
            validateDef(entry.getKey(), entry.getValue(), types);
        }
        Def productTypeDef = schema.attributes().get(PRODUCT_TYPE);
        if (productTypeDef == null || !"enum".equals(productTypeDef.type())) {
            throw V2ApiException.invalidArgument("attributes 必须包含 enum 类型的 product_type");
        }
        if (productTypeDef.values() == null || !new java.util.HashSet<>(productTypeDef.values()).equals(types)) {
            throw V2ApiException.invalidArgument("product_type 的枚举值必须与 productTypes 一致");
        }
    }

    private static void validateDef(String name, Def def, Set<String> schemaProductTypes) {
        if (def == null || def.type() == null || !TYPES.contains(def.type())) {
            throw V2ApiException.invalidArgument("属性 " + name + " 的类型不受支持");
        }
        if (def.productTypes() != null && !def.productTypes().isEmpty()) {
            if (!schemaProductTypes.containsAll(def.productTypes())) {
                throw V2ApiException.invalidArgument("属性 " + name + " 的适用类型未在 productTypes 中声明");
            }
        }
        if (def.unit() != null && def.unit().length() > 20) {
            throw V2ApiException.invalidArgument("属性 " + name + " 的单位过长");
        }
        switch (def.type()) {
            case "boolean" -> {
                if (def.values() != null || def.min() != null || def.max() != null) {
                    throw V2ApiException.invalidArgument("boolean 属性 " + name + " 不允许范围或枚举");
                }
            }
            case "integer" -> {
                if (def.min() != null && def.min().stripTrailingZeros().scale() > 0) {
                    throw V2ApiException.invalidArgument("integer 属性 " + name + " 的最小值必须为整数");
                }
                if (def.max() != null && def.max().stripTrailingZeros().scale() > 0) {
                    throw V2ApiException.invalidArgument("integer 属性 " + name + " 的最大值必须为整数");
                }
                requireOrderedRange(name, def);
            }
            case "decimal" -> {
                int scale = def.maxScale() == null ? 2 : def.maxScale();
                if (scale < 1 || scale > 6) {
                    throw V2ApiException.invalidArgument("decimal 属性 " + name + " 的 maxScale 必须在 1 到 6 之间");
                }
                requireOrderedRange(name, def);
            }
            case "enum" -> {
                if (def.values() == null || def.values().isEmpty() || def.values().size() > 50) {
                    throw V2ApiException.invalidArgument("enum 属性 " + name + " 必须有 1 到 50 个枚举值");
                }
                if (new java.util.HashSet<>(def.values()).size() != def.values().size()) {
                    throw V2ApiException.invalidArgument("enum 属性 " + name + " 的枚举值不能重复");
                }
                for (String value : def.values()) {
                    if (value == null || value.isBlank() || value.length() > 40) {
                        throw V2ApiException.invalidArgument("enum 属性 " + name + " 的枚举值不合法");
                    }
                }
            }
            case "bounded_string" -> {
                if (def.maxLength() == null || def.maxLength() < 1 || def.maxLength() > 500) {
                    throw V2ApiException.invalidArgument("bounded_string 属性 " + name + " 必须声明 1 到 500 的 maxLength");
                }
            }
            default -> throw V2ApiException.invalidArgument("属性 " + name + " 的类型不受支持");
        }
    }

    private static void requireOrderedRange(String name, Def def) {
        if (def.min() != null && def.max() != null && def.min().compareTo(def.max()) > 0) {
            throw V2ApiException.invalidArgument("属性 " + name + " 的最小值不能大于最大值");
        }
    }

    /** 写入前把 Java 维护的 schemaVersion 一并固化到 JSON。 */
    static Map<String, Object> toStorageMap(Schema schema, int version) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schemaVersion", version);
        root.put("productTypes", schema.productTypes());
        root.put("attributes", schema.attributes());
        return root;
    }

    /** 校验管理员提交的商品属性：product_type 必需，字段与取值必须符合当前 schema。 */
    static void validateProductAttributes(Schema schema, Map<String, Object> attributes) {
        if (schema == null) {
            throw V2ApiException.invalidArgument("该分类尚未定义属性 schema");
        }
        if (attributes == null || attributes.isEmpty()) {
            throw V2ApiException.invalidArgument("attributes 不能为空");
        }
        Object productType = attributes.get(PRODUCT_TYPE);
        if (!(productType instanceof String type) || !declaredTypes(schema).contains(type)) {
            throw V2ApiException.invalidArgument("attributes.product_type 必须是 schema 声明的类型");
        }
        for (Map.Entry<String, Object> entry : attributes.entrySet()) {
            Def def = schema.def(entry.getKey());
            if (def == null) {
                throw new V2ApiException(400, "ATTRIBUTE_UNKNOWN", false,
                        "未定义的属性: " + entry.getKey());
            }
            if (!def.appliesTo(type)) {
                throw new V2ApiException(400, "ATTRIBUTE_UNKNOWN", false,
                        "属性 " + entry.getKey() + " 不适用于 " + type);
            }
            requireValue(def, entry.getKey(), entry.getValue());
        }
    }

    private static void requireValue(Def def, String attribute, Object value) {
        switch (def.type()) {
            case "boolean" -> {
                if (!(value instanceof Boolean)) {
                    throw invalidValue(attribute, "布尔值");
                }
            }
            case "integer" -> {
                if (!(value instanceof Integer || value instanceof Long || value instanceof java.math.BigInteger)) {
                    throw invalidValue(attribute, "整数");
                }
                BigDecimal number = toNumber(value);
                if (!inRange(def, number)) {
                    throw invalidValue(attribute, "schema 允许的整数范围");
                }
                if (number.stripTrailingZeros().scale() > 0) {
                    throw invalidValue(attribute, "整数");
                }
            }
            case "decimal" -> {
                if (!(value instanceof String text)) {
                    throw invalidValue(attribute, "十进制字符串");
                }
                BigDecimal number = parseDecimal(attribute, text);
                int scale = def.maxScale() == null ? 2 : def.maxScale();
                if (number.scale() > scale) {
                    throw invalidValue(attribute, "最多 " + scale + " 位小数");
                }
                if (!inRange(def, number)) {
                    throw invalidValue(attribute, "schema 允许的数值范围");
                }
            }
            case "enum" -> {
                if (!(value instanceof String text) || !def.values().contains(text)) {
                    throw invalidValue(attribute, "schema 声明的枚举值");
                }
            }
            default -> {
                if (!(value instanceof String text) || text.length() > def.maxLength()) {
                    throw invalidValue(attribute, "不超过 " + def.maxLength() + " 字符的字符串");
                }
            }
        }
    }

    private static boolean inRange(Def def, BigDecimal value) {
        return (def.min() == null || value.compareTo(def.min()) >= 0)
                && (def.max() == null || value.compareTo(def.max()) <= 0);
    }

    private static BigDecimal parseDecimal(String attribute, String text) {
        if (!text.matches("^-?\\d{1,8}(\\.\\d{1,6})?$")) {
            throw invalidValue(attribute, "非指数形式的十进制字符串");
        }
        return new BigDecimal(text);
    }

    private static V2ApiException invalidValue(String attribute, String expected) {
        return V2ApiException.invalidArgument("属性 " + attribute + " 的取值不符合 schema，应为" + expected);
    }

    private static BigDecimal toNumber(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof String text) {
            return new BigDecimal(text);
        }
        return BigDecimal.valueOf(((Number) value).longValue());
    }

    /**
     * 校验需求约束能否按当前 schema 执行，并检查品牌偏好是否可执行。
     * 校验在任务创建/改版时进行，方案保存时再次求值。
     */
    static void validateRequirement(SelectionRequirements.Item item, Schema schema) {
        if (item.categoryId() == null || item.productType() == null) {
            return;
        }
        if (schema == null) {
            if (item.constraints() != null && !item.constraints().isEmpty()) {
                throw new V2ApiException(400, "ATTRIBUTE_UNKNOWN", false,
                        "分类尚未定义属性 schema，无法执行硬约束");
            }
            return;
        }
        if (!declaredTypes(schema).contains(item.productType())) {
            throw V2ApiException.invalidArgument("productType 未在分类 schema 中声明: " + item.productType());
        }
        if (item.constraints() != null) {
            for (SelectionRequirements.Constraint constraint : item.constraints()) {
                validateConstraint(item, schema, constraint);
            }
        }
    }

    static void validatePreferences(String ranking, List<SelectionRequirements.Constraint> preferences) {
        if (preferences == null || preferences.isEmpty()) {
            return;
        }
        if (!"BRAND_THEN_PRICE".equals(ranking)) {
            throw new V2ApiException(400, "UNSUPPORTED_CONSTRAINT", false,
                    "仅 BRAND_THEN_PRICE 排序支持 brand 偏好");
        }
        for (SelectionRequirements.Constraint preference : preferences) {
            if (!"brand".equals(preference.attribute()) || !"in".equals(preference.operator())
                    || !(preference.value() instanceof List<?> list)
                    || list.isEmpty() || list.size() > 10
                    || list.stream().anyMatch(value -> !(value instanceof String text)
                    || text.isBlank() || text.length() > 40)) {
                throw new V2ApiException(400, "UNSUPPORTED_CONSTRAINT", false,
                        "品牌偏好只接受 {attribute:brand, operator:in, value:[品牌名]}");
            }
        }
    }

    private static void validateConstraint(SelectionRequirements.Item item, Schema schema,
                                           SelectionRequirements.Constraint constraint) {
        Def def = schema.def(constraint.attribute());
        if (def == null) {
            throw new V2ApiException(400, "ATTRIBUTE_UNKNOWN", false,
                    "未定义的属性: " + constraint.attribute());
        }
        if (!def.appliesTo(item.productType())) {
            throw new V2ApiException(400, "UNSUPPORTED_CONSTRAINT", false,
                    "属性 " + constraint.attribute() + " 不适用于 " + item.productType());
        }
        String operator = constraint.operator();
        Object value = constraint.value();
        switch (def.type()) {
            case "boolean" -> {
                if (!"eq".equals(operator) || !(value instanceof Boolean)) {
                    throw new V2ApiException(400, "UNSUPPORTED_CONSTRAINT", false,
                            "boolean 属性只支持 eq 与布尔值");
                }
            }
            case "enum" -> {
                if (!"eq".equals(operator) && !"in".equals(operator)) {
                    throw new V2ApiException(400, "UNSUPPORTED_CONSTRAINT", false,
                            "枚举与字符串属性只支持 eq、in");
                }
                requireEnumValue(def, constraint.attribute(), value, "in".equals(operator));
            }
            case "bounded_string" -> {
                if (!"eq".equals(operator) && !"in".equals(operator)) {
                    throw new V2ApiException(400, "UNSUPPORTED_CONSTRAINT", false,
                            "枚举与字符串属性只支持 eq、in");
                }
                requireStringValue(def, constraint.attribute(), value, "in".equals(operator));
            }
            case "integer", "decimal" -> {
                if (!Set.of("eq", "in", "gte", "lte").contains(operator)) {
                    throw new V2ApiException(400, "UNSUPPORTED_CONSTRAINT", false,
                            "数值属性只支持 eq、in、gte、lte");
                }
                requireNumberValue(def, constraint.attribute(), value, "in".equals(operator));
            }
            default -> throw V2ApiException.invalidArgument("属性类型不受支持");
        }
    }

    private static void requireEnumValue(Def def, String attribute, Object value, boolean isIn) {
        if (isIn) {
            if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > 50) {
                throw new V2ApiException(400, "UNSUPPORTED_CONSTRAINT", false,
                        "in 需要 1 到 50 个取值");
            }
            for (Object entry : list) {
                if (!(entry instanceof String text) || !def.values().contains(text)) {
                    throw invalidValue(attribute, "schema 声明的枚举值");
                }
            }
            return;
        }
        if (!(value instanceof String text) || !def.values().contains(text)) {
            throw invalidValue(attribute, "schema 声明的枚举值");
        }
    }

    private static void requireStringValue(Def def, String attribute, Object value, boolean isIn) {
        if (isIn) {
            if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > 50) {
                throw new V2ApiException(400, "UNSUPPORTED_CONSTRAINT", false,
                        "in 需要 1 到 50 个取值");
            }
            for (Object entry : list) {
                requireStringValue(def, attribute, entry, false);
            }
            return;
        }
        if (!(value instanceof String text) || text.length() > def.maxLength()) {
            throw invalidValue(attribute, "不超过 " + def.maxLength() + " 字符的字符串");
        }
    }

    private static void requireNumberValue(Def def, String attribute, Object value, boolean isIn) {
        if (isIn) {
            if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > 50) {
                throw new V2ApiException(400, "UNSUPPORTED_CONSTRAINT", false,
                        "in 需要 1 到 50 个取值");
            }
            for (Object entry : list) {
                requireNumberValue(def, attribute, entry, false);
            }
            return;
        }
        requireValue(def, attribute, value);
    }

    /**
     * 求值单条需求项的硬约束。返回已通过的检查项，任一不满足即拒绝。
     */
    static List<Map<String, Object>> evaluateHardConstraints(SelectionRequirements.Item item, Schema schema,
                                                             Map<String, Object> attributes, long productId) {
        List<Map<String, Object>> checks = new ArrayList<>();
        if (item.constraints() == null) {
            return checks;
        }
        Map<String, Object> safe = attributes == null ? Map.of() : attributes;
        for (SelectionRequirements.Constraint constraint : item.constraints()) {
            Def def = schema.def(constraint.attribute());
            if (def == null) {
                throw new V2ApiException(400, "ATTRIBUTE_UNKNOWN", false,
                        "未定义的属性: " + constraint.attribute());
            }
            Object actual = safe.get(constraint.attribute());
            if (actual == null || !matches(def, constraint, actual)) {
                throw new V2ApiException(400, "CONSTRAINT_VIOLATED", false,
                        "商品 " + productId + " 不满足需求 " + item.requirementId()
                                + " 的约束 " + constraint.attribute());
            }
            Map<String, Object> check = new LinkedHashMap<>();
            check.put("requirementId", item.requirementId().toString());
            check.put("attribute", constraint.attribute());
            check.put("operator", constraint.operator());
            check.put("value", constraint.value());
            check.put("productId", productId);
            check.put("passed", true);
            checks.add(check);
        }
        return checks;
    }

    private static boolean matches(Def def, SelectionRequirements.Constraint constraint, Object actual) {
        Object expected = constraint.value();
        String operator = constraint.operator();
        switch (def.type()) {
            case "boolean" -> {
                return "eq".equals(operator) && actual.equals(expected);
            }
            case "enum", "bounded_string" -> {
                if ("eq".equals(operator)) {
                    return actual.equals(expected);
                }
                return expected instanceof List<?> list && list.contains(actual);
            }
            case "integer", "decimal" -> {
                BigDecimal left = toNumber(actual);
                if ("in".equals(operator)) {
                    return expected instanceof List<?> list && list.stream()
                            .anyMatch(entry -> left.compareTo(toNumber(entry)) == 0);
                }
                BigDecimal right = toNumber(expected);
                return switch (operator) {
                    case "eq" -> left.compareTo(right) == 0;
                    case "gte" -> left.compareTo(right) >= 0;
                    case "lte" -> left.compareTo(right) <= 0;
                    default -> false;
                };
            }
            default -> {
                return false;
            }
        }
    }

    /** 首个兼容规则：充电接口匹配，依据 charging_port 与 connector_type。 */
    static Map<String, Object> checkChargingConnector(SelectionRequirements.Item deviceItem,
                                                      Map<String, Object> deviceAttributes,
                                                      SelectionRequirements.Item accessoryItem,
                                                      Map<String, Object> accessoryAttributes) {
        Object port = deviceAttributes == null ? null : deviceAttributes.get("charging_port");
        Object connector = accessoryAttributes == null ? null : accessoryAttributes.get("connector_type");
        boolean passed = port instanceof String portText && connector instanceof String connectorText
                && portText.equals(connectorText);
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("type", "CHARGING_CONNECTOR_MATCH");
        check.put("deviceRequirementId", deviceItem.requirementId().toString());
        check.put("accessoryRequirementId", accessoryItem.requirementId().toString());
        check.put("passed", passed);
        check.put("detail", passed ? port : "charging_port 与 connector_type 不匹配或缺失");
        if (!passed) {
            throw new V2ApiException(400, "CONSTRAINT_VIOLATED", false,
                    "充电器与设备的接口不匹配：" + check.get("detail"));
        }
        return check;
    }
}
