package com.ecommerce.dto.v2;

import com.ecommerce.entity.ConversationStatus;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/**
 * 会话相关 v2 契约（camelCase）。所有时间均为 UTC ISO 8601（带 Z）。
 */
public final class ConversationDtos {

    private ConversationDtos() {
    }

    /** 创建会话：clientRequestId 同时作为会话 UUID，用于幂等重放。 */
    public record CreateRequest(
            @NotBlank @Pattern(regexp = "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
                    message = "clientRequestId must be a UUID") String clientRequestId,
            @Size(max = 100) String title) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ConversationView(
            String id,
            String title,
            ConversationStatus status,
            String activeTaskId,
            Instant createdAt,
            Instant updatedAt) {
    }

    /** 详情额外返回摘要元数据；A 批 activeTaskId 恒为 NULL（任务在 B 批接入）。 */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ConversationDetailView(
            String id,
            String title,
            ConversationStatus status,
            String activeTaskId,
            String summary,
            long summaryVersion,
            long summaryThroughSeq,
            long lastSeq,
            Instant createdAt,
            Instant updatedAt,
            Instant archivedAt,
            boolean runLeaseExpired) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ListResponse(List<ConversationView> items, Cursor nextCursor) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Cursor(Instant updatedAt, String id) {
    }
}
