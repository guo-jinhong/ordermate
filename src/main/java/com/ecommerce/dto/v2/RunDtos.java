package com.ecommerce.dto.v2;

import com.ecommerce.entity.MessageGenerationState;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** run 开始与结束契约。runId 固定等于该次 ASSISTANT 消息主键。 */
public final class RunDtos {

    private RunDtos() {
    }

    /** clientRequestId 同时是两条消息的 request_id；重放按它比对文本摘要。 */
    public record StartRequest(
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
                    message = "clientRequestId must be a UUID") String clientRequestId,
            @NotBlank String text) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record StartResponse(
            boolean created,
            String runId,
            List<String> messageIds,
            MessageGenerationState generationState,
            Instant leaseExpiresAt,
            String runOwner) {
    }

    /** 只接受 COMPLETED、FAILED、INTERRUPTED 三种终态。 */
    public record FinishRequest(
            @NotBlank String generationState,
            String text,
            Map<String, Object> cardPayload) {
    }
}
