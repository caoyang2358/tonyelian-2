-- 计划外生产改为独立任务：任务可脱离计划存在（plan_id 为空），用 origin 区分计划内外。
ALTER TABLE p2_plan_task
    ADD COLUMN origin VARCHAR(16) NOT NULL DEFAULT 'PLANNED' AFTER sequence_no,
    MODIFY COLUMN plan_id BIGINT NULL;

CREATE INDEX idx_p2_plan_task_origin_date
    ON p2_plan_task (origin, production_date, workshop_id);
