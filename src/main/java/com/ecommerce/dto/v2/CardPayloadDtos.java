package com.ecommerce.dto.v2;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.util.List;
import java.util.UUID;

/** v1 历史展示快照白名单。只保存展示字段和资源 ID，不承载执行权限或原始工具参数。 */
public final class CardPayloadDtos {
    private CardPayloadDtos() { }

    public record Payload(Integer schemaVersion, List<Card> cards,
                          List<ToolCall> toolCalls, Reference reference) { }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = ProductCard.class, name = "product"),
            @JsonSubTypes.Type(value = CartCard.class, name = "cart"),
            @JsonSubTypes.Type(value = OrderCard.class, name = "order"),
            @JsonSubTypes.Type(value = SelectionPlanCard.class, name = "selection_plan"),
            @JsonSubTypes.Type(value = ConfirmationCard.class, name = "confirmation"),
            @JsonSubTypes.Type(value = OperationResultCard.class, name = "operation_result")
    })
    public interface Card { }

    public record ProductCard(Long productId, String name, String price, String availability) implements Card { }
    public record CartCard(Long cartItemId, Long productId, String name, Integer quantity,
                           String unitPrice, String totalAmount) implements Card { }
    public record OrderCard(Long orderId, String orderNo, String status, String totalAmount) implements Card { }
    public record SelectionPlanCard(UUID taskId, UUID planId, String title, String totalAmount) implements Card { }
    public record ConfirmationCard(UUID taskId, UUID planId, UUID confirmationId,
                                   String description, String status) implements Card { }
    public record OperationResultCard(UUID taskId, UUID planId, UUID confirmationId, Long orderId,
                                      String status, String message) implements Card { }
    public record ToolCall(String name, String outcome, String summary) { }
    public record Reference(String type, String value, String source) { }
}
