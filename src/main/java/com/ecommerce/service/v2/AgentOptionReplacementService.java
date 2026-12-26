package com.ecommerce.service.v2;

import com.ecommerce.dto.v2.OptionDtos;
import com.ecommerce.entity.ConfirmationStatus;
import com.ecommerce.entity.ConversationStatus;
import com.ecommerce.entity.OmConversation;
import com.ecommerce.entity.OmOptionGroup;
import com.ecommerce.entity.OmPlanOption;
import com.ecommerce.entity.OmSelectionPlan;
import com.ecommerce.entity.OmSelectionPlanItem;
import com.ecommerce.entity.OmSelectionTask;
import com.ecommerce.entity.OptionGroupStatus;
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
import com.ecommerce.repository.UserRepository;
import com.ecommerce.dto.v2.PlanDtos.ItemRequest;
import lombok.RequiredArgsConstructor;
import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 槽位级换荐（本批只做内部能力，不开放对外接口）。
 *
 * 更新未选中套只推进该槽位的指针、版本与任务版本，不动选择版本和已选套的确认；
 * 更新已选中套成功后清除选择并关闭该套的旧确认，要求重新选择后再准备确认。
 * 整段写入在独立事务中执行，任一步失败整体回滚，原方案、指针、版本与确认保持不变。
 */
@Service
@RequiredArgsConstructor
@Transactional
public class AgentOptionReplacementService {

    static final String OP_REPLACE_OPTION = "REPLACE_OPTION";

    private final UserRepository users;
    private final OmConversationRepository conversations;
    private final OmSelectionTaskRepository tasks;
    private final OmOptionGroupRepository groups;
    private final OptionGroupService optionGroupService;
    private final EntityManager entityManager;
    private final OmPlanOptionRepository options;
    private final OmSelectionPlanRepository plans;
    private final OmSelectionPlanItemRepository planItems;
    private final OmPurchaseConfirmationRepository confirmations;
    private final AgentPlanService planCalculator;
    private final PlatformTransactionManager transactionManager;

    /** 该槽位已发布的最新方案（供第二批对外换荐与并发验证使用）。 */
    public String latestPlanId(String taskId, String optionId) {
        String id = V2Validation.requireUuid(taskId, "taskId");
        OmPlanOption option = options.findByIdAndTaskId(V2Validation.requireUuid(optionId, "optionId"), id)
                .orElseThrow(() -> V2ApiException.notFound("候选方案不存在"));
        return option.getCurrentPlanId();
    }

