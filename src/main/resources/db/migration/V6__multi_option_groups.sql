-- V6：多候选持久化、显式选择与确认隔离（对应详细设计第 3 节 seq 3）。
-- 1) 任务：recommendation_mode、共同需求版本、选择版本、当前组与选中槽位。
-- 2) 方案：需求/选择绑定、所属槽位、槽位内 revision、组合摘要、展示摘要与推荐证据。
-- 3) 确认：需求/选择绑定与所属槽位。
-- 4) 新表 om_option_groups（候选组）、om_plan_options（稳定槽位）、om_task_mutations（写操作幂等）。
-- 5) 存量回填：旧任务一律 LEGACY；合法 current_plan_id 建兼容组与槽位 1；
--    requirements_version/selection_version 与确认绑定按状态回填，原失效确认不复活。
--    不回算订单、token、purchase_intent_key、金额、库存与业务快照。
-- 6) 数据自检：悬空或跨任务 current_plan_id 直接失败，不自动丢弃（自检先于任何 DDL）。
-- 数据自检：悬空或跨任务 current_plan_id 必须让迁移失败并报告，而不是静默丢弃。
-- 自检放在任何 DDL 之前：MySQL DDL 无法回滚，失败时库保持 V5 且不残留半成品表。
-- 用一个临时表承载 SIGNAL：Flyway 逐语句提交，这里失败即中止 V6。
DROP TEMPORARY TABLE IF EXISTS om_v6_plan_guard;
CREATE TEMPORARY TABLE om_v6_plan_guard (
    dangling INT NOT NULL,
    cross_task INT NOT NULL,
    CHECK (dangling = 0 AND cross_task = 0)
);
INSERT INTO om_v6_plan_guard (dangling, cross_task)
SELECT (SELECT COUNT(*) FROM om_selection_tasks t
        WHERE t.current_plan_id IS NOT NULL
          AND NOT EXISTS (SELECT 1 FROM om_selection_plans p
                          WHERE p.id = t.current_plan_id AND p.task_id = t.id)),
       (SELECT COUNT(*) FROM om_selection_tasks t
        JOIN om_selection_plans p ON p.id = t.current_plan_id
        WHERE p.task_id <> t.id);
DROP TEMPORARY TABLE om_v6_plan_guard;

ALTER TABLE om_selection_tasks
    ADD COLUMN recommendation_mode VARCHAR(16) NOT NULL DEFAULT 'LEGACY' AFTER status,
    ADD COLUMN requirements_version BIGINT NOT NULL DEFAULT 1 AFTER requirements_hash,
    ADD COLUMN selection_version BIGINT NOT NULL DEFAULT 0 AFTER requirements_version,
    ADD COLUMN option_group_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL AFTER current_plan_id,
    ADD COLUMN selected_option_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL AFTER current_plan_id;

ALTER TABLE om_selection_plans
    ADD COLUMN requirements_version BIGINT NOT NULL DEFAULT 1 AFTER requirements_hash,
    ADD COLUMN option_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL AFTER plan_version,
    ADD COLUMN option_revision INT NULL AFTER option_id,
    ADD COLUMN combination_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL AFTER requirements_hash,
    ADD COLUMN display_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL AFTER combination_hash,
    ADD COLUMN recommendation_evidence JSON NULL AFTER validation_snapshot;

-- 多候选以「请求号 + 槽位/版本」登记内部发布指纹，超出 V5 的 CHAR(36) 请求号宽度。
ALTER TABLE om_selection_plans
    MODIFY COLUMN create_request_id VARCHAR(72) CHARACTER SET ascii COLLATE ascii_bin NOT NULL;

ALTER TABLE om_purchase_confirmations
    ADD COLUMN bound_requirements_version BIGINT NOT NULL DEFAULT 1 AFTER bound_task_version,
    ADD COLUMN bound_selection_version BIGINT NOT NULL DEFAULT 0 AFTER bound_requirements_version,
    ADD COLUMN option_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL AFTER plan_id,
    ADD COLUMN option_revision INT NULL AFTER option_id;

