-- 任务订单数量类型补 ROD_OUTPUT（铜杆订单直接排产）。
--
-- 背景：V20 曾有两个同号文件（meter reading 与 manual inventory movements），
-- Flyway 因同版本冲突拒绝加载，其中 manual 那份从未被应用、也从未进入迁移历史，
-- 于是「给 ck_p2_task_order_kind 放行 ROD_OUTPUT」这条修改一直没落库。
-- 后果：铜杆订单（如 111 / Φ8）点「确认生成正式计划」时，写 p2_task_order
-- quantity_kind='ROD_OUTPUT' 触发 CHECK 失败，被统一映射成
-- 「数据库连接或读取失败」，看起来像数据库连不上，实际是约束拦住了。
--
-- manual 那份里的另一段（重建 ck_p2_movement_delta 放行手工出入库）已由 V26 完整覆盖，
-- 且 V26 之后还多了 REJECT_RETURN；这里不再重放，否则会把 V26 的结果退回旧版。
--
-- 幂等：约束已含 ROD_OUTPUT 就跳过，便于在已手工补过的库上重放。

SET @has_rod_output := (SELECT COUNT(*) FROM information_schema.CHECK_CONSTRAINTS
                         WHERE CONSTRAINT_SCHEMA = DATABASE()
                           AND CONSTRAINT_NAME = 'ck_p2_task_order_kind'
                           AND CHECK_CLAUSE LIKE '%ROD_OUTPUT%');
SET @c_exists := (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
                   WHERE CONSTRAINT_SCHEMA = DATABASE() AND TABLE_NAME = 'p2_task_order'
                     AND CONSTRAINT_NAME = 'ck_p2_task_order_kind');
SET @body := 'quantity_kind IN (''ROD_DEMAND'', ''WIRE_OUTPUT'', ''ROD_OUTPUT'')';
SET @ddl := CASE
    WHEN @has_rod_output > 0 THEN 'DO 0'
    WHEN @c_exists > 0 THEN CONCAT('ALTER TABLE p2_task_order DROP CHECK ck_p2_task_order_kind, ADD CONSTRAINT ck_p2_task_order_kind CHECK (', @body, ')')
    ELSE CONCAT('ALTER TABLE p2_task_order ADD CONSTRAINT ck_p2_task_order_kind CHECK (', @body, ')')
END;
PREPARE migrate_stmt FROM @ddl; EXECUTE migrate_stmt; DEALLOCATE PREPARE migrate_stmt;
