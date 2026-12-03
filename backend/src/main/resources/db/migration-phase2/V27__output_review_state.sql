-- 生产记录闭环：产量登记与核对确认分离。
--
-- 会议口径：生产人员登记的产量只是「待核对数据」，只有核对人员确认后才入库，
-- 并同步生产计划的执行量与完成比例；未核对的记录不得改变库存和计划完成数据。
--
-- 1) p2_output_record 增加核对状态与核对留痕：
--    review_state = PENDING（待核对，未入库存） / CONFIRMED（已核对，已入库存） / VOID（已作废）。
-- 2) 增加 input_quantity_ton：登记时快照本次产出的投入量，
--    不合格数量 = 投入量 - 合格产量，核对时按最终数量重算。
-- 3) 历史数据全部视为已核对（它们的入库流水在登记时就已写入，库存里已经算过）。

ALTER TABLE p2_output_record
    ADD COLUMN review_state VARCHAR(16) NOT NULL DEFAULT 'PENDING' AFTER rejected_quantity_ton,
    ADD COLUMN reviewed_by VARCHAR(100) NULL AFTER review_state,
    ADD COLUMN reviewed_at DATETIME(3) NULL AFTER reviewed_by,
    ADD COLUMN input_quantity_ton DECIMAL(18,3) NULL AFTER rejected_quantity_ton,
    ADD CONSTRAINT ck_p2_output_review_state
        CHECK (review_state IN ('PENDING', 'CONFIRMED', 'VOID')),
    ADD CONSTRAINT ck_p2_output_input CHECK (input_quantity_ton IS NULL OR input_quantity_ton >= 0);

-- 历史数据回填：已写入库存流水的产出，视为已核对。
UPDATE p2_output_record
SET review_state = 'CONFIRMED',
    reviewed_at = recorded_at,
    reviewed_by = operator_name
WHERE review_state = 'PENDING';

UPDATE p2_output_record SET review_state = 'VOID' WHERE voided_at IS NOT NULL;

CREATE INDEX idx_p2_output_review
    ON p2_output_record (workshop_id, actual_date, review_state);
