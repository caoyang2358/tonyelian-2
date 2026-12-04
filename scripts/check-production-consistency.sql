-- 生产记录交付前数据一致性检查（只读，不改数据）
-- 用法：mysql --defaults-file=.local/database-admin.cnf copper_phase2_dev < scripts/check-production-consistency.sql
-- 输出：每行一项检查；violations 必须全部为 0 才可交付。
-- 口径：库存铁律「余额 = 流水合计」；产出守恒「合格 + 不合格 = 投入」；
--       核对闭环「已核对必须有入库流水，待核对不得有流水」。

SELECT '01 库存余额与流水合计不一致' AS check_name, COUNT(*) AS violations
FROM p2_stock_balance b
LEFT JOIN (SELECT material_id, SUM(quantity_delta_ton) AS movement_sum
           FROM p2_stock_movement GROUP BY material_id) m ON m.material_id = b.material_id
WHERE b.physical_quantity_ton <> COALESCE(m.movement_sum, 0)
   OR b.physical_quantity_ton < 0

UNION ALL

SELECT '02 已核对产出没有投入快照', COUNT(*)
FROM p2_output_record
WHERE record_type = 'QUALIFIED_OUTPUT' AND review_state = 'CONFIRMED'
  AND input_quantity_ton IS NULL

UNION ALL

SELECT '03 单条产出 合格+不合格 超过投入', COUNT(*)
FROM p2_output_record
WHERE record_type = 'QUALIFIED_OUTPUT' AND review_state = 'CONFIRMED'
  AND qualified_quantity_ton + rejected_quantity_ton > input_quantity_ton + 0.0001

UNION ALL

SELECT '04 车间一当日合格产出超铜板投料', COUNT(*)
FROM (SELECT o.task_id, o.actual_date, SUM(o.qualified_quantity_ton) AS qualified,
             (SELECT COALESCE(SUM(i.input_quantity_ton), 0) FROM p2_plate_input i
              WHERE i.task_id = o.task_id AND i.actual_date = o.actual_date) AS input_ton
      FROM p2_output_record o
      WHERE o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL AND o.task_id IS NOT NULL
        AND o.material_id = (SELECT material_id FROM p2_material WHERE material_code = 'COPPER-ROD-PHI8')
      GROUP BY o.task_id, o.actual_date) t
WHERE t.qualified > t.input_ton + 0.0005

UNION ALL

SELECT '05 车间二当日合格产出超领杆接收', COUNT(*)
FROM (SELECT o.task_id, o.actual_date, SUM(o.qualified_quantity_ton) AS qualified,
             (SELECT COALESCE(SUM(COALESCE(h.received_quantity_ton, h.sent_quantity_ton)), 0)
              FROM p2_rod_handover h
              WHERE h.task_id = o.task_id AND DATE(h.sent_at) = o.actual_date) AS input_ton
      FROM p2_output_record o
      WHERE o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL AND o.task_id IS NOT NULL
        AND o.material_id = (SELECT material_id FROM p2_material WHERE material_code = 'WIRE-2.6')
      GROUP BY o.task_id, o.actual_date) t
WHERE t.qualified > t.input_ton + 0.0005

UNION ALL

SELECT '06 待核对产出却已挂入库流水', COUNT(*)
FROM p2_output_record
WHERE record_type = 'QUALIFIED_OUTPUT' AND review_state = 'PENDING' AND movement_id IS NOT NULL

UNION ALL

SELECT '07 已核对产出缺少入库流水', COUNT(*)
FROM p2_output_record
WHERE record_type = 'QUALIFIED_OUTPUT' AND review_state = 'CONFIRMED' AND movement_id IS NULL

UNION ALL

SELECT '08 生产流水缺少车间归属', COUNT(*)
FROM p2_stock_movement
WHERE workshop_id IS NULL AND movement_type <> 'OPENING' AND movement_type <> 'PLATE_RECEIPT'

UNION ALL

SELECT '09 日录全状态自相矛盾', COUNT(*)
FROM p2_production_day_status
WHERE records_complete = 1
  AND (confirmed_source_revision IS NULL OR confirmed_by IS NULL OR confirmed_at IS NULL)

UNION ALL

SELECT '10 日录全状态落后于源数据修订', COUNT(*)
FROM p2_production_day_status
WHERE records_complete = 1 AND confirmed_source_revision <> source_revision

UNION ALL

SELECT '11 已核对不合格量缺回库流水', COUNT(*)
FROM p2_output_record
WHERE record_type = 'QUALIFIED_OUTPUT' AND review_state = 'CONFIRMED'
  AND rejected_quantity_ton > 0 AND rejected_movement_id IS NULL

UNION ALL

SELECT '12 不合格回库流水与产出记录不匹配', COUNT(*)
FROM p2_output_record o
JOIN p2_stock_movement m ON m.movement_id = o.rejected_movement_id
WHERE o.rejected_quantity_ton <> m.quantity_delta_ton
      + (SELECT COALESCE(SUM(c.quantity_delta_ton), 0) FROM p2_stock_movement c
         WHERE c.corrects_movement_id = m.movement_id);
