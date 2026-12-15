-- 库存流水补车间：不合格回库记录要能直接答出「哪个车间产出的」，
-- 不必再靠 source_id 反查产出记录才知道车间。
--
-- 幂等：列与索引先判断；两条回填 UPDATE 自带 WHERE workshop_id IS NULL，
-- 重复执行不会改写已归好的值。
SET @need := (SELECT COUNT(*) = 0 FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_stock_movement'
                 AND COLUMN_NAME = 'workshop_id');
SET @ddl := IF(@need,
    'ALTER TABLE p2_stock_movement ADD COLUMN workshop_id BIGINT NULL AFTER task_id',
    'DO 0');
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;

UPDATE p2_stock_movement m
JOIN p2_plan_task t ON t.task_id = m.task_id
SET m.workshop_id = t.workshop_id
WHERE m.workshop_id IS NULL;

UPDATE p2_stock_movement m
JOIN p2_output_record o ON m.source_id = CONCAT('REVIEW:', o.output_id)
SET m.workshop_id = o.workshop_id
WHERE m.workshop_id IS NULL
  AND m.source_type IN ('QUALIFIED_OUTPUT', 'REJECT_RETURN', 'REJECT_CORRECTION');

SET @need := (SELECT COUNT(*) = 0 FROM information_schema.STATISTICS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_stock_movement'
                 AND INDEX_NAME = 'idx_p2_stock_movement_workshop');
SET @ddl := IF(@need,
    'CREATE INDEX idx_p2_stock_movement_workshop ON p2_stock_movement (workshop_id, business_date)',
    'DO 0');
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;
