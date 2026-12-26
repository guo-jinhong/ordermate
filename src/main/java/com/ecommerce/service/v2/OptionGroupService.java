package com.ecommerce.service.v2;

import com.ecommerce.dto.v2.OptionDtos;
import com.ecommerce.dto.v2.TaskDtos;
import com.ecommerce.dto.v2.PlanDtos;
import com.ecommerce.entity.ConfirmationStatus;
import com.ecommerce.entity.ConversationStatus;
import com.ecommerce.entity.OmConversation;
import com.ecommerce.entity.OmOptionGroup;
import com.ecommerce.entity.OmPlanOption;
import com.ecommerce.entity.OmPurchaseConfirmation;
import com.ecommerce.entity.OmSelectionPlan;
import com.ecommerce.entity.OmSelectionPlanItem;
import com.ecommerce.entity.OmSelectionTask;
import com.ecommerce.entity.Product;
import com.ecommerce.entity.OmTaskMutation;
import com.ecommerce.entity.OptionGroupStatus;
import com.ecommerce.entity.OptionStrategy;
import com.ecommerce.entity.PlanOptionStatus;
import com.ecommerce.entity.RecommendationMode;
import com.ecommerce.entity.SelectionTaskStatus;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.repository.OmConversationRepository;
import com.ecommerce.repository.OmOptionGroupRepository;
import com.ecommerce.repository.OmPlanOptionRepository;
import com.ecommerce.repository.OmPurchaseConfirmationRepository;
import com.ecommerce.repository.OmSelectionPlanItemRepository;
import com.ecommerce.repository.OmSelectionPlanRepository;
import com.ecommerce.repository.OmSelectionTaskRepository;
import com.ecommerce.repository.ProductRepository;
import com.ecommerce.repository.OmTaskMutationRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.util.V2Hashes;
import lombok.RequiredArgsConstructor;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 多候选：激活 MULTI、初组发布、显式选择与共同需求整体替换。
 *
 * 锁顺序统一为用户行 → 会话行 → 任务行 → 组行 → 槽位 UUID 升序 → 确认 UUID 升序 → 地址 → 分类升序 → 商品升序。
 * 所有写入口先加锁再读实体（任务、会话、槽位都用 FOR UPDATE 或投影查询），避免一级缓存返回旧状态。
 * 价格、库存、分配、预算、硬约束与兼容规则全部由 {@link AgentPlanService} 重算，任一套失败整组回滚。
 */
@Service
@RequiredArgsConstructor
@Transactional
public class OptionGroupService {

    static final String OP_ACTIVATE_MULTI = "ACTIVATE_MULTI";
    static final String OP_PUBLISH_GROUPS = "PUBLISH_GROUPS";
    static final String OP_SELECT_OPTION = "SELECT_OPTION";
    static final String OP_UPDATE_REQUIREMENTS = "UPDATE_REQUIREMENTS";
    static final String OP_REPLACE_OPTION = "REPLACE_OPTION";
    static final String OP_PRIMARY_CONFIRMATION = "PRIMARY_CONFIRMATION";
    static final String OP_READ = "READ";

    private static final int MAX_OPTIONS = 3;
    private static final int MAX_DISPLAY_NAME = 80;

    private final UserRepository users;
    private final OmConversationRepository conversations;
    private final OmSelectionTaskRepository tasks;
    private final OmOptionGroupRepository groups;
    private final OmPlanOptionRepository options;
    private final OmSelectionPlanRepository plans;
    private final OmSelectionPlanItemRepository planItems;
    private final OmPurchaseConfirmationRepository confirmations;
    private final OmTaskMutationRepository mutations;
    private final EntityManager entityManager;
    private final AgentPlanService planCalculator;
    private final RecommendationEvidenceService rankingEvidence;
    private final RecommendationSearchService recommendationSearch;
    private final LegacyOptionBindingService legacyBinding;
    private final ProductRepository productRepository;
    private final com.ecommerce.repository.CategoryRepository categoryRepository;

    /** 激活 MULTI：只能 LEGACY → MULTI；GET 与普通读取永不触发升级。 */
    public OptionDtos.OptionsView activate(Long userId, String taskId, OptionDtos.ActivateRequest request,
                                          String runId, String runOwner) {
        String id = V2Validation.requireUuid(taskId, "taskId");
        String requestId = V2Validation.requireUuid(request.clientRequestId(), "clientRequestId");
        String requestHash = SelectionCanonical.multiHash(Map.of(
                "contract", "multi-v1", "taskId", id,
                "operation", OP_ACTIVATE_MULTI,
                "expectedTaskVersion", request.expectedTaskVersion()));

        V2Users.lockActive(users, userId);
        OmConversation conversation = lockConversation(id, userId);
        OmSelectionTask task = lockTask(id, userId);
        OmTaskMutation replay = mutations.findByTaskIdAndClientRequestId(id, requestId)
                .orElse(null);
        if (replay != null) {
            return replayMutation(replay, requestHash, () -> read(userId, id));
        }
        requireNotArchived(conversation);
        RunLeaseGuard.requireWritable(conversation, runId, runOwner);
        if (task.getStatus().isTerminal()) {
            throw V2ApiException.conflict("TASK_CLOSED", "任务已结束，无法切换推荐模式");
        }
        OptionInvariants.requireNotExpected(task, request.expectedTaskVersion());
        if (task.getRecommendationMode() == RecommendationMode.MULTI) {
            recordMutation(task, OP_ACTIVATE_MULTI, requestId, requestHash, null);
            return read(userId, id);
        }
        Instant now = V2Validation.now();
        task.setRecommendationMode(RecommendationMode.MULTI);
        legacyBinding.bind(task, now);
        saveTask(task, now);
        recordMutation(task, OP_ACTIVATE_MULTI, requestId, requestHash, null);
        return read(userId, id);
    }

