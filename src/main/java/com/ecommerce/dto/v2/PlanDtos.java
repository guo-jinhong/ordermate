package com.ecommerce.dto.v2;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 方案契约。数量由需求分配求和得到，客户端不提交行金额。 */
public final class PlanDtos {

    private PlanDtos() {
    }

    public record AllocationRequest(
            @NotNull UUID requirementId,
            @NotNull @Min(1) Integer quantity) {
    }

    public record ItemRequest(
            @NotNull Long productId,
            @NotEmpty @Valid List<AllocationRequest> requirementAllocations) {
    }

    public record CreateRequest(
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
                    message = "clientRequestId must be a UUID") String clientRequestId,
            @NotNull @Min(0) Long expectedTaskVersion,
            @NotEmpty @Valid List<ItemRequest> items,
            Map<String, Object> searchSummary) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PlanItemView(
            long productId,
            String name,
            String imageUrl,
            Long categoryId,
            int quantity,
            String unitPrice,
            String lineAmount,
            Map<String, Object> attributes,
            List<Map<String, Object>> requirementAllocations) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PlanView(
            String id,
            String taskId,
            int planVersion,
            long taskVersion,
            boolean isCurrent,
            String invalidationCode,
            List<PlanItemView> items,
            String totalAmount,
            String budget,
            Map<String, Object> validation,
            Instant createdAt,
            long requirementsVersion, String optionId, Integer optionRevision,
            String combinationHash, Map<String,Object> recommendationEvidence) {
    }
}
