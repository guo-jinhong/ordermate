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

import java.time.Instant;

/**
 * 稳定槽位：slot 为组内 1—3 的展示顺序，换荐不改变 option.id 与原策略。
 * revision 只随该套成功发布新版或显式重置排除递增。
 */
@Entity
@Table(name = "om_plan_options")
@Getter
@Setter
@NoArgsConstructor
public class OmPlanOption {

    @Id
    @Column(name = "id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String id;

    @Column(name = "group_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String groupId;

    @Column(name = "task_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String taskId;

    @Column(name = "slot_no", nullable = false)
    private int slotNo;

    /** 策略在槽位创建时固定，换荐不回退证据来源。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "strategy", nullable = false, length = 16)
    private OptionStrategy strategy;

    @Column(name = "revision", nullable = false)
    private int revision;

    /** 该套最近发布的不可变方案，不表示用户已选。 */
    @Column(name = "current_plan_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String currentPlanId;

    @Column(name = "combination_hash", nullable = false, length = 64, columnDefinition = "char(64)")
    private String combinationHash;

    @Column(name = "display_name", nullable = false, length = 80)
    private String displayName;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name="exclusion_state", columnDefinition="json")
    private java.util.Map<String,Object> exclusionState;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private PlanOptionStatus status;

    @Column(name = "invalidation_code", length = 64)
    private String invalidationCode;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "invalidated_at", columnDefinition = "datetime(6)")
    private Instant invalidatedAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "created_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "updated_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant updatedAt;
}
