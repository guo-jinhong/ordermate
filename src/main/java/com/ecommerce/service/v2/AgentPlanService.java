package com.ecommerce.service.v2;

import com.ecommerce.dto.v2.PlanDtos;
import com.ecommerce.entity.Category;
import com.ecommerce.entity.ConfirmationStatus;
import com.ecommerce.entity.ConversationStatus;
import com.ecommerce.entity.OmConversation;
import com.ecommerce.entity.OmSelectionPlan;
import com.ecommerce.entity.OmSelectionPlanItem;
import com.ecommerce.entity.OmSelectionTask;
import com.ecommerce.entity.Product;
import com.ecommerce.entity.RecommendationMode;
import com.ecommerce.entity.SelectionTaskStatus;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.repository.CategoryRepository;
import com.ecommerce.repository.OmConversationRepository;
import com.ecommerce.repository.OmPurchaseConfirmationRepository;
import com.ecommerce.repository.OmSelectionPlanItemRepository;
import com.ecommerce.repository.OmSelectionPlanRepository;
import com.ecommerce.repository.OmSelectionTaskRepository;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 方案保存：只接受商品与需求分配，价格、金额、属性、硬约束、兼容规则与预算全部由 Java 从数据库重算。
 * 锁顺序为用户行 → 会话行 → 任务行 → 分类行升序 → 商品行升序。
 */
@Service
@RequiredArgsConstructor
@Transactional
public class AgentPlanService {

    private static final int MAX_PLAN_ITEMS = 48;

    private final UserRepository users;
    private final LegacyOptionBindingService legacyBinding;
    private final OmConversationRepository conversations;
    private final OmSelectionTaskRepository tasks;
    private final OmSelectionPlanRepository plans;
    private final OmSelectionPlanItemRepository planItems;
    private final OmPurchaseConfirmationRepository confirmations;
    private final CategoryRepository categories;
    private final ProductRepository products;

    public PlanDtos.PlanView create(Long userId, String taskId, PlanDtos.CreateRequest request,
                                    String runId, String runOwner) {
        String id = V2Validation.requireUuid(taskId, "taskId");
        String requestId = V2Validation.requireUuid(request.clientRequestId(), "clientRequestId");
        List<ItemInput> inputs = normalizeItems(request.items());
        String requestHash = planRequestHash(request.expectedTaskVersion(), inputs);

        V2Users.lockActive(users, userId);
        String conversationId = tasks.findConversationId(id, userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
        OmConversation conversation = conversations
                .findForUpdate(conversationId, userId)
                .orElseThrow(() -> V2ApiException.notFound("会话不存在"));
        if (conversation.getStatus() == ConversationStatus.ARCHIVED) {
            throw V2ApiException.conflict("CONVERSATION_ARCHIVED", "会话已归档，无法继续操作");
        }
        OmSelectionTask task = tasks.findForUpdate(id, userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));

        OmSelectionPlan existing = plans.findByTaskIdAndCreateRequestId(id, requestId).orElse(null);
        if (existing != null) {
            if (!existing.getCreateRequestHash().equals(requestHash)) {
                throw V2ApiException.conflict("REQUEST_ID_CONFLICT", "该请求标识已用于不同内容");
            }
            return V2Mapper.toPlanView(existing,
                    planItems.findByPlanIdOrderByProductIdAsc(existing.getId()), task);
        }
        // 旧保存入口只保留 LEGACY 单方案语义，MULTI 任务必须走候选组发布。
        if (task.getRecommendationMode() == RecommendationMode.MULTI) {
            throw V2ApiException.conflict("TASK_MODE_CONFLICT", "该接口只适用于 LEGACY 单方案任务");
        }
        RunLeaseGuard.requireWritable(conversation, runId, runOwner);
        if (task.getStatus().isTerminal()) {
            throw V2ApiException.conflict("TASK_CLOSED", "任务已结束，无法继续生成方案");
        }
        if (task.getVersion().longValue() != request.expectedTaskVersion()) {
            throw V2ApiException.conflict("TASK_VERSION_CONFLICT", "任务已被修改，请重新读取后再试");
        }

        SelectionRequirements.Model model = SelectionRequirements.parse(task.getRequirements());
        if (task.getStatus() == SelectionTaskStatus.NEEDS_INPUT || !model.isComplete()) {
            throw V2ApiException.conflict("TASK_NEEDS_INPUT", "需求尚未完整，请先补齐品类、类型和数量");
        }
        requireAllocationsMatch(model, inputs);

        Calculated calculated = calculate(task, model, inputs, request.searchSummary());

        Instant now = V2Validation.now();
        int planVersion = tasks.nextPlanVersion(task.getId());
        OmSelectionPlan plan = new OmSelectionPlan();
        plan.setId(UUID.randomUUID().toString());
        plan.setTaskId(task.getId());
        plan.setPlanVersion(planVersion);
        plan.setBasedOnTaskVersion(request.expectedTaskVersion());
        plan.setCreateRequestId(requestId);
        plan.setCreateRequestHash(requestHash);
        plan.setRequirementsHash(task.getRequirementsHash());
        plan.setRequirementsVersion(task.getRequirementsVersion());
        plan.setTotalAmount(calculated.total());
        plan.setValidationSnapshot(calculated.validation());
        plan.setCreatedAt(now);
        plans.save(plan);

        for (OmSelectionPlanItem item : calculated.items()) {
            item.setPlanId(plan.getId());
            planItems.save(item);
        }

        String previousPlanId = task.getCurrentPlanId();
        confirmations.closePendingConfirmations(task.getId(), ConfirmationStatus.INVALIDATED, now);
        task.setActiveConfirmationId(null);
        task.setCurrentPlanId(plan.getId());
        task.setSelectionVersion(task.getSelectionVersion() + 1);
        legacyBinding.bind(task, now);
        task.setStatus(SelectionTaskStatus.PLAN_READY);
        task.setVersion(task.getVersion() + 1);
        task.setUpdatedAt(now);
        invalidatePlan(previousPlanId, task.getId(), "SUPERSEDED", now);

        return V2Mapper.toPlanView(plan, calculated.items(), task);
    }