    /**
     * LEGACY 激活 MULTI：把旧选择转成兼容组与槽位 1。
     * 不重算方案、不改 selectionVersion、不改方案快照；旧有效确认绑到该槽位后可继续批准，
     * 旧失效确认仍按方案/确认自身状态拒绝，不能复活。
     */
    /** 初组发布：同一需求版本只能首发布一次；保存不等于选中，也不创建确认。 */
    public OptionDtos.GroupView publish(Long userId, String taskId, OptionDtos.GroupCreateRequest request,
                                        String runId, String runOwner) {
        String id = V2Validation.requireUuid(taskId, "taskId");
        String requestId = V2Validation.requireUuid(request.clientRequestId(), "clientRequestId");
        if (request.options() == null || request.options().isEmpty()) {
            throw V2ApiException.invalidArgument("options 不能为空");
        }
        if (request.options().size() > MAX_OPTIONS) {
            throw V2ApiException.invalidArgument("候选组最多 " + MAX_OPTIONS + " 套");
        }
        List<SlotInput> slots = normalizeSlots(request.options());

        String requestHash = SelectionCanonical.multiHash(Map.of(
                "contract", "multi-v1", "taskId", id,
                "operation", OP_PUBLISH_GROUPS,
                "requirementsVersion", request.expectedRequirementsVersion() == null
                        ? null : request.expectedRequirementsVersion(),
                "options", canonicalSlots(slots), "evidence", request.options().stream().map(o -> {
                    Map<String,Object> refs = new LinkedHashMap<>(); refs.put("slot",o.slot());
                    if(o.evidenceContext()!=null){refs.put("metricRunId",o.evidenceContext().metricRunId());
                        refs.put("releaseFacts",o.evidenceContext().releaseFactVersions()==null?List.of():o.evidenceContext().releaseFactVersions().stream().sorted(Comparator.comparing(OptionDtos.ReleaseFactVersion::productId)).toList());}
                    return refs; }).sorted(Comparator.comparing(m -> (Integer)m.get("slot"))).toList()));

        V2Users.lockActive(users, userId);
        OmConversation conversation = lockConversation(id, userId);
        OmSelectionTask task = lockTask(id, userId);
        OmTaskMutation replay = mutations.findByTaskIdAndClientRequestId(id, requestId)
                .orElse(null);
        if (replay != null) {
            return replayPublished(replay, requestHash, userId, task);
        }
        requireNotArchived(conversation);
        RunLeaseGuard.requireWritable(conversation, runId, runOwner);
        if (task.getRecommendationMode() != RecommendationMode.MULTI) {
            throw V2ApiException.conflict("TASK_MODE_CONFLICT", "该接口只适用于 MULTI 推荐模式任务");
        }
        if (task.getStatus().isTerminal()) {
            throw V2ApiException.conflict("TASK_CLOSED", "任务已结束，无法发布候选");
        }
        OptionInvariants.requireRequirementsVersion(task, request.expectedRequirementsVersion());
        SelectionRequirements.Model model = SelectionRequirements.parse(task.getRequirements());
        if (task.getStatus() == SelectionTaskStatus.NEEDS_INPUT || !model.isComplete()) {
            throw V2ApiException.conflict("TASK_NEEDS_INPUT", "需求尚未完整，请先补齐品类、类型和数量");
        }
        String existingGroupId = groups.findIdByTaskIdAndRequirementsVersion(id, task.getRequirementsVersion())
                .orElse(null);
        if (existingGroupId != null) {
            throw V2ApiException.conflict("OPTION_GROUP_EXISTS", "该需求版本已有候选组，请修改需求后再发布");
        }
        // 先按请求声明按商品聚合锁顺序加锁，再逐套重算；业务校验抛错时整组从未写入数据库，
        // 调用方不会拿到回滚占位记录（回滚事务仍会被持久化成"任务已更新"）。
        java.util.Set<Long> categoryIds = new java.util.TreeSet<>();
        for (Long productId : declaredProductIds(slots)) {
            categoryIds.add(productRepository.findCategoryIdById(productId)
                    .orElseThrow(() -> V2ApiException.conflict("PLAN_STALE", "商品分类不存在")));
        }
        for (Long categoryId : categoryIds) categoryRepository.findByIdForUpdate(categoryId)
                .orElseThrow(() -> V2ApiException.conflict("PLAN_STALE", "商品分类不存在"));
        for (Long productId : declaredProductIds(slots)) productRepository.findByIdForUpdate(productId)
                .orElseThrow(() -> V2ApiException.conflict("PLAN_STALE", "商品不存在"));
        // 逐套按权威数据重算：任一套失败抛出即整组回滚，不会留下部分槽位。
        List<AgentPlanService.Calculated> calculated = new ArrayList<>();
        for (SlotInput slot : slots) {
            calculated.add(planCalculator.calculate(task, model, slot.items(), null));
        }
        Map<String, Integer> combinationOwners = new LinkedHashMap<>();
        for (int index = 0; index < calculated.size(); index++) {
            Integer owner = combinationOwners.putIfAbsent(calculated.get(index).combinationHash(),
                    slots.get(index).slotNo());
            if (owner != null) {
                throw V2ApiException.conflict("DUPLICATE_COMBINATION",
                        "第 " + slots.get(index).slotNo() + " 套与第 " + owner + " 套是同一组合，请更换商品或数量");
            }
        }
        Set<String> displays = new HashSet<>();
        for (int index = 0; index < calculated.size(); index++) {
            if (!displays.add(calculated.get(index).displayHash())) {
                throw V2ApiException.conflict("DUPLICATE_COMBINATION",
                        "第 " + slots.get(index).slotNo() + " 套与已有候选重复，请更换商品或数量");
            }
        }

        Instant now = V2Validation.now();
        String groupId = UUID.randomUUID().toString();
        OmOptionGroup group = new OmOptionGroup();
        group.setId(groupId);
        group.setTaskId(id);
        group.setUserId(userId);
        group.setRequirementsVersion(task.getRequirementsVersion());
        group.setOptionCount(calculated.size());
        group.setGroupHash(groupHash(calculated, slots));
        group.setClientRequestId(requestId);
        group.setCreateRequestHash(requestHash);
        group.setStatus(OptionGroupStatus.ACTIVE);

        group.setCreatedAt(now);
        group.setUpdatedAt(now);
        groups.save(group);

        for (int index = 0; index < calculated.size(); index++) {
            SlotInput input = slots.get(index);
            AgentPlanService.Calculated result = calculated.get(index);
            OmSelectionPlan plan = newPlan(task, result, now, requestId, input.slotNo());
            OmPlanOption option = new OmPlanOption();
            option.setId(UUID.randomUUID().toString());
            option.setGroupId(groupId);
            option.setTaskId(id);
            option.setSlotNo(input.slotNo());
            option.setRevision(1);
            option.setStrategy(input.strategy());
            option.setDisplayName(input.displayName());
            option.setCombinationHash(result.combinationHash());
            option.setStatus(PlanOptionStatus.ACTIVE);
            option.setCreatedAt(now);
            option.setUpdatedAt(now);
            options.save(option);

            plan.setOptionId(option.getId());
            plan.setOptionRevision(option.getRevision());
            var context = request.options().stream().filter(o -> o.slot() == input.slotNo()).findFirst().orElseThrow().evidenceContext();
            plan.setRecommendationEvidence(rankingEvidence.evidence(input.strategy(), result.items().stream().map(OmSelectionPlanItem::getProductId).toList(), context));
            plans.save(plan);
            savePlanItems(plan.getId(), result.items());
            option.setCurrentPlanId(plan.getId());
            options.save(option);
        }

        RunLeaseGuard.requireWritable(conversation, runId, runOwner);
        task.setOptionGroupId(groupId);
        saveTask(task, now);
        recordMutation(task, OP_PUBLISH_GROUPS, requestId, requestHash, groupId);
        return viewGroup(task, group, true);
    }

