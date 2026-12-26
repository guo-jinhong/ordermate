package com.ecommerce.entity;

import jakarta.persistence.Column;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Entity;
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

/** 不可变方案版本：内容保存后不再修改，被替代时只记录失效时间与原因。 */
@Entity
@Table(name = "om_selection_plans")
@Getter
@Setter
@NoArgsConstructor
public class OmSelectionPlan {

    @Id
    @Column(name = "id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String id;

    @Column(name = "task_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String taskId;

    @Column(name = "plan_version", nullable = false)
    private int planVersion;

    /** 所属稳定槽位；历史 LEGACY 方案可为空。 */
    @Column(name = "option_id", length = 36, columnDefinition = "char(36)")
    private String optionId;

    @Column(name = "option_revision")
    private Integer optionRevision;

    @Column(name = "based_on_task_version", nullable = false)
    private Long basedOnTaskVersion;

    @Column(name = "create_request_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String createRequestId;

    @Column(name = "create_request_hash", nullable = false, length = 64, columnDefinition = "char(64)")
    private String createRequestHash;

    @Column(name = "requirements_hash", nullable = false, length = 64, columnDefinition = "char(64)")
    private String requirementsHash;

    /** 发布时绑定的需求版本，用于确认准备与批准的隔离核验。 */
    @Column(name = "requirements_version", nullable = false)
    private Long requirementsVersion;

    /** 组合摘要：按商品与分配规范化后取哈希，重排商品或等价分配不改变结果。 */
    @Column(name = "combination_hash", length = 64, columnDefinition = "char(64)")
    private String combinationHash;

    /** 展示摘要：允许同一商品组合出现在不同槽位，但展示内容不得完全重复。 */
    @Column(name = "display_hash", length = 64, columnDefinition = "char(64)")
    private String displayHash;

    @Column(name = "total_amount", nullable = false, precision = 10, scale = 2)
    private BigDecimal totalAmount;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "validation_snapshot", nullable = false, columnDefinition = "json")
    private Map<String, Object> validationSnapshot;

    /** 推荐证据：第一批只保存 BUDGET 的 run / searchReport 引用，不存整库结果。 */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "recommendation_evidence", columnDefinition = "json")
    private Map<String, Object> recommendationEvidence;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "invalidated_at", columnDefinition = "datetime(6)")
    private Instant invalidatedAt;

    @Column(name = "invalidation_code", length = 64)
    private String invalidationCode;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "created_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    /** 旧 LEGACY 写入路径未显式绑定需求版本时，按迁移默认值 1 落库，避免覆盖 DDL 默认。 */
    @PrePersist
    void applyRequirementDefaults() {
        if (requirementsVersion == null) {
            requirementsVersion = 1L;
        }
    }
}
