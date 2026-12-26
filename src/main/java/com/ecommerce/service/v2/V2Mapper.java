package com.ecommerce.service.v2;

import com.ecommerce.dto.v2.ConversationDtos;
import com.ecommerce.dto.v2.MessageDtos;
import com.ecommerce.dto.v2.PlanDtos;
import com.ecommerce.dto.v2.TaskDtos;
import com.ecommerce.entity.OmConversation;
import com.ecommerce.entity.OmMessage;
import com.ecommerce.entity.OmPurchaseConfirmation;
import com.ecommerce.entity.OmSelectionPlan;
import com.ecommerce.entity.OmSelectionPlanItem;
import com.ecommerce.entity.OmSelectionTask;

import java.util.List;

/** v2 视图映射，集中一处便于核对字段来源与金额口径。 */
final class V2Mapper {

    private V2Mapper() {
    }

    static ConversationDtos.ConversationView toView(OmConversation conversation) {
        return new ConversationDtos.ConversationView(
                conversation.getId(),
                conversation.getTitle(),
                conversation.getStatus(),
                conversation.getActiveTaskId(),
                conversation.getCreatedAt(),
                conversation.getUpdatedAt());
    }

    static ConversationDtos.ConversationDetailView toDetail(OmConversation conversation) {
        return new ConversationDtos.ConversationDetailView(
                conversation.getId(),
                conversation.getTitle(),
                conversation.getStatus(),
                conversation.getActiveTaskId(),
                conversation.getSummary(),
                conversation.getSummaryVersion(),
                conversation.getSummaryThroughSeq(),
                conversation.getNextSeq() - 1,
                conversation.getCreatedAt(),
                conversation.getUpdatedAt(),
                conversation.getArchivedAt(),
                conversation.getActiveRunId() != null && conversation.getRunLeaseExpiresAt() != null
                        && !conversation.getRunLeaseExpiresAt().isAfter(V2Validation.now()));
    }

    static MessageDtos.MessageView toMessageView(OmMessage message) {
        return new MessageDtos.MessageView(
                message.getId(),
                message.getSeq(),
                message.getRequestId(),
                message.getRole(),
                message.getText(),
                message.getCardPayload(),
                message.getPayloadVersion(),
                message.getGenerationState(),
                message.getCreatedAt());
    }

    static TaskDtos.TaskView toTaskView(OmSelectionTask task) {
        return toTaskView(task, null);
    }

    /** 已完成任务带出订单摘要，按当前用户核实后的订单实时状态返回。 */
    static TaskDtos.TaskView toTaskView(OmSelectionTask task, TaskDtos.OrderSummary orderSummary) {
        return new TaskDtos.TaskView(
                task.getId(),
                task.getConversationId(),
                task.getVersion(),
                task.getStatus(),
                SelectionMoney.text(task.getBudget()),
                task.getRequirements(),
                task.getCurrentPlanId(),
                task.getActiveConfirmationId(),
                orderSummary, task.getRecommendationMode(), task.getRequirementsVersion(),
                task.getSelectionVersion(), task.getOptionGroupId(), task.getSelectedOptionId(),
                task.getOptionGroupId() != null);
    }

    static TaskDtos.ConfirmationBrief toConfirmationBrief(OmPurchaseConfirmation confirmation) {
        if (confirmation == null) {
            return null;
        }
        return new TaskDtos.ConfirmationBrief(
                confirmation.getId(), confirmation.getStatus(), confirmation.getExpiresAt());
    }

    static PlanDtos.PlanView toPlanView(OmSelectionPlan plan, List<OmSelectionPlanItem> items,
                                        OmSelectionTask task) {
        List<PlanDtos.PlanItemView> itemViews = items.stream().map(V2Mapper::toPlanItemView).toList();
        return new PlanDtos.PlanView(
                plan.getId(),
                plan.getTaskId(),
                plan.getPlanVersion(),
                task.getVersion(),
                plan.getId().equals(task.getCurrentPlanId()),
                plan.getInvalidationCode(),
                itemViews,
                SelectionMoney.text(plan.getTotalAmount()),
                SelectionMoney.text(task.getBudget()),
                plan.getValidationSnapshot(),
                plan.getCreatedAt(), plan.getRequirementsVersion(), plan.getOptionId(),
                plan.getOptionRevision(), plan.getCombinationHash(), plan.getRecommendationEvidence());
    }

    static PlanDtos.PlanItemView toPlanItemView(OmSelectionPlanItem item) {
        return new PlanDtos.PlanItemView(
                item.getProductId(),
                item.getProductName(),
                item.getImageUrl(),
                item.getCategoryId(),
                item.getQuantity(),
                SelectionMoney.text(item.getUnitPrice()),
                SelectionMoney.text(item.getLineAmount()),
                item.getAttributesSnapshot(),
                item.getRequirementAllocations());
    }
}
