-- 增加第四种可定价类型：铜原材料（COPPER_RAW）。
--
-- 原来只有铜板、铜杆、铜丝三种，铜原材料价借用铜板价（BASE_TYPE = COPPER_PLATE）。
-- 这样「铜板自己的价」与「纯铜基准价」被绑在一起：想把铜板按售价估、同时用纯铜价
-- 反算加工增值，做不到。放开约束后两者各维护各的，未单独定价的类型仍回落到
-- COPPER_RAW，回落关系由 MaterialPriceModels.BASE_TYPE 表达。
--
-- 写成可重复执行：约束已含 COPPER_RAW 时不动。这样在已手工改过的库上重放不会报
-- 「约束不存在」，从零重建时也能正常生效。
SET @has_raw := (
    SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS
     WHERE CONSTRAINT_SCHEMA = DATABASE()
       AND CONSTRAINT_NAME = 'ck_p2_material_price_type'
       AND CHECK_CLAUSE LIKE '%COPPER_RAW%'
);
SET @ddl := IF(@has_raw = 0,
    'ALTER TABLE p2_material_price DROP CHECK ck_p2_material_price_type, ADD CONSTRAINT ck_p2_material_price_type CHECK (material_type IN (''COPPER_PLATE'', ''COPPER_ROD'', ''FINISHED_WIRE'', ''COPPER_RAW''))',
    'DO 0');
PREPARE migrate_price_type FROM @ddl;
EXECUTE migrate_price_type;
DEALLOCATE PREPARE migrate_price_type;
