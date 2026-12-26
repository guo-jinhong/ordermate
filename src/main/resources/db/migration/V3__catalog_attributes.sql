-- V3：分类属性 schema 与商品属性扩展（对应参考 DDL 的 V3 段）。
-- 原有数据保持 NULL，版本 0 表示属性尚未建模；旧创建接口的 INSERT 依赖 DEFAULT 0。
ALTER TABLE categories
    ADD COLUMN attribute_schema JSON NULL,
    ADD COLUMN attribute_schema_version INT NOT NULL DEFAULT 0;

ALTER TABLE products
    ADD COLUMN attributes JSON NULL,
    ADD COLUMN attributes_version INT NOT NULL DEFAULT 0;
