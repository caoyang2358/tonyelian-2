-- 物料单价从「物料类型」细化到「具体物料（含规格）」。
--
-- 原因：铜丝会按规格分成 Φ2.0、Φ2.6 等多件物料，而原表一条 FINISHED_WIRE 价
-- 会被所有规格共用——新增一个规格会直接拿到另一个规格的价，规格越多错得越明显。
-- 价格必须挂在 material_id 上，一件物料一条价。
--
-- 版本号说明：本迁移原编号 V33，但本地开发库在 2026-12-14 已先应用了会 skip 空号的 V34，
-- 而 V33 从未登记，再按 V33 执行会被 Flyway 视为版本乱序而拒绝启动；空号 V33 按约定
-- 永久保留（不补号、不重用），因此顺延为 V35，语句内容与原 V33 完全一致（已按无
-- material_id 列的库整理，省去无意义的 COPPER_RAW 分支）。
--
-- 唯一键改用 scope_key：物料价归自己的 material_id，这样「同一天同物料只能有一条
-- 当前价」仍然成立。分两句：生成列的表达式只能引用语句执行时已存在的列，
-- 和新增列写进同一条 ALTER 时 MySQL 会报「未知列」。
ALTER TABLE p2_material_price
    ADD COLUMN material_id BIGINT NULL
        COMMENT '实体物料 ID'
        AFTER material_type;

ALTER TABLE p2_material_price
    ADD COLUMN scope_key BIGINT
        GENERATED ALWAYS AS (COALESCE(material_id, 0)) STORED
        COMMENT '唯一键用：物料价归 material_id';

-- 回填：只在该类型下恰好有一件启用物料时对接。多于一件说明已经分规格，
-- 光凭类型判断不出这条价属于哪个规格，宁可留 NULL 让人重新维护，也不猜。
UPDATE p2_material_price p
    JOIN (SELECT material_type, MIN(material_id) AS material_id, COUNT(*) AS n
            FROM p2_material
           WHERE enabled = 1
           GROUP BY material_type) m
      ON m.material_type = p.material_type
     AND m.n = 1
   SET p.material_id = m.material_id
 WHERE p.material_type <> 'COPPER_RAW';

-- 换键：先加后删，避免中途同名键冲突。
ALTER TABLE p2_material_price
    ADD UNIQUE KEY uk_p2_material_price_scope (scope_key, effective_date, current_marker);
ALTER TABLE p2_material_price
    DROP INDEX uk_p2_material_price_active,
    DROP INDEX ix_p2_material_price_lookup,
    ADD KEY ix_p2_material_price_lookup (scope_key, effective_date);

-- 形状约束：价格行必须对应一件具体物料（material_id > 0，且不是基准价类型）。
ALTER TABLE p2_material_price
    ADD CONSTRAINT ck_p2_material_price_shape CHECK (
        material_id IS NOT NULL AND material_id > 0 AND material_type <> 'COPPER_RAW');
