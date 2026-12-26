-- OrderMate 2.0 多候选增量结构参考，2026-12-01。
-- 设计材料：本轮未执行；不是可直接向开发库运行的脚本。
-- DeepSeek 将 V6/V7 两段分别转为正式迁移并在唯一临时 MySQL 库验证。
-- 已执行 V1—V5 不修改。所有新增 DATETIME(6) 由应用按 UTC 写入。

-- V6：任务独立版本、候选组、槽位与幂等结果引用。
ALTER TABLE om_selection_tasks
    ADD COLUMN recommendation_mode VARCHAR(8) NOT NULL DEFAULT 'LEGACY',
    ADD COLUMN requirements_version BIGINT NOT NULL DEFAULT 1,
    ADD COLUMN selection_version BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN active_option_group_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN selected_option_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT ck_om_task_mode CHECK (recommendation_mode IN ('LEGACY', 'MULTI')),
    ADD CONSTRAINT ck_om_task_split_versions CHECK (requirements_version >= 1 AND selection_version >= 0);

CREATE TABLE om_option_groups (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    requirements_version BIGINT NOT NULL,
    requirements_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    invalidated_at DATETIME(6) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_om_group_task (id, task_id),
    UNIQUE KEY uk_om_group_requirements (task_id, requirements_version),
    CONSTRAINT fk_om_group_task FOREIGN KEY (task_id) REFERENCES om_selection_tasks(id) ON DELETE CASCADE,
    CONSTRAINT ck_om_group_version CHECK (requirements_version >= 1),
    CONSTRAINT ck_om_group_status CHECK (status IN ('ACTIVE', 'INVALIDATED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE om_plan_options (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    group_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    slot TINYINT NOT NULL,
    strategy VARCHAR(16) NOT NULL,
    revision BIGINT NOT NULL,
    current_plan_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    exclusion_state JSON NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_om_option_task (id, task_id),
    UNIQUE KEY uk_om_option_slot (group_id, slot),
    CONSTRAINT fk_om_option_group FOREIGN KEY (group_id, task_id) REFERENCES om_option_groups(id, task_id) ON DELETE CASCADE,
    CONSTRAINT ck_om_option_slot CHECK (slot BETWEEN 1 AND 3),
    CONSTRAINT ck_om_option_revision CHECK (revision >= 1),
    CONSTRAINT ck_om_option_strategy CHECK (strategy IN ('LEGACY', 'BUDGET', 'NEWEST', 'POPULAR'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE om_selection_plans
    ADD COLUMN option_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN option_revision BIGINT NULL,
    ADD COLUMN requirements_version BIGINT NULL,
    ADD COLUMN combination_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN display_combination_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN recommendation_evidence JSON NULL,
    ADD UNIQUE KEY uk_om_plan_option_revision (option_id, option_revision),
    ADD KEY idx_om_plan_option_owner (option_id, task_id),
    ADD CONSTRAINT fk_om_plan_option FOREIGN KEY (option_id, task_id) REFERENCES om_plan_options(id, task_id) ON DELETE CASCADE,
    ADD CONSTRAINT ck_om_plan_option_fields CHECK (
        (option_id IS NULL AND option_revision IS NULL)
        OR (option_id IS NOT NULL AND option_revision IS NOT NULL AND option_revision >= 1
            AND requirements_version IS NOT NULL AND requirements_version >= 1));

CREATE TABLE om_task_mutations (
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    client_request_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation_code VARCHAR(32) NOT NULL,
    request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    http_status SMALLINT NOT NULL,
    result_refs JSON NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (task_id, client_request_id),
    CONSTRAINT fk_om_mutation_task FOREIGN KEY (task_id) REFERENCES om_selection_tasks(id) ON DELETE CASCADE,
    CONSTRAINT ck_om_mutation_http CHECK (http_status BETWEEN 200 AND 499)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 先可空、回填，再改为非空，避免已有确认被默认 0 意外复活。
ALTER TABLE om_purchase_confirmations
    ADD COLUMN bound_selection_version BIGINT NULL,
    ADD COLUMN bound_requirements_version BIGINT NULL;

UPDATE om_selection_tasks SET selection_version = version;
UPDATE om_purchase_confirmations
    SET bound_selection_version = bound_task_version, bound_requirements_version = 1;
ALTER TABLE om_purchase_confirmations
    MODIFY COLUMN bound_selection_version BIGINT NOT NULL,
    MODIFY COLUMN bound_requirements_version BIGINT NOT NULL,
    ADD CONSTRAINT ck_om_confirmation_split_versions CHECK (
        bound_selection_version >= 0 AND bound_requirements_version >= 1);

-- 正式 Java/Flyway 数据迁移必须先校验每个非空 current_plan_id 确实归属于该 task。
-- 校验失败立即终止并报告，不能用下方 JOIN 漏掉异常任务后假装成功。
INSERT INTO om_option_groups (id, task_id, requirements_version, requirements_hash, status, created_at)
SELECT t.id, t.id, 1, t.requirements_hash, 'ACTIVE', t.created_at
FROM om_selection_tasks t JOIN om_selection_plans p ON p.id = t.current_plan_id AND p.task_id = t.id;

INSERT INTO om_plan_options
    (id, task_id, group_id, slot, strategy, revision, current_plan_id, exclusion_state, created_at, updated_at)
SELECT t.id, t.id, t.id, 1, 'LEGACY', 1, t.current_plan_id,
    JSON_OBJECT('combinationHashes', JSON_ARRAY(), 'itemExclusions', JSON_ARRAY()), t.created_at, t.updated_at
FROM om_selection_tasks t JOIN om_option_groups g ON g.id = t.id AND g.task_id = t.id;

UPDATE om_selection_plans p JOIN om_selection_tasks t ON t.current_plan_id = p.id AND p.task_id = t.id
SET p.option_id = t.id, p.option_revision = 1, p.requirements_version = 1;
UPDATE om_selection_tasks t JOIN om_option_groups g ON g.id = t.id AND g.task_id = t.id
SET t.active_option_group_id = g.id, t.selected_option_id = t.id;

-- combination hash 及新证据：历史为空，读取时由原快照计算 hash/标记 LEGACY，
-- 不重写 validation_snapshot、请求 hash、订单或已执行确认。
-- current_plan_id / active_option_group_id / selected_option_id 为避免循环级联不建 FK；
-- 服务在 task/group/option 锁内保证归属、组版本和指针一致，迁移与恢复测试覆盖悬空情况。

-- V7：有来源的上市资料及不可变店内销量统计。
CREATE TABLE om_product_release_facts (
    product_id BIGINT NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    release_date DATE NULL,
    source_kind VARCHAR(24) NULL,
    source_ref VARCHAR(500) NULL,
    verified_at DATETIME(6) NULL,
    PRIMARY KEY (product_id),
    KEY idx_om_release_rank (release_date, product_id),
    CONSTRAINT fk_om_release_product FOREIGN KEY (product_id) REFERENCES products(id) ON DELETE CASCADE,
    CONSTRAINT ck_om_release_version CHECK (version >= 0),
    CONSTRAINT ck_om_release_source CHECK (source_kind IS NULL OR source_kind IN ('MANUFACTURER', 'VERIFIED_DOCUMENT', 'DEMO')),
    CONSTRAINT ck_om_release_present CHECK (
        (release_date IS NULL AND source_kind IS NULL AND source_ref IS NULL AND verified_at IS NULL)
        OR (release_date IS NOT NULL AND source_kind IS NOT NULL AND source_ref IS NOT NULL AND verified_at IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE om_sales_metric_runs (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    refresh_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    data_kind VARCHAR(24) NOT NULL,
    status VARCHAR(16) NOT NULL,
    window_start DATETIME(6) NOT NULL,
    window_end DATETIME(6) NOT NULL,
    as_of DATETIME(6) NOT NULL,
    completed_at DATETIME(6) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_om_metric_refresh (refresh_key),
    KEY idx_om_metric_latest (data_kind, status, as_of, id),
    CONSTRAINT ck_om_metric_kind CHECK (data_kind IN ('DEMO', 'VERIFIED_LOCAL')),
    CONSTRAINT ck_om_metric_status CHECK (status IN ('BUILDING', 'COMPLETE')),
    CONSTRAINT ck_om_metric_window CHECK (window_start < window_end AND window_end = as_of)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE om_sales_metric_items (
    metric_run_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    product_id BIGINT NOT NULL,
    units_30d BIGINT NOT NULL,
    PRIMARY KEY (metric_run_id, product_id),
    KEY idx_om_metric_rank (metric_run_id, units_30d DESC, product_id),
    CONSTRAINT fk_om_metric_item_run FOREIGN KEY (metric_run_id) REFERENCES om_sales_metric_runs(id) ON DELETE CASCADE,
    CONSTRAINT fk_om_metric_item_product FOREIGN KEY (product_id) REFERENCES products(id) ON DELETE CASCADE,
    CONSTRAINT ck_om_metric_units CHECK (units_30d >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- COMPLETE 批次不可修改，统计不使用 products.sold_count。
-- VERIFIED_LOCAL 仅为保留枚举，本批应用不生成，不接受客户端/管理员改标。
-- 当前种子、支付及统计均处于明确 DEMO 域；真实域禁用热销直至可信来源适配完成。
-- 指标快照可在 7 天后清理，方案 JSON 已保存所用值与窗口，不对快照 run 建历史强 FK。
