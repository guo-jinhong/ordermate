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
 * 会话消息。seq 在会话内连续单调递增，用户消息与助手占位各占一个 seq。
 * card_payload 保存结构化卡片快照，token、地址原文与内部凭证不得写入。
 */
@Entity
@Table(name = "om_messages")
@Getter
@Setter
@NoArgsConstructor
public class OmMessage {

    @Id
    @Column(name = "id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String id;

    @Column(name = "conversation_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String conversationId;

    @Column(name = "request_id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String requestId;

    @Column(name = "request_hash", nullable = false, length = 64, columnDefinition = "char(64)")
    private String requestHash;

    @Column(name = "seq", nullable = false)
    private Long seq;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 16)
    private MessageRole role;

    @Column(name = "text", nullable = false, columnDefinition = "TEXT")
    private String text;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "card_payload", columnDefinition = "json")
    private Map<String, Object> cardPayload;

    /** 对应 SMALLINT 列，保留 DDL 的紧凑类型。 */
    @Column(name = "payload_version", nullable = false)
    private short payloadVersion;

    @Enumerated(EnumType.STRING)
    @Column(name = "generation_state", nullable = false, length = 16)
    private MessageGenerationState generationState;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "created_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "updated_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant updatedAt;
}
