package com.ecommerce.controller.v2;

import com.ecommerce.dto.ApiResponse;
import com.ecommerce.dto.v2.ConfirmationDtos;
import com.ecommerce.dto.v2.OptionDtos;
import com.ecommerce.service.v2.AgentConfirmationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * v2 确认接口。准备确认属于 Agent 写入口，要求有效 run 租期；
 * 按钮决定与只读核实是用户直接动作，按用户、会话、token 归属与版本收敛。
 */
@Tag(name = "Agent v2 Confirmation", description = "确认准备、批准/放弃与结果核实")
@RestController
@RequiredArgsConstructor
public class AgentConfirmationController {

    private final AgentConfirmationService confirmationService;

    @Operation(summary = "准备确认：保存权威报价、地址快照并生成新 token")
    @PostMapping("/v2/agent/tasks/{taskId}/confirmations")
    public ApiResponse<ConfirmationDtos.ConfirmationView> prepare(
            Authentication authentication,
            @PathVariable String taskId,
            @RequestHeader(value = "X-Agent-Run-Id", required = false) String runId,
            @RequestHeader(value = "X-Agent-Run-Owner", required = false) String runOwner,
            @Valid @RequestBody ConfirmationDtos.CreateRequest request) {
        return ApiResponse.success(confirmationService
                .prepareLegacy(userId(authentication), taskId, request, runId, runOwner)
                .require());
    }

    @Operation(summary = "对已选中方案准备确认（MULTI 任务入口）")
    @PostMapping("/v2/agent/tasks/{taskId}/selected-confirmations")
    public ApiResponse<OptionDtos.OperationResponse<OptionDtos.SelectedState>> prepareSelected(
            Authentication authentication,
            @PathVariable String taskId,
            @RequestHeader(value = "X-Agent-Run-Id", required = false) String runId,
            @RequestHeader(value = "X-Agent-Run-Owner", required = false) String runOwner,
            @Valid @RequestBody OptionDtos.SelectedConfirmationRequest request) {
        return ApiResponse.success(confirmationService
                .prepareSelected(userId(authentication), taskId, request, runId, runOwner).require());
    }

    @Operation(summary = "批准或放弃确认（单事务下单并返回结果）")
    @PostMapping("/v2/agent/confirmations/{token}/decision")
    public ApiResponse<ConfirmationDtos.DecisionView> decide(
            Authentication authentication,
            @PathVariable String token,
            @Valid @RequestBody ConfirmationDtos.DecisionRequest request) {
        return ApiResponse.success(confirmationService.decide(userId(authentication), token, request)
                .require());
    }

    @Operation(summary = "按历史 confirmationId 批准或放弃确认")
    @PostMapping("/v2/agent/confirmations/id/{confirmationId}/decision")
    public ApiResponse<ConfirmationDtos.DecisionView> decideById(
            Authentication authentication,
            @PathVariable String confirmationId,
            @Valid @RequestBody ConfirmationDtos.DecisionRequest request) {
        return ApiResponse.success(confirmationService
                .decide(userId(authentication), null, confirmationId, request)
                .require());
    }

    @Operation(summary = "按原 token 或历史 confirmationId 只读核实最新已提交结果")
    @GetMapping("/v2/agent/confirmations/{token}")
    public ApiResponse<ConfirmationDtos.ResultView> result(
            Authentication authentication,
            @PathVariable String token,
            @RequestParam String conversationId) {
        return ApiResponse.success(
                confirmationService.get(userId(authentication), token, conversationId));
    }

    private Long userId(Authentication authentication) {
        return (Long) authentication.getPrincipal();
    }
}
