package com.ecommerce.service.v2;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.dto.v2.MessageDtos;
import com.ecommerce.dto.v2.RunDtos;
import com.ecommerce.dto.v2.SummaryDtos;
import com.ecommerce.entity.MessageGenerationState;
import com.ecommerce.entity.MessageRole;
import com.ecommerce.entity.OmConversation;
import com.ecommerce.entity.OmMessage;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.repository.OmConversationRepository;
import com.ecommerce.repository.OmMessageRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.util.V2Hashes;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 生成租期、消息落库与摘要 CAS。
 * runId 固定等于该次 ASSISTANT 消息主键，接管与 finish 都以会话行锁收敛。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class AgentRunService {

    private final OmConversationRepository conversations;
    private final OmMessageRepository messages;
    private final UserRepository users;
    private final AgentProperties properties;
    private final ObjectMapper objectMapper;

    /** 开始 run：原子写用户消息与助手占位，返回首次持有者。 */
    public RunDtos.StartResponse start(Long userId, String conversationId, RunDtos.StartRequest request) {
        String cid = V2Validation.requireUuid(conversationId, "conversationId");
        String requestId = V2Validation.requireUuid(request.clientRequestId(), "clientRequestId");
        String text = V2Validation.requireUserText(request.text(), properties.getLimits());
        String requestHash = V2Hashes.sha256Hex(text);

        com.ecommerce.entity.User user = users.findByIdForUpdate(userId)
                .orElseThrow(() -> V2ApiException.forbidden("ACCOUNT_DISABLED", "账号不可用"));
        if (user.getStatus() == null || user.getStatus() != 1) {
            throw V2ApiException.forbidden("ACCOUNT_DISABLED", "账号不可用");
        }
        OmConversation conversation = lockConversation(cid, userId);
        requireActive(conversation);

        List<OmMessage> existing = messages.findByConversationIdAndRequestIdOrderBySeqAsc(cid, requestId);
        if (!existing.isEmpty()) {
            return replay(conversation, existing, requestHash);
        }

        Instant now = V2Validation.now();
        if (conversation.getActiveRunId() != null) {
            if (conversation.getRunLeaseExpiresAt() != null
                    && conversation.getRunLeaseExpiresAt().isAfter(now)) {
                throw V2ApiException.conflict("RUN_BUSY", "当前会话正在生成回复，请稍后再试");
            }
            interruptPreviousRun(conversation, now);
        }

        int maxMessages = properties.getLimits().getMaxMessagesPerConversation();
        long userSeq = conversation.getNextSeq();
        if (userSeq + 1 > maxMessages) {
            throw V2ApiException.resourceLimit("会话消息数量已达上限，请新建会话继续");
        }

        OmMessage userMessage = newMessage(conversation.getId(), requestId, requestHash, userSeq,
                MessageRole.USER, text, MessageGenerationState.COMPLETED, now);
        OmMessage assistantMessage = newMessage(conversation.getId(), requestId, requestHash, userSeq + 1,
                MessageRole.ASSISTANT, "", MessageGenerationState.PENDING, now);
        messages.save(userMessage);
        messages.save(assistantMessage);

        String runOwner = V2Hashes.newRunOwner();
        conversation.setNextSeq(userSeq + 2);
        conversation.setActiveRunId(assistantMessage.getId());
        conversation.setRunOwnerHash(V2Hashes.sha256Hex(runOwner));
        conversation.setRunLeaseExpiresAt(now.plusSeconds(properties.getRunLeaseSeconds()));
        conversation.setUpdatedAt(now);

        return new RunDtos.StartResponse(true, assistantMessage.getId(),
                List.of(userMessage.getId(), assistantMessage.getId()),
                MessageGenerationState.PENDING, conversation.getRunLeaseExpiresAt(), runOwner);
    }

    /** 结束 run：只接受三种终态，校验持有者与租期后保存并释放占位。 */
    public MessageDtos.MessageView finish(Long userId, String conversationId, String runId,
                                          String runIdHeader, String runOwnerHeader,
                                          RunDtos.FinishRequest request) {
        String cid = V2Validation.requireUuid(conversationId, "conversationId");
        String rid = V2Validation.requireUuid(runId, "runId");
        requireRunHeaders(runIdHeader, runOwnerHeader);
        if (!rid.equals(runIdHeader)) {
            throw V2ApiException.conflict("RUN_LEASE_LOST", "该次生成已不是当前 run");
        }
        MessageGenerationState target = terminalState(request.generationState());
        String text = V2Validation.assistantText(request.text(), properties.getLimits());
        var cardPayload = V2Validation.cardPayload(request.cardPayload(), properties.getLimits(), objectMapper);

        OmConversation conversation = lockConversation(cid, userId);
        requireActive(conversation);
        requireActiveRun(conversation, rid, runOwnerHeader);

        OmMessage message = messages.findForUpdate(rid, cid)
                .orElseThrow(() -> {
                    log.error("v2 run association missing: conversationId={}, runId={}", cid, rid);
                    return V2ApiException.internal("会话生成关联异常");
                });
        if (message.getRole() != MessageRole.ASSISTANT
                || message.getGenerationState() != MessageGenerationState.PENDING) {
            throw V2ApiException.conflict("RUN_LEASE_LOST", "该次生成已结束，请读取原消息确认结果");
        }

        Instant now = V2Validation.now();
        message.setText(text);
        message.setCardPayload(cardPayload);
        message.setGenerationState(target);
        message.setUpdatedAt(now);
        releaseRun(conversation, now);
        return V2Mapper.toMessageView(message);
    }

    /** 摘要：在本轮 finish 前更新，只覆盖当前 USER 消息之前已闭合的消息。 */
    public SummaryDtos.View updateSummary(Long userId, String conversationId, String runIdHeader,
                                          String runOwnerHeader, SummaryDtos.UpdateRequest request) {
        String cid = V2Validation.requireUuid(conversationId, "conversationId");
        String summary = V2Validation.requireSummary(request.summary(), properties.getLimits());

        OmConversation conversation = lockConversation(cid, userId);
        requireActive(conversation);
        requireActiveRun(conversation, runIdHeader, runOwnerHeader);

        OmMessage assistant = messages.findById(runIdHeader)
                .filter(message -> message.getConversationId().equals(cid)
                        && message.getRole() == MessageRole.ASSISTANT)
                .orElseThrow(() -> {
                    log.error("v2 summary run association missing: conversationId={}, runId={}", cid, runIdHeader);
                    return V2ApiException.internal("会话生成关联异常");
                });

        if (request.expectedSummaryVersion().longValue() != conversation.getSummaryVersion().longValue()) {
            throw V2ApiException.conflict("SUMMARY_VERSION_CONFLICT", "摘要版本已变化，请重新读取会话");
        }
        long throughSeq = request.throughSeq();
        if (throughSeq <= conversation.getSummaryThroughSeq()) {
            throw V2ApiException.invalidArgument("压缩位置只能前进");
        }
        if (throughSeq >= assistant.getSeq() - 1) {
            throw V2ApiException.invalidArgument("摘要只能覆盖当前轮次之前的已闭合消息");
        }
        OmMessage boundary = messages.findByConversationIdAndSeq(cid, throughSeq)
                .orElseThrow(() -> V2ApiException.invalidArgument("throughSeq 没有对应消息"));
        if (boundary.getGenerationState() != MessageGenerationState.COMPLETED) {
            throw V2ApiException.invalidArgument("摘要位置必须落在已完成消息上");
        }

        Instant now = V2Validation.now();
        conversation.setSummary(summary);
        conversation.setSummaryThroughSeq(throughSeq);
        conversation.setSummaryVersion(conversation.getSummaryVersion() + 1);
        conversation.setUpdatedAt(now);
        return new SummaryDtos.View(conversation.getSummaryVersion(), throughSeq, now);
    }

    private RunDtos.StartResponse replay(OmConversation conversation, List<OmMessage> existing,
                                         String requestHash) {
        OmMessage userMessage = existing.stream()
                .filter(message -> message.getRole() == MessageRole.USER).findFirst()
                .orElseThrow(() -> V2ApiException.internal("会话消息关联异常"));
        OmMessage assistantMessage = existing.stream()
                .filter(message -> message.getRole() == MessageRole.ASSISTANT).findFirst()
                .orElseThrow(() -> V2ApiException.internal("会话消息关联异常"));
        if (!requestHash.equals(userMessage.getRequestHash())) {
            throw V2ApiException.conflict("REQUEST_ID_CONFLICT", "该请求标识已用于不同内容");
        }
        boolean stillActive = assistantMessage.getId().equals(conversation.getActiveRunId());
        return new RunDtos.StartResponse(false, assistantMessage.getId(),
                List.of(userMessage.getId(), assistantMessage.getId()),
                assistantMessage.getGenerationState(),
                stillActive ? conversation.getRunLeaseExpiresAt() : null, null);
    }

    /**
     * 租期已过：按 active_run_id 精确定位旧助手占位并置为 INTERRUPTED。
     * 关联缺失或角色不符时不修改任何消息，返回内部错误并留下安全日志。
     */
    private void interruptPreviousRun(OmConversation conversation, Instant now) {
        String previousRunId = conversation.getActiveRunId();
        OmMessage previous = messages.findForUpdate(previousRunId, conversation.getId()).orElse(null);
        if (previous == null || previous.getRole() != MessageRole.ASSISTANT) {
            log.error("v2 stale run association invalid: conversationId={}, runId={}",
                    conversation.getId(), previousRunId);
            throw V2ApiException.internal("会话生成关联异常");
        }
        if (previous.getGenerationState() == MessageGenerationState.PENDING) {
            previous.setGenerationState(MessageGenerationState.INTERRUPTED);
            previous.setUpdatedAt(now);
        }
    }

    private void requireRunHeaders(String runId, String runOwner) {
        if (runId == null || runId.isBlank()) {
            throw V2ApiException.invalidArgument("缺少 X-Agent-Run-Id");
        }
        if (runOwner == null || runOwner.isBlank()) {
            throw V2ApiException.invalidArgument("缺少 X-Agent-Run-Owner");
        }
    }

    private void requireActiveRun(OmConversation conversation, String runId, String runOwner) {
        requireRunHeaders(runId, runOwner);
        Instant now = V2Validation.now();
        if (!runId.equals(conversation.getActiveRunId())
                || !V2Hashes.constantTimeEquals(V2Hashes.sha256Hex(runOwner), conversation.getRunOwnerHash())
                || conversation.getRunLeaseExpiresAt() == null
                || !conversation.getRunLeaseExpiresAt().isAfter(now)) {
            throw V2ApiException.conflict("RUN_LEASE_LOST", "生成租期已失效，请重新开始一轮生成");
        }
    }

    private void releaseRun(OmConversation conversation, Instant now) {
        conversation.setActiveRunId(null);
        conversation.setRunOwnerHash(null);
        conversation.setRunLeaseExpiresAt(null);
        conversation.setUpdatedAt(now);
    }

    private MessageGenerationState terminalState(String value) {
        MessageGenerationState state;
        try {
            state = MessageGenerationState.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw V2ApiException.invalidArgument("generationState 只接受 COMPLETED、FAILED、INTERRUPTED");
        }
        if (state == MessageGenerationState.PENDING) {
            throw V2ApiException.invalidArgument("generationState 只接受 COMPLETED、FAILED、INTERRUPTED");
        }
        return state;
    }

    private OmMessage newMessage(String conversationId, String requestId, String requestHash, long seq,
                                 MessageRole role, String text, MessageGenerationState state, Instant now) {
        OmMessage message = new OmMessage();
        message.setId(UUID.randomUUID().toString());
        message.setConversationId(conversationId);
        message.setRequestId(requestId);
        message.setRequestHash(requestHash);
        message.setSeq(seq);
        message.setRole(role);
        message.setText(text);
        message.setPayloadVersion((short) 1);
        message.setGenerationState(state);
        message.setCreatedAt(now);
        message.setUpdatedAt(now);
        return message;
    }

    private OmConversation lockConversation(String conversationId, Long userId) {
        return conversations.findForUpdate(conversationId, userId)
                .orElseThrow(() -> V2ApiException.notFound("会话不存在"));
    }

    private void requireActive(OmConversation conversation) {
        if (conversation.isArchived()) {
            throw V2ApiException.conflict("CONVERSATION_ARCHIVED", "会话已归档，无法继续操作");
        }
    }
}
