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
        assertThat(service.evaluate(PARAMETER_ID, BigDecimal.TEN, NOW.plusSeconds(1)))
                .isEqualTo(AlertEventAutoTriggerService.Verdict.ALREADY_ACTIVE);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void disabledParameterNeitherTriggersNorRecoversAnEvent() throws Exception {
        assertDisabledDoesNotJudge(false, true);
    }

    @Test
    void disabledSensorNeitherTriggersNorRecoversAnEvent() throws Exception {
        assertDisabledDoesNotJudge(true, false);
    }

    private void assertDisabledDoesNotJudge(boolean parameterEnabled, boolean sensorEnabled) throws Exception {
        Object rule = record("Rule", 100L, BigDecimal.ZERO, new BigDecimal("80"),
                null, new BigDecimal("90"), "C", "IMMEDIATE", null, null, parameterEnabled, sensorEnabled, 1L, 1L);
        when(jdbc.query(contains("p2_alert_rule_version"), any(RowMapper.class), eq(PARAMETER_ID)))
                .thenReturn(List.of(rule));
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("101"), NOW))
                .isEqualTo(AlertEventAutoTriggerService.Verdict.NO_RULE);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("50"), NOW.plusSeconds(1)))
                .isEqualTo(AlertEventAutoTriggerService.Verdict.NO_RULE);
        verify(jdbc, never()).query(contains("FROM p2_alert_event"), any(RowMapper.class), eq(PARAMETER_ID));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    @Test
    void sustainedAlarmWaitsUntilDurationAndRecordsDistinctStartAndTriggerTimes() throws Exception {
        stubSustained(100L, 1L, 30, null);
        stubSensorRef(); stubActiveEvents(List.of());
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW)).isEqualTo(AlertEventAutoTriggerService.Verdict.PENDING);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(29))).isEqualTo(AlertEventAutoTriggerService.Verdict.PENDING);
        verify(jdbc, never()).update(contains("INSERT INTO p2_alert_event"), any(Object[].class));
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(30))).isEqualTo(AlertEventAutoTriggerService.Verdict.TRIGGERED);
        var arguments = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(contains("INSERT INTO p2_alert_event"), arguments.capture());
        assertThat(arguments.getValue()[4]).isEqualTo(java.sql.Timestamp.valueOf(NOW));
        assertThat(arguments.getValue()[5]).isEqualTo(java.sql.Timestamp.valueOf(NOW.plusSeconds(30)));
    }

    @Test
    void recoveryDuringWaitingRestartsTheEntireDuration() throws Exception {
        stubSustained(100L, 1L, 30, null); stubSensorRef(); stubActiveEvents(List.of());
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW)).isEqualTo(AlertEventAutoTriggerService.Verdict.PENDING);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("90"), NOW.plusSeconds(20))).isEqualTo(AlertEventAutoTriggerService.Verdict.NORMAL);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(30))).isEqualTo(AlertEventAutoTriggerService.Verdict.PENDING);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(59))).isEqualTo(AlertEventAutoTriggerService.Verdict.PENDING);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(60))).isEqualTo(AlertEventAutoTriggerService.Verdict.TRIGGERED);
    }

    @Test
    void samplingGapCannotBeCountedAsContinuousAbnormality() throws Exception {
        stubSustained(100L, 1L, 30, 10); stubSensorRef(); stubActiveEvents(List.of());
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW)).isEqualTo(AlertEventAutoTriggerService.Verdict.PENDING);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(30))).isEqualTo(AlertEventAutoTriggerService.Verdict.PENDING);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(45))).isEqualTo(AlertEventAutoTriggerService.Verdict.PENDING);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(60))).isEqualTo(AlertEventAutoTriggerService.Verdict.TRIGGERED);
    }

    @Test
    void repeatedAndOutOfOrderReadingsDoNotAdvanceOrResetTheTimer() throws Exception {
        stubSustained(100L, 1L, 30, null); stubSensorRef(); stubActiveEvents(List.of());
        service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW)).isEqualTo(AlertEventAutoTriggerService.Verdict.IGNORED);
        assertThat(service.evaluate(PARAMETER_ID, BigDecimal.ZERO, NOW.minusSeconds(5))).isEqualTo(AlertEventAutoTriggerService.Verdict.IGNORED);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(30))).isEqualTo(AlertEventAutoTriggerService.Verdict.TRIGGERED);
    }

    @Test
    void ruleOrConfigurationChangeRestartsWaiting() throws Exception {
        stubSustained(100L, 1L, 30, null); stubSensorRef(); stubActiveEvents(List.of());
        service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW);
        stubSustained(101L, 1L, 30, null);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(30))).isEqualTo(AlertEventAutoTriggerService.Verdict.PENDING);
        stubSustained(101L, 2L, 30, null);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(60))).isEqualTo(AlertEventAutoTriggerService.Verdict.PENDING);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(90))).isEqualTo(AlertEventAutoTriggerService.Verdict.TRIGGERED);
    }

    @Test
    void simulatedAndRealReadingsDoNotShareWaitingTime() throws Exception {
        stubSustained(100L, 1L, 30, null); stubSensorRef(); stubActiveEvents(List.of());
        service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW, 1L);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(30))).isEqualTo(AlertEventAutoTriggerService.Verdict.PENDING);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(60))).isEqualTo(AlertEventAutoTriggerService.Verdict.TRIGGERED);
    }

    @Test
    void disabledRuleDiscardsWaitingAndReenableStartsAgain() throws Exception {
        stubSustained(100L, 1L, 30, null); stubSensorRef(); stubActiveEvents(List.of());
        service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW);
        when(jdbc.query(contains("p2_alert_rule_version"), any(RowMapper.class), eq(PARAMETER_ID))).thenReturn(List.of());
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(15))).isEqualTo(AlertEventAutoTriggerService.Verdict.NO_RULE);
        stubSustained(100L, 1L, 30, null);
        assertThat(service.evaluate(PARAMETER_ID, new BigDecimal("95"), NOW.plusSeconds(30))).isEqualTo(AlertEventAutoTriggerService.Verdict.PENDING);
    }

    @Test
    void lateNormalReadingCannotRecoverAnEventBeforeItsTriggerTime() throws Exception {
        stubRule("80", "90"); stubActiveEvents(List.of(activeEvent(31L, "REALTIME", "2026-12-14T21:00:30")));
        assertThat(service.evaluate(PARAMETER_ID, BigDecimal.ZERO, NOW)).isEqualTo(AlertEventAutoTriggerService.Verdict.IGNORED);
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    private void stubSustained(long ruleVersion, long configurationVersion, int seconds, Integer interval) throws Exception {
        Object rule = record("Rule", ruleVersion, BigDecimal.ZERO, new BigDecimal("80"),
                null, new BigDecimal("90"), "C", "SUSTAINED", seconds, interval, true, true, configurationVersion, 1L);
        when(jdbc.query(contains("p2_alert_rule_version"), any(RowMapper.class), eq(PARAMETER_ID))).thenReturn(List.of(rule));
    }

    // ---------------------------------------------------------------- 反射造私有 record

    private void stubRule(String normalUpper, String alarmUpper) throws Exception {
        Object rule = record("Rule", 100L, new BigDecimal("0"), new BigDecimal(normalUpper),
                null, new BigDecimal(alarmUpper), "C", "IMMEDIATE", null, null, true, true, 1L, 1L);
        when(jdbc.query(contains("p2_alert_rule_version"), any(RowMapper.class), eq(PARAMETER_ID)))
                .thenReturn(List.of(rule));
    }

    private void stubSensorRef() {
        when(jdbc.query(contains("SELECT s.sensor_id"), any(RowMapper.class), eq(PARAMETER_ID)))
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
