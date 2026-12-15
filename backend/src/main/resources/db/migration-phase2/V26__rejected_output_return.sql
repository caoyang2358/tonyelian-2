-- 生产记录优化：不合格品自动回库。
--
-- 1) p2_output_record 增加不合格量与本笔回库流水：不合格量与合格量同一次登记写入，
--    回库流水的 movement_id 挂在产出记录上，便于追溯「这批不合格品是从哪次称重回出来的」。
-- 2) p2_stock_movement 新增 REJECT_RETURN 类型（数量为正、不允许 CORRECTION 语义）。
--    这里重建 ck_p2_movement_delta，必须同时保留 V20 里放行的
--    PURCHASE_RECEIPT / OTHER_RECEIPT / OTHER_ISSUE，否则手工出入库会写不进流水。
--
-- 本文件按「对象不存在才执行」组织：开发库曾长期靠手工补列，部分对象已提前存在，
-- 直接 ADD 会因 duplicate 中断。MySQL 的 DDL 不在事务内，Flyway 无法回滚半途失败，
-- 所以每条 DDL 先查 information_schema 再决定执行还是跳过（重放无副作用）。

-- 不合格量：与合格量同一次登记写入，默认 0 兼容历史行。
SET @need := (SELECT COUNT(*) = 0 FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_output_record'
                 AND COLUMN_NAME = 'rejected_quantity_ton');
SET @ddl := IF(@need,
    'ALTER TABLE p2_output_record ADD COLUMN rejected_quantity_ton DECIMAL(18,3) NOT NULL DEFAULT 0 AFTER qualified_quantity_ton',
    'DO 0');
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;

-- 本笔不合格品回库的流水；追溯「从哪次称重回出来的」靠它。
SET @need := (SELECT COUNT(*) = 0 FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_output_record'
                 AND COLUMN_NAME = 'rejected_movement_id');
SET @ddl := IF(@need,
    'ALTER TABLE p2_output_record ADD COLUMN rejected_movement_id BIGINT NULL AFTER movement_id',
    'DO 0');
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;

SET @need := (SELECT COUNT(*) = 0 FROM information_schema.TABLE_CONSTRAINTS
               WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_output_record'
                 AND CONSTRAINT_NAME = 'ck_p2_output_rejected');
SET @ddl := IF(@need,
    'ALTER TABLE p2_output_record ADD CONSTRAINT ck_p2_output_rejected CHECK (rejected_quantity_ton >= 0)',
    'DO 0');
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;

SET @need := (SELECT COUNT(*) = 0 FROM information_schema.TABLE_CONSTRAINTS
               WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_output_record'
                 AND CONSTRAINT_NAME = 'fk_p2_output_rejected_movement');
SET @ddl := IF(@need,
    'ALTER TABLE p2_output_record ADD CONSTRAINT fk_p2_output_rejected_movement FOREIGN KEY (rejected_movement_id) REFERENCES p2_stock_movement (movement_id)',
    'DO 0');
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;

-- 流水方向约束：放行 REJECT_RETURN（正数、无更正语义）。
-- 三种情形分开处理，避免 DROP 一个不存在的约束而中断：
--   已含 REJECT_RETURN → 跳过；约束存在但缺 → 先删后建；约束不存在 → 直接建。
SET @c_exists := (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
                   WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_stock_movement'
                     AND CONSTRAINT_NAME = 'ck_p2_movement_delta');
SET @c_has := (SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS
                WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'ck_p2_movement_delta'
                  AND CHECK_CLAUSE LIKE '%REJECT_RETURN%');
SET @body := '(movement_type = ''OPENING'' AND quantity_delta_ton >= 0 AND corrects_movement_id IS NULL)
        OR (movement_type IN (''PLATE_RECEIPT'', ''PRODUCTION_RECEIPT'', ''PURCHASE_RECEIPT'', ''OTHER_RECEIPT'', ''REJECT_RETURN'')
            AND quantity_delta_ton > 0 AND corrects_movement_id IS NULL)
        OR (movement_type IN (''PRODUCTION_ISSUE'', ''DELIVERY'', ''OTHER_ISSUE'')
            AND quantity_delta_ton < 0 AND corrects_movement_id IS NULL)
        OR (movement_type = ''CORRECTION'' AND corrects_movement_id IS NOT NULL)';
SET @ddl := CASE
    WHEN @c_has > 0 THEN 'DO 0'
    WHEN @c_exists > 0 THEN CONCAT('ALTER TABLE p2_stock_movement DROP CHECK ck_p2_movement_delta, ADD CONSTRAINT ck_p2_movement_delta CHECK (', @body, ')')
    ELSE CONCAT('ALTER TABLE p2_stock_movement ADD CONSTRAINT ck_p2_movement_delta CHECK (', @body, ')')
END;
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;
