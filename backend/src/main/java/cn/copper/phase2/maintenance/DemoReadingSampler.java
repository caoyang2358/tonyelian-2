package cn.copper.phase2.maintenance;

import cn.copper.phase2.sensor.SensorModels.RuleSnapshot;
import cn.copper.phase2.sensor.SensorRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 只在显式开启模拟的本机开发库运行。每个参数的历史、快照和事件同事务提交。 */
@Component
@ConditionalOnProperty(name = "phase2.monitoring.demo.enabled", havingValue = "true")
class DemoReadingSampler {
    private static final Logger log = LoggerFactory.getLogger(DemoReadingSampler.class);
    private final JdbcTemplate jdbc;
    private final SensorRepository sensors;
    private final AlertEventAutoTriggerService alerts;
    private final TransactionTemplate transaction;
    private long tick;
    private List<Long> eligible = List.of();

    DemoReadingSampler(JdbcTemplate jdbc, SensorRepository sensors, AlertEventAutoTriggerService alerts,
                       TransactionTemplate transaction, @Value("${phase2.environment}") String environment,
                       @Value("${spring.datasource.url}") String url) {
        if (!isLocalDemo(environment, url)) {
            throw new IllegalStateException("模拟采集仅可用于本机隔离开发库，请关闭 PHASE2_DEMO_READINGS_ENABLED");
        }
        this.jdbc = jdbc;
        this.sensors = sensors;
        this.alerts = alerts;
        this.transaction = transaction;
    }

    static boolean isLocalDemo(String environment, String url) {
        if (!"development".equals(environment) || !url.startsWith("jdbc:mysql://")) return false;
        URI db = URI.create(url.substring(5));
        return ("127.0.0.1".equals(db.getHost()) || "localhost".equals(db.getHost()))
                && db.getPath().matches("/copper_phase2_(dev|demo_test)");
    }

    @Scheduled(fixedDelayString = "${phase2.monitoring.demo.interval-ms}", initialDelay = 2000)
    void collect() {
        collectAt(AlertEventAutoTriggerService.now().withNano(0));
    }

    void collectAt(LocalDateTime now) {
        List<Long> ids = jdbc.queryForList("""
                SELECT p.parameter_id FROM dim_sensor_parameter p JOIN dim_sensor s ON p.sensor_id=s.sensor_id
                 WHERE s.data_source='DEV_DEMO_METADATA' AND s.enabled=1 AND p.enabled=1
                   AND p.data_type IN ('DECIMAL','INTEGER') ORDER BY p.parameter_id
                """, Long.class);
        // 每 12 轮只选一个参数，连续 4 轮超限，然后恢复；首轮先收集可用参数。
        long pulse = tick % 12 >= 1 && tick % 12 <= 4 && !eligible.isEmpty()
                ? eligible.get((int) ((tick / 12) % eligible.size())) : -1;
        List<Long> next = new ArrayList<>();
        for (long id : ids) {
            try {
                if (Boolean.TRUE.equals(transaction.execute(status -> sample(id, now, id == pulse)))) {
                    next.add(id);
                }
            } catch (RuntimeException ex) {
                log.warn("模拟采集回滚，参数 {}，原因 {}", id, ex.getMessage());
            }
        }
        if (tick % 12 == 0) eligible = next;
        tick++;
    }

    private record Target(long sensorId, String code, String parameter, String unit, int places,
                          long workshopId, long equipmentId) {}

    private boolean sample(long id, LocalDateTime now, boolean pulse) {
        // 与参数编辑共用行锁。已有其他来源的原始数据或最新值时，让出该参数。
        List<Target> rows = jdbc.query("""
                SELECT s.sensor_id,s.sensor_code,p.parameter_code,p.unit_code,p.decimal_places,
                       e.workshop_id,e.equipment_id
                  FROM dim_sensor_parameter p JOIN dim_sensor s ON p.sensor_id=s.sensor_id
                  JOIN dim_equipment e ON e.equipment_id=s.equipment_id
                  JOIN dim_workshop w ON w.workshop_id=e.workshop_id
                  LEFT JOIN ads_parameter_monitor m ON m.parameter_id=p.parameter_id AND m.sensor_id=s.sensor_id
                 WHERE p.parameter_id=? AND p.enabled=1 AND p.data_type IN ('DECIMAL','INTEGER')
                   AND s.data_source='DEV_DEMO_METADATA' AND s.enabled=1 AND e.enabled=1 AND w.enabled=1
                   AND s.energy_type_id IS NULL
                   AND (m.parameter_id IS NULL OR (m.latest_collect_time < ? AND EXISTS (
                       SELECT 1 FROM ods_sensor_data d WHERE d.source_system IN ('DEMO-LIVE','DEMO-SEED')
                          AND d.sensor_code=s.sensor_code AND d.parameter_code=p.parameter_code
                          AND d.collect_time=m.latest_collect_time AND d.value_num=m.latest_value)))
                   AND NOT EXISTS (SELECT 1 FROM ods_sensor_data d WHERE d.sensor_code=s.sensor_code
                          AND d.parameter_code=p.parameter_code AND d.source_system NOT IN ('DEMO-LIVE','DEMO-SEED'))
                 FOR UPDATE
                """, (rs, row) -> new Target(rs.getLong(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getInt(5), rs.getLong(6), rs.getLong(7)), id, now);
        if (rows.isEmpty()) return false;
        Target target = rows.get(0);
        DemoSignal signal = DemoSignal.forParameter(target.code(), target.parameter(), target.unit());
        if (signal == null) return false;
        RuleSnapshot rule = sensors.currentRule(id).map(SensorRepository.CurrentRule::rule).orElseGet(() -> {
            RuleSnapshot initial = signal.initialRule(target.unit());
            sensors.insertRuleVersion(id, 1, null, initial, "模拟采集初始规则，仅供演示，待现场核实", "演示采集", now);
            return initial;
        });
        var sample = signal.sample(rule, target.places(), Math.sin(tick * 0.45 + id), pulse);
        jdbc.update("""
                INSERT INTO ods_sensor_data (source_system,source_record_id,sensor_code,parameter_code,
                      collect_time,value_num,source_unit,quality_code)
                VALUES ('DEMO-LIVE',?,?,?,?,?,?,'GOOD')
                """, id + "-" + now, target.code(), target.parameter(), now, sample.value(), target.unit());
        Long recordId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("""
                INSERT INTO ads_parameter_monitor (sensor_id,parameter_id,workshop_id,equipment_id,
                    unit_code,latest_value,quality_status,limit_status,latest_collect_time,refresh_time)
                VALUES (?,?,?,?,?,?,'GOOD',?,?,?)
                ON DUPLICATE KEY UPDATE workshop_id=VALUES(workshop_id),equipment_id=VALUES(equipment_id),
                    unit_code=VALUES(unit_code),latest_value=VALUES(latest_value),latest_value_text=NULL,
                    quality_status='GOOD',limit_status=VALUES(limit_status),
                    latest_collect_time=VALUES(latest_collect_time),refresh_time=VALUES(refresh_time)
                """, target.sensorId(), id, target.workshopId(), target.equipmentId(), target.unit(),
                sample.value(), sample.status(), now, now);
        alerts.evaluate(id, sample.value(), now, recordId);
        return rule.enabled() && (rule.alarmUpper() != null || rule.alarmLower() != null);
    }
}
