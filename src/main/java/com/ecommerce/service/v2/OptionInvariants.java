package com.ecommerce.service.v2;

import com.ecommerce.entity.OmOptionGroup;
import com.ecommerce.entity.OmPlanOption;
import com.ecommerce.entity.OmSelectionPlan;
import com.ecommerce.entity.OmSelectionTask;
import com.ecommerce.entity.OptionGroupStatus;
import com.ecommerce.entity.PlanOptionStatus;
import com.ecommerce.entity.RecommendationMode;
import com.ecommerce.exception.V2ApiException;

import java.time.Instant;

/**
 * 多候选在图不变式：
 * 任务指针成对非空，选择的槽位改版后旧方案保持不可选择，
 * 组内槽位可以部分失效，但同一需求版本的组只能有一个 ACTIVE。
 */
final class OptionInvariants {

    private OptionInvariants() {
    }

    static boolean isMulti(RecommendationMode mode) {
        return mode == RecommendationMode.MULTI;
    }

    /** LEGACY 任务没有稳定槽位；MULTI 选中槽位后 revision 字段必然存在。 */
    static int legacyBoundRevision(com.ecommerce.entity.OmSelectionTask task) {
        return 1;
    }

    static void requireSelected(OmSelectionTask task) {
        if (task.getCurrentPlanId() == null || task.getSelectedOptionId() == null) {
            throw V2ApiException.conflict("OPTION_NOT_SELECTED", "请先明确选择一套候选方案");
        }
    }

    static void requirePlanSelected(OmSelectionTask task, String planId) {
        requireSelected(task);
        if (!task.getCurrentPlanId().equals(planId)) {
            throw V2ApiException.conflict("PLAN_STALE", "所选方案已变化，请重新读取后再试");
        }
    }

    static void requireNotExpected(OmSelectionTask task, long expectedTaskVersion) {
        if (task.getVersion().longValue() != expectedTaskVersion) {
            throw V2ApiException.conflict("TASK_VERSION_CONFLICT", "任务已被修改，请重新读取后再试");
        }
    }

    /** 同一槽位、同一方案、同一 revision 的重复选择：版本号落后只可能来自其他槽位或并发写，按成功处理。 */
    static void tolerateStaleTaskVersion(OmSelectionTask task, long expected) {
        long actual = task.getVersion();
        if (actual < expected) {
            throw V2ApiException.conflict("TASK_VERSION_CONFLICT", "任务已被修改，请重新读取后再试");
        }
    }

    static void tolerateStaleRevision(OmPlanOption option, long expected) {
        if (option.getRevision() < expected) {
            throw V2ApiException.conflict("OPTION_VERSION_CONFLICT", "候选方案已更新，请重新读取后再试");
        }
    }

    static void requireRequirementsVersion(OmSelectionTask task, long expected) {
        if (task.getRequirementsVersion().longValue() != expected) {
            throw V2ApiException.conflict("REQUIREMENTS_VERSION_CONFLICT", "需求已更新，请重新读取后再试");
        }
    }

    static void requireOptionRevision(OmPlanOption option, long expected) {
        if (option.getRevision() != expected) {
            throw V2ApiException.conflict("OPTION_VERSION_CONFLICT", "候选方案已更新，请重新读取后再试");
        }
    }

    static void requireSelectionVersion(OmSelectionTask task, long expected) {
        if (task.getSelectionVersion().longValue() != expected) {
            throw V2ApiException.conflict("SELECTION_VERSION_CONFLICT", "当前选择已变化，请重新读取后再试");
        }
    }

    /** 选择的槽位必须是自身有效、所属组仍 ACTIVE、当前方案未失效。 */
    static void requireSelectable(OmSelectionTask task, OmOptionGroup group,
                                  OmPlanOption option, OmSelectionPlan plan) {
        if (option.getTaskId() == null || !option.getTaskId().equals(task.getId())) {
            throw V2ApiException.notFound("候选方案不存在");
        }
        if (group == null || group.getStatus() != OptionGroupStatus.ACTIVE
                || group.getRequirementsVersion().longValue() != task.getRequirementsVersion().longValue()
                || !task.getRequirementsHash().equals(plan.getRequirementsHash())) {
            throw V2ApiException.conflict("OPTION_GROUP_STALE", "候选组已失效，请重新发布候选");
        }
        if (option.getStatus() != PlanOptionStatus.ACTIVE) {
            throw V2ApiException.conflict("OPTION_INVALIDATED", "该候选方案已失效，无法选择");
        }
        if (plan == null || plan.getInvalidatedAt() != null || !plan.getId().equals(option.getCurrentPlanId())
                || plan.getOptionRevision() == null) {
            throw V2ApiException.conflict("OPTION_INVALIDATED", "该候选方案已失效，无法选择");
        }
    }

    /** 失效范围只有该槽位当前方案；不动任务指针、选择与其他槽位。 */
    static void invalidateOption(OmPlanOption option, OmSelectionPlan plan, String code, Instant now) {
        option.setStatus(PlanOptionStatus.INVALIDATED);
        option.setInvalidationCode(code);
        option.setInvalidatedAt(now);
        option.setUpdatedAt(now);
        if (plan != null && plan.getInvalidatedAt() == null) {
            plan.setInvalidatedAt(now);
            plan.setInvalidationCode(code);
        }
    }

    static void invalidateGroup(OmOptionGroup group, String code, Instant now) {
        if (group.getStatus() == OptionGroupStatus.INVALIDATED) {
            return;
        }
        group.setStatus(OptionGroupStatus.INVALIDATED);
        group.setInvalidationCode(code);
        group.setInvalidatedAt(now);
        group.setUpdatedAt(now);
    }
}
