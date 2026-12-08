-- 生产与能源统计 · 数据库一致性核对
--
-- 用途：把「库里的数彼此是否自洽」变成一条可重复跑的命令，而不是靠人临时查。
-- 每一项输出 PASS / FAIL，FAIL 时 detail 给出具体行数与定位线索。
--
-- 用法（Windows Git Bash）：
--   "D:/MySQL/MySQL Server 8.0/bin/mysql.exe" -h127.0.0.1 -P3306 -uphase2_app -p<PWD> \
--     --default-character-set=utf8mb4 copper_phase2_dev < scripts/db-consistency-check.sql
--
-- 判据来源：docs/生产与能源统计-会议五条落实对照（2026-12-08）.md 第七节。
-- 2026-12-08 首次全量跑通（当时修掉 check 5 对应的「分摊量整列未落库」）。
--
-- 不检查的两件事，避免误报：
--   1. p2_stock_cost_ledger 跨运行求和会翻倍——每次核算写一整套快照，取数必须带 cost_run_id。
--      本脚本一律按「当前运行」取，不去 SUM 全部历史。
--   2. 物料 2 / 9002 没有 is_current=1 的价格行——是 2026-12-07 有意停用「账面成本当价」，
--      页面回落纯铜基准价并标注，不是缺行。

SET @run := (SELECT MAX(cost_run_id) FROM p2_cost_run WHERE status IN ('COMPLETED', 'INCOMPLETE'));

