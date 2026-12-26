package com.ecommerce.entity;

/**
 * 消息生成状态。用户消息写库即为 COMPLETED；助手占位为 PENDING，
 * 由 finish 收敛为 COMPLETED / FAILED / INTERRUPTED。
 */
public enum MessageGenerationState {
    PENDING,
    COMPLETED,
    FAILED,
    INTERRUPTED
}
