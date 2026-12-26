package com.ecommerce.dto.v2;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;

/** 摘要 CAS 契约：版本必须匹配，压缩位置只能前进且必须落在当前 USER 消息之前。 */
public final class SummaryDtos {

    private SummaryDtos() {
    }

    public record UpdateRequest(
            @NotNull @Min(0) Long expectedSummaryVersion,
            @NotNull @Min(1) Long throughSeq,
            @NotBlank String summary) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record View(long summaryVersion, long throughSeq, Instant updatedAt) {
    }
}
