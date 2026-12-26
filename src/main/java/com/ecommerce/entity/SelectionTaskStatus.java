package com.ecommerce.entity;

/** 选购任务状态，对应 om_selection_tasks 的 CHECK 约束。 */
public enum SelectionTaskStatus {
    NEEDS_INPUT,
    READY_TO_PLAN,
    PLAN_READY,
    COMPLETED,
    CANCELLED;

    public boolean isTerminal() {
        return this == COMPLETED || this == CANCELLED;
    }
}
