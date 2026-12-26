package com.ecommerce.controller.v2;

import com.ecommerce.dto.ApiResponse;
import com.ecommerce.dto.v2.MessageDtos;
import com.ecommerce.dto.v2.RunDtos;
import com.ecommerce.dto.v2.SummaryDtos;
import com.ecommerce.service.v2.AgentRunService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** v2 生成租期与摘要接口；写入口同时校验服务身份、用户归属、runId 与持有者。 */
@Tag(name = "Agent v2 Run", description = "Agent 生成租期与摘要接口")
@RestController
@RequestMapping("/v2/agent/conversations")
@RequiredArgsConstructor
public class AgentRunController {

    private final AgentRunService runService;

    @Operation(summary = "开始 run：写用户消息与助手占位，返回租期及首次持有者")
    @PostMapping("/{conversationId}/runs")
    public ApiResponse<RunDtos.StartResponse> start(
            Authentication authentication,
            @PathVariable String conversationId,
            @Valid @RequestBody RunDtos.StartRequest request) {
        return ApiResponse.success(runService.start(userId(authentication), conversationId, request));
    }

    @Operation(summary = "结束 run：只接受 COMPLETED、FAILED、INTERRUPTED")
    @PostMapping("/{conversationId}/runs/{runId}/finish")
    public ApiResponse<MessageDtos.MessageView> finish(
            Authentication authentication,
            @PathVariable String conversationId,
            @PathVariable String runId,
            @RequestHeader(value = "X-Agent-Run-Id", required = false) String runIdHeader,
            @RequestHeader(value = "X-Agent-Run-Owner", required = false) String runOwnerHeader,
            @Valid @RequestBody RunDtos.FinishRequest request) {
        return ApiResponse.success(runService.finish(userId(authentication), conversationId, runId,
                runIdHeader, runOwnerHeader, request));
    }

    @Operation(summary = "按版本更新摘要，必须在同一 run 的 finish 之前调用")
    @PutMapping("/{conversationId}/summary")
    public ApiResponse<SummaryDtos.View> updateSummary(
            Authentication authentication,
            @PathVariable String conversationId,
            @RequestHeader(value = "X-Agent-Run-Id", required = false) String runIdHeader,
            @RequestHeader(value = "X-Agent-Run-Owner", required = false) String runOwnerHeader,
            @Valid @RequestBody SummaryDtos.UpdateRequest request) {
        return ApiResponse.success(runService.updateSummary(userId(authentication), conversationId,
                runIdHeader, runOwnerHeader, request));
    }

    private Long userId(Authentication authentication) {
        return (Long) authentication.getPrincipal();
    }
}