    private void invalidatePlan(String planId, String taskId, String code, Instant now) {
        if (planId == null) {
            return;
        }
        OmSelectionPlan previous = plans.findByIdAndTaskId(planId, taskId).orElse(null);
        if (previous != null && previous.getInvalidatedAt() == null) {
            previous.setInvalidatedAt(now);
            previous.setInvalidationCode(code);
        }
    }

    /** 结构校验：商品唯一、分配非空、数量在 1 到 99，商品数有上限。多候选发布复用同一规则。 */
    List<ItemInput> normalizeItems(List<PlanDtos.ItemRequest> items) {
        if (items == null || items.isEmpty()) {
            throw V2ApiException.invalidArgument("items 不能为空");
        }
        if (items.size() > MAX_PLAN_ITEMS) {
            throw V2ApiException.invalidArgument("方案商品数超过上限 " + MAX_PLAN_ITEMS);
        }
        Set<Long> productIds = new HashSet<>();
        List<ItemInput> result = new ArrayList<>();
        for (PlanDtos.ItemRequest item : items) {
            if (item == null || item.productId() == null || item.productId() <= 0) {
                throw V2ApiException.invalidArgument("productId 必须为正整数");
            }
            if (!productIds.add(item.productId())) {
                throw V2ApiException.invalidArgument("同一商品只能出现一次，数量请合并到 requirementAllocations");
            }
            if (item.requirementAllocations() == null || item.requirementAllocations().isEmpty()) {
                throw V2ApiException.invalidArgument("每个商品必须声明需求分配");
            }
            List<Allocation> allocations = new ArrayList<>();
            int quantity = 0;
            for (PlanDtos.AllocationRequest allocation : item.requirementAllocations()) {
                if (allocation == null || allocation.requirementId() == null) {
                    throw V2ApiException.invalidArgument("分配缺少 requirementId");
                }
                if (allocation.quantity() == null || allocation.quantity() < 1
                        || allocation.quantity() > SelectionRequirements.MAX_QUANTITY) {
                    throw V2ApiException.invalidArgument("分配数量必须在 1 到 99 之间");
                }
                allocations.add(new Allocation(allocation.requirementId(), allocation.quantity()));
                quantity += allocation.quantity();
            }
            if (quantity > SelectionRequirements.MAX_QUANTITY) {
                throw V2ApiException.invalidArgument("同一商品聚合数量不能超过 99");
            }
            allocations.sort(Comparator.comparing(allocation -> allocation.requirementId().toString()));
            result.add(new ItemInput(item.productId(), quantity, allocations));
        }
        result.sort(Comparator.comparingLong(ItemInput::productId));
        return result;
    }

