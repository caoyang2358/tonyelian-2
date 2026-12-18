package cn.copper.phase2.maintenance;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * 异常事件的自动触发与自动恢复（实时判定链路）。
 *
 * <p>之前的实现里事件只有"人工补录"（{@code MANUAL}）一个来源，实时判定
 * （{@code source_reference.type=REALTIME}）的链路并不存在。本服务补上这一段：
 * 读数写入后按参数当前生效的规则版本判定——超出报警阈值且该参数没有进行中的事件
 * 就新建一条 {@code ONGOING} 事件；读数回到报警范围内且存在由采集判定产生的进行中事件
 * 时，登记 {@code recovered_at} 并按「自然恢复」结束（{@code ended_at}、</p>
 *
 * <p>三条约束：</p>
 * <ul>
 *   <li>同一参数至多一条未结束事件（唯一索引 {@code uk_p2_alert_active_parameter} 兜底），
 *       持续超限只更新阈值不重复建事件；</li>
 *   <li>只有采集判定（{@code REALTIME}）产生的事件会被自动恢复；人工补录的事件不自动结束；</li>
 *   <li>维修工单不因读数恢复而自动关闭，仍走审核、维修、验收的人工流程。</li>
 * </ul>
 */
@Service
public class AlertEventAutoTriggerService {
    private static final Logger log = LoggerFactory.getLogger(AlertEventAutoTriggerService.class);

    /** 与 {@code p2_alert_event.end_reason} 的约定值一致：读数回到报警范围内即自然恢复。 */
    static final String END_REASON_RECOVERED = "RECOVERED";

    private final JdbcTemplate jdbc;

    public AlertEventAutoTriggerService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 判定结果：便于调用方与测试断言语义，不影响主流程。 */
    public enum Verdict {
        /** 读数正常且该参数没有进行中事件。 */
        NORMAL,
        /** 读数正常，已登记一条采集判定事件的自然恢复。 */
        RECOVERED,
        /** 读数超限，没有进行中事件，已新建一条。 */
        TRIGGERED,
        /** 读数超限但该参数已有进行中事件（持续异常，不重复新增）。 */
        ALREADY_ACTIVE,
        /** 参数没有可用的规则版本或阈值未配置，不判定。 */
        NO_RULE,
        /** 人工补录的事件不自动恢复。 */
        MANUAL_EVENT_KEPT
    }

    private record ActiveEvent(long eventId, String sourceType, String startedAt, boolean simulated) {}

    private record Rule(long ruleVersionId, BigDecimal normalLower, BigDecimal normalUpper,
                        BigDecimal alarmLower, BigDecimal alarmUpper, String unitCode,
                        String triggerMode) {}

    /**
     * 根据一次读数执行自动判定。
     *
     * @param parameterId 参数 ID
     * @param value       读数
     * @param observedAt  读数时间（判定时刻）
     */
    public Verdict evaluate(long parameterId, BigDecimal value, LocalDateTime observedAt) {
        return evaluate(parameterId, value, observedAt, null);
    }

    /** 模拟读数和实际采集共用判定；只有同一来源的后续读数才能自然恢复对应事件。 */
    Verdict evaluate(long parameterId, BigDecimal value, LocalDateTime observedAt, Long demoReadingId) {
        if (parameterId <= 0) {
            return Verdict.NO_RULE;
        }
        Rule rule = currentRule(parameterId);
        if (rule == null || (rule.alarmLower() == null && rule.alarmUpper() == null)) {
            return Verdict.NO_RULE;
        }
        boolean overAlarm = (rule.alarmUpper() != null && value.compareTo(rule.alarmUpper()) > 0)
                || (rule.alarmLower() != null && value.compareTo(rule.alarmLower()) < 0);

        ActiveEvent active = activeEvent(parameterId);
        if (overAlarm) {
            if (active != null) {
                return Verdict.ALREADY_ACTIVE;
            }
            return trigger(parameterId, rule, value, observedAt, demoReadingId);
        }

        // 读数回到报警范围内：只有采集判定产生的事件才按「自然恢复」结束；人工补录的不自动结束。
        if (active != null && AlertEventStates.SOURCE_REALTIME.equals(active.sourceType())
                && active.simulated() == (demoReadingId != null)) {
            recover(active, value, observedAt);
            return Verdict.RECOVERED;
        }
        if (active == null) return Verdict.NORMAL;
        return AlertEventStates.SOURCE_MANUAL.equals(active.sourceType())
                ? Verdict.MANUAL_EVENT_KEPT : Verdict.ALREADY_ACTIVE;
    }

