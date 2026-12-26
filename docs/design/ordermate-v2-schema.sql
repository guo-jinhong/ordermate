-- OrderMate 2.0 第一层参考 DDL，2026-11-19。
-- 目标为已有 V1、V2 的 MySQL 8.0.46 数据库，仅用于设计校验。
-- 第二层按下述 V3/V4/V5 分段生成 Flyway 文件，再在隔离库验证。
-- 本文件无 USE，不在应用迁移目录中，执行目标由调用方显式指定。

-- V3__catalog_attributes.sql
ALTER TABLE categories
    ADD COLUMN attribute_schema JSON NULL,
    ADD COLUMN attribute_schema_version INT NOT NULL DEFAULT 0;
ALTER TABLE products
    ADD COLUMN attributes JSON NULL,
    ADD COLUMN attributes_version INT NOT NULL DEFAULT 0;

-- V4__conversations_and_messages.sql
-- runId 定义为对应 ASSISTANT 行的 om_messages.id。
-- active_run_id 直接指向该主键，关联时同时核验 conversation_id 和 role。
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

-- V5__selection_tasks_and_confirmations.sql
CREATE TABLE om_selection_tasks (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    conversation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_id BIGINT NOT NULL,
    create_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    create_request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    next_plan_version INT NOT NULL DEFAULT 1,
    status VARCHAR(24) NOT NULL,
    budget DECIMAL(10,2) NULL,
    requirements JSON NOT NULL,
    requirements_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    current_plan_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    active_confirmation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    purchase_intent_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    order_id BIGINT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_om_task_owner (id, user_id),
    UNIQUE KEY uk_om_task_create (conversation_id, create_request_id),
    UNIQUE KEY uk_om_task_intent (user_id, purchase_intent_key),
    UNIQUE KEY uk_om_task_order (order_id),
    KEY idx_om_task_conversation (conversation_id, created_at, id),
    CONSTRAINT fk_om_task_conversation_owner FOREIGN KEY (conversation_id, user_id) REFERENCES om_conversations(id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_om_task_order FOREIGN KEY (order_id) REFERENCES orders(id),
    CONSTRAINT ck_om_task_state CHECK (status IN ('NEEDS_INPUT', 'READY_TO_PLAN', 'PLAN_READY', 'COMPLETED', 'CANCELLED')),
    CONSTRAINT ck_om_task_budget CHECK (budget IS NULL OR budget > 0),
    CONSTRAINT ck_om_task_ready_budget CHECK (status IN ('NEEDS_INPUT', 'CANCELLED') OR budget IS NOT NULL),
    CONSTRAINT ck_om_task_completed CHECK ((status = 'COMPLETED' AND order_id IS NOT NULL) OR (status <> 'COMPLETED' AND order_id IS NULL)),
    CONSTRAINT ck_om_task_version CHECK (version >= 0 AND next_plan_version > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE om_selection_plans (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    plan_version INT NOT NULL,
    based_on_task_version BIGINT NOT NULL,
    create_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    create_request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    requirements_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    total_amount DECIMAL(10,2) NOT NULL,
    validation_snapshot JSON NOT NULL,
    invalidated_at DATETIME(6) NULL,
    invalidation_code VARCHAR(64) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_om_plan_task (id, task_id),
    UNIQUE KEY uk_om_plan_version (task_id, plan_version),
    UNIQUE KEY uk_om_plan_request (task_id, create_request_id),
    CONSTRAINT fk_om_plan_task FOREIGN KEY (task_id) REFERENCES om_selection_tasks(id) ON DELETE CASCADE,
    CONSTRAINT ck_om_plan_version CHECK (plan_version > 0 AND based_on_task_version >= 0),
    CONSTRAINT ck_om_plan_amount CHECK (total_amount > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE om_selection_plan_items (
    id BIGINT NOT NULL AUTO_INCREMENT,
    plan_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    product_id BIGINT NOT NULL,
    category_id BIGINT NOT NULL,
    product_name VARCHAR(255) NOT NULL,
    image_url VARCHAR(500) NULL,
    quantity INT NOT NULL,
    unit_price DECIMAL(10,2) NOT NULL,
    line_amount DECIMAL(10,2) NOT NULL,
    attributes_snapshot JSON NOT NULL,
    attributes_version INT NOT NULL,
    category_schema_version INT NOT NULL,
    requirement_allocations JSON NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_om_plan_product (plan_id, product_id),
    CONSTRAINT fk_om_plan_item_plan FOREIGN KEY (plan_id) REFERENCES om_selection_plans(id) ON DELETE CASCADE,
    CONSTRAINT fk_om_plan_item_product FOREIGN KEY (product_id) REFERENCES products(id),
    CONSTRAINT ck_om_plan_item_quantity CHECK (quantity BETWEEN 1 AND 99),
    CONSTRAINT ck_om_plan_item_amount CHECK (unit_price > 0 AND line_amount > 0),
    CONSTRAINT ck_om_plan_item_versions CHECK (attributes_version >= 0 AND category_schema_version >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE om_purchase_confirmations (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    token VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_id BIGINT NOT NULL,
    plan_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    bound_task_version BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    address_id BIGINT NOT NULL,
    address_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    address_snapshot JSON NOT NULL,
    payment_method VARCHAR(32) NOT NULL,
    remark VARCHAR(500) NULL,
    snapshot_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    total_amount DECIMAL(10,2) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    decided_at DATETIME(6) NULL,
    order_id BIGINT NULL,
    result_payload JSON NULL,
    error_code VARCHAR(64) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_om_confirmation_token (token),
    UNIQUE KEY uk_om_confirmation_order (order_id),
    KEY idx_om_confirmation_task (task_id, status, expires_at),
    CONSTRAINT fk_om_confirmation_task_owner FOREIGN KEY (task_id, user_id) REFERENCES om_selection_tasks(id, user_id) ON DELETE CASCADE,
    CONSTRAINT fk_om_confirmation_plan_task FOREIGN KEY (plan_id, task_id) REFERENCES om_selection_plans(id, task_id) ON DELETE CASCADE,
    CONSTRAINT fk_om_confirmation_order FOREIGN KEY (order_id) REFERENCES orders(id),
    CONSTRAINT ck_om_confirmation_state CHECK (status IN ('PENDING', 'EXECUTED', 'CANCELLED', 'EXPIRED', 'INVALIDATED', 'REJECTED')),
    CONSTRAINT ck_om_confirmation_result CHECK ((status = 'EXECUTED' AND order_id IS NOT NULL) OR (status <> 'EXECUTED' AND order_id IS NULL)),
    CONSTRAINT ck_om_confirmation_amount CHECK (total_amount > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
