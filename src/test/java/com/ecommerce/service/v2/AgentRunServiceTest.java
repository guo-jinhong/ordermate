package com.ecommerce.service.v2;

import com.ecommerce.config.AgentProperties;
import com.ecommerce.dto.v2.MessageDtos;
import com.ecommerce.dto.v2.RunDtos;
import com.ecommerce.dto.v2.SummaryDtos;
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
import com.ecommerce.util.V2Hashes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentRunServiceTest {

    private static final String CONVERSATION_ID = "11111111-1111-4111-8111-111111111111";
    private static final String REQUEST_ID = "22222222-2222-4222-8222-222222222222";
    private static final String RUN_ID = "33333333-3333-4333-8333-333333333333";
    private static final String OWNER = "owner-value-for-test-0123456789abcdefghijk";

    private final OmConversationRepository conversations = mock(OmConversationRepository.class);
    private final OmMessageRepository messages = mock(OmMessageRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final AgentProperties properties = new AgentProperties();
    private AgentRunService service;

    @BeforeEach
    void setUp() {
        service = new AgentRunService(conversations, messages, users, properties, new ObjectMapper());
        when(users.findByIdForUpdate(anyLong()))
                .thenReturn(Optional.of(User.builder().id(1L).status(1).build()));
    }

    @Test
    void startWritesUserMessageAndAssistantPlaceholder() {
        OmConversation conversation = activeConversation();
        conversation.setNextSeq(3L);
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(conversation));
        when(messages.findByConversationIdAndRequestIdOrderBySeqAsc(CONVERSATION_ID, REQUEST_ID))
                .thenReturn(List.of());

        RunDtos.StartResponse response = service.start(1L, CONVERSATION_ID,
                new RunDtos.StartRequest(REQUEST_ID, "帮我配一台 4000 以内的手机和耳机"));

        assertThat(response.created()).isTrue();
        assertThat(response.generationState()).isEqualTo(MessageGenerationState.PENDING);
        assertThat(response.messageIds()).hasSize(2);
        assertThat(response.runId()).isEqualTo(response.messageIds().get(1));
        assertThat(response.runOwner()).isNotBlank();
        assertThat(response.leaseExpiresAt()).isAfter(Instant.now());
        assertThat(conversation.getNextSeq()).isEqualTo(5L);
        assertThat(conversation.getActiveRunId()).isEqualTo(response.runId());
        assertThat(conversation.getRunOwnerHash()).isEqualTo(V2Hashes.sha256Hex(response.runOwner()));
    }

    @Test
    void startReplayReturnsOriginalRunWithoutOwner() {
        OmConversation conversation = activeConversation();
        conversation.setActiveRunId(RUN_ID);
        conversation.setRunOwnerHash(V2Hashes.sha256Hex(OWNER));
        conversation.setRunLeaseExpiresAt(Instant.now().plusSeconds(60));
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(conversation));

        OmMessage userMessage = message("user-1", 1L, MessageRole.USER, MessageGenerationState.COMPLETED);
        userMessage.setRequestHash(V2Hashes.sha256Hex("同一条请求"));
        OmMessage assistant = message(RUN_ID, 2L, MessageRole.ASSISTANT, MessageGenerationState.PENDING);
        assistant.setRequestHash(V2Hashes.sha256Hex("同一条请求"));
        when(messages.findByConversationIdAndRequestIdOrderBySeqAsc(CONVERSATION_ID, REQUEST_ID))
                .thenReturn(List.of(userMessage, assistant));

        RunDtos.StartResponse response = service.start(1L, CONVERSATION_ID,
                new RunDtos.StartRequest(REQUEST_ID, "同一条请求"));

        assertThat(response.created()).isFalse();
        assertThat(response.runId()).isEqualTo(RUN_ID);
        assertThat(response.runOwner()).isNull();
        assertThat(response.leaseExpiresAt()).isNotNull();
        assertThat(response.generationState()).isEqualTo(MessageGenerationState.PENDING);
    }

    @Test
    void startReplayDropsLeaseWhenRunIsNoLongerActive() {
        OmConversation conversation = activeConversation();
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(conversation));

        OmMessage userMessage = message("user-1", 1L, MessageRole.USER, MessageGenerationState.COMPLETED);
        userMessage.setRequestHash(V2Hashes.sha256Hex("旧请求"));
        OmMessage assistant = message(RUN_ID, 2L, MessageRole.ASSISTANT, MessageGenerationState.COMPLETED);
        assistant.setRequestHash(V2Hashes.sha256Hex("旧请求"));
        when(messages.findByConversationIdAndRequestIdOrderBySeqAsc(CONVERSATION_ID, REQUEST_ID))
                .thenReturn(List.of(userMessage, assistant));

        RunDtos.StartResponse response = service.start(1L, CONVERSATION_ID,
                new RunDtos.StartRequest(REQUEST_ID, "旧请求"));

        assertThat(response.created()).isFalse();
        assertThat(response.leaseExpiresAt()).isNull();
        assertThat(response.generationState()).isEqualTo(MessageGenerationState.COMPLETED);
    }

    @Test
    void startRejectsReplayWithDifferentText() {
        OmConversation conversation = activeConversation();
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(conversation));

        OmMessage userMessage = message("user-1", 1L, MessageRole.USER, MessageGenerationState.COMPLETED);
        userMessage.setRequestHash(V2Hashes.sha256Hex("原文本"));
        OmMessage assistant = message(RUN_ID, 2L, MessageRole.ASSISTANT, MessageGenerationState.COMPLETED);
        when(messages.findByConversationIdAndRequestIdOrderBySeqAsc(CONVERSATION_ID, REQUEST_ID))
                .thenReturn(List.of(userMessage, assistant));

        assertThatThrownBy(() -> service.start(1L, CONVERSATION_ID,
                new RunDtos.StartRequest(REQUEST_ID, "被改过的文本")))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("REQUEST_ID_CONFLICT"));
    }

    @Test
    void startRejectsWhileLeaseStillValid() {
        OmConversation conversation = activeConversation();
        conversation.setActiveRunId("another-run");
        conversation.setRunLeaseExpiresAt(Instant.now().plusSeconds(60));
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(conversation));
        when(messages.findByConversationIdAndRequestIdOrderBySeqAsc(anyString(), anyString())).thenReturn(List.of());

        assertThatThrownBy(() -> service.start(1L, CONVERSATION_ID,
                new RunDtos.StartRequest(REQUEST_ID, "新的请求")))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("RUN_BUSY"));
    }

    @Test
    void startInterruptsExpiredPlaceholder() {
        OmConversation conversation = activeConversation();
        conversation.setActiveRunId(RUN_ID);
        conversation.setRunLeaseExpiresAt(Instant.now().minusSeconds(5).truncatedTo(ChronoUnit.MICROS));
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(conversation));
        when(messages.findByConversationIdAndRequestIdOrderBySeqAsc(anyString(), anyString())).thenReturn(List.of());

        OmMessage placeholder = message(RUN_ID, 2L, MessageRole.ASSISTANT, MessageGenerationState.PENDING);
        when(messages.findForUpdate(RUN_ID, CONVERSATION_ID)).thenReturn(Optional.of(placeholder));

        RunDtos.StartResponse response = service.start(1L, CONVERSATION_ID,
                new RunDtos.StartRequest(REQUEST_ID, "接管后的请求"));

        assertThat(placeholder.getGenerationState()).isEqualTo(MessageGenerationState.INTERRUPTED);
        assertThat(response.created()).isTrue();
        assertThat(response.runId()).isNotEqualTo(RUN_ID);
    }

    @Test
    void startRejectsArchivedConversation() {
        OmConversation archived = activeConversation();
        archived.setStatus(ConversationStatus.ARCHIVED);
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(archived));

        assertThatThrownBy(() -> service.start(1L, CONVERSATION_ID,
                new RunDtos.StartRequest(REQUEST_ID, "请求")))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("CONVERSATION_ARCHIVED"));
    }

    @Test
    void startRejectsWhenMessageLimitReached() {
        OmConversation conversation = activeConversation();
        conversation.setNextSeq((long) properties.getLimits().getMaxMessagesPerConversation());
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(conversation));
        when(messages.findByConversationIdAndRequestIdOrderBySeqAsc(anyString(), anyString())).thenReturn(List.of());

        assertThatThrownBy(() -> service.start(1L, CONVERSATION_ID,
                new RunDtos.StartRequest(REQUEST_ID, "请求")))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getStatus()).isEqualTo(429));
    }

    @Test
    void finishRejectsWrongOwner() {
        OmConversation conversation = activeConversation();
        conversation.setActiveRunId(RUN_ID);
        conversation.setRunOwnerHash(V2Hashes.sha256Hex(OWNER));
        conversation.setRunLeaseExpiresAt(Instant.now().plusSeconds(60));
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(conversation));

        assertThatThrownBy(() -> service.finish(1L, CONVERSATION_ID, RUN_ID, RUN_ID, "wrong-owner",
                new RunDtos.FinishRequest("COMPLETED", "答复", null)))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("RUN_LEASE_LOST"));
    }

    @Test
    void finishCompletesPlaceholderAndReleasesLease() {
        OmConversation conversation = activeConversation();
        conversation.setActiveRunId(RUN_ID);
        conversation.setRunOwnerHash(V2Hashes.sha256Hex(OWNER));
        conversation.setRunLeaseExpiresAt(Instant.now().plusSeconds(60));
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(conversation));

        OmMessage placeholder = message(RUN_ID, 2L, MessageRole.ASSISTANT, MessageGenerationState.PENDING);
        when(messages.findForUpdate(RUN_ID, CONVERSATION_ID)).thenReturn(Optional.of(placeholder));

        MessageDtos.MessageView view = service.finish(1L, CONVERSATION_ID, RUN_ID, RUN_ID, OWNER,
                new RunDtos.FinishRequest("completed", "这是答复", null));

        assertThat(view.generationState()).isEqualTo(MessageGenerationState.COMPLETED);
        assertThat(view.text()).isEqualTo("这是答复");
        assertThat(conversation.getActiveRunId()).isNull();
        assertThat(conversation.getRunOwnerHash()).isNull();
        assertThat(conversation.getRunLeaseExpiresAt()).isNull();
    }

    @Test
    void summaryRejectsStaleVersion() {
        OmConversation conversation = activeConversation();
        conversation.setActiveRunId(RUN_ID);
        conversation.setRunOwnerHash(V2Hashes.sha256Hex(OWNER));
        conversation.setRunLeaseExpiresAt(Instant.now().plusSeconds(60));
        conversation.setSummaryVersion(3L);
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(conversation));
        when(messages.findById(RUN_ID)).thenReturn(Optional.of(
                message(RUN_ID, 10L, MessageRole.ASSISTANT, MessageGenerationState.PENDING)));

        assertThatThrownBy(() -> service.updateSummary(1L, CONVERSATION_ID, RUN_ID, OWNER,
                new SummaryDtos.UpdateRequest(2L, 5L, "摘要")))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("SUMMARY_VERSION_CONFLICT"));
    }

    @Test
    void summaryRejectsPositionAtOrAfterCurrentUserMessage() {
        OmConversation conversation = activeConversation();
        conversation.setActiveRunId(RUN_ID);
        conversation.setRunOwnerHash(V2Hashes.sha256Hex(OWNER));
        conversation.setRunLeaseExpiresAt(Instant.now().plusSeconds(60));
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(conversation));
        when(messages.findById(RUN_ID)).thenReturn(Optional.of(
                message(RUN_ID, 10L, MessageRole.ASSISTANT, MessageGenerationState.PENDING)));

        assertThatThrownBy(() -> service.updateSummary(1L, CONVERSATION_ID, RUN_ID, OWNER,
                new SummaryDtos.UpdateRequest(0L, 9L, "摘要")))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getStatus()).isEqualTo(400));
    }

    @Test
    void summaryAdvancesVersion() {
        OmConversation conversation = activeConversation();
        conversation.setActiveRunId(RUN_ID);
        conversation.setRunOwnerHash(V2Hashes.sha256Hex(OWNER));
        conversation.setRunLeaseExpiresAt(Instant.now().plusSeconds(60));
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(conversation));
        when(messages.findById(RUN_ID)).thenReturn(Optional.of(
                message(RUN_ID, 10L, MessageRole.ASSISTANT, MessageGenerationState.PENDING)));
        when(messages.findByConversationIdAndSeq(CONVERSATION_ID, 7L)).thenReturn(Optional.of(
                message("old-assistant", 7L, MessageRole.ASSISTANT, MessageGenerationState.COMPLETED)));

        SummaryDtos.View view = service.updateSummary(1L, CONVERSATION_ID, RUN_ID, OWNER,
                new SummaryDtos.UpdateRequest(0L, 7L, "前几轮摘要"));

        assertThat(view.summaryVersion()).isEqualTo(1L);
        assertThat(view.throughSeq()).isEqualTo(7L);
        assertThat(conversation.getSummary()).isEqualTo("前几轮摘要");
        assertThat(conversation.getSummaryThroughSeq()).isEqualTo(7L);
    }

    private OmConversation activeConversation() {
        OmConversation conversation = new OmConversation();
        conversation.setId(CONVERSATION_ID);
        conversation.setUserId(1L);
        conversation.setTitle("新会话");
        conversation.setStatus(ConversationStatus.ACTIVE);
        conversation.setNextSeq(1L);
        conversation.setSummaryThroughSeq(0L);
        conversation.setSummaryVersion(0L);
        conversation.setCreatedAt(Instant.parse("2026-11-19T06:00:00Z"));
        conversation.setUpdatedAt(Instant.parse("2026-11-19T06:00:00Z"));
        return conversation;
    }

    private OmMessage message(String id, long seq, MessageRole role, MessageGenerationState state) {
        OmMessage message = new OmMessage();
        message.setId(id);
        message.setConversationId(CONVERSATION_ID);
        message.setRequestId(REQUEST_ID);
        message.setRequestHash(V2Hashes.sha256Hex("text"));
        message.setSeq(seq);
        message.setRole(role);
        message.setText("text");
        message.setPayloadVersion((short) 1);
        message.setGenerationState(state);
        message.setCreatedAt(Instant.parse("2026-11-19T06:00:00Z"));
        message.setUpdatedAt(Instant.parse("2026-11-19T06:00:00Z"));
        return message;
    }
}
