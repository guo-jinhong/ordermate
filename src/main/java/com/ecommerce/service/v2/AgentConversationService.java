package com.ecommerce.service.v2;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.dto.v2.ConversationDtos;
import com.ecommerce.dto.v2.MessageDtos;
import com.ecommerce.entity.ConversationStatus;
import com.ecommerce.entity.MessageGenerationState;
import com.ecommerce.entity.MessageRole;
import com.ecommerce.entity.OmConversation;
import com.ecommerce.entity.OmMessage;
import com.ecommerce.entity.User;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.repository.OmConversationRepository;
import com.ecommerce.repository.OmMessageRepository;
import com.ecommerce.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * 会话与消息读取。写入口按“用户行 → 会话行”顺序加锁，跨账号统一 404。
 * 任务、方案与确认在 B、C 批接入，本批 activeTaskId 恒为 NULL。
 */
@Service
@RequiredArgsConstructor
@Transactional
public class AgentConversationService {

    private final OmConversationRepository conversations;
    private final OmMessageRepository messages;
    private final UserRepository users;
    private final AgentProperties properties;
    private final AgentTaskService taskService;

    /** 创建会话：clientRequestId 即会话 UUID，同 ID 重放返回原会话并保持原标题。 */
    public ConversationDtos.ConversationView create(Long userId, ConversationDtos.CreateRequest request) {
        String conversationId = V2Validation.requireUuid(request.clientRequestId(), "clientRequestId");
        User user = lockUser(userId);

        Optional<OmConversation> existing = conversations.findById(conversationId);
        if (existing.isPresent()) {
            OmConversation conversation = existing.get();
            if (!conversation.getUserId().equals(userId)) {
                throw V2ApiException.notFound("会话不存在");
            }
            return V2Mapper.toView(conversation);
        }

        long active = conversations.countByUserIdAndStatus(userId, ConversationStatus.ACTIVE);
        if (active >= properties.getLimits().getMaxActiveConversationsPerUser()) {
            throw V2ApiException.resourceLimit("会话数量已达上限，请归档不用的会话后再创建");
        }

        Instant now = V2Validation.now();
        OmConversation conversation = new OmConversation();
        conversation.setId(conversationId);
        conversation.setUserId(user.getId());
        conversation.setTitle(V2Validation.title(request.title()));
        conversation.setStatus(ConversationStatus.ACTIVE);
        conversation.setNextSeq(1L);
        conversation.setSummaryThroughSeq(0L);
        conversation.setSummaryVersion(0L);
        conversation.setCreatedAt(now);
        conversation.setUpdatedAt(now);
        conversations.save(conversation);
        return V2Mapper.toView(conversation);
    }

    /** 键集分页：updatedAt DESC、id DESC；游标必须成对出现。 */
    @Transactional(readOnly = true)
    public ConversationDtos.ListResponse list(Long userId, Instant beforeUpdatedAt, String beforeId, Integer limit) {
        int pageSize = V2Validation.pageSize(limit, properties.getLimits());
        if ((beforeUpdatedAt == null) != (beforeId == null)) {
            throw V2ApiException.invalidArgument("beforeUpdatedAt 与 beforeId 必须同时提供");
        }
        String cursorId = beforeId == null ? null : V2Validation.requireUuid(beforeId, "beforeId");

        PageRequest pageable = PageRequest.of(0, pageSize + 1);
        List<OmConversation> rows = beforeUpdatedAt == null
                ? conversations.findFirstPage(userId, pageable)
                : conversations.findPageBefore(userId, beforeUpdatedAt, cursorId, pageable);

        boolean hasMore = rows.size() > pageSize;
        List<OmConversation> page = hasMore ? rows.subList(0, pageSize) : rows;
        List<ConversationDtos.ConversationView> items = page.stream().map(V2Mapper::toView).toList();
        ConversationDtos.Cursor next = null;
        if (hasMore && !page.isEmpty()) {
            OmConversation last = page.get(page.size() - 1);
            next = new ConversationDtos.Cursor(last.getUpdatedAt(), last.getId());
        }
        return new ConversationDtos.ListResponse(items, next);
    }

