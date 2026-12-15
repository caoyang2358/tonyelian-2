-- 生产记录优化：不合格品自动回库。
--
-- 1) p2_output_record 增加不合格量与本笔回库流水：不合格量与合格量同一次登记写入，
--    回库流水的 movement_id 挂在产出记录上，便于追溯「这批不合格品是从哪次称重回出来的」。
-- 2) p2_stock_movement 新增 REJECT_RETURN 类型（数量为正、不允许 CORRECTION 语义）。
--    这里重建 ck_p2_movement_delta，必须同时保留 V20 里放行的
--    PURCHASE_RECEIPT / OTHER_RECEIPT / OTHER_ISSUE，否则手工出入库会写不进流水。

ALTER TABLE p2_output_record
    ADD COLUMN rejected_quantity_ton DECIMAL(18,3) NOT NULL DEFAULT 0 AFTER qualified_quantity_ton,
    ADD COLUMN rejected_movement_id BIGINT NULL AFTER movement_id,
    ADD CONSTRAINT ck_p2_output_rejected CHECK (rejected_quantity_ton >= 0),
    ADD CONSTRAINT fk_p2_output_rejected_movement FOREIGN KEY (rejected_movement_id)
        REFERENCES p2_stock_movement (movement_id);

ALTER TABLE p2_stock_movement DROP CHECK ck_p2_movement_delta;

ALTER TABLE p2_stock_movement ADD CONSTRAINT ck_p2_movement_delta CHECK (
    (movement_type = 'OPENING' AND quantity_delta_ton >= 0 AND corrects_movement_id IS NULL)
    OR (movement_type IN ('PLATE_RECEIPT', 'PRODUCTION_RECEIPT', 'PURCHASE_RECEIPT',
            'OTHER_RECEIPT', 'REJECT_RETURN')
        AND quantity_delta_ton > 0 AND corrects_movement_id IS NULL)
    OR (movement_type IN ('PRODUCTION_ISSUE', 'DELIVERY', 'OTHER_ISSUE')
        AND quantity_delta_ton < 0 AND corrects_movement_id IS NULL)
    OR (movement_type = 'CORRECTION' AND corrects_movement_id IS NOT NULL)
);
