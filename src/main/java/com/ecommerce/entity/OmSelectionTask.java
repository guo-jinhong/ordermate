package com.ecommerce.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/**
 * 选购任务：需求版本可更新，购买意图在本行创建时固定，
 * 改方案与确认都复用它，任务关闭后新的购买请求建立新任务。
 */
@Entity
@Table(name = "om_selection_tasks")
@Getter
@Setter
@NoArgsConstructor
public class OmSelectionTask {

    @Id
    @Column(name = "id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String id;

    @Column(name = "conversation_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String conversationId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "create_request_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String createRequestId;

    @Column(name = "create_request_hash", nullable = false, length = 64, columnDefinition = "char(64)")
    private String createRequestHash;

    @Column(name = "version", nullable = false)
    private Long version;

    /** 方案版本计数器只由数据库原子自增推进，实体不得回写，避免并发下用旧值覆盖。 */
    @Column(name = "next_plan_version", nullable = false, insertable = false, updatable = false)
    private int nextPlanVersion;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 24)
    private SelectionTaskStatus status;

    /** LEGACY 保留单方案旧语义；MULTI 使用候选组与显式选择。模式不能降级。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "recommendation_mode", nullable = false, length = 16)
    private RecommendationMode recommendationMode;

    @Column(name = "budget", precision = 10, scale = 2)
    private BigDecimal budget;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "requirements", nullable = false, columnDefinition = "json")
    private Map<String, Object> requirements;

    @Column(name = "requirements_hash", nullable = false, length = 64, columnDefinition = "char(64)")
    private String requirementsHash;

    /** 共同预算与需求整体更新时递增；同 requestId 重放不递增。初值 1。 */
    @Column(name = "requirements_version", nullable = false)
    private Long requirementsVersion;

    /** 选择变化、准备内部确认、选中方案失效、全局改需求、取消或成交时递增；仅更新未选中套不递增。 */
    @Column(name = "selection_version", nullable = false)
    private Long selectionVersion;

    @Column(name = "current_plan_id", length = 36, columnDefinition = "char(36)")
    private String currentPlanId;

    @Column(name = "option_group_id", length = 36, columnDefinition = "char(36)")
    private String optionGroupId;

    /** 与 currentPlanId 同时有值或同时为空，共同表达用户明确选择。 */
    @Column(name = "selected_option_id", length = 36, columnDefinition = "char(36)")
    private String selectedOptionId;

    @Column(name = "active_confirmation_id", length = 36, columnDefinition = "char(36)")
    private String activeConfirmationId;

    @Column(name = "purchase_intent_key", nullable = false, length = 64, columnDefinition = "char(64)")
    private String purchaseIntentKey;

    @Column(name = "order_id")
    private Long orderId;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "created_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "updated_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant updatedAt;
}
