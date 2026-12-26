package com.ecommerce.service.v2;

import com.ecommerce.exception.V2ApiException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 需求模型：结构校验、草稿判定与稳定序列化。
 * 只做与业务无关的结构约束，属性与品类相关校验在 {@link AttributeSchemaSupport} 中完成。
 */
final class SelectionRequirements {

    static final int MAX_ITEMS = 4;
    static final int MAX_RULES = 4;
    static final int MAX_QUERY_LENGTH = 200;
    static final int MAX_QUANTITY = 99;
    private static final Set<String> RANKINGS = Set.of("PRICE_ASC", "BRAND_THEN_PRICE");
    private static final ObjectMapper STRICT = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);

    static {
        STRICT.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
    }

    private SelectionRequirements() {
    }

    record Model(int schemaVersion, List<Item> items, List<Rule> compatibilityRules, String ranking) {

        /** 存储用结构：字段顺序固定，便于人工核对与稳定摘要。 */
        Map<String, Object> toMap() {
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("schemaVersion", schemaVersion);
            List<Map<String, Object>> itemMaps = new ArrayList<>();
            for (Item item : items) {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("requirementId", item.requirementId().toString());
                map.put("categoryId", item.categoryId());
                map.put("productType", item.productType());
                map.put("quantity", item.quantity());
                if (item.query() != null) {
                    map.put("query", item.query());
                }
                map.put("constraints", constraintsToMaps(item.constraints()));
                map.put("preferences", constraintsToMaps(item.preferences()));
                itemMaps.add(map);
            }
            root.put("items", itemMaps);
            List<Map<String, Object>> ruleMaps = new ArrayList<>();
            for (Rule rule : compatibilityRules) {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("type", rule.type());
                map.put("deviceRequirementId", rule.deviceRequirementId().toString());
                map.put("accessoryRequirementId", rule.accessoryRequirementId().toString());
                ruleMaps.add(map);
            }
            root.put("compatibilityRules", ruleMaps);
            root.put("ranking", ranking);
            return root;
        }

        boolean isComplete() {
            return items.stream().allMatch(item -> item.categoryId() != null
                    && item.productType() != null && !item.productType().isBlank()
                    && item.quantity() != null);
        }

        Item item(UUID requirementId) {
            return items.stream()
                    .filter(item -> item.requirementId().equals(requirementId))
                    .findFirst()
                    .orElseThrow(() -> V2ApiException.invalidArgument("方案引用了不存在的需求项"));
        }

        Set<UUID> requirementIds() {
            Set<UUID> ids = new HashSet<>();
            items.forEach(item -> ids.add(item.requirementId()));
            return ids;
        }
    }

    record Item(UUID requirementId, Long categoryId, String productType, Integer quantity, String query,
                List<Constraint> constraints, List<Constraint> preferences) {
    }

    record Constraint(String attribute, String operator, Object value) {
    }

    record Rule(String type, UUID deviceRequirementId, UUID accessoryRequirementId) {
    }

    static Model parse(Object raw) {
        if (raw == null) {
            throw V2ApiException.invalidArgument("requirements 不能为空");
        }
        Model model;
        try {
            model = STRICT.convertValue(raw, Model.class);
        } catch (IllegalArgumentException e) {
            throw V2ApiException.invalidArgument("requirements 结构不正确");
        }
        validate(model);
        return new Model(model.schemaVersion(), model.items(),
                model.compatibilityRules() == null ? List.of() : model.compatibilityRules(),
                model.ranking() == null ? "PRICE_ASC" : model.ranking());
    }

    private static void validate(Model model) {
        if (model.schemaVersion() != 1) {
            throw V2ApiException.invalidArgument("requirements.schemaVersion 只支持 1");
        }
        if (model.items() == null || model.items().isEmpty()) {
            throw V2ApiException.invalidArgument("requirements.items 不能为空");
        }
        if (model.items().size() > MAX_ITEMS) {
            throw V2ApiException.invalidArgument("每任务最多 " + MAX_ITEMS + " 个需求项，请拆分需求");
        }
        Set<UUID> ids = new HashSet<>();
        for (Item item : model.items()) {
            if (item == null) {
                throw V2ApiException.invalidArgument("需求项不能为 NULL");
            }
            if (item.requirementId() == null) {
                throw V2ApiException.invalidArgument("需求项缺少 requirementId");
            }
            if (!ids.add(item.requirementId())) {
                throw V2ApiException.invalidArgument("requirementId 不能重复");
            }
            if (item.query() != null && item.query().length() > MAX_QUERY_LENGTH) {
                throw V2ApiException.invalidArgument("草稿需求描述最多 " + MAX_QUERY_LENGTH + " 个字符");
            }
            if (item.quantity() != null && (item.quantity() < 1 || item.quantity() > MAX_QUANTITY)) {
                throw V2ApiException.invalidArgument("需求数量必须在 1 到 " + MAX_QUANTITY + " 之间");
            }
            if (item.categoryId() != null && item.categoryId() <= 0) {
                throw V2ApiException.invalidArgument("categoryId 必须为正整数");
            }
            validateConstraintsStructure(item.constraints());
            validateConstraintsStructure(item.preferences());
        }
        String ranking = model.ranking() == null ? "PRICE_ASC" : model.ranking();
        if (!RANKINGS.contains(ranking)) {
            throw V2ApiException.invalidArgument("requirements.ranking 只支持 PRICE_ASC 或 BRAND_THEN_PRICE");
        }
        List<Rule> rules = model.compatibilityRules() == null ? List.of() : model.compatibilityRules();
        if (rules.size() > MAX_RULES) {
            throw V2ApiException.invalidArgument("兼容规则最多 " + MAX_RULES + " 条");
        }
        for (Rule rule : rules) {
            if (rule == null) {
                throw V2ApiException.invalidArgument("兼容规则不能为 NULL");
            }
            if (!"CHARGING_CONNECTOR_MATCH".equals(rule.type())) {
                throw V2ApiException.invalidArgument("不支持的兼容规则类型");
            }
            if (rule.deviceRequirementId() == null || rule.accessoryRequirementId() == null
                    || rule.deviceRequirementId().equals(rule.accessoryRequirementId())) {
                throw V2ApiException.invalidArgument("兼容规则必须引用两个不同的需求项");
            }
            if (!ids.contains(rule.deviceRequirementId()) || !ids.contains(rule.accessoryRequirementId())) {
                throw V2ApiException.invalidArgument("兼容规则引用了不存在的需求项");
            }
        }
    }

    private static void validateConstraintsStructure(List<Constraint> constraints) {
        if (constraints == null) {
            return;
        }
        for (Constraint constraint : constraints) {
            if (constraint == null) {
                throw V2ApiException.invalidArgument("约束不能为 NULL");
            }
            if (constraint.attribute() == null || constraint.attribute().isBlank()) {
                throw V2ApiException.invalidArgument("约束缺少 attribute");
            }
            if (constraint.operator() == null
                    || !Set.of("eq", "in", "gte", "lte").contains(constraint.operator())) {
                throw new V2ApiException(400, "UNSUPPORTED_CONSTRAINT", false,
                        "约束操作符只支持 eq、in、gte、lte");
            }
            if (constraint.value() == null) {
                throw V2ApiException.invalidArgument("约束缺少 value");
            }
        }
    }

    /** 规范化后写入或比对：需求项按 requirementId、约束按属性与操作符排序。 */
    static String canonical(Model model, java.math.BigDecimal budget) {
        List<Item> sortedItems = new ArrayList<>(model.items());
        sortedItems.sort((left, right) -> left.requirementId().toString()
                .compareTo(right.requirementId().toString()));
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("budget", SelectionMoney.canonical(budget));
        root.put("schemaVersion", model.schemaVersion());
        List<Object> items = new ArrayList<>();
        for (Item item : sortedItems) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("requirementId", item.requirementId().toString());
            map.put("categoryId", item.categoryId());
            map.put("productType", item.productType());
            map.put("quantity", item.quantity());
            map.put("query", item.query());
            map.put("constraints", canonicalConstraints(item.constraints()));
            map.put("preferences", canonicalConstraints(item.preferences()));
            items.add(map);
        }
        root.put("items", items);
        List<Object> rules = new ArrayList<>();
        List<Rule> sortedRules = new ArrayList<>(
                model.compatibilityRules() == null ? List.of() : model.compatibilityRules());
        sortedRules.sort((left, right) -> canonicalRule(left).compareTo(canonicalRule(right)));
        for (Rule rule : sortedRules) {
            rules.add(Map.of("type", rule.type(),
                    "device", rule.deviceRequirementId().toString(),
                    "accessory", rule.accessoryRequirementId().toString()));
        }
        root.put("compatibilityRules", rules);
        root.put("ranking", model.ranking() == null ? "PRICE_ASC" : model.ranking());
        return SelectionCanonical.toJson(root);
    }

    private static String canonicalRule(Rule rule) {
        return rule.type() + "|" + rule.deviceRequirementId() + "|" + rule.accessoryRequirementId();
    }

    private static List<Object> canonicalConstraints(List<Constraint> constraints) {
        List<Object> result = new ArrayList<>();
        if (constraints == null) {
            return result;
        }
        List<Constraint> sorted = new ArrayList<>(constraints);
        sorted.sort((left, right) -> (left.attribute() + "|" + left.operator())
                .compareTo(right.attribute() + "|" + right.operator()));
        for (Constraint constraint : sorted) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("attribute", constraint.attribute());
            map.put("operator", constraint.operator());
            map.put("value", canonicalValue(constraint.value()));
            result.add(map);
        }
        return result;
    }

    private static Object canonicalValue(Object value) {
        if (value instanceof List<?> list) {
            List<String> texts = new ArrayList<>();
            list.forEach(entry -> texts.add(String.valueOf(entry)));
            texts.sort(String::compareTo);
            return texts;
        }
        if (value instanceof java.math.BigDecimal decimal) {
            return decimal.stripTrailingZeros().toPlainString();
        }
        return value;
    }

    private static List<Map<String, Object>> constraintsToMaps(List<Constraint> constraints) {
        List<Map<String, Object>> result = new ArrayList<>();
        if (constraints == null) {
            return result;
        }
        for (Constraint constraint : constraints) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("attribute", constraint.attribute());
            map.put("operator", constraint.operator());
            map.put("value", constraint.value());
            result.add(map);
        }
        return result;
    }
}
