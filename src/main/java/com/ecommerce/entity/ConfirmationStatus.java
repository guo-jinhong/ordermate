package com.ecommerce.entity;

/** 确认快照状态，对应 om_purchase_confirmations 的 CHECK 约束。 */
public enum ConfirmationStatus {
    PENDING,
    EXECUTED,
    CANCELLED,
    EXPIRED,
    INVALIDATED,
    REJECTED;

    public boolean isPending() {
        return this == PENDING;
    }
}
