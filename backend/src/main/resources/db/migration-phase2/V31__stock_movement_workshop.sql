-- 库存流水补车间：不合格回库记录要能直接答出「哪个车间产出的」，
-- 不必再靠 source_id 反查产出记录才知道车间。
ALTER TABLE p2_stock_movement ADD COLUMN workshop_id BIGINT NULL AFTER task_id;

UPDATE p2_stock_movement m
JOIN p2_plan_task t ON t.task_id = m.task_id
SET m.workshop_id = t.workshop_id
WHERE m.workshop_id IS NULL;

UPDATE p2_stock_movement m
JOIN p2_output_record o ON m.source_id = CONCAT('REVIEW:', o.output_id)
SET m.workshop_id = o.workshop_id
WHERE m.workshop_id IS NULL
  AND m.source_type IN ('QUALIFIED_OUTPUT', 'REJECT_RETURN', 'REJECT_CORRECTION');

CREATE INDEX idx_p2_stock_movement_workshop
    ON p2_stock_movement (workshop_id, business_date);