    private Rule currentRule(long parameterId) {
        List<Rule> rows = jdbc.query("""
                SELECT rule_version_id, normal_lower, normal_upper, alarm_lower, alarm_upper,
                       unit_code, trigger_mode
                  FROM (SELECT * FROM p2_alert_rule_version
                         WHERE parameter_id = ? ORDER BY rule_version DESC LIMIT 1) latest
                 WHERE enabled = 1
                """, (rs, row) -> new Rule(
                rs.getLong("rule_version_id"),
                rs.getBigDecimal("normal_lower"), rs.getBigDecimal("normal_upper"),
                rs.getBigDecimal("alarm_lower"), rs.getBigDecimal("alarm_upper"),
                rs.getString("unit_code"), rs.getString("trigger_mode")), parameterId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private ActiveEvent activeEvent(long parameterId) {
        List<ActiveEvent> rows = jdbc.query("""
                SELECT event_id,
                       JSON_UNQUOTE(JSON_EXTRACT(source_reference, '$.type')) AS source_type,
                       JSON_UNQUOTE(JSON_EXTRACT(source_reference, '$.sourceSystem')) = 'DEMO-LIVE' AS simulated,
                       DATE_FORMAT(started_at, '%Y-%m-%dT%H:%i:%s.%f') AS started_at
                  FROM p2_alert_event
                 WHERE parameter_id = ? AND ended_at IS NULL
                """, (rs, row) -> new ActiveEvent(
                rs.getLong("event_id"),
                rs.getString("source_type"),
                rs.getString("started_at"), rs.getBoolean("simulated")), parameterId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Verdict trigger(long parameterId, Rule rule, BigDecimal value, LocalDateTime observedAt, Long demoReadingId) {
        List<long[]> refs = jdbc.query("""
                SELECT s.sensor_id, s.equipment_id
                  FROM dim_sensor_parameter p
                  JOIN dim_sensor s ON s.sensor_id = p.sensor_id
                 WHERE p.parameter_id = ?
                """, (rs, row) -> new long[]{rs.getLong("sensor_id"), rs.getLong("equipment_id")},
                parameterId);
        if (refs.isEmpty()) {
            return Verdict.NO_RULE;
        }
        long sensorId = refs.get(0)[0];
        long equipmentId = refs.get(0)[1];
        String reference = demoReadingId == null ? "{\"type\":\"REALTIME\"}"
                : "{\"type\":\"REALTIME\",\"sourceSystem\":\"DEMO-LIVE\",\"recordId\":\"" + demoReadingId + "\"}";
        try {
            jdbc.update("""
                    INSERT INTO p2_alert_event
                        (equipment_id, sensor_id, parameter_id, rule_version_id,
                         started_at, triggered_at, trigger_value, unit_code, source_reference,
                         version, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                    """, equipmentId, sensorId, parameterId, rule.ruleVersionId(),
                    Timestamp.valueOf(observedAt), Timestamp.valueOf(observedAt), value,
                    rule.unitCode(), reference, Timestamp.valueOf(observedAt));
        } catch (DuplicateKeyException raced) {
            // 并发下另一条线程已经建了同一参数的事件：唯一索引兜底，视为已存在。
            return Verdict.ALREADY_ACTIVE;
        }
        log.info("自动判定触发异常事件：parameterId={} value={} at={}", parameterId, value, observedAt);
        return Verdict.TRIGGERED;
    }

    private void recover(ActiveEvent active, BigDecimal value, LocalDateTime observedAt) {
        LocalDateTime startedAt = LocalDateTime.parse(active.startedAt().replace(' ', 'T'));
        LocalDateTime endedAt = observedAt.isBefore(startedAt) ? startedAt : observedAt;
        jdbc.update("""
                UPDATE p2_alert_event
                   SET recovered_at = ?, ended_at = ?, end_reason = ?,
                       version = version + 1, updated_at = ?
                 WHERE event_id = ? AND ended_at IS NULL
                """, Timestamp.valueOf(endedAt), Timestamp.valueOf(endedAt),
                END_REASON_RECOVERED, Timestamp.valueOf(endedAt), active.eventId());
        log.info("读数恢复，自动结束异常事件：eventId={} value={} at={}",
                active.eventId(), value, observedAt);
    }

    /** 供运维脚本/演示用：按给定时刻对当前时间做判定。 */
    public static LocalDateTime now() {
        return LocalDateTime.now(ZoneId.of("Asia/Shanghai"));
    }
}
