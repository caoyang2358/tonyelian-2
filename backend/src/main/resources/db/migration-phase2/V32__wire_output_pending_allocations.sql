-- 铜丝称重先保存待核对归属意图，核对确认后才写库存预留与成品归属。
--
-- 幂等：列先判断；ck_p2_output_facts 只在「未含 review_state」或「仍要求任务/组」时重建。
-- 本版是最终口径（V28 那版要求必须有任务或组，这里放开），
-- 所以判断条件是「含 review_state 且不含 production_group_key」才算已完成。

SET @need := (SELECT COUNT(*) = 0 FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_output_record'
                 AND COLUMN_NAME = 'allocation_references');
SET @ddl := IF(@need,
    'ALTER TABLE p2_output_record ADD COLUMN allocation_references JSON NULL AFTER input_references',
    'DO 0');
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;

-- 多任务合并称重在同一事务内紧接写 p2_output_task_share。
-- MySQL CHECK 不能子查询校验份额，因此去掉“必须挂任务/组”的即时约束；
-- 归属关系由生产命令服务与份额表共同保证。
SET @c_exists := (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
                   WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_output_record'
                     AND CONSTRAINT_NAME = 'ck_p2_output_facts');
SET @c_done := (SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS
                 WHERE CONSTRAINT_SCHEMA = DATABASE() AND CONSTRAINT_NAME = 'ck_p2_output_facts'
                   AND CHECK_CLAUSE LIKE '%review_state%'
                   AND CHECK_CLAUSE NOT LIKE '%production_group_key%');
SET @body := '(record_type = ''QUALIFIED_OUTPUT''
        AND material_id IS NOT NULL
        AND qualified_quantity_ton IS NOT NULL
        AND qualified_quantity_ton > 0
        AND ((review_state = ''PENDING'' AND movement_id IS NULL)
             OR (review_state <> ''PENDING'' AND movement_id IS NOT NULL)))
    OR (record_type = ''NO_OUTPUT'' AND movement_id IS NULL
        AND qualified_quantity_ton IS NOT NULL AND qualified_quantity_ton = 0)
    OR (record_type = ''EXECUTION'' AND movement_id IS NULL
        AND qualified_quantity_ton IS NULL
        AND (task_id IS NOT NULL OR production_group_id IS NOT NULL)
        AND (started_at IS NOT NULL OR stopped_at IS NOT NULL))';
SET @ddl := CASE
    WHEN @c_done > 0 THEN 'DO 0'
    WHEN @c_exists > 0 THEN CONCAT('ALTER TABLE p2_output_record DROP CHECK ck_p2_output_facts, ADD CONSTRAINT ck_p2_output_facts CHECK (', @body, ')')
    ELSE CONCAT('ALTER TABLE p2_output_record ADD CONSTRAINT ck_p2_output_facts CHECK (', @body, ')')
END;
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;