    /**
     * 独立事务更新一个槽位：调用方若已在事务中，也必须等这里整个提交后才能看到新版。
     */
    public OptionDtos.ReplaceResult replaceInNewTransaction(Long userId, String taskId, String optionId,
                                                            List<ItemRequest> items, Map<String, Object> searchSummary,
                                                            String clientRequestId, String runId, String runOwner) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(Propagation.REQUIRES_NEW.value());
        OptionDtos.ReplaceResult result = template.execute(status -> replace(userId, taskId, optionId, items,
                searchSummary, clientRequestId, runId, runOwner));
        if (result == null) {
            throw V2ApiException.internal("槽位更新结果丢失");
        }
        return result;
    }

    /** 槽位更新主入口：锁顺序 用户 → 会话 → 任务 → 组 → 槽位。 */
    public OptionDtos.ReplaceResult replace(Long userId, String taskId, String optionId,
                                            List<ItemRequest> items, Map<String, Object> searchSummary,
                                            String clientRequestId, String runId, String runOwner) {
        return replace(userId, taskId, optionId, items, searchSummary, clientRequestId, runId, runOwner,
                null, null, null);
    }

    public OptionDtos.ReplaceResult replace(Long userId, String taskId, String optionId,
            List<ItemRequest> items, Map<String,Object> searchSummary, String clientRequestId,
            String runId, String runOwner, Long expectedRequirementsVersion, Long expectedOptionRevision,
            String basePlanId) {
        String id = V2Validation.requireUuid(taskId, "taskId");
        String oid = V2Validation.requireUuid(optionId, "optionId");
        String groupId = options.findGroupId(oid, id).orElseThrow(() -> V2ApiException.notFound("候选方案不存在"));
        requireGroupOwned(userId, groupId, id);
        if (items == null || items.isEmpty()) {
            throw V2ApiException.invalidArgument("items 不能为空");
        }

        V2Users.lockActive(users, userId);
        OmConversation conversation = lockConversation(id, userId);
        if (conversation.getStatus() == ConversationStatus.ARCHIVED) {
            throw V2ApiException.conflict("CONVERSATION_ARCHIVED", "会话已归档，无法继续操作");
        }
        RunLeaseGuard.requireWritable(conversation, runId, runOwner);
        OmSelectionTask task = lockTask(id, userId);
        if (task.getRecommendationMode() != RecommendationMode.MULTI) {
            throw V2ApiException.conflict("TASK_MODE_CONFLICT", "该能力只适用于 MULTI 推荐模式任务");
        }
        if (task.getStatus().isTerminal()) {
            throw V2ApiException.conflict("TASK_CLOSED", "任务已结束，无法继续更新候选");
        }
        OmOptionGroup group = groups.findForUpdate(groupId, id)
                .orElseThrow(() -> V2ApiException.notFound("候选组不存在"));
        if (group.getStatus() != OptionGroupStatus.ACTIVE) {
            throw V2ApiException.conflict("OPTION_GROUP_STALE", "候选组已失效，请更新需求后重新发布");
        }
        if (!java.util.Objects.equals(task.getRequirementsVersion(), group.getRequirementsVersion())) {
            throw V2ApiException.conflict("REQUIREMENTS_VERSION_CONFLICT", "任务需求已更新，请重新发布候选组");
        }
        // 需求以加锁后的任务行为准，等待组锁期间若被改需求会在这里重新发现。
        SelectionRequirements.Model model = SelectionRequirements.parse(task.getRequirements());
        OmPlanOption option = options.findForUpdate(oid, id)
                .orElseThrow(() -> V2ApiException.notFound("候选方案不存在"));
        if (option.getStatus() != PlanOptionStatus.ACTIVE) {
            throw V2ApiException.conflict("OPTION_INVALIDATED", "该套候选已失效，请重新发布候选组");
        }
        if (expectedRequirementsVersion != null) OptionInvariants.requireRequirementsVersion(task, expectedRequirementsVersion);
        if (expectedOptionRevision != null) OptionInvariants.requireOptionRevision(option, expectedOptionRevision);
        if (basePlanId != null && !basePlanId.equals(option.getCurrentPlanId()))
            throw V2ApiException.conflict("OPTION_VERSION_CONFLICT", "基准方案已变化");
        boolean selected = oid.equals(task.getSelectedOptionId());

        AgentPlanService.Calculated calculated = planCalculator.calculate(task, model,
                planCalculator.normalizeItems(items), searchSummary);

        RunLeaseGuard.requireWritable(conversation, runId, runOwner);
        Instant now = V2Validation.now();
        OmSelectionPlan plan = newSelectionPlan(task, calculated, now, oid, option, searchSummary, clientRequestId);
        plans.save(plan);
        savePlanItems(plan.getId(), calculated.items());

        String invalidatedPlanId = option.getCurrentPlanId();
        option.setCurrentPlanId(plan.getId());
        int revision = option.getRevision() + 1;
        option.setRevision(revision);
        option.setCombinationHash(calculated.combinationHash());
        option.setUpdatedAt(now);
        options.save(option);

        if (invalidatedPlanId != null) retirePlan(id, invalidatedPlanId, "SUPERSEDED", now);
        if (selected) {
            // 选中套更新成功即作废本次选择：清指针、关确认、推进选择版本，必须重新选择。
            confirmations.closePendingConfirmationsForOption(id, oid, ConfirmationStatus.INVALIDATED, now);
            task.setSelectedOptionId(null);
            task.setCurrentPlanId(null);
            task.setActiveConfirmationId(null);
            if (task.getStatus() != SelectionTaskStatus.COMPLETED) {
                task.setStatus(SelectionTaskStatus.READY_TO_PLAN);
            }
            task.setSelectionVersion(task.getSelectionVersion() == null ? 1L : task.getSelectionVersion() + 1);
            if (invalidatedPlanId != null) {
                retirePlan(id, invalidatedPlanId, "REPLACED", now);
            }
        }
        // 任务版本只表达“有写入发生”：选中套失效时再推一次选择版本，确认仍按绑定版本判定。
        saveTask(task, now);
        conversation.setUpdatedAt(now);
        return new OptionDtos.ReplaceResult(oid, option.getRevision(), plan.getId(), task.getVersion(),
                task.getSelectionVersion(), selected);
    }

    /** 内部发布指纹固定 36 位，与 V5 的 CHAR(36) 唯一键宽度一致，不含 token、地址或卡片原文。 */
    private void saveTask(OmSelectionTask task, Instant now) {
        task.setVersion(task.getVersion() + 1);
        task.setUpdatedAt(now);
        tasks.save(task);
    }

    static String fingerprint(String prefix, String clientRequestId) {
        String body = clientRequestId == null ? "" : clientRequestId.replaceAll("[^0-9a-zA-Z]", "");
        return (prefix + body + "00000000000000000000000000000000").substring(0, 36);
    }

    private OmSelectionPlan newSelectionPlan(OmSelectionTask task, AgentPlanService.Calculated calculated,
                                             Instant now, String optionId, OmPlanOption option,
                                             Map<String, Object> searchSummary, String clientRequestId) {
        OmSelectionPlan plan = new OmSelectionPlan();
        plan.setId(UUID.randomUUID().toString());
        plan.setTaskId(task.getId());
        // 自增按加锁行原值做条件更新，并发替换不同槽位不会共用同一方案版本号。
        int planVersion = tasks.nextPlanVersion(task.getId());
        plan.setPlanVersion(planVersion);
        plan.setBasedOnTaskVersion(task.getVersion());
        plan.setCreateRequestId(fingerprint("rep", clientRequestId + ":" + optionId));
        plan.setCreateRequestHash(calculated.displayHash());
        plan.setRequirementsHash(task.getRequirementsHash());
        plan.setRequirementsVersion(task.getRequirementsVersion());
        plan.setOptionId(optionId);
        plan.setOptionRevision(option.getRevision() + 1);
        plan.setCombinationHash(calculated.combinationHash());
        plan.setDisplayHash(calculated.displayHash());
        plan.setValidationSnapshot(calculated.validation());
        plan.setRecommendationEvidence(slotEvidence(option));
        plan.setTotalAmount(calculated.total());
        plan.setCreatedAt(now);
        return plan;
    }

    private Map<String, Object> slotEvidence(OmPlanOption option) {
        Map<String, Object> evidence = new java.util.LinkedHashMap<>();
        evidence.put("strategy", option.getStrategy().name());
        evidence.put("source", "OM_OPTION_REPLACEMENT");
        return evidence;
    }

    private void savePlanItems(String planId, List<OmSelectionPlanItem> items) {
        for (OmSelectionPlanItem item : items) {
            item.setPlanId(planId);
        }
        planItems.saveAll(items);
    }

    private void retirePlan(String taskId, String planId, String code, Instant now) {
        plans.findByIdAndTaskId(planId, taskId).ifPresent(previous -> {
            if (previous.getInvalidatedAt() == null) {
                previous.setInvalidatedAt(now);
                previous.setInvalidationCode(code);
            }
        });
    }

    private void requireGroupOwned(Long userId, String groupId, String taskId) {
        groups.findTaskIdForOwnership(groupId, taskId, userId)
                .orElseThrow(() -> V2ApiException.notFound("候选组不存在"));
    }

    private OmConversation lockConversation(String taskId, Long userId) {
        String conversationId = tasks.findConversationId(taskId, userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
        return conversations.findForUpdate(conversationId, userId)
                .orElseThrow(() -> V2ApiException.notFound("会话不存在"));
    }

    /** 加锁后刷新：一级缓存里可能残留本事务早先读到的旧任务快照。 */
    private OmSelectionTask lockTask(String taskId, Long userId) {
        OmSelectionTask task = tasks.findForUpdate(taskId, userId)
                .orElseThrow(() -> V2ApiException.notFound("任务不存在"));
        entityManager.refresh(task);
        return task;
    }
}
