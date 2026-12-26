package com.ecommerce.entity;

/** 任务推荐模式：LEGACY 为单方案旧流程，MULTI 为候选组 + 显式选择。模式不能降级。 */
public enum RecommendationMode {
    LEGACY,
    MULTI
}
