-- 铜丝称重先保存待核对归属意图，核对确认后才写库存预留与成品归属。
ALTER TABLE p2_output_record
    ADD COLUMN allocation_references JSON NULL AFTER input_references;

-- 多任务合并称重在同一事务内紧接写 p2_output_task_share。
-- MySQL CHECK 不能子查询校验份额，因此去掉“必须挂任务/组”的即时约束；
-- 归属关系由生产命令服务与份额表共同保证。
ALTER TABLE p2_output_record DROP CHECK ck_p2_output_facts;
ALTER TABLE p2_output_record ADD CONSTRAINT ck_p2_output_facts CHECK (
    (record_type = 'QUALIFIED_OUTPUT'
        AND material_id IS NOT NULL
        AND qualified_quantity_ton IS NOT NULL
        AND qualified_quantity_ton > 0
        AND ((review_state = 'PENDING' AND movement_id IS NULL)
             OR (review_state <> 'PENDING' AND movement_id IS NOT NULL)))
    OR (record_type = 'NO_OUTPUT' AND movement_id IS NULL
        AND qualified_quantity_ton IS NOT NULL AND qualified_quantity_ton = 0)
    OR (record_type = 'EXECUTION' AND movement_id IS NULL
        AND qualified_quantity_ton IS NULL
        AND (task_id IS NOT NULL OR production_group_id IS NOT NULL)
        AND (started_at IS NOT NULL OR stopped_at IS NOT NULL))
);
