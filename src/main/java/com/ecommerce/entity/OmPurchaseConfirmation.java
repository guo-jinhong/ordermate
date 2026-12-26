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
 * 确认快照。创建、批准与结果核实由 C 批实现；
 * 本批只在改需求、取消任务和归档时把 PENDING 快照置为失效或取消。
 */
@Entity
@Table(name = "om_purchase_confirmations")
@Getter
@Setter
@NoArgsConstructor
public class OmPurchaseConfirmation {

    @Id
    @Column(name = "id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String id;

    @Column(name = "token", nullable = false, length = 64, columnDefinition = "char(64)")
    private String token;

    @Column(name = "task_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String taskId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "plan_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String planId;

    /** 所属槽位与修订：批准时核验用户仍选中同一套、且该套未发布新版。 */
    @Column(name = "option_id", length = 36, columnDefinition = "char(36)")
    private String optionId;

    @Column(name = "option_revision")
    private Integer optionRevision;

    @Column(name = "bound_task_version", nullable = false)
    private Long boundTaskVersion;

    @Column(name = "bound_requirements_version", nullable = false)
    private Long boundRequirementsVersion;

    @Column(name = "bound_selection_version", nullable = false)
    private Long boundSelectionVersion;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private ConfirmationStatus status;

    @Column(name = "address_id", nullable = false)
    private Long addressId;

    @Column(name = "address_hash", nullable = false, length = 64, columnDefinition = "char(64)")
    private String addressHash;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "address_snapshot", nullable = false, columnDefinition = "json")
    private Map<String, Object> addressSnapshot;

    @Column(name = "payment_method", nullable = false, length = 32)
    private String paymentMethod;

    @Column(name = "remark", length = 500)
    private String remark;

    @Column(name = "snapshot_hash", nullable = false, length = 64, columnDefinition = "char(64)")
    private String snapshotHash;

    @Column(name = "total_amount", nullable = false, precision = 10, scale = 2)
    private BigDecimal totalAmount;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "expires_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant expiresAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "decided_at", columnDefinition = "datetime(6)")
    private Instant decidedAt;

    @Column(name = "order_id")
    private Long orderId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "result_payload", columnDefinition = "json")
    private Map<String, Object> resultPayload;

    @Column(name = "error_code", length = 64)
    private String errorCode;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "created_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;
}