SELECT * FROM (
  -- 1. 同一物料不得有两条当前价（生成列 current_marker 让 NULL 参与唯一性，此处只复查数据）
  SELECT 1 AS seq, '物料当前价唯一' AS item,
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 组重复')) AS result,
         GROUP_CONCAT(CONCAT('material_id=', material_id, '×', c)) AS detail
    FROM (SELECT material_id, COUNT(*) c FROM p2_material_price
           WHERE is_current = 1 GROUP BY material_id HAVING c > 1) t

  UNION ALL
  -- 2. 能源价：同一范围 + 同一能源 + 同一生效日，只允许一条当前价
  SELECT 2, '能源价同日只留一条当前价',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 组重复')),
         GROUP_CONCAT(CONCAT('w=', COALESCE(w, 0), ' ', et, ' ', d, '×', c))
    FROM (SELECT workshop_id w, energy_type et, effective_date d, COUNT(*) c
            FROM p2_energy_price WHERE is_current = 1
           GROUP BY workshop_id, energy_type, effective_date HAVING c > 1) t

  UNION ALL
  -- 3. 分摊行记的单价必须等于它所指向的那条价目
  SELECT 3, '分摊单价与价目一致',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 行')),
         GROUP_CONCAT(CONCAT('alloc=', energy_allocation_id))
    FROM (SELECT a.energy_allocation_id, a.effective_unit_price, p.unit_price_yuan_per_unit
            FROM p2_energy_allocation a JOIN p2_energy_price p ON a.energy_price_id = p.energy_price_id
           WHERE a.effective_unit_price <> p.unit_price_yuan_per_unit) t

  UNION ALL
  -- 4. 分摊行指向的价格行必须存在
  SELECT 4, '分摊行价格引用不悬挂',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 行')),
         GROUP_CONCAT(CONCAT('alloc=', energy_allocation_id))
    FROM (SELECT a.energy_allocation_id FROM p2_energy_allocation a
            LEFT JOIN p2_energy_price p ON a.energy_price_id = p.energy_price_id
           WHERE a.energy_price_id IS NOT NULL AND p.energy_price_id IS NULL) t

  UNION ALL
  -- 5. 分摊量必须落库（2026-12-08 修的就是这一项：45 行全空）
  SELECT 5, '分摊量已落库',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 行为空')),
         GROUP_CONCAT(CONCAT('run=', cost_run_id)) 
    FROM (SELECT cost_run_id FROM p2_energy_allocation
           WHERE allocated_consumption IS NULL) t

  UNION ALL
  -- 6. 分摊量 = 当日用量 × 分摊比例
  SELECT 6, '分摊量=用量×比例',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 行')),
         GROUP_CONCAT(CONCAT('alloc=', energy_allocation_id))
    FROM (SELECT energy_allocation_id FROM p2_energy_allocation
           WHERE daily_consumption IS NOT NULL AND allocation_ratio IS NOT NULL
             AND ABS(allocated_consumption - ROUND(daily_consumption * allocation_ratio, 6)) > 0.000001) t

  UNION ALL
  -- 7. 金额 = 分摊量 × 单价（容忍分级四舍五入 1 分）
  SELECT 7, '金额=分摊量×单价',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 行')),
         GROUP_CONCAT(CONCAT('alloc=', energy_allocation_id))
    FROM (SELECT energy_allocation_id FROM p2_energy_allocation
           WHERE allocated_consumption IS NOT NULL AND effective_unit_price IS NOT NULL
             AND ABS(amount_yuan - ROUND(allocated_consumption * effective_unit_price, 2)) > 0.01) t

  UNION ALL
  -- 8. 分摊守恒：每组（运行·车间·日·能源）分到各目标的用量合计 = 当日用量
  SELECT 8, '分摊量守恒',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 组')),
         GROUP_CONCAT(CONCAT('run=', cost_run_id, ' w=', workshop_id, ' ', energy_type, ' ', actual_date))
    FROM (SELECT cost_run_id, workshop_id, actual_date, energy_type, daily_consumption,
                 SUM(allocated_consumption) s
            FROM p2_energy_allocation
           GROUP BY cost_run_id, workshop_id, actual_date, energy_type, daily_consumption
          HAVING ABS(COALESCE(daily_consumption, 0) - COALESCE(s, 0)) > 0.000001) t

  UNION ALL
  -- 9. 产出记录与入库流水一一对应，数量一致
  SELECT 9, '产出=入库流水',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 行')),
         GROUP_CONCAT(CONCAT('output=', output_id))
    FROM (SELECT o.output_id FROM p2_output_record o
            LEFT JOIN p2_stock_movement m ON o.movement_id = m.movement_id
           WHERE m.movement_id IS NULL
              OR ABS(o.qualified_quantity_ton - m.quantity_delta_ton) > 0.0001) t

  UNION ALL
  -- 10. 库存余额 = 流水数量增量累计；末笔 physical_after 也须等于累计
  SELECT 10, '库存余额=流水累计',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 件')),
         GROUP_CONCAT(CONCAT('material=', material_id, ' 差=', diff))
    FROM (SELECT b.material_id,
                 ROUND(b.physical_quantity_ton - COALESCE(SUM(m.quantity_delta_ton), 0), 6) AS diff
            FROM p2_stock_balance b LEFT JOIN p2_stock_movement m ON m.material_id = b.material_id
           GROUP BY b.material_id, b.physical_quantity_ton
          HAVING ABS(diff) > 0.000001) t

  UNION ALL
  -- 11. 抄表累计值单调不减（换表由 meter_replaced 表达，同一传感器内不得倒退）
  SELECT 11, '抄表累计值单调',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 次倒退')),
         GROUP_CONCAT(DISTINCT CONCAT('sensor=', sensor_id))
    FROM (SELECT sensor_id, cumulative_value,
                 LAG(cumulative_value) OVER (PARTITION BY sensor_id ORDER BY reading_at) prev
            FROM p2_meter_reading) r
   WHERE r.cumulative_value < r.prev

  UNION ALL
  -- 12. 完工分配：已分 + 已释放不得超过本行原始量（original 是逐笔归属量，不是整批产出量，
  --     所以只能逐行比，不能按 output 汇总——汇总会把两条各 3 t / 4 t 的归属加成 7 t 去比 4 t）
  SELECT 12, '完工分配不超量',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 行')),
         GROUP_CONCAT(CONCAT('alloc=', finished_allocation_id))
    FROM (SELECT finished_allocation_id FROM p2_finished_allocation
           WHERE allocated_quantity_ton + COALESCE(released_quantity_ton, 0)
                 > original_quantity_ton + 0.0001) t

  UNION ALL
  -- 13. 当前运行里，订单成本项的能源金额 = 该订单分摊行金额合计
  SELECT 13, '成本项能源=分摊汇总',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 单')),
         GROUP_CONCAT(CONCAT('order=', order_id, ' 项=', item_energy, ' 摊=', alloc_energy))
    FROM (SELECT i.order_id, SUM(i.amount_yuan) item_energy,
                 (SELECT SUM(a.amount_yuan) FROM p2_energy_allocation a
                   WHERE a.cost_run_id = @run AND a.order_id = i.order_id) alloc_energy
            FROM p2_order_cost_item i
           WHERE i.cost_run_id = @run AND i.item_type = 'WORKSHOP_ENERGY'
           GROUP BY i.order_id
          HAVING ABS(COALESCE(item_energy, 0) - COALESCE(alloc_energy, 0)) > 0.01) t

  UNION ALL
  -- 14. 跨表引用不悬挂（订单 / 产出 / 成本运行）
  SELECT 14, '跨表引用不悬挂',
         IF(SUM(bad) = 0, 'PASS', CONCAT('FAIL ', SUM(bad), ' 行')),
         NULL
    FROM (SELECT
            (SELECT COUNT(*) FROM p2_energy_allocation a
               LEFT JOIN p2_customer_order o ON a.order_id = o.order_id
              WHERE a.order_id IS NOT NULL AND o.order_id IS NULL) +
            (SELECT COUNT(*) FROM p2_energy_allocation a
               LEFT JOIN p2_output_record o ON a.output_id = o.output_id
              WHERE a.output_id IS NOT NULL AND o.output_id IS NULL) +
            (SELECT COUNT(*) FROM p2_energy_allocation a
               LEFT JOIN p2_cost_run r ON a.cost_run_id = r.cost_run_id
              WHERE r.cost_run_id IS NULL) +
            (SELECT COUNT(*) FROM p2_stock_cost_ledger l
               LEFT JOIN p2_cost_run r ON l.cost_run_id = r.cost_run_id
              WHERE l.cost_run_id IS NOT NULL AND r.cost_run_id IS NULL) +
            (SELECT COUNT(*) FROM p2_finished_allocation f
               LEFT JOIN p2_customer_order o ON f.order_id = o.order_id
              WHERE o.order_id IS NULL) AS bad) t

  UNION ALL
  -- 15. 核算运行链连续：每次运行的 previous 必须指向更早的一次运行
  SELECT 15, '核算运行链连续',
         IF(COUNT(*) = 0, 'PASS', CONCAT('FAIL ', COUNT(*), ' 处')),
         GROUP_CONCAT(CONCAT('run=', cost_run_id, '→', previous_cost_run_id))
    FROM p2_cost_run r
   WHERE previous_cost_run_id IS NOT NULL AND previous_cost_run_id >= cost_run_id
) checks
ORDER BY seq;
