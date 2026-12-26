package com.ecommerce.dto.v2;

import com.ecommerce.entity.MessageGenerationState;
import com.ecommerce.entity.MessageRole;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 消息读取契约：先取最新一页，页内按 seq 升序。 */
public final class MessageDtos {

    private MessageDtos() {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record MessageView(
            String id,
            long seq,
            String requestId,
            MessageRole role,
            String text,
            Map<String, Object> cardPayload,
            int payloadVersion,
            MessageGenerationState generationState,
            Instant createdAt) {
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record MessagePage(List<MessageView> items, Long nextBeforeSeq) {
    }
}
