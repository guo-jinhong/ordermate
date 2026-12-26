package com.ecommerce.entity;

/** 槽位策略：第一批只有 BUDGET 有可用证据，LEGACY 原槽位不冒称具体策略。 */
public enum OptionStrategy {
    LEGACY,
    BUDGET,
    NEWEST,
    POPULAR
}
