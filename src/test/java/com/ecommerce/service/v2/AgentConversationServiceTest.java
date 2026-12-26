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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentConversationServiceTest {

    private static final String CONVERSATION_ID = "11111111-1111-4111-8111-111111111111";

    private final OmConversationRepository conversations = mock(OmConversationRepository.class);
    private final OmMessageRepository messages = mock(OmMessageRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final AgentProperties properties = new AgentProperties();
    private final AgentTaskService taskService = mock(AgentTaskService.class);
    private AgentConversationService service;

    @BeforeEach
    void setUp() {
        service = new AgentConversationService(conversations, messages, users, properties, taskService);
        when(users.findByIdForUpdate(anyLong()))
                .thenReturn(Optional.of(User.builder().id(1L).status(1).build()));
    }

    @Test
    void createIsIdempotentForSameOwner() {
        OmConversation existing = conversation(CONVERSATION_ID, 1L, ConversationStatus.ACTIVE);
        when(conversations.findById(CONVERSATION_ID)).thenReturn(Optional.of(existing));

        ConversationDtos.ConversationView view = service.create(1L,
                new ConversationDtos.CreateRequest(CONVERSATION_ID, "另一个标题"));

        assertThat(view.id()).isEqualTo(CONVERSATION_ID);
        assertThat(view.title()).isEqualTo(existing.getTitle());
        verify(conversations, never()).save(any());
    }

    @Test
    void createHidesConversationOfAnotherAccount() {
        when(conversations.findById(CONVERSATION_ID))
                .thenReturn(Optional.of(conversation(CONVERSATION_ID, 2L, ConversationStatus.ACTIVE)));

        assertThatThrownBy(() -> service.create(1L,
                new ConversationDtos.CreateRequest(CONVERSATION_ID, null)))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getStatus()).isEqualTo(404));
    }

    @Test
    void createRejectsWhenActiveLimitReached() {
        when(conversations.findById(anyString())).thenReturn(Optional.empty());
        when(conversations.countByUserIdAndStatus(1L, ConversationStatus.ACTIVE))
                .thenReturn((long) properties.getLimits().getMaxActiveConversationsPerUser());

        assertThatThrownBy(() -> service.create(1L,
                new ConversationDtos.CreateRequest(CONVERSATION_ID, null)))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> {
                    assertThat(((V2ApiException) e).getStatus()).isEqualTo(429);
                    assertThat(((V2ApiException) e).getErrorCode()).isEqualTo("RESOURCE_LIMIT");
                });
    }

    @Test
    void createDefaultsTitleAndStartsSequence() {
        when(conversations.findById(anyString())).thenReturn(Optional.empty());
        when(conversations.countByUserIdAndStatus(anyLong(), any())).thenReturn(0L);

        service.create(1L, new ConversationDtos.CreateRequest(CONVERSATION_ID, "  "));

        ArgumentCaptor<OmConversation> captor = ArgumentCaptor.forClass(OmConversation.class);
        verify(conversations).save(captor.capture());
        OmConversation saved = captor.getValue();
        assertThat(saved.getId()).isEqualTo(CONVERSATION_ID);
        assertThat(saved.getTitle()).isEqualTo("新会话");
        assertThat(saved.getNextSeq()).isEqualTo(1L);
        assertThat(saved.getSummaryVersion()).isZero();
        assertThat(saved.getStatus()).isEqualTo(ConversationStatus.ACTIVE);
    }

    @Test
    void archiveIsIdempotentForArchivedConversation() {
        OmConversation archived = conversation(CONVERSATION_ID, 1L, ConversationStatus.ARCHIVED);
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(archived));

        ConversationDtos.ConversationView view = service.archive(1L, CONVERSATION_ID);

        assertThat(view.status()).isEqualTo(ConversationStatus.ARCHIVED);
        verify(messages, never()).findForUpdate(anyString(), anyString());
    }

    @Test
    void archiveInterruptsPendingPlaceholderAndClearsLease() {
        OmConversation active = conversation(CONVERSATION_ID, 1L, ConversationStatus.ACTIVE);
        active.setActiveRunId("assistant-run");
        active.setRunOwnerHash("owner-hash");
        active.setRunLeaseExpiresAt(Instant.now().plusSeconds(30));
        when(conversations.findForUpdate(CONVERSATION_ID, 1L)).thenReturn(Optional.of(active));

        OmMessage placeholder = new OmMessage();
        placeholder.setId("assistant-run");
        placeholder.setConversationId(CONVERSATION_ID);
        placeholder.setRole(MessageRole.ASSISTANT);
        placeholder.setGenerationState(MessageGenerationState.PENDING);
        when(messages.findForUpdate("assistant-run", CONVERSATION_ID)).thenReturn(Optional.of(placeholder));

        service.archive(1L, CONVERSATION_ID);

        assertThat(placeholder.getGenerationState()).isEqualTo(MessageGenerationState.INTERRUPTED);
        assertThat(active.getActiveRunId()).isNull();
        assertThat(active.getRunOwnerHash()).isNull();
        assertThat(active.getRunLeaseExpiresAt()).isNull();
        assertThat(active.getArchivedAt()).isNotNull();
    }

    @Test
    void messagesReturnsAscendingPageWithCursor() {
        OmMessage newest = message("msg-5", 5);
        OmMessage older = message("msg-4", 4);
        OmMessage extra = message("msg-3", 3);
        when(conversations.findByIdAndUserId(CONVERSATION_ID, 1L))
                .thenReturn(Optional.of(conversation(CONVERSATION_ID, 1L, ConversationStatus.ACTIVE)));
        when(messages.findLatest(eq(CONVERSATION_ID), any(Pageable.class)))
                .thenReturn(List.of(newest, older, extra));

        MessageDtos.MessagePage page = service.messages(1L, CONVERSATION_ID, null, 2);

        assertThat(page.items()).extracting(MessageDtos.MessageView::seq).containsExactly(4L, 5L);
        assertThat(page.nextBeforeSeq()).isEqualTo(4L);
    }

    @Test
    void messagesRequiresPairCursor() {
        assertThatThrownBy(() -> service.list(1L, Instant.now(), null, 10))
                .isInstanceOf(V2ApiException.class)
                .satisfies(e -> assertThat(((V2ApiException) e).getStatus()).isEqualTo(400));
    }

    private OmConversation conversation(String id, Long userId, ConversationStatus status) {
        OmConversation conversation = new OmConversation();
        conversation.setId(id);
        conversation.setUserId(userId);
        conversation.setTitle("新会话");
        conversation.setStatus(status);
        conversation.setNextSeq(1L);
        conversation.setSummaryThroughSeq(0L);
        conversation.setSummaryVersion(0L);
        conversation.setCreatedAt(Instant.parse("2026-11-19T06:00:00Z"));
        conversation.setUpdatedAt(Instant.parse("2026-11-19T06:00:00Z"));
        return conversation;
    }

    private OmMessage message(String id, long seq) {
        OmMessage message = new OmMessage();
        message.setId(id);
        message.setConversationId(CONVERSATION_ID);
        message.setRequestId("req-" + seq);
        message.setSeq(seq);
        message.setRole(MessageRole.USER);
        message.setText("text");
        message.setPayloadVersion((short) 1);
        message.setGenerationState(MessageGenerationState.COMPLETED);
        message.setCreatedAt(Instant.parse("2026-11-19T06:00:00Z"));
        return message;
    }
}
