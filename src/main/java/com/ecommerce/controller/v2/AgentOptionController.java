package com.ecommerce.controller.v2;

import com.ecommerce.dto.ApiResponse;
import com.ecommerce.dto.v2.OptionDtos;
import com.ecommerce.service.v2.OptionGroupService;
import com.ecommerce.service.v2.OptionOperationService;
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

/**
 * 多候选接口：激活、恢复读取、初组发布、显式选择与共同需求更新。
 *
 * 生成类写入口必须带有效 run；select 允许用户直接操作，但只要出现 run 头就必须完整有效。
 * 本批不开放换荐、排除项等第二批接口。
 */
@Tag(name = "Agent v2 Options", description = "多候选方案接口")
@RestController
@RequiredArgsConstructor
public class AgentOptionController {

    private final OptionGroupService optionGroupService;
    private final OptionOperationService operations;
    private final com.ecommerce.service.v2.ReplacementPublicationService replacement;

    @Operation(summary = "显式激活 MULTI 推荐模式（仅 LEGACY→MULTI）")
    @PostMapping("/v2/agent/tasks/{taskId}/multi-mode")
    public ApiResponse<OptionDtos.OperationResponse<OptionDtos.OptionsView>> activate(
            Authentication authentication,
            @PathVariable String taskId,
            @RequestHeader(value = "X-Agent-Run-Id", required = false) String runId,
            @RequestHeader(value = "X-Agent-Run-Owner", required = false) String runOwner,
            @Valid @RequestBody OptionDtos.ActivateRequest request) {
        return ApiResponse.success(operations.activate(userId(authentication), taskId, request,
                runId, runOwner));
    }

    @Operation(summary = "恢复读取候选组、当前选择与活动确认摘要")
    @GetMapping("/v2/agent/tasks/{taskId}/options")
    public ApiResponse<OptionDtos.OptionsView> options(Authentication authentication,
                                                       @PathVariable String taskId) {
        return ApiResponse.success(optionGroupService.read(userId(authentication), taskId));
    }

    @Operation(summary = "发布 1—3 套候选（保存不等于选中）")
    @PostMapping("/v2/agent/tasks/{taskId}/option-groups")
    public ApiResponse<OptionDtos.OperationResponse<OptionDtos.OptionsView>> publish(
            Authentication authentication,
            @PathVariable String taskId,
            @RequestHeader(value = "X-Agent-Run-Id", required = false) String runId,
            @RequestHeader(value = "X-Agent-Run-Owner", required = false) String runOwner,
            @Valid @RequestBody OptionDtos.GroupCreateRequest request) {
        return ApiResponse.success(operations.publish(userId(authentication), taskId, request,
                runId, runOwner));
    }

    @Operation(summary = "用户显式选中某套当前方案")
    @PostMapping("/v2/agent/tasks/{taskId}/options/{optionId}/select")
    public ApiResponse<OptionDtos.OperationResponse<OptionDtos.OptionsView>> select(
            Authentication authentication,
            @PathVariable String taskId,
            @PathVariable String optionId,
            @RequestHeader(value = "X-Agent-Run-Id", required = false) String runId,
            @RequestHeader(value = "X-Agent-Run-Owner", required = false) String runOwner,
            @Valid @RequestBody OptionDtos.SelectRequest request) {
        return ApiResponse.success(operations.select(userId(authentication), taskId, optionId,
                request, runId, runOwner));
    }

    @Operation(summary = "共同需求整体替换（旧组与选择失效）")
    @PatchMapping("/v2/agent/tasks/{taskId}/requirements")
    public ApiResponse<OptionDtos.OperationResponse<OptionDtos.OptionsView>> updateRequirements(
            Authentication authentication,
            @PathVariable String taskId,
            @RequestHeader(value = "X-Agent-Run-Id", required = false) String runId,
            @RequestHeader(value = "X-Agent-Run-Owner", required = false) String runOwner,
            @Valid @RequestBody OptionDtos.RequirementsUpdateRequest request) {
        return ApiResponse.success(operations.updateRequirements(userId(authentication), taskId,
                request, runId, runOwner));
    }

    @PostMapping("/v2/agent/tasks/{taskId}/options/{optionId}/replacements")
    public ApiResponse<OptionDtos.OperationResponse<OptionDtos.OptionsView>> replace(
            Authentication authentication,@PathVariable String taskId,@PathVariable String optionId,
            @RequestHeader(value="X-Agent-Run-Id",required=false) String run,
            @RequestHeader(value="X-Agent-Run-Owner",required=false) String owner,
            @Valid @RequestBody OptionDtos.ReplacementRequest request) {
        return ApiResponse.success(replacement.replace(userId(authentication),taskId,optionId,request,run,owner));
    }
    @PostMapping("/v2/agent/tasks/{taskId}/options/{optionId}/reset-exclusions")
    public ApiResponse<OptionDtos.OperationResponse<OptionDtos.OptionsView>> reset(
            Authentication authentication,@PathVariable String taskId,@PathVariable String optionId,
            @RequestHeader(value="X-Agent-Run-Id",required=false) String run,
            @RequestHeader(value="X-Agent-Run-Owner",required=false) String owner,
            @Valid @RequestBody OptionDtos.ResetExclusionsRequest request) {
        return ApiResponse.success(replacement.reset(userId(authentication),taskId,optionId,request,run,owner));
    }

    private Long userId(Authentication authentication) {
        return (Long) authentication.getPrincipal();
    }
}
