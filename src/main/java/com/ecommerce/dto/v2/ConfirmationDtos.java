package com.ecommerce.dto.v2;

import com.ecommerce.entity.ConfirmationStatus;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/**
 * 确认准备、批准/放弃与结果核实契约（camelCase）。
 * 金额为两位小数字符串，token 只在所属用户的确认交互中返回。
 */
public final class ConfirmationDtos {

    private ConfirmationDtos() {
    }

    /** 准备确认：绑定当前方案与任务版本，服务端生成权威报价与地址快照。 */
    public record CreateRequest(
            @NotNull @Min(0) Long expectedTaskVersion,
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
                    message = "planId must be a UUID") String planId,
            @NotNull @Min(1) Long addressId,
            @NotBlank @Size(max = 32) String paymentMethod,
            @Size(max = 500) String remark) {
    }

    /** 按钮决定：只接受 approved，conversationId 用于校验归属。 */
    public record DecisionRequest(
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
                    message = "conversationId must be a UUID") String conversationId,
            @NotNull Boolean approved) {
    }

    /** 脱敏收货信息：姓名、电话与地址只返回展示用片段。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ShippingSummary(String name, String phone, String address) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ConfirmationView(
            String id,
            String token,
            String conversationId,
            String taskId,
            String planId,
            long taskVersion,
            String optionId,
            Integer optionRevision,
            long requirementsVersion,
            long selectionVersion,
            ConfirmationStatus status,
            Instant expiresAt,
            List<PlanDtos.PlanItemView> items,
            String totalAmount,
            ShippingSummary shippingSummary,
            String paymentMethod,
            String remark) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record DecisionView(
            ConfirmationStatus status,
            String conversationId,
            String taskId,
            String planId,
            TaskDtos.OrderSummary orderSummary,
            String errorCode,
            String message) {
    }

    /** 只读核实：confirmation 为当前已提交状态，expired 表示 PENDING 已派生过期。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ResultView(
            ConfirmationView confirmation,
            TaskDtos.OrderSummary orderSummary,
            boolean expired,
            String errorCode,
            String message) {
    }
}
