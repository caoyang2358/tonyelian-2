-- 铜原材料单价及其历史。
--
-- 形态与 p2_energy_price 一致：改价不是覆盖一行，而是插入一条新的生效价，
-- 被更正的原行保留全部字段、只退出「当前有效」集合。原因同上——价格一旦被
-- 某次核算引用过，覆盖或删除会让那次核算无法复算，历史账就变成了推测。
--
-- 为什么不塞进 p2_energy_price：那张表的 energy_type 只允许电、水、气，
-- 放宽约束会让「能源成本」的口径里混进铜料，报表与分摊规则都得跟着改。
--
-- 为什么不建「铜价」单列表：铜杆、铜丝确实可能各有自己的结算价（含加工费）。
-- 这里按物料类型分行，未单独维护的类型在查询时回落到铜原材料价，见服务层说明。
CREATE TABLE p2_material_price (
    material_price_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    material_type VARCHAR(24) NOT NULL,
    effective_date DATE NOT NULL,
    unit_price_yuan_per_ton DECIMAL(24,10) NOT NULL,
    supersedes_price_id BIGINT NULL,
    is_current BOOLEAN NOT NULL DEFAULT TRUE,
    -- 只对当前有效行取 1，已更正的行为 NULL。配合唯一键，保证「同物料同生效日
    -- 只能有一条当前价」，而历史行不受限制。
    current_marker TINYINT GENERATED ALWAYS AS (CASE WHEN is_current THEN 1 ELSE NULL END) STORED,
    reason TEXT NULL,
    operator_name VARCHAR(100) NOT NULL,
    recorded_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    version BIGINT NOT NULL DEFAULT 0,
    UNIQUE KEY uk_p2_material_price_active (material_type, effective_date, current_marker),
    UNIQUE KEY uk_p2_material_price_superseded (supersedes_price_id),
    KEY ix_p2_material_price_lookup (material_type, effective_date),
    CONSTRAINT fk_p2_material_price_supersedes FOREIGN KEY (supersedes_price_id)
        REFERENCES p2_material_price (material_price_id),
    -- 只给含铜物料定价，避免这张表将来被当成通用物料价格表滥用。
    CONSTRAINT ck_p2_material_price_type
        CHECK (material_type IN ('COPPER_PLATE', 'COPPER_ROD', 'FINISHED_WIRE')),
    -- 铜价为零不是「便宜」，而是「没填」；这种值进入估值只会让页面显示一个假的零。
    CONSTRAINT ck_p2_material_price_value CHECK (unit_price_yuan_per_ton > 0),
    CONSTRAINT ck_p2_material_price_current CHECK (is_current IN (0, 1)),
    CONSTRAINT ck_p2_material_price_version CHECK (version >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
