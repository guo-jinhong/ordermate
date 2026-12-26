package com.ecommerce.service.v2;
import com.ecommerce.entity.*;
import com.ecommerce.repository.*;
import com.ecommerce.util.V2Hashes;
import com.ecommerce.exception.V2ApiException;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
/** 仅在已锁定任务的事务内维护旧入口的兼容槽位，不改变原方案业务快照。 */
@Service
@RequiredArgsConstructor
public class LegacyOptionBindingService {
    private final OmSelectionPlanRepository plans;
    private final OmOptionGroupRepository groups;
    private final OmPlanOptionRepository options;
    private final OmPurchaseConfirmationRepository confirmations;
    public void bind(OmSelectionTask task, Instant now) {
        if (task.getCurrentPlanId() == null) {
            return;
        }
        OmSelectionPlan plan = plans.findByIdAndTaskId(task.getCurrentPlanId(), task.getId())
                .orElseThrow(() -> V2ApiException.conflict("PLAN_CHANGED", "当前方案已失效，请重新选择"));
        if (task.getSelectedOptionId() != null && task.getOptionGroupId() != null) {
            OmPlanOption existing = options.findForUpdate(task.getSelectedOptionId(), task.getId()).orElseThrow();
            if (!plan.getId().equals(existing.getCurrentPlanId())) {
                existing.setCurrentPlanId(plan.getId());
                existing.setRevision(existing.getRevision() + 1);
                existing.setStatus(PlanOptionStatus.ACTIVE);
                existing.setInvalidationCode(null);
                existing.setInvalidatedAt(null);
                plan.setOptionId(existing.getId());
                plan.setOptionRevision(existing.getRevision());
                plans.save(plan);
            }
            confirmations.bindPendingToOption(task.getId(), plan.getId(), existing.getId(), existing.getRevision());
            return;
        }
        String groupId = UUID.randomUUID().toString();
        String optionId = UUID.randomUUID().toString();

        OmOptionGroup group = new OmOptionGroup();
        group.setId(groupId);
        group.setTaskId(task.getId());
        group.setUserId(task.getUserId());
        group.setRequirementsVersion(task.getRequirementsVersion());
        group.setOptionCount(1);
        group.setGroupHash(V2Hashes.sha256Hex("legacy-compat:" + task.getId() + ":" + plan.getId()));
        group.setClientRequestId(groupId);
        group.setCreateRequestHash(V2Hashes.sha256Hex("legacy-compat-group:" + task.getId()));
        group.setStatus(OptionGroupStatus.ACTIVE);
        group.setCreatedAt(now);
        group.setUpdatedAt(now);
        groups.save(group);

        String combinationHash = plan.getCombinationHash() != null
                ? plan.getCombinationHash() : V2Hashes.sha256Hex("legacy-plan:" + plan.getId());
        OmPlanOption option = new OmPlanOption();
        option.setId(optionId);
        option.setGroupId(groupId);
        option.setTaskId(task.getId());
        option.setSlotNo(1);
        option.setRevision(1);
        option.setStrategy(OptionStrategy.LEGACY);
        option.setCurrentPlanId(plan.getId());
        option.setCombinationHash(combinationHash);
        option.setDisplayName("方案 v" + plan.getPlanVersion());
        boolean valid = plan.getInvalidatedAt() == null;
        option.setStatus(valid ? PlanOptionStatus.ACTIVE : PlanOptionStatus.INVALIDATED);
        option.setInvalidationCode(valid ? null : plan.getInvalidationCode());
        option.setInvalidatedAt(plan.getInvalidatedAt());
        option.setCreatedAt(now);
        option.setUpdatedAt(now);
        options.save(option);

        plan.setOptionId(optionId);
        plan.setOptionRevision(1);
        plans.save(plan);

        task.setOptionGroupId(groupId);
        task.setSelectedOptionId(optionId);
        confirmations.bindPendingToOption(task.getId(), plan.getId(), optionId, 1);
    }


    public void invalidate(OmSelectionTask task, Instant now) {
        if (task.getOptionGroupId() != null) groups.findById(task.getOptionGroupId())
                .ifPresent(g -> OptionInvariants.invalidateGroup(g, "REQUIREMENTS_CHANGED", now));
        task.setOptionGroupId(null);
        task.setSelectedOptionId(null);
    }
}
