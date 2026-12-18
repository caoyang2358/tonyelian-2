-- 补产闭环：计划外补产任务记录「它补的是哪条欠产任务」。
--
-- 背景：计划外补产任务和原任务各算各的实际量，补产入库后原任务差额仍在、
-- 卡片上「补产」按钮还挂着，容易重复补产、也看不出欠产已被补上。
-- 加一列 source_task_id（仅补产任务使用，普通任务为空）：
--   * 建补产任务时写入被补的原任务；
--   * 补产产出核对确认入库时，把补产的合格量作为「共享产出」挂到原任务上
--     （p2_output_task_share），原任务的已核对总量随之增加、差额归零、补产按钮消失。
-- 非补产任务列保持 NULL；幂等，列已存在则跳过。
SET @need := (SELECT COUNT(*) = 0 FROM information_schema.COLUMNS
               WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_plan_task'
                 AND COLUMN_NAME = 'source_task_id');
SET @ddl := IF(@need,
    'ALTER TABLE p2_plan_task ADD COLUMN source_task_id BIGINT NULL AFTER origin',
    'DO 0');
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;
