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
 * 会话聚合。runId 固定等于 active_run_id 指向的 ASSISTANT 消息主键，
 * 生成租期与持有者哈希同存本行，接管和 finish 都按本行加锁收敛。
 */
@Entity
@Table(name = "om_conversations")
@Getter
@Setter
@NoArgsConstructor
public class OmConversation {

    @Id
    @Column(name = "id", nullable = false, length = 36, columnDefinition = "char(36)")
    private String id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "title", nullable = false, length = 100)
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private ConversationStatus status;

    @Column(name = "next_seq", nullable = false)
    private Long nextSeq;

    @Column(name = "active_task_id", length = 36, columnDefinition = "char(36)")
    private String activeTaskId;

    @Column(name = "active_run_id", length = 36, columnDefinition = "char(36)")
    private String activeRunId;

    @Column(name = "run_owner_hash", length = 64, columnDefinition = "char(64)")
    private String runOwnerHash;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "run_lease_expires_at", columnDefinition = "datetime(6)")
    private Instant runLeaseExpiresAt;

    @Column(name = "summary", columnDefinition = "TEXT")
    private String summary;

    @Column(name = "summary_through_seq", nullable = false)
    private Long summaryThroughSeq;

    @Column(name = "summary_version", nullable = false)
    private Long summaryVersion;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "created_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant createdAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "updated_at", nullable = false, columnDefinition = "datetime(6)")
    private Instant updatedAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "archived_at", columnDefinition = "datetime(6)")
    private Instant archivedAt;

    public boolean isArchived() {
        return status == ConversationStatus.ARCHIVED;
    }
}
