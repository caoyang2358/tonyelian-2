-- 单价从「物料类型」细化到「具体物料（含规格）」。
--
-- 原因：铜丝会按规格分成 Φ2.0、Φ2.6 等多件物料，而原表一条 FINISHED_WIRE 价
-- 会被所有规格共用——新增一个规格会直接拿到另一个规格的价，规格越多错得越明显。
-- 价格必须挂在 material_id 上，一件物料一条价。
--
-- 铜市场参考价（纯铜基准）不是物料，material_id 留 NULL 表示「只作估值基准，
-- 不对应任何库存行」。它仍然留在这张表里，因为它是价格的来源，不是库存；
-- 但不能让它冒充一件物料出现在库存清单上。
--
-- 唯一键改用 scope_key：基准价归 0，物料价归自己的 material_id。这样
-- 「同一天同主体只能有一条当前价」仍然成立，而基准价不会因为 material_id 为 NULL
-- 被 MySQL 当成互不相同的值、允许同一天录多条。
-- 分两句：生成列的表达式只能引用语句执行时已存在的列，
-- 和新增列写进同一条 ALTER 时 MySQL 会报「未知列」。
ALTER TABLE p2_material_price
    ADD COLUMN material_id BIGINT NULL
        COMMENT '实体物料 ID；NULL 表示纯铜基准价，不对应任何库存物料'
        AFTER material_type;

ALTER TABLE p2_material_price
    ADD COLUMN scope_key BIGINT
        GENERATED ALWAYS AS (COALESCE(material_id, 0)) STORED
        COMMENT '唯一键用：基准价归 0，物料价归 material_id';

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

-- 形状约束：基准价与物料价不能互相冒充。
-- 基准价必须没有物料、类型为 COPPER_RAW；物料价必须有物料、类型不是 COPPER_RAW。
-- 少了这条，一条 material_id 为空的铜杆价会被当成基准价参与全库估值。
ALTER TABLE p2_material_price
    ADD CONSTRAINT ck_p2_material_price_shape CHECK (
        (material_id IS NULL AND material_type = 'COPPER_RAW')
        OR (material_id IS NOT NULL AND material_id > 0 AND material_type <> 'COPPER_RAW'));