    /** 显式选择：重复选择同一方案成功且不打断确认；切换选择关闭旧待确认。 */
    public OptionDtos.OptionsView select(Long userId, String taskId, String optionId,
                                         OptionDtos.SelectRequest request, String runId, String runOwner) {
        String id = V2Validation.requireUuid(taskId, "taskId");
        String oid = V2Validation.requireUuid(optionId, "optionId");
        String requestId = V2Validation.requireUuid(request.clientRequestId(), "clientRequestId");
        String planId = V2Validation.requireUuid(request.planId(), "planId");
        String requestHash = SelectionCanonical.multiHash(Map.of(
                "contract", "multi-v1", "taskId", id,
                "operation", OP_SELECT_OPTION,
                "expectedSelectionVersion", request.expectedSelectionVersion(),
                "optionId", oid,
                "planId", planId,
                "expectedOptionRevision", request.expectedOptionRevision() == null
                        ? null : request.expectedOptionRevision(),
                "expectedRequirementsVersion", request.expectedRequirementsVersion() == null
                        ? null : request.expectedRequirementsVersion()));
        requireOptionOwnership(id, userId, oid);

        V2Users.lockActive(users, userId);
        OmConversation conversation = lockConversation(id, userId);
        OmSelectionTask task = lockTask(id, userId);
        OmTaskMutation replay = mutations.findByTaskIdAndClientRequestId(id, requestId)
                .orElse(null);
        if (replay != null) {
            return replayMutation(replay, requestHash, () -> read(userId, id));
        }
        requireNotArchived(conversation);
        RunLeaseGuard.requireMaybeDirect(conversation, runId, runOwner);
        if (task.getRecommendationMode() != RecommendationMode.MULTI) {
            throw V2ApiException.conflict("TASK_MODE_CONFLICT", "该接口只适用于 MULTI 推荐模式任务");
        }
        if (task.getStatus().isTerminal()) {
            throw V2ApiException.conflict("TASK_CLOSED", "任务已结束，无法选择方案");
        }
        OptionInvariants.requireRequirementsVersion(task, request.expectedRequirementsVersion());
        // 先按 UUID 升序确定组/槽位加锁顺序，锁内读到的权威状态再决定是否容忍旧版本号。
        OmOptionGroup group = lockGroupOfOption(oid, id, userId);
        OmPlanOption option = options.findForUpdate(oid, id)
                .orElseThrow(() -> V2ApiException.notFound("候选方案不存在"));
        OptionInvariants.requireOptionRevision(option, request.expectedOptionRevision());
        OmSelectionPlan plan = plans.findByIdAndTaskId(planId, id)
                .orElseThrow(() -> V2ApiException.notFound("方案不存在"));
        OptionInvariants.requireSelectable(task, group, option, plan);

        Instant now = V2Validation.now();
        boolean sameSelection = option.getId().equals(task.getSelectedOptionId())
                && option.getCurrentPlanId().equals(plan.getId())
                && plan.getOptionRevision() != null;
        OptionInvariants.requireSelectionVersion(task, request.expectedSelectionVersion());
        OptionInvariants.requireRequirementsVersion(task, request.expectedRequirementsVersion());
        if (!sameSelection) {
            closePendingConfirmations(task.getId(), now);
            task.setActiveConfirmationId(null);
        }
        if (!sameSelection) {
            task.setOptionGroupId(group.getId());
            task.setSelectedOptionId(option.getId());
            task.setCurrentPlanId(plan.getId());
            task.setStatus(SelectionTaskStatus.PLAN_READY);
            task.setSelectionVersion(task.getSelectionVersion() + 1);
        }
        if (!sameSelection) {
            saveTask(task, now);
            conversation.setUpdatedAt(now);
        }
        RunLeaseGuard.requireMaybeDirect(conversation, runId, runOwner);
        recordMutation(task, OP_SELECT_OPTION, requestId, requestHash, oid);
        return read(userId, id);
    }

