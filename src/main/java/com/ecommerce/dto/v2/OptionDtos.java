package com.ecommerce.dto.v2;

import com.ecommerce.entity.ConfirmationStatus;
import com.ecommerce.entity.OptionGroupStatus;
import com.ecommerce.entity.OptionStrategy;
import com.ecommerce.entity.PlanOptionStatus;
import com.ecommerce.entity.RecommendationMode;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 多候选契约（camelCase）。请求只接受公开的候选组、槽位与确认字段；
 * 价格、金额、库存、组合摘要与推荐证据全部由服务端从数据库重算。
 */
public final class OptionDtos {

    private OptionDtos() {
    }

    /** 激活 MULTI：只能从 LEGACY 单向升级，重复调用按同模式幂等返回最新视图。 */
    public record ActivateRequest(
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
                    message = "clientRequestId must be a UUID") String clientRequestId,
            @NotNull @Min(0) Long expectedTaskVersion) {
    }

    /** 单槽位发布内容：名称与策略可选，商品与需求分配规则沿用现有方案校验。 */
    public record OptionRequest(
            String displayName,
            OptionStrategy strategy,
            @NotEmpty @Valid List<PlanDtos.ItemRequest> items) {
    }

    /** 初组发布：1—3 套，slot 从 1 连续排列。第一批只允许 BUDGET 证据。 */
    public record GroupCreateRequest(
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F-]{36}$") String clientRequestId,
            @NotNull @Min(1) Long expectedRequirementsVersion,
            @NotEmpty @Size(max = 3) @Valid List<SlotRequest> options) { }

    public record ReleaseFactVersion(@NotNull Long productId, @NotNull @Min(0) Long version) { }
    public record SearchReport(OptionStrategy strategy, Map<String, Integer> returnedPerRequirement,
                               @Min(0) Long evaluatedCombinations, Boolean truncated,
                               @Size(max = 1000) String stopReason) { }
    public record EvidenceContext(String metricRunId,
            @Size(max = 48) @Valid List<ReleaseFactVersion> releaseFactVersions,
            @Valid SearchReport searchReport) { }
    public record SlotRequest(
            @NotNull @Min(1) @Max(3) Integer slot,
            @NotNull OptionStrategy strategy,
            @NotEmpty @Size(max = 48) @Valid List<PlanDtos.ItemRequest> items,
            @Valid EvidenceContext evidenceContext) {
        public Integer slotNo() { return slot; }
        public String displayName() { return null; }
    }

    /** 显式选择某一槽位当前方案；切换选择会关闭旧待确认。 */
    public record SelectRequest(
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
                    message = "clientRequestId must be a UUID") String clientRequestId,
            @NotNull @Min(1) Long expectedRequirementsVersion,
            @NotNull @Min(0) Long expectedSelectionVersion,
            @NotNull @Min(1) Long expectedOptionRevision,
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
                    message = "planId must be a UUID") String planId) {
    }

    /** 共同需求整体替换：成功后旧组与选择失效，需重新发布候选。 */
    public record RequirementsUpdateRequest(
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
                    message = "clientRequestId must be a UUID") String clientRequestId,
            @NotNull @Min(1) Long expectedRequirementsVersion,
            String budget,
            @NotNull Map<String, Object> requirements) {
    }

    /** 选中方案的确认准备：planId 必须等于任务当前选择。 */
    public record SelectedConfirmationRequest(
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
                    message = "clientRequestId must be a UUID") String clientRequestId,
            @NotNull @Min(1) Long expectedRequirementsVersion,
            @NotNull @Min(0) Long expectedSelectionVersion,
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
                    message = "planId must be a UUID") String planId,
            @NotNull @Min(1) Long addressId,
            @NotBlank @Size(max = 32) String paymentMethod,
            @Size(max = 500) String remark) {
    }

    /** 槽位摘要：slot、revision、策略与当前方案，不表示用户已选。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record OptionView(
            String id,
            int slotNo,
            int revision,
            OptionStrategy strategy,
            String displayName,
            String planId,
            int planVersion,
            PlanOptionStatus status,
            String invalidationCode,
            String totalAmount,
            List<PlanDtos.PlanItemView> items,
            Map<String, Object> evidence,
            boolean selected,
            boolean canSelect,
            PlanDtos.PlanView plan,
            Map<String,Object> exclusions,
            boolean exclusionLimitReached) {
        @com.fasterxml.jackson.annotation.JsonProperty("slot") public int slot() { return slotNo; }
        @com.fasterxml.jackson.annotation.JsonProperty("currentPlanId") public String currentPlanId() { return planId; }
        @com.fasterxml.jackson.annotation.JsonProperty("isSelected") public boolean isSelected() { return selected; }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record GroupView(
            String id,
            String taskId,
            long requirementsVersion,
            int optionCount,
            OptionGroupStatus status,
            Instant createdAt,
            List<OptionView> options) {
    }

    /** 用户明确选择的方案；未选中时 options 为空、activeConfirmationId 为空。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record SelectionView(
            String groupId,
            String optionId,
            int optionRevision,
            int slotNo,
            String planId,
            long requirementsVersion,
            long selectionVersion,
            TaskDtos.ConfirmationBrief activeConfirmation) {
    }

    /** 恢复读取：同一只读事务内的一致视图，按 slot 升序。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record OptionsView(
            RecommendationMode mode,
            String taskId,
            String conversationId,
            long taskVersion,
            long requirementsVersion,
            long selectionVersion,
            boolean hasOptions,
            GroupView group,
            SelectionView selection,
            TaskDtos.TaskView task,
            List<Map<String,Object>> capabilities,
            List<String> dataLimitations) {
    }

    public enum ReplacementKind { WHOLE, ITEM }
    public record ReplacementTarget(@NotNull UUID requirementId, @NotNull @Min(1) Long productId) { }
    public record ReplacementRequest(@NotBlank String clientRequestId,
            @NotNull @Min(1) Long expectedRequirementsVersion,
            @NotNull @Min(1) Long expectedOptionRevision, @NotBlank String basePlanId,
            @NotNull ReplacementKind kind, @Valid ReplacementTarget target,
            @NotNull Boolean replaceAllProducts, OptionStrategy strategy,
            @NotEmpty @Size(max=48) @Valid List<PlanDtos.ItemRequest> items,
            @Valid EvidenceContext evidenceContext) { }
    public record ResetExclusionsRequest(@NotBlank String clientRequestId,
            @NotNull @Min(1) Long expectedRequirementsVersion,
            @NotNull @Min(1) Long expectedOptionRevision) { }

    public record OperationResult(String resourceId, long taskVersion, long requirementsVersion,
                                  long selectionVersion, Map<String,Object> references) { }
    public record Operation(String clientRequestId, boolean replayed, OperationResult result) { }
    public record OperationResponse<T>(Operation operation, T state) { }
    public record SelectedState(OptionsView task, ConfirmationDtos.ConfirmationView confirmation) { }

    /** 第一批内部的槽位替换请求：不对外暴露，供服务级事务测试与第二批复用。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ReplaceResult(
            String optionId,
            int revision,
            String planId,
            long taskVersion,
            long selectionVersion,
            boolean selectionCleared) {
    }
}
