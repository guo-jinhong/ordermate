package com.ecommerce.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * 写操作幂等记录：只保存规范化摘要与结果引用，
 * 不保存 token、地址原文和整张卡片。
 */
@Entity
@Table(name = "om_task_mutations")
@Getter
@Setter
@NoArgsConstructor
public class OmTaskMutation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Column(name = "task_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String taskId;

    @Column(name = "operation", nullable = false, length = 32)
    private String operation;

    @Column(name = "client_request_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String clientRequestId;

    @Column(name = "request_hash", nullable = false, length = 64, columnDefinition = "char(64)")
    private String requestHash;

    /** 原操作结果引用：方案、槽位或组 ID；不含 token 与业务正文。 */
    @Column(name = "resource_id", length = 36, columnDefinition = "char(36)")
    private String resourceId;

    @Column(name = "applied_task_version", nullable = false)
    private Long appliedTaskVersion;

    @Column(name = "applied_requirements_version", nullable = false)
    private Long appliedRequirementsVersion;

    @Column(name = "applied_selection_version", nullable = false)
    private Long appliedSelectionVersion;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "result_refs", columnDefinition = "json")
    private java.util.Map<String,Object> resultRefs;

    @Column(name = "http_status", nullable = false)
    private Integer httpStatus = 200;
    @Column(name = "error_code", length = 64)
    private String errorCode;
    @Column(name = "error_message", length = 500)
    private String errorMessage;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "created_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;
}
