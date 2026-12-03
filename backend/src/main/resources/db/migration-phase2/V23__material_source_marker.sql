-- V23：物料主数据补上「来源」标记，把「哪些是既定值、哪些是演示录入」写进库里。
--
-- 背景：库存价值页显示的物料编码里，铜板（COPPER-PLATE）与 Φ8 铜杆（COPPER-ROD-PHI8）
-- 来自 V4 迁移脚本的 INSERT，是项目初期的既定值；而 Φ2.6 铜丝（WIRE-2.6）是 2026-11-19
-- 联调时通过接口建出来的演示规格，迁移脚本与数据来源清单里都没有记录。
-- 两者在页面上长得完全一样，读的人无法区分「这个编码可靠」与「这个规格还没人确认过」。
--
-- 这里只加两列说明性字段，不改编码、不改规格：物料编码已被 11 张表按字符串引用
-- （ProductionQueryService 直接按 'COPPER-PLATE' / 'COPPER-ROD-PHI8' 查），
-- 改名会让投料、产出归属、成本流水全部对不上。
--
-- 可重复执行。

SET @has_col := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_material' AND COLUMN_NAME = 'data_source'
);
SET @sql := IF(@has_col = 0,
    'ALTER TABLE p2_material
       ADD COLUMN data_source VARCHAR(32) NOT NULL DEFAULT ''UNMARKED'' COMMENT ''来源：MIGRATION 迁移既定值 / DEV_DEMO 联调演示录入 / CONFIRMED 车间确认'' AFTER enabled,
       ADD COLUMN source_note VARCHAR(500) NULL COMMENT ''来源说明与待确认事项'' AFTER data_source,
       ADD COLUMN confirmed_by VARCHAR(100) NULL COMMENT ''确认人；非空即视为已核实'' AFTER source_note',
    'DO 0');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 铜板、Φ8 铜杆：V4 迁移脚本第 257–258 行 INSERT，编码被代码按字符串引用，属既定值。
UPDATE p2_material
SET data_source = 'MIGRATION',
    source_note = 'V4 迁移脚本建库时写入；编码被 ProductionQueryService 按字符串引用，不可改名'
WHERE material_code IN ('COPPER-PLATE', 'COPPER-ROD-PHI8');

-- Φ2.6 铜丝：迁移脚本里没有，2026-11-19 20:47 联调时通过接口建出；规格由录入人选定，
-- 与同一期前端里出现的「直径 2.6mm」写法也不一致，需车间确认后再定。
UPDATE p2_material
SET data_source = 'DEV_DEMO',
    source_note = '2026-11-19 联调时通过接口建出，非迁移脚本写入；规格由录入人选定，待车间确认'
WHERE material_code = 'WIRE-2.6' AND data_source = 'UNMARKED';

-- 名称统一成「Φ8 铜杆」「Φ2.6 铜丝」：原先「Φ8铜杆」把符号与汉字直接贴在一起，
-- 与界面上另一处写作「直径 8mm 铜杆」的写法并存，同一种物料出现三种叫法。
-- 只改显示名，不改编码与规格（规格是唯一键的一部分）。
UPDATE p2_material SET material_name = 'Φ8 铜杆'
WHERE material_code = 'COPPER-ROD-PHI8' AND material_name = 'Φ8铜杆';
UPDATE p2_material SET material_name = 'Φ2.6 铜丝'
WHERE material_code = 'WIRE-2.6' AND material_name = 'Φ2.6 铜丝';
