package com.ecommerce.controller.v2;

import com.ecommerce.dto.ApiResponse;
import com.ecommerce.dto.v2.PlanDtos;
import com.ecommerce.dto.v2.TaskDtos;
import com.ecommerce.service.v2.AgentPlanService;
import com.ecommerce.service.v2.AgentTaskService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** v2 选购任务与方案接口。写入口在会话存在活动 run 时校验租期与持有者。 */
@Tag(name = "Agent v2 Task", description = "选购任务与方案接口")
@RestController
@RequiredArgsConstructor
public class AgentTaskController {

    private final AgentTaskService taskService;
    private final AgentPlanService planService;

    @Operation(summary = "创建选购任务（同会话仅一个未终结任务）")
    @PostMapping("/v2/agent/conversations/{conversationId}/tasks")
    public ApiResponse<TaskDtos.TaskView> create(
            Authentication authentication,
            @PathVariable String conversationId,
            @RequestHeader(value = "X-Agent-Run-Id", required = false) String runId,
            @RequestHeader(value = "X-Agent-Run-Owner", required = false) String runOwner,
            @Valid @RequestBody TaskDtos.CreateRequest request) {
        return ApiResponse.success(taskService.create(userId(authentication), conversationId, request,
                runId, runOwner));
    }

    @Operation(summary = "任务详情、当前方案与活动确认状态")
    @GetMapping("/v2/agent/tasks/{taskId}")
    public ApiResponse<TaskDtos.Detail> detail(Authentication authentication, @PathVariable String taskId) {
        return ApiResponse.success(taskService.detail(userId(authentication), taskId));
    }

    @Operation(summary = "整体替换预算与需求（版本 CAS）")
    @PatchMapping("/v2/agent/tasks/{taskId}")
    public ApiResponse<TaskDtos.TaskView> update(
            Authentication authentication,
            @PathVariable String taskId,
            @RequestHeader(value = "X-Agent-Run-Id", required = false) String runId,
            @RequestHeader(value = "X-Agent-Run-Owner", required = false) String runOwner,
            @Valid @RequestBody TaskDtos.UpdateRequest request) {
        return ApiResponse.success(taskService.update(userId(authentication), taskId, request,
                runId, runOwner));
    }

    @Operation(summary = "取消任务及其待确认快照")
    @PostMapping("/v2/agent/tasks/{taskId}/cancel")
    public ApiResponse<TaskDtos.TaskView> cancel(
            Authentication authentication,
            @PathVariable String taskId,
            @RequestHeader(value = "X-Agent-Run-Id", required = false) String runId,
            @RequestHeader(value = "X-Agent-Run-Owner", required = false) String runOwner,
            @Valid @RequestBody TaskDtos.CancelRequest request) {
        return ApiResponse.success(taskService.cancel(userId(authentication), taskId, request,
                runId, runOwner));
    }

    @Operation(summary = "保存不可变方案版本（Java 重算价格、约束与预算）")
    @PostMapping("/v2/agent/tasks/{taskId}/plans")
    public ApiResponse<PlanDtos.PlanView> createPlan(
            Authentication authentication,
            @PathVariable String taskId,
            @RequestHeader(value = "X-Agent-Run-Id", required = false) String runId,
            @RequestHeader(value = "X-Agent-Run-Owner", required = false) String runOwner,
            @Valid @RequestBody PlanDtos.CreateRequest request) {
        return ApiResponse.success(planService.create(userId(authentication), taskId, request,
                runId, runOwner));
    }

    private Long userId(Authentication authentication) {
        return (Long) authentication.getPrincipal();
    }
}