    /** 共同需求整体替换：旧组与选择失效并保留历史，之后必须重新发布候选。 */
    public OptionDtos.OptionsView updateRequirements(Long userId, String taskId,
                                                     OptionDtos.RequirementsUpdateRequest request,
                                                     String runId, String runOwner) {
        String id = V2Validation.requireUuid(taskId, "taskId");
        String requestId = V2Validation.requireUuid(request.clientRequestId(), "clientRequestId");
        PreparedRequirements prepared = prepareRequirements(request.budget(), request.requirements());
        String requestHash = SelectionCanonical.multiHash(Map.of(
                "contract", "multi-v1", "taskId", id,
                "operation", OP_UPDATE_REQUIREMENTS,
                "expectedRequirementsVersion", request.expectedRequirementsVersion(),
                "budget", SelectionMoney.canonical(prepared.budget()),
                "requirements", prepared.model().toMap()));

        V2Users.lockActive(users, userId);
        OmConversation conversation = lockConversation(id, userId);
        OmSelectionTask task = lockTask(id, userId);
        OmTaskMutation replay = mutations
                .findByTaskIdAndClientRequestId(id, requestId).orElse(null);
        if (replay != null) {
            return replayMutation(replay, requestHash, () -> read(userId, id));
        }
        requireNotArchived(conversation);
        RunLeaseGuard.requireWritable(conversation, runId, runOwner);
        if (task.getRecommendationMode() != RecommendationMode.MULTI) {
            throw V2ApiException.conflict("TASK_MODE_CONFLICT", "该接口只适用于 MULTI 推荐模式任务");
        }
        if (task.getStatus().isTerminal()) {
            throw V2ApiException.conflict("TASK_CLOSED", "任务已结束，无法修改需求");
        }
        OptionInvariants.requireRequirementsVersion(task, request.expectedRequirementsVersion());

        Instant now = V2Validation.now();
        for (OmOptionGroup group : groups.findAllByTaskIdAndStatusOrderByCreatedAtAscIdAsc(id,
                OptionGroupStatus.ACTIVE)) {
            OptionInvariants.invalidateGroup(group, "REQUIREMENTS_CHANGED", now);
            for (OmPlanOption option : options.findAllByGroupIdOrderBySlotNoAsc(group.getId())) {
                OmSelectionPlan plan = option.getCurrentPlanId() == null ? null
                        : plans.findByIdAndTaskId(option.getCurrentPlanId(), id).orElse(null);
                OptionInvariants.invalidateOption(option, plan, "REQUIREMENTS_CHANGED", now);
            }
        }
        closePendingConfirmations(id, now);

        task.setBudget(prepared.budget());
        task.setRequirements(prepared.model().toMap());
        task.setRequirementsHash(prepared.requestHash());
        task.setStatus(prepared.status());
        task.setCurrentPlanId(null);
        task.setOptionGroupId(null);
        task.setSelectedOptionId(null);
        task.setActiveConfirmationId(null);
        task.setRequirementsVersion(task.getRequirementsVersion() + 1);
        task.setSelectionVersion(task.getSelectionVersion() + 1);
        saveTask(task, now);
        conversation.setUpdatedAt(now);
        recordMutation(task, OP_UPDATE_REQUIREMENTS, requestId, requestHash, null);
        return read(userId, id);
    }

