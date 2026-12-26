package com.ecommerce.service.v2;

import com.ecommerce.entity.OmConversation;
import com.ecommerce.exception.V2ApiException;
import com.ecommerce.util.V2Hashes;

import java.time.Instant;

/**
 * 任务与方案的写入口保护：
 * Agent 新写入始终要求有效 run，空闲也不能放行迟到回写。
 * 无 run 头的明确取消动作通过独立入口处理。
 */
final class RunLeaseGuard {

    private RunLeaseGuard() {
    }

    static void requireWritable(OmConversation conversation, String runId, String runOwner) {
        if (runId == null || runId.isBlank() || runOwner == null || runOwner.isBlank()) {
            throw V2ApiException.conflict("RUN_LEASE_LOST", "生成租期已失效，请重新开始一轮生成");
        }
        Instant now = V2Validation.now();
        boolean matches = runId.equals(conversation.getActiveRunId())
                && V2Hashes.constantTimeEquals(V2Hashes.sha256Hex(runOwner), conversation.getRunOwnerHash())
                && conversation.getRunLeaseExpiresAt() != null
                && conversation.getRunLeaseExpiresAt().isAfter(now);
        if (!matches) {
            throw V2ApiException.conflict("RUN_LEASE_LOST", "生成租期已失效，请重新开始一轮生成");
        }
    }

    static void requireCancellation(OmConversation conversation, String runId, String runOwner) {
        // 用户按钮无需生成租期；携带任一 run 头时仍按 Agent 写入校验，不能用旧头降级为直接动作。
        if (runId != null || runOwner != null) {
            requireWritable(conversation, runId, runOwner);
        }
    }

    /**
     * 用户可直接操作的写入口（如选择方案）：完全不带 run 头时放行；
     * 只要出现任一 run 头，就必须完整且有效，不能拿残缺或过期的头冒充 Agent 写入。
     */
    static void requireMaybeDirect(OmConversation conversation, String runId, String runOwner) {
        if (runId != null || runOwner != null) {
            requireWritable(conversation, runId, runOwner);
        }
    }
}
