package com.ecommerce.service.v2;

import com.ecommerce.dto.v2.PlanDtos;
import com.ecommerce.dto.v2.TaskDtos;
import com.ecommerce.entity.Category;
import com.ecommerce.entity.ConfirmationStatus;
import com.ecommerce.entity.ConversationStatus;
import com.ecommerce.entity.OmConversation;
import com.ecommerce.entity.OmPurchaseConfirmation;
import com.ecommerce.entity.OmSelectionPlan;
import com.ecommerce.entity.OmSelectionTask;
import com.ecommerce.entity.RecommendationMode;
import com.ecommerce.entity.SelectionTaskStatus;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.repository.CategoryRepository;
import com.ecommerce.repository.OmConversationRepository;
import com.ecommerce.repository.OmPurchaseConfirmationRepository;
import com.ecommerce.repository.OmSelectionPlanItemRepository;
import com.ecommerce.repository.OmSelectionPlanRepository;
import com.ecommerce.repository.OmSelectionTaskRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.util.V2Hashes;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 选购任务：需求版本可改，购买意图与创建请求固定，版本 CAS 保护并发。
 * 锁顺序为用户行 → 会话行 → 任务行；Agent 写入口必须校验租期。
 */
@Service
@RequiredArgsConstructor
@Transactional
public class AgentTaskService {

    private final UserRepository users;
    private final LegacyOptionBindingService legacyBinding;
    private final OmConversationRepository conversations;
    private final OmSelectionTaskRepository tasks;
    private final OmSelectionPlanRepository plans;
    private final OmSelectionPlanItemRepository planItems;
    private final OmPurchaseConfirmationRepository confirmations;
    private final CategoryRepository categories;
    private final com.ecommerce.repository.OrderRepository orders;

    /** 创建任务：同一会话只允许一个未终结任务，clientRequestId 幂等。 */
    public TaskDtos.TaskView create(Long userId, String conversationId, TaskDtos.CreateRequest request,
                                    String runId, String runOwner) {
        String cid = V2Validation.requireUuid(conversationId, "conversationId");
        String requestId = V2Validation.requireUuid(request.clientRequestId(), "clientRequestId");
        Prepared prepared = prepare(request.budget(), request.requirements());

        RecommendationMode mode = request.recommendationMode() == null ? RecommendationMode.LEGACY : request.recommendationMode();
        String createHash = mode == RecommendationMode.LEGACY ? prepared.requestHash()
                : SelectionCanonical.multiHash(Map.of("contract", "multi-v1", "mode", mode.name(), "requirementsHash", prepared.requestHash()));
        V2Users.lockActive(users, userId);
        OmConversation conversation = conversations.findForUpdate(cid, userId)
                .orElseThrow(() -> V2ApiException.notFound("会话不存在"));
        requireActive(conversation);
        RunLeaseGuard.requireWritable(conversation, runId, runOwner);

        OmSelectionTask existing = tasks.findByConversationIdAndCreateRequestId(cid, requestId).orElse(null);
        if (existing != null) {
            if (!existing.getCreateRequestHash().equals(createHash)) throw V2ApiException.conflict("REQUEST_ID_CONFLICT", "该请求标识已用于不同内容");
            return V2Mapper.toTaskView(existing);
        }
        requireNoOpenTask(conversation, userId);

        Instant now = V2Validation.now();
        OmSelectionTask task = new OmSelectionTask();
        task.setId(UUID.randomUUID().toString());
        task.setConversationId(cid);
        task.setUserId(userId);
        task.setCreateRequestId(requestId);
        task.setCreateRequestHash(createHash);
        task.setVersion(0L);
        task.setStatus(prepared.status());
        task.setBudget(prepared.budget());
        task.setRequirements(prepared.model().toMap());
        task.setRequirementsHash(prepared.requestHash());
        // 新创建请求缺省仍为 LEGACY 单方案；新客户端必须显式调用激活接口才进入 MULTI。
        task.setRecommendationMode(mode);
        task.setRequirementsVersion(1L);
        task.setSelectionVersion(0L);
        task.setPurchaseIntentKey(V2Hashes.newPurchaseIntentKey());
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        tasks.save(task);

        conversation.setActiveTaskId(task.getId());
        conversation.setUpdatedAt(now);
        return V2Mapper.toTaskView(task);
    }

