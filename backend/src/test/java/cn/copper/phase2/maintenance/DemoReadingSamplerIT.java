package cn.copper.phase2.maintenance;

import cn.copper.phase2.sensor.SensorRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** 专用空白测试库，按 001、V3、002 顺序准备。整个测试回滚，禁止改指向日常开发库。 */
@EnabledIfEnvironmentVariable(named = "DEMO_MYSQL_TEST", matches = "1")
class DemoReadingSamplerIT {
    private static final String URL = "jdbc:mysql://127.0.0.1:13307/copper_phase2_demo_test"
            + "?connectionTimeZone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true";
    private final DriverManagerDataSource db = new DriverManagerDataSource(URL,
            System.getenv("DEMO_TEST_USER"), System.getenv("DEMO_TEST_PASSWORD"));
    private final JdbcTemplate jdbc = new JdbcTemplate(db);
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(db));

    @Test
    void sampleAndRecoverWithMatchingEvidenceWithoutChangingOtherSources() {
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            assertThat(count("ods_sensor_data")).isZero();
            jdbc.update("UPDATE dim_sensor SET enabled=0 WHERE sensor_code='TEMP-004'");
            jdbc.update("UPDATE dim_sensor SET data_source='PLC' WHERE sensor_code='LEVEL-002'");
            jdbc.update("""
                    INSERT INTO ods_sensor_data(source_system,sensor_code,parameter_code,collect_time,value_num)
                    VALUES ('PLC','TEMP-003','temperature',NOW(),900)
                    """);
            jdbc.update("""
                    INSERT INTO p2_alert_event(equipment_id,sensor_id,parameter_id,rule_version_id,
                         started_at,triggered_at,trigger_value,source_reference,updated_at)
                    SELECT s.equipment_id,s.sensor_id,p.parameter_id,r.rule_version_id,NOW(),NOW(),100,
                           JSON_OBJECT('type','MANUAL'),NOW()
                    FROM dim_sensor s JOIN dim_sensor_parameter p ON p.sensor_id=s.sensor_id
                    JOIN p2_alert_rule_version r ON r.parameter_id=p.parameter_id
                    WHERE s.sensor_code='TEMP-002'
                    """);
            var generator = new DemoReadingSampler(jdbc, new SensorRepository(jdbc),
                    new AlertEventAutoTriggerService(jdbc), tx, "development", URL);
            var start = LocalDateTime.now().withNano(0);
            generator.collectAt(start);
            assertThat(count("ads_parameter_monitor")).isEqualTo(13);
            assertThat(count("p2_alert_event")).isOne();
            int rules = count("p2_alert_rule_version");
            assertThat(rules).isGreaterThan(10);
            for (int i = 1; i <= 4; i++) generator.collectAt(start.plusSeconds(10L * i));
            assertThat(count("p2_alert_event")).isEqualTo(2);
            assertThat(count("p2_alert_event e JOIN ods_sensor_data d ON d.record_id=e.source_reference->>'$.recordId'"
                    + " WHERE d.value_num=e.trigger_value AND d.collect_time=e.triggered_at"
                    + " AND d.source_system='DEMO-LIVE' AND e.ended_at IS NULL")).isOne();
            assertThat(count("ads_parameter_monitor WHERE limit_status='ALARM'")).isOne();
            generator.collectAt(start.plusSeconds(50));
            assertThat(count("ads_parameter_monitor WHERE limit_status='ALARM'")).isZero();
            assertThat(count("p2_alert_event WHERE end_reason='RECOVERED' AND recovered_at IS NOT NULL")).isOne();
            assertThat(count("p2_alert_event WHERE ended_at IS NULL AND source_reference->>'$.type'='MANUAL'")).isOne();
            assertThat(count("p2_alert_rule_version")).isEqualTo(rules);
            assertThat(count("ods_sensor_data WHERE source_system='DEMO-LIVE'")).isEqualTo(13 * 6);
        });
        assertThat(count("ods_sensor_data")).isZero();
    }

    @Test
    void evaluationFailureRollsBackHistorySnapshotAndRuleForEachParameter() {
        int rules = count("p2_alert_rule_version");
        var calls = new AtomicInteger();
        var failed = new AlertEventAutoTriggerService(jdbc) {
            @Override
            Verdict evaluate(long id, BigDecimal value, LocalDateTime time, Long recordId) {
                calls.incrementAndGet();
                throw new IllegalStateException("回滚验证");
            }
        };
        new DemoReadingSampler(jdbc, new SensorRepository(jdbc), failed, tx, "development", URL)
                .collectAt(LocalDateTime.now().withNano(0));
        assertThat(calls.get()).isEqualTo(16);
        assertThat(count("ods_sensor_data")).isZero();
        assertThat(count("ads_parameter_monitor")).isZero();
        assertThat(count("p2_alert_rule_version")).isEqualTo(rules);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }
}
