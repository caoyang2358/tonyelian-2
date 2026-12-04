-- 核对闭环配套：放宽产出记录的既有约束。
--
-- 原 ck_p2_output_facts 要求 QUALIFIED_OUTPUT 必须有 movement_id（登记即入库），
-- 与「未核对不得改变库存」冲突。改为：
--   * 待核对（review_state = 'PENDING'）：movement_id 必须为空，数量照常登记；
--   * 已核对/已作废（CONFIRMED / VOID）：保持原口径，必须有入库流水。
-- 不合格回库保持可选（核对时按「投入 − 合格」算出后才写流水）。

ALTER TABLE p2_output_record DROP CHECK ck_p2_output_facts;

ALTER TABLE p2_output_record ADD CONSTRAINT ck_p2_output_facts CHECK (
    (record_type = 'QUALIFIED_OUTPUT'
        AND material_id IS NOT NULL
        AND qualified_quantity_ton IS NOT NULL
        AND qualified_quantity_ton > 0
        AND (task_id IS NOT NULL OR production_group_id IS NOT NULL
             OR production_group_key IS NOT NULL)
        AND ((review_state = 'PENDING' AND movement_id IS NULL)
             OR (review_state <> 'PENDING' AND movement_id IS NOT NULL)))
    OR (record_type = 'NO_OUTPUT' AND movement_id IS NULL
        AND qualified_quantity_ton IS NOT NULL AND qualified_quantity_ton = 0)
    OR (record_type = 'EXECUTION' AND movement_id IS NULL
        AND qualified_quantity_ton IS NULL
        AND (task_id IS NOT NULL OR production_group_id IS NOT NULL)
        AND (started_at IS NOT NULL OR stopped_at IS NOT NULL))
);

-- 已核对且不合格量大于零的记录，必须能追到回库流水。
ALTER TABLE p2_output_record ADD CONSTRAINT ck_p2_output_rejected_movement CHECK (
    rejected_quantity_ton = 0
    OR rejected_movement_id IS NOT NULL
    OR review_state = 'PENDING'
);
