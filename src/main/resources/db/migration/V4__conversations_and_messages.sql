-- V4：会话与消息（对应参考 DDL 的 V4 段）。
-- runId 固定等于对应 ASSISTANT 消息主键，om_conversations.active_run_id 保存该值。
-- 时间统一为 DATETIME(6) UTC；updated_at 由服务端显式维护，不使用 ON UPDATE。
CREATE TABLE om_conversations (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_id BIGINT NOT NULL,
    title VARCHAR(100) NOT NULL DEFAULT '新会话',
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    next_seq BIGINT UNSIGNED NOT NULL DEFAULT 1,
    active_task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    active_run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    run_owner_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    run_lease_expires_at DATETIME(6) NULL,
    summary TEXT NULL,
    summary_through_seq BIGINT UNSIGNED NOT NULL DEFAULT 0,
    summary_version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    archived_at DATETIME(6) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_om_conversation_owner (id, user_id),
    KEY idx_om_conversation_list (user_id, status, updated_at, id),
    CONSTRAINT fk_om_conversation_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    CONSTRAINT ck_om_conversation_status CHECK (status IN ('ACTIVE', 'ARCHIVED')),
    CONSTRAINT ck_om_conversation_version CHECK (summary_version >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE om_messages (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    conversation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    seq BIGINT UNSIGNED NOT NULL,
    role VARCHAR(16) NOT NULL,
    text TEXT NOT NULL,
    card_payload JSON NULL,
    payload_version SMALLINT NOT NULL DEFAULT 1,
    generation_state VARCHAR(16) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_om_message_seq (conversation_id, seq),
    UNIQUE KEY uk_om_message_request_role (conversation_id, request_id, role),
    CONSTRAINT fk_om_message_conversation FOREIGN KEY (conversation_id) REFERENCES om_conversations(id) ON DELETE CASCADE,
    CONSTRAINT ck_om_message_role CHECK (role IN ('USER', 'ASSISTANT', 'SYSTEM')),
    CONSTRAINT ck_om_message_state CHECK (generation_state IN ('PENDING', 'COMPLETED', 'FAILED', 'INTERRUPTED')),
    CONSTRAINT ck_om_message_payload CHECK (payload_version > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