    /** 恢复读取：同一只读事务内的一致视图，按 slot 升序；token 与地址原文不进入视图。 */
    @Transactional(readOnly = true)
    public OptionDtos.OptionsView read(Long userId, String taskId) {
        String id = V2Validation.requireUuid(taskId, "taskId");
        OmSelectionTask task = tasks.findOwned(id, userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
        OmOptionGroup activeGroup = null;
        for (OmOptionGroup group : groups.findAllByTaskIdAndStatusOrderByCreatedAtAscIdAsc(id,
                OptionGroupStatus.ACTIVE)) {
            activeGroup = group;
        }
        OptionDtos.GroupView groupView = activeGroup == null ? null : viewGroup(task, activeGroup, false);
        OptionDtos.SelectionView selection = null;
        boolean hasOptions = activeGroup != null;
        if (hasOptions) {
            boolean selected = task.getSelectedOptionId() != null && task.getCurrentPlanId() != null;
            if (selected) {
                OmPlanOption option = options.findByIdAndTaskId(task.getSelectedOptionId(), id).orElse(null);
                OmSelectionPlan plan = plans.findByIdAndTaskId(task.getCurrentPlanId(), id).orElse(null);
                if (option != null && plan != null) {
                    selection = new OptionDtos.SelectionView(option.getGroupId(), option.getId(),
                            option.getRevision(), option.getSlotNo(), plan.getId(), task.getRequirementsVersion(),
                            task.getSelectionVersion(), activeConfirmation(task));
                }
            }
            if (groupView == null) {
                selection = null;
            }
        }
        return new OptionDtos.OptionsView(task.getRecommendationMode(), id, task.getConversationId(),
                task.getVersion(), task.getRequirementsVersion(), task.getSelectionVersion(), hasOptions,
                groupView, selection, V2Mapper.toTaskView(task),
                capabilityRows(userId, id),
                List.of("预算为商品合计，不含运费和优惠", "上市资料和演示销量的可用性见 capabilities"));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String,Object>> capabilityRows(Long userId,String taskId){
        return (List<Map<String,Object>>)recommendationSearch.capabilities(userId,taskId).get("strategies");
    }

    /** 组内槽位视图：金额取不可变快照，展示时不重算。 */
    OptionDtos.GroupView viewGroup(OmSelectionTask task, OmOptionGroup group, boolean justPublished) {
        List<OmPlanOption> slots = options.findAllByGroupIdOrderBySlotNoAsc(group.getId());
        List<OptionDtos.OptionView> views = new ArrayList<>();
        for (OmPlanOption option : slots) {
            OmSelectionPlan plan = option.getCurrentPlanId() == null ? null
                    : plans.findByIdAndTaskId(option.getCurrentPlanId(), task.getId()).orElse(null);
            boolean selected = option.getId().equals(task.getSelectedOptionId())
                    && option.getCurrentPlanId() != null
                    && option.getCurrentPlanId().equals(task.getCurrentPlanId());
            List<PlanDtos.PlanItemView> items = plan == null ? List.of()
                    : planItems.findByPlanIdOrderByProductIdAsc(plan.getId()).stream()
                    .map(V2Mapper::toPlanItemView).toList();
            views.add(new OptionDtos.OptionView(option.getId(), option.getSlotNo(), option.getRevision(),
                    option.getStrategy(), option.getDisplayName(), option.getCurrentPlanId(),
                    plan == null ? 0 : plan.getPlanVersion(), option.getStatus(), option.getInvalidationCode(),
                    plan == null ? null : SelectionMoney.text(plan.getTotalAmount()), items,
                    plan == null ? null : plan.getRecommendationEvidence(), selected,
                    !task.getStatus().isTerminal() && group.getStatus() == OptionGroupStatus.ACTIVE
                            && group.getRequirementsVersion().equals(task.getRequirementsVersion())
                            && option.getStatus() == PlanOptionStatus.ACTIVE && plan != null && plan.getInvalidatedAt() == null,
                    plan == null ? null : V2Mapper.toPlanView(plan,
                            planItems.findByPlanIdOrderByProductIdAsc(plan.getId()), task),
                    option.getExclusionState() == null ? Map.of("combinations", List.of(), "items", Map.of()) : option.getExclusionState(),
                    ReplacementPublicationService.limitReached(option.getExclusionState())));
        }
        return new OptionDtos.GroupView(group.getId(), group.getTaskId(), group.getRequirementsVersion(),
                group.getOptionCount(), group.getStatus(), group.getCreatedAt(), views);
    }

    OmOptionGroup requireOwnedGroup(Long userId, String groupId, String taskId) {
        OmOptionGroup group = groups.findByIdAndUserId(groupId, userId)
                .orElseThrow(() -> V2ApiException.notFound("候选组不存在"));
        if (!group.getTaskId().equals(taskId)) {
            throw V2ApiException.notFound("候选组不存在");
        }
        return group;
    }

    /** 槽位归属校验先于任何写入：跨任务或跨账号一律按不存在处理。 */
    void requireOptionOwnership(String taskId, Long userId, String optionId) {
        String owner = options.findTaskId(optionId).orElse(null);
        if (owner != null && !owner.equals(taskId)) {
            throw V2ApiException.notFound("候选方案不存在");
        }
    }

    OmPlanOption lockOptionOwned(Long userId, String taskId, String optionId) {
        String groupId = options.findGroupId(optionId, taskId)
                .orElseThrow(() -> V2ApiException.notFound("候选方案不存在"));
        OmOptionGroup group = requireOwnedGroup(userId, groupId, taskId);
        if (group.getStatus() != OptionGroupStatus.ACTIVE) {
            throw V2ApiException.conflict("OPTION_GROUP_STALE", "候选组已失效，请重新发布候选");
        }
        return options.findForUpdate(optionId, taskId)
                .orElseThrow(() -> V2ApiException.notFound("候选方案不存在"));
    }

    /** 方案版本由数据库原子自增分配，再按加锁后的任务行读取；避免并发槽位共用同一版本号撞上唯一键。 */
    int nextPlanVersion(OmSelectionTask task) {
        // 计数器在数据库里原子推进；实体字段只读，保存任务不会把旧值写回。
        return tasks.nextPlanVersion(task.getId());
    }

    void saveTask(OmSelectionTask task, Instant now) {
        task.setVersion(task.getVersion() + 1);
        task.setUpdatedAt(now);
        tasks.save(task);
    }

    void lockGroupOrder(OmOptionGroup group) {
        groups.findForUpdate(group.getId(), group.getTaskId(), group.getUserId())
                .orElseThrow(() -> V2ApiException.notFound("候选组不存在"));
    }

    void saveOption(OmPlanOption option) {
        options.save(option);
    }

    /** 槽位替换成功后登记 revision 与指针，任务版本由调用方统一递增。 */
    OmSelectionPlan newPlan(OmSelectionTask task, AgentPlanService.Calculated calculated, Instant now,
                            String requestId, int slotNo) {
        OmSelectionPlan plan = new OmSelectionPlan();
        plan.setId(UUID.randomUUID().toString());
        plan.setTaskId(task.getId());
        plan.setPlanVersion(nextPlanVersion(task));
        plan.setRequirementsVersion(task.getRequirementsVersion());
        plan.setBasedOnTaskVersion(task.getVersion());
        plan.setCreateRequestId(AgentOptionReplacementService.fingerprint("pub", requestId + ":" + slotNo));
        plan.setCreateRequestHash(calculated.displayHash());
        plan.setRequirementsHash(task.getRequirementsHash());
        plan.setCombinationHash(calculated.combinationHash());
        plan.setDisplayHash(calculated.displayHash());
        plan.setTotalAmount(calculated.total());
        plan.setValidationSnapshot(calculated.validation());
        plan.setCreatedAt(now);
        return plans.save(plan);
    }

    void savePlanItems(String planId, List<OmSelectionPlanItem> items) {
        for (OmSelectionPlanItem item : items) {
            item.setPlanId(planId);
            planItems.save(item);
        }
    }

    void recordMutation(OmSelectionTask task, String operation, String requestId, String requestHash,
                        String resourceId) {
        OmTaskMutation mutation = mutations
                .findByTaskIdAndOperationAndClientRequestId(task.getId(), operation, requestId)
                .orElseGet(OmTaskMutation::new);
        mutation.setTaskId(task.getId());
        mutation.setOperation(operation);
        mutation.setClientRequestId(requestId);
        mutation.setRequestHash(requestHash);
        mutation.setResourceId(resourceId);
        Map<String,Object> refs = new LinkedHashMap<>();
        refs.put("taskId", task.getId());
        if (task.getOptionGroupId() != null) refs.put("groupId", task.getOptionGroupId());
        if (task.getCurrentPlanId() != null) refs.put("planId", task.getCurrentPlanId());
        if (task.getSelectedOptionId() != null) {
            refs.put("optionId", task.getSelectedOptionId());
            options.findByIdAndTaskId(task.getSelectedOptionId(), task.getId())
                    .ifPresent(o -> refs.put("optionRevision", o.getRevision()));
        }
        if ("SELECTED_CONFIRMATION".equals(operation) && resourceId != null) refs.put("confirmationId", resourceId);
        mutation.setResultRefs(refs);
        mutation.setAppliedTaskVersion(task.getVersion());
        mutation.setAppliedRequirementsVersion(task.getRequirementsVersion());
        mutation.setAppliedSelectionVersion(task.getSelectionVersion());
        mutation.setCreatedAt(V2Validation.now());
        mutations.save(mutation);
    }

    OmConversation lockConversation(String taskId, Long userId) {
        String conversationId = tasks.findConversationId(taskId, userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
        return conversations.findForUpdate(conversationId, userId)
                .orElseThrow(() -> V2ApiException.notFound("会话不存在"));
    }

    /**
     * 任务行锁后必须 refresh：同一事务里此前已载入过该任务实体，一级缓存会返回旧快照，
     * 等待锁期间其他事务推进的 version / selected_option_id / active_confirmation_id 都会被忽略。
     */
    OmSelectionTask lockTask(String taskId, Long userId) {
        OmSelectionTask task = tasks.findForUpdate(taskId, userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
        entityManager.refresh(task);
        return task;
    }

    void requireNotArchived(OmConversation conversation) {
        if (conversation.getStatus() == ConversationStatus.ARCHIVED) {
            throw V2ApiException.conflict("CONVERSATION_ARCHIVED", "会话已归档，无法继续操作");
        }
    }

    private <T> T replayMutation(OmTaskMutation mutation, String requestHash,
                                 java.util.function.Supplier<T> current) {
        if (!mutation.getRequestHash().equals(requestHash)) {
            throw V2ApiException.conflict("REQUEST_ID_CONFLICT", "该请求标识已用于不同内容");
        }
        // 只读重放：返回首次结果的引用与当前最新状态，不重写历史、不刷新时间。
        return current.get();
    }

    private OptionDtos.GroupView replayPublished(OmTaskMutation mutation, String requestHash, Long userId,
                                                 OmSelectionTask task) {
        if (!mutation.getRequestHash().equals(requestHash)) {
            throw V2ApiException.conflict("REQUEST_ID_CONFLICT", "该请求标识已用于不同内容");
        }
        if (mutation.getResourceId() == null) {
            throw V2ApiException.conflict("REQUEST_ID_CONFLICT", "该请求标识已用于不同操作");
        }
        OmOptionGroup group = groups.findByIdAndUserId(mutation.getResourceId(), userId)
                .orElseThrow(() -> V2ApiException.notFound("候选组不存在"));
        return viewGroup(task, group, true);
    }

    private void closePendingConfirmations(String taskId, Instant now) {
        confirmations.closePendingConfirmations(taskId, ConfirmationStatus.INVALIDATED, now);
    }

    private OmOptionGroup lockGroupOfOption(String optionId, String taskId, Long userId) {
        OmOptionGroup group = groups.findByIdAndUserId(
                        options.findGroupId(optionId, taskId)
                                .orElseThrow(() -> V2ApiException.notFound("候选方案不存在")), userId)
                .orElseThrow(() -> V2ApiException.notFound("候选组不存在"));
        if (!group.getTaskId().equals(taskId)) {
            throw V2ApiException.notFound("候选组不存在");
        }
        return groups.findForUpdate(group.getId(), taskId)
                .orElseThrow(() -> V2ApiException.notFound("候选组不存在"));
    }

    private TaskDtos.ConfirmationBrief activeConfirmation(OmSelectionTask task) {
        if (task.getActiveConfirmationId() == null) {
            return null;
        }
        OmPurchaseConfirmation confirmation = confirmations.findById(task.getActiveConfirmationId())
                .orElse(null);
        return confirmation == null ? null : V2Mapper.toConfirmationBrief(confirmation);
    }

    private record PreparedRequirements(SelectionRequirements.Model model, BigDecimal budget, String requestHash,
                                SelectionTaskStatus status) {
    }

    private PreparedRequirements prepareRequirements(String budget, Map<String, Object> requirements) {
        SelectionRequirements.Model model = SelectionRequirements.parse(requirements);
        BigDecimal parsedBudget = SelectionMoney.parseBudget(budget);
        String requestHash = SelectionCanonical.multiHash(SelectionRequirements.canonical(model, parsedBudget));
        SelectionTaskStatus status = model.isComplete() ? SelectionTaskStatus.READY_TO_PLAN
                : SelectionTaskStatus.NEEDS_INPUT;
        return new PreparedRequirements(model, parsedBudget, requestHash, status);
    }

    private List<SlotInput> normalizeSlots(List<OptionDtos.SlotRequest> rawSlots) {
        Set<Integer> slotNos = new HashSet<>();
        List<SlotInput> result = new ArrayList<>();
        for (OptionDtos.SlotRequest slot : rawSlots) {
            if (slot == null || slot.slotNo() == null) {
                throw V2ApiException.invalidArgument("每个候选都要声明 slotNo");
            }
            if (slot.slotNo() < 1) {
                throw V2ApiException.invalidArgument("slotNo 必须从 1 开始");
            }
            if (!slotNos.add(slot.slotNo())) {
                throw V2ApiException.invalidArgument("slotNo 不能重复");
            }
            OptionStrategy strategy = slot.strategy() == null ? OptionStrategy.BUDGET : slot.strategy();
            if (slot.evidenceContext() != null) {
                if (SelectionCanonical.toJson(slot.evidenceContext().searchReport()).getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 8192)
                    throw V2ApiException.invalidArgument("searchReport 超出上限");
                if (strategy == OptionStrategy.BUDGET && (slot.evidenceContext().metricRunId() != null || (slot.evidenceContext().releaseFactVersions() != null
                        && !slot.evidenceContext().releaseFactVersions().isEmpty())))
                    throw V2ApiException.invalidArgument("BUDGET 不接受排名事实引用");
            }
            if (strategy == OptionStrategy.LEGACY) throw V2ApiException.invalidArgument("初组不能声明 LEGACY 策略");
            result.add(new SlotInput(slot.slotNo(), displayName(slot.displayName(), slot.slotNo()), strategy,
                    planCalculator.normalizeItems(slot.items())));
        }
        SlotSequence.requireContinuous(slotNos);
        result.sort(Comparator.comparingInt(SlotInput::slotNo));
        return result;
    }

    /** 第一批只有 BUDGET 证据可用，不能凭字符串冒充新品或热销推荐。 */
    private void requireBudgetEvidence(OptionStrategy strategy) {
        if (strategy != OptionStrategy.BUDGET) {
            throw V2ApiException.conflict("STRATEGY_UNAVAILABLE",
                    "第一批只有 BUDGET 证据可用，" + strategy + " 方向尚未开放");
        }
    }

    private String displayName(String requested, int slotNo) {
        String value = requested == null || requested.isBlank() ? "方案 " + slotNo : requested.trim();
        if (value.length() > MAX_DISPLAY_NAME) {
            throw V2ApiException.invalidArgument("displayName 最多 " + MAX_DISPLAY_NAME + " 个字符");
        }
        return value;
    }

    private Map<String, Object> slotEvidence(OptionStrategy strategy) {
        return Map.of("strategy", strategy.name(), "source", "OM_OPTION_GROUP");
    }

    private String groupHash(List<AgentPlanService.Calculated> calculated, List<SlotInput> slots) {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (int index = 0; index < calculated.size(); index++) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("slotNo", slots.get(index).slotNo());
            entry.put("combinationHash", calculated.get(index).combinationHash());
            entries.add(entry);
        }
        return SelectionCanonical.hash(Map.of("schemaVersion", 1, "slots", entries));
    }

    /** 请求声明涉及的商品 id，按升序去重，用于在计算前统一加锁。 */
    private List<Long> declaredProductIds(List<SlotInput> slots) {
        Set<Long> ids = new java.util.TreeSet<>();
        for (SlotInput slot : slots) {
            for (AgentPlanService.ItemInput item : slot.items()) {
                ids.add(item.productId());
            }
        }
        return new ArrayList<>(ids);
    }

    private List<Object> canonicalSlots(List<SlotInput> slots) {
        List<Object> result = new ArrayList<>();
        for (SlotInput slot : slots) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("slotNo", slot.slotNo());
            entry.put("displayName", slot.displayName());
            entry.put("strategy", slot.strategy().name());
            List<Object> items = new ArrayList<>();
            for (AgentPlanService.ItemInput input : slot.items()) {
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("productId", input.productId());
                line.put("quantity", input.quantity());
                line.put("requirementAllocations", input.allocations());
                items.add(line);
            }
            entry.put("items", items);
            result.add(entry);
        }
        return result;
    }

    /** slot 必须从 1 连续排列。 */
    static final class SlotSequence {
        private SlotSequence() {
        }

        static void requireContinuous(Set<Integer> slotNos) {
            if (slotNos.isEmpty()) {
                throw V2ApiException.invalidArgument("options 不能为空");
            }
            int max = slotNos.stream().mapToInt(Integer::intValue).max().orElse(0);
            for (int expected = 1; expected <= max; expected++) {
                if (!slotNos.contains(expected)) {
                    throw V2ApiException.invalidArgument("slotNo 必须从 1 连续排列");
                }
            }
        }
    }

    record SlotInput(int slotNo, String displayName, OptionStrategy strategy, List<AgentPlanService.ItemInput> items) {
    }

}