    /** 每个需求的数量分配总和必须等于任务需求数量。 */
    void requireAllocationsMatch(SelectionRequirements.Model model, List<ItemInput> inputs) {
        Map<UUID, Integer> totals = new HashMap<>();
        for (ItemInput input : inputs) {
            for (Allocation allocation : input.allocations()) {
                model.item(allocation.requirementId());
                totals.merge(allocation.requirementId(), allocation.quantity(), Integer::sum);
            }
        }
        for (SelectionRequirements.Item item : model.items()) {
            int allocated = totals.getOrDefault(item.requirementId(), 0);
            if (allocated != item.quantity()) {
                throw V2ApiException.invalidArgument("需求 " + item.requirementId()
                        + " 的分配数量与需求数量不一致");
            }
        }
    }

    Calculated calculate(OmSelectionTask task, SelectionRequirements.Model model,
                         List<ItemInput> inputs, Map<String, Object> searchSummary) {
        requireAllocationsMatch(model, inputs);
        Map<Long, Long> productCategories = new HashMap<>();
        for (ItemInput input : inputs) {
            productCategories.put(input.productId(), products.findCategoryIdById(input.productId())
                    .orElseThrow(() -> V2ApiException.conflict("PLAN_STALE", "商品不存在或缺少分类")));
        }
        Map<Long, Category> categoryCache = new HashMap<>();
        for (Long categoryId : productCategories.values().stream().distinct().sorted().toList()) {
            categoryCache.put(categoryId, categories.findByIdForUpdate(categoryId)
                    .orElseThrow(() -> V2ApiException.conflict("PLAN_STALE", "商品分类不存在")));
        }
        Map<String, AttributeSchemaSupport.Schema> schemaCache = new HashMap<>();
        Map<UUID, Map<String, Object>> attributesByRequirement = new HashMap<>();
        Map<UUID, Integer> productCountByRequirement = new HashMap<>();
        List<Map<String, Object>> hardChecks = new ArrayList<>();
        List<OmSelectionPlanItem> items = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;

        for (ItemInput input : inputs) {
            Product product = products.findByIdForUpdate(input.productId())
                    .orElseThrow(() -> V2ApiException.invalidArgument("商品不存在: " + input.productId()));
            if (product.getStatus() == null || product.getStatus() != 1) {
                throw V2ApiException.conflict("PLAN_STALE", "商品已下架: " + product.getName());
            }
            if (product.getCategory() == null) {
                throw V2ApiException.conflict("PLAN_STALE", "商品缺少分类: " + product.getName());
            }
            if (!productCategories.get(input.productId()).equals(product.getCategory().getId())) {
                throw V2ApiException.conflict("PLAN_STALE", "商品分类已变化，请重新读取候选");
            }
            Category category = categoryCache.get(product.getCategory().getId());
            if (category.getStatus() == null || category.getStatus() != 1) {
                throw V2ApiException.conflict("PLAN_STALE", "商品分类已停用: " + category.getName());
            }
            if (product.getStock() == null || product.getStock() < input.quantity()) {
                throw V2ApiException.conflict("STOCK_CHANGED", "商品可用数量不足，请重新生成方案");
            }
            Map<String, Object> attributes = product.getAttributes() == null
                    ? Map.of() : product.getAttributes();
            AttributeSchemaSupport.Schema schema = schemaCache.computeIfAbsent(
                    String.valueOf(category.getId()),
                    key -> AttributeSchemaSupport.parseStored(category.getAttributeSchema()));

            for (Allocation allocation : input.allocations()) {
                SelectionRequirements.Item requirement = model.item(allocation.requirementId());
                AttributeSchemaSupport.validateRequirement(requirement, schema);
                if (!category.getId().equals(requirement.categoryId())) {
                    throw new V2ApiException(400, "CONSTRAINT_VIOLATED", false,
                            "商品 " + product.getId() + " 不属于需求 " + requirement.requirementId() + " 的分类");
                }
                Object productType = attributes.get(AttributeSchemaSupport.PRODUCT_TYPE);
                if (!(productType instanceof String type) || !type.equals(requirement.productType())) {
                    throw new V2ApiException(400, "CONSTRAINT_VIOLATED", false,
                            "商品 " + product.getId() + " 的类型与需求 " + requirement.requirementId() + " 不一致");
                }
                hardChecks.addAll(AttributeSchemaSupport.evaluateHardConstraints(
                        requirement, schema, attributes, product.getId()));
                productCountByRequirement.merge(requirement.requirementId(), 1, Integer::sum);
                attributesByRequirement.putIfAbsent(requirement.requirementId(), attributes);
            }

            BigDecimal line = SelectionMoney.lineAmount(product.getPrice(), input.quantity());
            total = SelectionMoney.requireTotal(total.add(line));

            OmSelectionPlanItem item = new OmSelectionPlanItem();
            item.setProductId(product.getId());
            item.setCategoryId(category.getId());
            item.setProductName(product.getName());
            item.setImageUrl(product.getImageUrl());
            item.setQuantity(input.quantity());
            item.setUnitPrice(product.getPrice().setScale(2, java.math.RoundingMode.UNNECESSARY));
            item.setLineAmount(line);
            item.setAttributesSnapshot(new LinkedHashMap<>(attributes));
            item.setAttributesVersion(product.getAttributesVersion());
            item.setCategorySchemaVersion(category.getAttributeSchemaVersion());
            item.setRequirementAllocations(allocationMaps(input.allocations()));
            items.add(item);
        }

        BigDecimal budget = task.getBudget();
        if (budget == null) {
            throw V2ApiException.conflict("TASK_NEEDS_INPUT", "任务缺少预算");
        }
        if (total.compareTo(budget) > 0) {
            throw new V2ApiException(400, "BUDGET_EXCEEDED", false,
                    "方案合计 " + SelectionMoney.text(total) + " 超过预算 " + SelectionMoney.text(budget));
        }

        List<Map<String, Object>> compatibilityChecks = new ArrayList<>();
        if (model.compatibilityRules() != null) {
            for (SelectionRequirements.Rule rule : model.compatibilityRules()) {
                SelectionRequirements.Item device = model.item(rule.deviceRequirementId());
                SelectionRequirements.Item accessory = model.item(rule.accessoryRequirementId());
                Map<String, Object> deviceAttributes = attributesByRequirement.get(device.requirementId());
                Map<String, Object> accessoryAttributes = attributesByRequirement.get(accessory.requirementId());
                if (deviceAttributes == null || accessoryAttributes == null) {
                    throw new V2ApiException(400, "CONSTRAINT_VIOLATED", false,
                            "兼容规则引用的需求没有分配商品");
                }
                if (productCountByRequirement.getOrDefault(device.requirementId(), 0) > 1
                        || productCountByRequirement.getOrDefault(accessory.requirementId(), 0) > 1) {
                    throw new V2ApiException(400, "CONSTRAINT_VIOLATED", false,
                            "兼容规则要求被引用的需求只对应一个商品");
                }
                compatibilityChecks.add(AttributeSchemaSupport.checkChargingConnector(
                        device, deviceAttributes, accessory, accessoryAttributes));
            }
        }

        Map<String, Object> validation = new LinkedHashMap<>();
        validation.put("schemaVersion", 1);
        validation.put("hardConstraints", hardChecks);
        validation.put("compatibilityChecks", compatibilityChecks);
        validation.put("searchSummary", agentReported(searchSummary));
        return new Calculated(items, total, validation,
                combinationHash(items), displayHash(items));
    }