    @Transactional(readOnly = true)
    public TaskDtos.Detail detail(Long userId, String taskId) {
        OmSelectionTask task = tasks.findByIdAndUserId(V2Validation.requireUuid(taskId, "taskId"), userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
        PlanDtos.PlanView plan = currentPlan(task);
        OmPurchaseConfirmation confirmation = task.getActiveConfirmationId() == null ? null
                : confirmations.findById(task.getActiveConfirmationId()).orElse(null);
        return new TaskDtos.Detail(V2Mapper.toTaskView(task, orderSummary(task)), plan,
                V2Mapper.toConfirmationBrief(confirmation));
    }

    /** 已完成任务读取实时订单状态；订单缺失时保持 null，由确认结果解释。 */
    private TaskDtos.OrderSummary orderSummary(OmSelectionTask task) {
        if (task.getOrderId() == null) {
            return null;
        }
        return orders.findById(task.getOrderId())
                .map(order -> new TaskDtos.OrderSummary(order.getId(), order.getOrderNo(), order.getStatus(),
                        order.getPaymentStatus(), SelectionMoney.text(order.getTotalAmount())))
                .orElse(null);
    }

    /** 改需求：版本 CAS、清空当前方案指针、旧方案标记失效、待确认快照失效。 */
    public TaskDtos.TaskView update(Long userId, String taskId, TaskDtos.UpdateRequest request,
                                    String runId, String runOwner) {
        String id = V2Validation.requireUuid(taskId, "taskId");
        Prepared prepared = prepare(request.budget(), request.requirements());
        V2Users.lockActive(users, userId);
        OmConversation conversation = lockConversationForTask(id, userId);
        if (conversation.getStatus() == ConversationStatus.ARCHIVED) {
            throw V2ApiException.conflict("CONVERSATION_ARCHIVED", "会话已归档，无法继续操作");
        }
        RunLeaseGuard.requireWritable(conversation, runId, runOwner);
        OmSelectionTask task = lockTask(id, userId);
        if (task.getRecommendationMode() == RecommendationMode.MULTI) {
            throw V2ApiException.conflict("TASK_MODE_CONFLICT", "MULTI 任务请使用候选组需求更新接口");
        }
        if (task.getStatus().isTerminal()) {
            throw V2ApiException.conflict("TASK_CLOSED", "任务已结束，无法继续修改");
        }
        if (task.getVersion().longValue() != request.expectedTaskVersion()) {
            throw V2ApiException.conflict("TASK_VERSION_CONFLICT", "任务已被修改，请重新读取后再试");
        }

        Instant now = V2Validation.now();
        invalidateCurrentPlan(task, "REQUIREMENTS_CHANGED", now);
        confirmations.closePendingConfirmations(id, ConfirmationStatus.INVALIDATED, now);

        task.setBudget(prepared.budget());
        task.setRequirements(prepared.model().toMap());
        task.setRequirementsHash(prepared.requestHash());
        task.setStatus(prepared.status());
        legacyBinding.invalidate(task, now);
        task.setCurrentPlanId(null);
        task.setActiveConfirmationId(null);
        // 需求整体变化同时推进需求版本与选择版本，旧确认按绑定版本自然失效。
        task.setRequirementsVersion(task.getRequirementsVersion() == null ? 1L : task.getRequirementsVersion() + 1);
        task.setSelectionVersion(task.getSelectionVersion() == null ? 1L : task.getSelectionVersion() + 1);
        task.setVersion(task.getVersion() + 1);
        task.setUpdatedAt(now);
        return V2Mapper.toTaskView(task);
    }

    /** 取消任务：只取消当次任务与待确认快照，已生成订单不受影响。 */
    public TaskDtos.TaskView cancel(Long userId, String taskId, TaskDtos.CancelRequest request,
                                    String runId, String runOwner) {
        String id = V2Validation.requireUuid(taskId, "taskId");
        V2Users.lockActive(users, userId);
        OmConversation conversation = lockConversationForTask(id, userId);
        if (conversation.getStatus() == ConversationStatus.ARCHIVED) {
            throw V2ApiException.conflict("CONVERSATION_ARCHIVED", "会话已归档，无法继续操作");
        }
        RunLeaseGuard.requireCancellation(conversation, runId, runOwner);
        OmSelectionTask task = lockTask(id, userId);
        if (task.getStatus().isTerminal()) {
            throw V2ApiException.conflict("TASK_CLOSED", "任务已结束，无法取消");
        }
        if (task.getVersion().longValue() != request.expectedTaskVersion()) {
            throw V2ApiException.conflict("TASK_VERSION_CONFLICT", "任务已被修改，请重新读取后再试");
        }
        Instant now = V2Validation.now();
        confirmations.closePendingConfirmations(id, ConfirmationStatus.CANCELLED, now);
        task.setStatus(SelectionTaskStatus.CANCELLED);
        task.setActiveConfirmationId(null);
        task.setSelectionVersion(task.getSelectionVersion() == null ? 1L : task.getSelectionVersion() + 1);
        task.setVersion(task.getVersion() + 1);
        task.setUpdatedAt(now);
        return V2Mapper.toTaskView(task);
    }

    /** 归档时由会话服务调用：取消未完成任务并关闭待确认快照。 */
    public void cancelOpenTasksForArchive(String conversationId, Instant now) {
        List<OmSelectionTask> openTasks = tasks.findOpenTasksForUpdate(conversationId,
                List.of(SelectionTaskStatus.COMPLETED, SelectionTaskStatus.CANCELLED));
        for (OmSelectionTask task : openTasks) {
            confirmations.closePendingConfirmations(task.getId(), ConfirmationStatus.CANCELLED, now);
            task.setStatus(SelectionTaskStatus.CANCELLED);
            task.setActiveConfirmationId(null);
            task.setSelectionVersion(task.getSelectionVersion() == null ? 1L : task.getSelectionVersion() + 1);
            task.setVersion(task.getVersion() + 1);
            task.setUpdatedAt(now);
        }
    }

    private OmConversation lockConversationForTask(String taskId, Long userId) {
        String conversationId = tasks.findConversationId(taskId, userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
        OmConversation conversation = conversations.findForUpdate(conversationId, userId)
                .orElseThrow(() -> V2ApiException.notFound("会话不存在"));
        return conversation;
    }

    private void requireActive(OmConversation conversation) {
        if (conversation.getStatus() == ConversationStatus.ARCHIVED) {
            throw V2ApiException.conflict("CONVERSATION_ARCHIVED", "会话已归档，无法继续操作");
        }
    }

    private TaskDtos.TaskView replayTask(OmSelectionTask existing, Prepared prepared) {
        if (!existing.getCreateRequestHash().equals(prepared.requestHash())) {
            throw V2ApiException.conflict("REQUEST_ID_CONFLICT", "该请求标识已用于不同内容");
        }
        return V2Mapper.toTaskView(existing);
    }

    private void requireNoOpenTask(OmConversation conversation, Long userId) {
        if (conversation.getActiveTaskId() == null) {
            return;
        }
        OmSelectionTask active = tasks.findByIdAndUserId(conversation.getActiveTaskId(), userId).orElse(null);
        if (active != null && !active.getStatus().isTerminal()) {
            throw V2ApiException.conflict("ACTIVE_TASK_EXISTS", "当前会话已有进行中的选购任务，请先修改或取消");
        }
    }

    private Prepared prepare(String budgetText, Map<String, Object> rawRequirements) {
        BigDecimal budget = SelectionMoney.parseBudget(budgetText);
        SelectionRequirements.Model model = SelectionRequirements.parse(rawRequirements);
        for (SelectionRequirements.Item item : model.items()) {
            AttributeSchemaSupport.validatePreferences(model.ranking(), item.preferences());
            if (item.categoryId() == null || item.productType() == null || item.productType().isBlank()) {
                continue;
            }
            Category category = categories.findById(item.categoryId())
                    .orElseThrow(() -> V2ApiException.invalidArgument(
                            "categoryId 不存在: " + item.categoryId()));
            if (category.getStatus() == null || category.getStatus() != 1) {
                throw V2ApiException.invalidArgument("分类不可用: " + category.getName());
            }
            AttributeSchemaSupport.validateRequirement(item, AttributeSchemaSupport
                    .parseStored(category.getAttributeSchema()));
        }
        String requestHash = SelectionCanonical.hash(SelectionRequirements.canonical(model, budget));
        SelectionTaskStatus status = model.isComplete() && budget != null
                ? SelectionTaskStatus.READY_TO_PLAN
                : SelectionTaskStatus.NEEDS_INPUT;
        return new Prepared(model, budget, requestHash, status);
    }

    private void invalidateCurrentPlan(OmSelectionTask task, String code, Instant now) {
        if (task.getCurrentPlanId() == null) {
            return;
        }
        OmSelectionPlan plan = plans.findByIdAndTaskId(task.getCurrentPlanId(), task.getId()).orElse(null);
        if (plan != null && plan.getInvalidatedAt() == null) {
            plan.setInvalidatedAt(now);
            plan.setInvalidationCode(code);
        }
    }

    private PlanDtos.PlanView currentPlan(OmSelectionTask task) {
        if (task.getCurrentPlanId() == null) {
            return null;
        }
        OmSelectionPlan plan = plans.findByIdAndTaskId(task.getCurrentPlanId(), task.getId()).orElse(null);
        if (plan == null) {
            return null;
        }
        return V2Mapper.toPlanView(plan, planItems.findByPlanIdOrderByProductIdAsc(plan.getId()), task);
    }

    private OmSelectionTask lockTask(String taskId, Long userId) {
        return tasks.findForUpdate(taskId, userId).orElseThrow(() -> V2ApiException.notFound("任务不存在"));
    }

    private record Prepared(SelectionRequirements.Model model, BigDecimal budget,
                            String requestHash, SelectionTaskStatus status) {
    }
}
