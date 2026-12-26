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

ALTER TABLE om_plan_options ADD COLUMN exclusion_state JSON NULL;

CREATE TABLE om_metric_refresh_lock(id INT NOT NULL PRIMARY KEY) ENGINE=InnoDB;
INSERT INTO om_metric_refresh_lock VALUES(1);
CREATE INDEX idx_om_order_metric_paid ON orders(payment_status,status,paid_at,id);
CREATE INDEX idx_om_product_sale_price ON products(category_id,status,price,id);