    /**
     * 组合哈希只取商品与聚合数量，不取需求分配：把数量从 A 挪到 B 的等价替换得到同一哈希，
     * 因此"重排商品或改换等价分配"想绕过去重都会被识别。
     */
    String combinationHash(List<OmSelectionPlanItem> items) {
        List<Map<String, Object>> lines = new ArrayList<>();
        for (OmSelectionPlanItem item : items) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("productId", item.getProductId());
            line.put("quantity", item.getQuantity());
            lines.add(line);
        }
        lines.sort(Comparator.comparing(line -> String.valueOf(line.get("productId"))));
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schemaVersion", "1");
        root.put("lines", lines);
        return SelectionCanonical.hash(root);
    }

    /**
     * 展示哈希：商品、分类、数量、单价与需求分配，用于提示"同一套商品重复发布"。
     * 与组合哈希分开，避免展示名称或描述变化被当成不同方案。
     */
    String displayHash(List<OmSelectionPlanItem> items) {
        List<Map<String, Object>> lines = new ArrayList<>();
        for (OmSelectionPlanItem item : items) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("productId", item.getProductId());
            line.put("categoryId", item.getCategoryId());
            line.put("quantity", item.getQuantity());
            line.put("unitPrice", item.getUnitPrice().toPlainString());
            line.put("requirementAllocations", item.getRequirementAllocations());
            lines.add(line);
        }
        lines.sort(Comparator.comparing(line -> String.valueOf(line.get("productId"))));
        return SelectionCanonical.hash(Map.of("schemaVersion", 1, "lines", lines));
    }


    private List<Map<String, Object>> allocationMaps(List<Allocation> allocations) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Allocation allocation : allocations) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("requirementId", allocation.requirementId().toString());
            map.put("quantity", allocation.quantity());
            result.add(map);
        }
        return result;
    }

    /** 检索范围说明由 Agent 上报，只做结构与边界检查，不作为业务核验结果。 */
    private Map<String, Object> agentReported(Map<String, Object> searchSummary) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", "AGENT_REPORTED");
        if (searchSummary == null) {
            return result;
        }
        for (String key : searchSummary.keySet()) {
            if (!Set.of("searchComplete", "requirements").contains(key)) {
                throw V2ApiException.invalidArgument("searchSummary 含未定义字段: " + key);
            }
        }
        Object complete = searchSummary.get("searchComplete");
        if (complete != null && !(complete instanceof Boolean)) {
            throw V2ApiException.invalidArgument("searchSummary.searchComplete 必须是布尔值");
        }
        result.put("searchComplete", complete);
        Object requirements = searchSummary.get("requirements");
        if (requirements != null) {
            if (!(requirements instanceof List<?> list) || list.size() > SelectionRequirements.MAX_ITEMS) {
                throw V2ApiException.invalidArgument("searchSummary.requirements 结构不正确");
            }
            List<Map<String, Object>> items = new ArrayList<>();
            for (Object entry : list) {
                if (!(entry instanceof Map<?, ?> map)) {
                    throw V2ApiException.invalidArgument("searchSummary.requirements 结构不正确");
                }
                Map<String, Object> item = new LinkedHashMap<>();
                for (Object key : map.keySet()) {
                    if (!Set.of("requirementId", "returnedCount", "retainedCount", "truncated").contains(key)) {
                        throw V2ApiException.invalidArgument("searchSummary.requirements 含未定义字段");
                    }
                }
                Object requirementId = map.get("requirementId");
                if (!(requirementId instanceof String text)) {
                    throw V2ApiException.invalidArgument("searchSummary 缺少 requirementId");
                }
                item.put("requirementId", V2Validation.requireUuid(text, "searchSummary.requirementId"));
                item.put("returnedCount", count(map.get("returnedCount")));
                item.put("retainedCount", count(map.get("retainedCount")));
                Object truncated = map.get("truncated");
                if (truncated != null && !(truncated instanceof Boolean)) {
                    throw V2ApiException.invalidArgument("searchSummary.truncated 必须是布尔值");
                }
                item.put("truncated", truncated);
                items.add(item);
            }
            result.put("requirements", items);
        }
        return result;
    }

    private int count(Object value) {
        if (!(value instanceof Integer number) || number < 0) {
            throw V2ApiException.invalidArgument("searchSummary 计数必须是非负整数");
        }
        return number;
    }

    private String planRequestHash(long expectedTaskVersion, List<ItemInput> inputs) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("expectedTaskVersion", expectedTaskVersion);
        List<Object> items = new ArrayList<>();
        for (ItemInput input : inputs) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("productId", input.productId());
            List<Object> allocations = new ArrayList<>();
            for (Allocation allocation : input.allocations()) {
                allocations.add(Map.of("requirementId", allocation.requirementId().toString(),
                        "quantity", allocation.quantity()));
            }
            item.put("requirementAllocations", allocations);
            items.add(item);
        }
        root.put("items", items);
        return SelectionCanonical.hash(root);
    }

    private record Allocation(UUID requirementId, int quantity) {
    }

    record ItemInput(long productId, int quantity, List<Allocation> allocations) {
    }

    /** 方案计算结果：校验快照、合计、商品行，以及用于组合去重的规范化哈希。 */
    record Calculated(List<OmSelectionPlanItem> items, BigDecimal total,
                      Map<String, Object> validation, String combinationHash, String displayHash) {
    }
}
