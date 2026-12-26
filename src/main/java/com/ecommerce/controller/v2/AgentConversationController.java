package com.ecommerce.controller.v2;

import com.ecommerce.dto.ApiResponse;
import com.ecommerce.dto.v2.ConversationDtos;
import com.ecommerce.dto.v2.MessageDtos;
import com.ecommerce.service.v2.AgentConversationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/** v2 会话与消息接口，供受信任的 Agent 服务携带用户 JWT 调用。 */
@Tag(name = "Agent v2 Conversation", description = "Agent 会话与消息接口")
@RestController
@RequestMapping("/v2/agent/conversations")
@RequiredArgsConstructor
public class AgentConversationController {

    private final AgentConversationService conversationService;

    @Operation(summary = "创建会话（clientRequestId 即会话 UUID，可重放）")
    @PostMapping
    public ApiResponse<ConversationDtos.ConversationView> create(
            Authentication authentication,
            @Valid @RequestBody ConversationDtos.CreateRequest request) {
        return ApiResponse.success(conversationService.create(userId(authentication), request));
    }

    @Operation(summary = "会话列表，updatedAt DESC、id DESC 键集分页")
    @GetMapping
    public ApiResponse<ConversationDtos.ListResponse> list(
            Authentication authentication,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant beforeUpdatedAt,
            @RequestParam(required = false) String beforeId,
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.success(conversationService.list(userId(authentication), beforeUpdatedAt, beforeId, limit));
    }

    @Operation(summary = "会话详情与摘要元数据")
    @GetMapping("/{conversationId}")
    public ApiResponse<ConversationDtos.ConversationDetailView> detail(
            Authentication authentication,
            @PathVariable String conversationId) {
        return ApiResponse.success(conversationService.detail(userId(authentication), conversationId));
    }

    @Operation(summary = "归档会话并释放生成租期")
    @PostMapping("/{conversationId}/archive")
    public ApiResponse<ConversationDtos.ConversationView> archive(
            Authentication authentication,
            @PathVariable String conversationId) {
        return ApiResponse.success(conversationService.archive(userId(authentication), conversationId));
    }

    @Operation(summary = "消息分页，先取最新一页，页内 seq 升序")
    @GetMapping("/{conversationId}/messages")
    public ApiResponse<MessageDtos.MessagePage> messages(
            Authentication authentication,
            @PathVariable String conversationId,
            @RequestParam(required = false) Long beforeSeq,
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.success(
                conversationService.messages(userId(authentication), conversationId, beforeSeq, limit));
    }

    private Long userId(Authentication authentication) {
        return (Long) authentication.getPrincipal();
    }
}
