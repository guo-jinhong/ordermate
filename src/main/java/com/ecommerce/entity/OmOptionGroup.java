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
import java.util.Map;

/**
 * 候选组：同一任务同一需求版本只有一组，包含 1—3 个槽位。
 * ACTIVE/INVALIDATED 只描述需求是否有效，不表示用户已选。
 */
@Entity
@Table(name = "om_option_groups")
@Getter
@Setter
@NoArgsConstructor
public class OmOptionGroup {

    @Id
    @Column(name = "id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String id;

    @Column(name = "task_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String taskId;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "requirements_version", nullable = false)
    private Long requirementsVersion;

    @Column(name = "option_count", nullable = false)
    private int optionCount;

    @Column(name = "group_hash", nullable = false, length = 64, columnDefinition = "char(64)")
    private String groupHash;

    @Column(name = "client_request_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String clientRequestId;

    @Column(name = "create_request_hash", nullable = false, length = 64, columnDefinition = "char(64)")
    private String createRequestHash;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "evidence", columnDefinition = "json")
    private Map<String, Object> evidence;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private OptionGroupStatus status;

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