    @Transactional(readOnly = true)
    public ConversationDtos.ConversationDetailView detail(Long userId, String conversationId) {
        OmConversation conversation = conversations
                .findByIdAndUserId(V2Validation.requireUuid(conversationId, "conversationId"), userId)
                .orElseThrow(() -> V2ApiException.notFound("会话不存在"));
        return V2Mapper.toDetail(conversation);
    }

    /**
     * 归档：取消未执行的生成占位并清除租期。已归档时幂等返回当前状态。
     * 关联任务与待确认快照的处理在 B 批补入同一入口。
     */
    public ConversationDtos.ConversationView archive(Long userId, String conversationId) {
        String id = V2Validation.requireUuid(conversationId, "conversationId");
        lockUser(userId);
        OmConversation conversation = conversations.findForUpdate(id, userId)
                .orElseThrow(() -> V2ApiException.notFound("会话不存在"));
        if (conversation.isArchived()) {
            return V2Mapper.toView(conversation);
        }

        Instant now = V2Validation.now();
        if (conversation.getActiveRunId() != null) {
            OmMessage placeholder = messages.findForUpdate(conversation.getActiveRunId(), id).orElse(null);
            if (placeholder != null
                    && placeholder.getRole() == MessageRole.ASSISTANT
                    && placeholder.getGenerationState() == MessageGenerationState.PENDING) {
                placeholder.setGenerationState(MessageGenerationState.INTERRUPTED);
                placeholder.setUpdatedAt(now);
            }
            conversation.setActiveRunId(null);
            conversation.setRunOwnerHash(null);
            conversation.setRunLeaseExpiresAt(null);
        }
        // 归档连同未完成任务及待确认快照一起取消；已生成订单保留。
        taskService.cancelOpenTasksForArchive(id, now);
        conversation.setStatus(ConversationStatus.ARCHIVED);
        conversation.setArchivedAt(now);
        conversation.setUpdatedAt(now);
        return V2Mapper.toView(conversation);
    }

    /** 消息分页：先取最新一页，页内按 seq 升序；nextBeforeSeq 为空表示没有更早消息。 */
    @Transactional(readOnly = true)
    public MessageDtos.MessagePage messages(Long userId, String conversationId, Long beforeSeq, Integer limit) {
        String id = V2Validation.requireUuid(conversationId, "conversationId");
        conversations.findByIdAndUserId(id, userId)
                .orElseThrow(() -> V2ApiException.notFound("会话不存在"));
        int pageSize = V2Validation.pageSize(limit, properties.getLimits());
        if (beforeSeq != null && beforeSeq < 1) {
            throw V2ApiException.invalidArgument("beforeSeq 必须为正整数");
        }

        PageRequest pageable = PageRequest.of(0, pageSize + 1);
        List<OmMessage> rows = beforeSeq == null
                ? messages.findLatest(id, pageable)
                : messages.findBefore(id, beforeSeq, pageable);

        boolean hasMore = rows.size() > pageSize;
        List<OmMessage> page = new ArrayList<>(hasMore ? rows.subList(0, pageSize) : rows);
        Collections.reverse(page);
        List<MessageDtos.MessageView> items = page.stream().map(V2Mapper::toMessageView).toList();
        Long nextBeforeSeq = hasMore && !page.isEmpty() ? page.get(0).getSeq() : null;
        return new MessageDtos.MessagePage(items, nextBeforeSeq);
    }

    private User lockUser(Long userId) {
        User user = users.findByIdForUpdate(userId)
                .orElseThrow(() -> V2ApiException.forbidden("ACCOUNT_DISABLED", "账号不可用"));
        if (user.getStatus() == null || user.getStatus() != 1) {
            throw V2ApiException.forbidden("ACCOUNT_DISABLED", "账号不可用");
        }
        return user;
    }
}