-- 候选组：同一任务同一需求版本只有一组，组内 slot 1—3。
CREATE TABLE om_option_groups (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_id BIGINT NOT NULL,
    requirements_version BIGINT NOT NULL,
    option_count INT NOT NULL,
    evidence JSON NULL,
    group_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    client_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    create_request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    invalidation_code VARCHAR(64) NULL,
    invalidated_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_om_group_task (id, task_id),
    UNIQUE KEY uk_om_group_version (task_id, requirements_version),
    UNIQUE KEY uk_om_group_request (task_id, client_request_id),
    KEY idx_om_group_task (task_id, status),
    CONSTRAINT fk_om_group_task_owner FOREIGN KEY (task_id, user_id) REFERENCES om_selection_tasks(id, user_id) ON DELETE CASCADE,
    CONSTRAINT ck_om_group_count CHECK (option_count BETWEEN 1 AND 3),
    CONSTRAINT ck_om_group_version CHECK (requirements_version >= 1),
    CONSTRAINT ck_om_group_state CHECK (status IN ('ACTIVE', 'INVALIDATED')),
    CONSTRAINT ck_om_group_invalidation CHECK ((status = 'ACTIVE' AND invalidation_code IS NULL AND invalidated_at IS NULL)
        OR (status = 'INVALIDATED' AND invalidation_code IS NOT NULL AND invalidated_at IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 稳定槽位：slot_no 组内连续 1—3，revision 只随该槽位成功发布新版递增。
CREATE TABLE om_plan_options (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    group_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    slot_no INT NOT NULL,
    revision INT NOT NULL DEFAULT 1,
    strategy VARCHAR(16) NOT NULL DEFAULT 'LEGACY',
    current_plan_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    combination_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    display_name VARCHAR(80) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    invalidation_code VARCHAR(64) NULL,
    invalidated_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_om_option_slot (group_id, slot_no),
    UNIQUE KEY uk_om_option_task (id, task_id),
    UNIQUE KEY uk_om_option_plan (current_plan_id),
    CONSTRAINT fk_om_option_group FOREIGN KEY (group_id, task_id) REFERENCES om_option_groups(id, task_id) ON DELETE CASCADE,
    CONSTRAINT ck_om_option_slot CHECK (slot_no BETWEEN 1 AND 3),
    CONSTRAINT ck_om_option_revision CHECK (revision > 0),
    CONSTRAINT ck_om_option_strategy CHECK (strategy IN ('LEGACY', 'BUDGET', 'NEWEST', 'POPULAR')),
    CONSTRAINT ck_om_option_state CHECK (status IN ('ACTIVE', 'INVALIDATED')),
    CONSTRAINT ck_om_option_invalidation CHECK ((status = 'ACTIVE' AND invalidation_code IS NULL AND invalidated_at IS NULL)
        OR (status = 'INVALIDATED' AND invalidation_code IS NOT NULL AND invalidated_at IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 写操作幂等：同 requestId 同操作同摘要返回原结果引用，不同内容返回 REQUEST_ID_CONFLICT。
-- 不保存 token、地址原文与卡片正文。
CREATE TABLE om_task_mutations (
    id BIGINT NOT NULL AUTO_INCREMENT,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    client_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    resource_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    applied_task_version BIGINT NOT NULL,
    applied_requirements_version BIGINT NOT NULL,
    applied_selection_version BIGINT NOT NULL,
    result_refs JSON NULL,
    http_status INT NOT NULL DEFAULT 200,
    error_code VARCHAR(64) NULL,
    error_message VARCHAR(500) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (id),
    UNIQUE KEY uk_om_mutation_request (task_id, client_request_id),
    CONSTRAINT fk_om_mutation_task FOREIGN KEY (task_id) REFERENCES om_selection_tasks(id) ON DELETE CASCADE,
    CONSTRAINT ck_om_mutation_versions CHECK (applied_task_version >= 0 AND applied_requirements_version >= 0
        AND applied_selection_version >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;



-- 存量回填：旧任务一律 LEGACY，保留旧 CAS 与刷新排序语义的 version 不变。
-- requirements_version 初值 1；selection_version 取原 task.version（设计第 3 节第 1 条）。
UPDATE om_selection_tasks t
SET t.recommendation_mode = 'LEGACY',
    t.requirements_version = 1,
    t.selection_version = t.version
WHERE t.recommendation_mode = 'LEGACY';

UPDATE om_selection_plans p
JOIN om_selection_tasks t ON t.id = p.task_id
SET p.requirements_version = t.requirements_version
WHERE p.requirements_version = 1;

-- 合法旧 current_plan_id：为每个 LEGACY 任务建兼容组与槽位 1，保留选择与历史恢复。
-- 组/槽位 ID 由任务 ID 与保留前缀确定，幂等且不重算方案本身。
INSERT INTO om_option_groups (id, task_id, user_id, requirements_version, option_count, group_hash,
                              client_request_id, create_request_hash, status, created_at, updated_at)
SELECT t.id,
       t.id, t.user_id, t.requirements_version, 1,
       SHA2(CONCAT('legacy-compat:', t.id, ':', t.current_plan_id), 256),
       CONCAT(SUBSTRING(t.id, 1, 8), '-0000-4000-8000-000000000000'),
       SHA2(CONCAT('legacy-compat-group:', t.id), 256),
       'ACTIVE', t.created_at, t.created_at
FROM om_selection_tasks t
JOIN om_selection_plans p ON p.id = t.current_plan_id AND p.task_id = t.id
WHERE t.recommendation_mode = 'LEGACY'
  AND t.current_plan_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM om_option_groups g WHERE g.task_id = t.id);

INSERT INTO om_plan_options (id, group_id, task_id, slot_no, revision, strategy, current_plan_id,
                             combination_hash, display_name, status, invalidation_code, invalidated_at,
                             created_at, updated_at)
SELECT t.id,
       g.id, t.id, 1, 1, 'LEGACY', t.current_plan_id,
       COALESCE(p.combination_hash, SHA2(CONCAT('legacy-plan:', p.id), 256)),
       CONCAT('方案 v', p.plan_version),
       CASE WHEN p.invalidated_at IS NULL THEN 'ACTIVE' ELSE 'INVALIDATED' END,
       CASE WHEN p.invalidated_at IS NULL THEN NULL ELSE p.invalidation_code END,
       p.invalidated_at,
       p.created_at,
       p.created_at
FROM om_selection_tasks t
JOIN om_selection_plans p ON p.id = t.current_plan_id AND p.task_id = t.id
JOIN om_option_groups g ON g.task_id = t.id
WHERE t.recommendation_mode = 'LEGACY'
  AND t.current_plan_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM om_plan_options o WHERE o.task_id = t.id);

UPDATE om_selection_tasks t
JOIN om_option_groups g ON g.task_id = t.id
JOIN om_plan_options o ON o.current_plan_id = t.current_plan_id AND o.task_id = t.id
SET t.option_group_id = g.id,
    t.selected_option_id = o.id
WHERE t.recommendation_mode = 'LEGACY'
  AND t.current_plan_id IS NOT NULL
  AND t.selected_option_id IS NULL;

-- 旧确认绑定：bound_selection_version 取原 bound_task_version，bound_requirements_version 取任务需求版本，
-- 按计划失效状态回填所属槽位，原失效确认不复活，原有效确认仍可按新绑定核验。
UPDATE om_selection_tasks t
JOIN om_selection_plans p ON p.id = t.current_plan_id AND p.task_id = t.id
SET p.option_id = (SELECT o.id FROM om_plan_options o WHERE o.current_plan_id = t.current_plan_id),
    p.option_revision = 1
WHERE t.recommendation_mode = 'LEGACY'
  AND t.current_plan_id IS NOT NULL;

UPDATE om_purchase_confirmations c
JOIN om_selection_plans p ON p.id = c.plan_id
JOIN om_selection_tasks t ON t.id = c.task_id
LEFT JOIN om_plan_options o ON o.current_plan_id = c.plan_id AND o.task_id = c.task_id
SET c.bound_requirements_version = t.requirements_version,
    c.bound_selection_version = c.bound_task_version,
    c.option_id = o.id,
    c.option_revision = o.revision
WHERE p.task_id = c.task_id;

ALTER TABLE om_purchase_confirmations
    ADD KEY idx_om_confirmation_task_state (task_id, status, bound_requirements_version, bound_selection_version);

ALTER TABLE om_selection_tasks
    ADD CONSTRAINT ck_om_task_mode CHECK (recommendation_mode IN ('LEGACY', 'MULTI')),
    -- 选择指针成对出现只约束 MULTI；LEGACY 保留旧 current_plan_id 语义（旧保存入口不写槽位）。
    ADD CONSTRAINT ck_om_task_selection_pointer CHECK (
        recommendation_mode <> 'MULTI'
        OR (current_plan_id IS NULL AND selected_option_id IS NULL)
        OR (current_plan_id IS NOT NULL AND selected_option_id IS NOT NULL)),
    ADD CONSTRAINT ck_om_task_versions CHECK (requirements_version >= 1 AND selection_version >= 0);

-- 当前方案/组/槽位是受任务锁保护的指针，不增加循环外键。

ALTER TABLE om_selection_plans
    ADD CONSTRAINT ck_om_plan_versions CHECK (requirements_version >= 1 AND (option_revision IS NULL OR option_revision > 0)),
    ADD CONSTRAINT ck_om_plan_option_pair CHECK (
        (option_id IS NULL AND option_revision IS NULL) OR (option_id IS NOT NULL AND option_revision IS NOT NULL)),
    ADD CONSTRAINT fk_om_plan_option FOREIGN KEY (option_id, task_id) REFERENCES om_plan_options(id, task_id) ON DELETE CASCADE;

ALTER TABLE om_purchase_confirmations
    ADD CONSTRAINT ck_om_confirmation_versions CHECK (
        bound_requirements_version >= 1 AND bound_selection_version >= 0);
