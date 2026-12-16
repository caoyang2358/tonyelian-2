-- 计划外生产改为独立任务：任务可脱离计划存在（plan_id 为空），用 origin 区分计划内外。
--
-- 幂等：列、可空性、索引分别判断。plan_id 已经是 NULL 时不重复 MODIFY
-- （重复 MODIFY 虽不报错，但会白白重建一次表）。
SET @need := (SELECT COUNT(*) = 0 FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_plan_task'
                 AND COLUMN_NAME = 'origin');
SET @ddl := IF(@need,
    'ALTER TABLE p2_plan_task ADD COLUMN origin VARCHAR(16) NOT NULL DEFAULT ''PLANNED'' AFTER sequence_no',
    'DO 0');
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;

SET @need := (SELECT COUNT(*) > 0 FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_plan_task'
                 AND COLUMN_NAME = 'plan_id' AND IS_NULLABLE = 'NO');
SET @ddl := IF(@need,
    'ALTER TABLE p2_plan_task MODIFY COLUMN plan_id BIGINT NULL',
    'DO 0');
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;

SET @need := (SELECT COUNT(*) = 0 FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_plan_task'
                 AND INDEX_NAME = 'idx_p2_plan_task_origin_date');
SET @ddl := IF(@need,
    'CREATE INDEX idx_p2_plan_task_origin_date ON p2_plan_task (origin, production_date, workshop_id)',
    'DO 0');
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;
