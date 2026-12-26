package com.ecommerce.dto.v2;

import com.ecommerce.entity.ConfirmationStatus;
import com.ecommerce.entity.SelectionTaskStatus;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;
import java.util.Map;

/** 选购任务契约。金额为十进制字符串，需求结构由服务层严格校验。 */
public final class TaskDtos {

    private TaskDtos() {
    }

    public record CreateRequest(
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
                    message = "clientRequestId must be a UUID") String clientRequestId,
            String budget,
            @NotNull Map<String, Object> requirements,
            com.ecommerce.entity.RecommendationMode recommendationMode) {
        public CreateRequest(String clientRequestId, String budget, Map<String,Object> requirements) {
            this(clientRequestId, budget, requirements, null);
        }
    }

    public record UpdateRequest(
            @NotNull @Min(0) Long expectedTaskVersion,
            String budget,
            @NotNull Map<String, Object> requirements) {
    }

    public record CancelRequest(@NotNull @Min(0) Long expectedTaskVersion) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record TaskView(
            String id,
            String conversationId,
            long version,
            SelectionTaskStatus status,
            String budget,
            Map<String, Object> requirements,
            String currentPlanId,
            String activeConfirmationId,
            OrderSummary orderSummary,
            com.ecommerce.entity.RecommendationMode recommendationMode,
            long requirementsVersion, long selectionVersion, String activeOptionGroupId,
            String selectedOptionId, boolean hasOptions) {
    }

    /** 订单结果在任务完成后返回；未完成或未下单时为 null。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record OrderSummary(Long orderId, String orderNo, Integer status, Integer paymentStatus,
                               String totalAmount) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ConfirmationBrief(String id, ConfirmationStatus status, Instant expiresAt) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Detail(TaskView task, PlanDtos.PlanView plan, ConfirmationBrief activeConfirmation) {
    }
}
