package cn.copper.phase2.maintenance;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 自动判定：读数超限建事件、持续超限不重复、恢复后自然结束、人工补录不自动恢复。
 *
 * <p>用 mock 的 JdbcTemplate 验证判定分支与写入语义，不依赖真实数据库：
 * 规则与活动事件都是本类的私有 record，这里按构造参数顺序用反射造实例，
 * 断言只落在对外可见的判定结果和实际执行的 SQL 上。</p>
 */
class AlertEventAutoTriggerServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.parse("2026-12-14T21:00:00");
    private static final long PARAMETER_ID = 12L;

    private JdbcTemplate jdbc;
    private AlertEventAutoTriggerService service;

    @BeforeEach
    void setUp() {
        jdbc = Mockito.mock(JdbcTemplate.class);
        service = new AlertEventAutoTriggerService(jdbc);
    }

    @Test
    void noRuleConfiguredMeansNoJudgement() {
        when(jdbc.query(contains("p2_alert_rule_version"), any(RowMapper.class), eq(PARAMETER_ID)))
                .thenReturn(List.of());

        AlertEventAutoTriggerService.Verdict verdict =
                service.evaluate(PARAMETER_ID, new BigDecimal("101.5"), NOW);

        assertThat(verdict).isEqualTo(AlertEventAutoTriggerService.Verdict.NO_RULE);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void readingOverAlarmWithoutActiveEventTriggersNewEvent() throws Exception {
        stubRule("80", "90");
        stubSensorRef();
        stubActiveEvents(List.of());

        AlertEventAutoTriggerService.Verdict verdict =
                service.evaluate(PARAMETER_ID, new BigDecimal("92.3"), NOW);

        assertThat(verdict).isEqualTo(AlertEventAutoTriggerService.Verdict.TRIGGERED);
        verify(jdbc).update(contains("INSERT INTO p2_alert_event"), any(Object[].class));
    }

    @Test
    void readingWithinAlarmRangeDoesNotTrigger() throws Exception {
        stubRule("80", "90");
        stubActiveEvents(List.of());

        AlertEventAutoTriggerService.Verdict verdict =
                service.evaluate(PARAMETER_ID, new BigDecimal("55.0"), NOW);

        assertThat(verdict).isEqualTo(AlertEventAutoTriggerService.Verdict.NORMAL);
        verify(jdbc, never()).update(contains("INSERT INTO p2_alert_event"), any(Object[].class));
    }

    @Test
    void sustainedOverAlarmDoesNotCreateSecondEvent() throws Exception {
        stubRule("80", "90");
        stubActiveEvents(List.of(activeEvent(31L, "REALTIME", "2026-12-14T20:00:00")));

        AlertEventAutoTriggerService.Verdict verdict =
                service.evaluate(PARAMETER_ID, new BigDecimal("95.0"), NOW);

        assertThat(verdict).isEqualTo(AlertEventAutoTriggerService.Verdict.ALREADY_ACTIVE);
        verify(jdbc, never()).update(contains("INSERT INTO p2_alert_event"), any(Object[].class));
        verify(jdbc, never()).update(contains("UPDATE p2_alert_event"), any(Object[].class));
    }

    @Test
    void concurrentTriggerIsAbsorbedByUniqueIndex() throws Exception {
        stubRule("80", "90");
        stubSensorRef();
        stubActiveEvents(List.of());
        when(jdbc.update(contains("INSERT INTO p2_alert_event"), any(Object[].class)))
                .thenThrow(new DuplicateKeyException("uk_p2_alert_active_parameter"));

        AlertEventAutoTriggerService.Verdict verdict =
                service.evaluate(PARAMETER_ID, new BigDecimal("92.3"), NOW);

        assertThat(verdict).isEqualTo(AlertEventAutoTriggerService.Verdict.ALREADY_ACTIVE);
    }

    @Test
    void readingBackToNormalClosesRealtimeEventAsRecovered() throws Exception {
        stubRule("80", "90");
        stubActiveEvents(List.of(activeEvent(31L, "REALTIME", "2026-12-14T20:00:00")));

        AlertEventAutoTriggerService.Verdict verdict =
                service.evaluate(PARAMETER_ID, new BigDecimal("55.0"), NOW);

        assertThat(verdict).isEqualTo(AlertEventAutoTriggerService.Verdict.RECOVERED);
        verify(jdbc).update(contains("UPDATE p2_alert_event"), any(Object[].class));
    }

    @Test
    void manualEventIsNotAutoRecovered() throws Exception {
        stubRule("80", "90");
        stubActiveEvents(List.of(activeEvent(31L, "MANUAL", "2026-12-14T20:00:00")));

        AlertEventAutoTriggerService.Verdict verdict =
                service.evaluate(PARAMETER_ID, new BigDecimal("55.0"), NOW);

        assertThat(verdict).isEqualTo(AlertEventAutoTriggerService.Verdict.MANUAL_EVENT_KEPT);
        verify(jdbc, never()).update(contains("UPDATE p2_alert_event"), any(Object[].class));
    }

    @Test
    void simulationCannotRecoverARealAlertAndViceVersa() throws Exception {
        stubRule("80", "90");
        stubActiveEvents(List.of(activeEvent(31L, "REALTIME", "2026-12-14T20:00:00")));
        assertThat(service.evaluate(PARAMETER_ID, BigDecimal.TEN, NOW, 5L))
                .isEqualTo(AlertEventAutoTriggerService.Verdict.ALREADY_ACTIVE);
        stubActiveEvents(List.of(record("ActiveEvent", 32L, "REALTIME", "2026-12-14T20:00:00", true)));
        assertThat(service.evaluate(PARAMETER_ID, BigDecimal.TEN, NOW))
                .isEqualTo(AlertEventAutoTriggerService.Verdict.ALREADY_ACTIVE);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    // ---------------------------------------------------------------- 反射造私有 record

    private void stubRule(String normalUpper, String alarmUpper) throws Exception {
        Object rule = record("Rule", 100L, new BigDecimal("0"), new BigDecimal(normalUpper),
                null, new BigDecimal(alarmUpper), "C", "IMMEDIATE");
        when(jdbc.query(contains("p2_alert_rule_version"), any(RowMapper.class), eq(PARAMETER_ID)))
                .thenReturn(List.of(rule));
    }

    private void stubSensorRef() {
        when(jdbc.query(contains("dim_sensor_parameter"), any(RowMapper.class), eq(PARAMETER_ID)))
                .thenReturn(List.of(new long[]{1L, 1L}));
    }

    private void stubActiveEvents(List<Object> active) {
        when(jdbc.query(contains("FROM p2_alert_event"), any(RowMapper.class), eq(PARAMETER_ID)))
                .thenReturn(active);
    }

    private Object activeEvent(long eventId, String sourceType, String startedAt) throws Exception {
        return record("ActiveEvent", eventId, sourceType, startedAt, false);
    }

    private static Object record(String simpleName, Object... args) throws Exception {
        Class<?> type = Class.forName("cn.copper.phase2.maintenance.AlertEventAutoTriggerService$" + simpleName);
        Constructor<?> constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        return constructor.newInstance(args);
    }
}
