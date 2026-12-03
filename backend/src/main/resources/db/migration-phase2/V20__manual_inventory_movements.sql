ALTER TABLE p2_stock_movement DROP CHECK ck_p2_movement_delta,
    ADD CONSTRAINT ck_p2_movement_delta CHECK (
        (movement_type = 'OPENING' AND quantity_delta_ton >= 0 AND corrects_movement_id IS NULL)
        OR (movement_type IN ('PLATE_RECEIPT', 'PRODUCTION_RECEIPT', 'PURCHASE_RECEIPT', 'OTHER_RECEIPT')
            AND quantity_delta_ton > 0 AND corrects_movement_id IS NULL)
        OR (movement_type IN ('PRODUCTION_ISSUE', 'DELIVERY', 'OTHER_ISSUE')
            AND quantity_delta_ton < 0 AND corrects_movement_id IS NULL)
        OR (movement_type = 'CORRECTION' AND corrects_movement_id IS NOT NULL)
    );

ALTER TABLE p2_task_order DROP CHECK ck_p2_task_order_kind,
    ADD CONSTRAINT ck_p2_task_order_kind CHECK (quantity_kind IN ('ROD_DEMAND','WIRE_OUTPUT','ROD_OUTPUT'));
