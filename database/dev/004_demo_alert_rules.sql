-- DEVELOPMENT DEMO ONLY. Apply AFTER phase-two Flyway migrations.
-- Resolve IDs by business codes. Existing rule versions are never changed.
SET NAMES utf8mb4;
START TRANSACTION;
INSERT INTO p2_alert_rule_version
  (parameter_id, rule_version, normal_lower, normal_upper, alarm_lower, alarm_upper,
   unit_code, trigger_mode, enabled, effective_at, reason, operator_name)
SELECT p.parameter_id, 1, x.normal_lower, x.normal_upper, x.alarm_lower, x.alarm_upper,
       p.unit_code, 'IMMEDIATE', 1, NOW(3),
       '演示初始规则，待现场核实', '系统管理员'
FROM dim_sensor s
JOIN dim_sensor_parameter p ON p.sensor_id = s.sensor_id
JOIN (
  SELECT 'TEMP-001' AS sensor_code, 'temperature' AS parameter_code,
         0 AS normal_lower, 80 AS normal_upper, NULL AS alarm_lower, 95 AS alarm_upper
  UNION ALL SELECT 'TEMP-002', 'temperature', 0, 80, NULL, 95
  UNION ALL SELECT 'TEMP-003', 'temperature', 0, 80, NULL, 95
  UNION ALL SELECT 'PRESS-001', 'pressure', 0, 15, NULL, 20
  UNION ALL SELECT 'TEMP-004', 'temperature', 0, 80, NULL, 95
  UNION ALL SELECT 'LEVEL-002', 'level', 30, 80, 20, 90
  UNION ALL SELECT 'SPEED-004', 'speed', 5, 25, 3, 30
  UNION ALL SELECT 'TENSION-004', 'tension', 5, 40, 2, 50
  UNION ALL SELECT 'SPEED-005', 'speed', 5, 25, 3, 30
  UNION ALL SELECT 'TENSION-005', 'tension', 5, 40, 2, 50
) x ON x.sensor_code = s.sensor_code AND x.parameter_code = p.parameter_code
WHERE s.data_source = 'DEV_DEMO_METADATA'
  AND NOT EXISTS (SELECT 1 FROM p2_alert_rule_version r WHERE r.parameter_id = p.parameter_id);
COMMIT;
