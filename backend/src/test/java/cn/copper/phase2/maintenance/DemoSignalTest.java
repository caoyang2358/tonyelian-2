package cn.copper.phase2.maintenance;

import cn.copper.phase2.sensor.SensorModels.RuleSnapshot;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DemoSignalTest {
    @Test
    void onlyExplicitlyLocalDevelopmentDatabasesAreEligible() {
        String local = "jdbc:mysql://127.0.0.1:13307/copper_phase2_dev?useSSL=false";
        assertThat(DemoReadingSampler.isLocalDemo("development", local)).isTrue();
        assertThat(DemoReadingSampler.isLocalDemo("production", local)).isFalse();
        assertThat(DemoReadingSampler.isLocalDemo("development", local.replace("127.0.0.1", "db.example"))).isFalse();
        assertThat(DemoReadingSampler.isLocalDemo("development", local.replace("_dev", "_prod"))).isFalse();
    }

    @Test
    void normalWavesStayInsideTheBandAndPulsesSurviveRounding() {
        var signal = DemoSignal.forParameter("TEMP-002", "temperature", "C");
        var rule = signal.initialRule("C");
        for (int i = 0; i < 100; i++) {
            assertThat(signal.sample(rule, 0, Math.sin(i), false).status()).isEqualTo("NORMAL");
        }
        var high = signal.sample(rule, 0, 0, true);
        assertThat(high.value()).isEqualByComparingTo("1121");
        assertThat(high.status()).isEqualTo("ALARM");
        var lowerOnly = new RuleSnapshot(null, null, "4", null, "C", "IMMEDIATE", null, true);
        assertThat(signal.sample(lowerOnly, 2, 0, true).value()).isEqualByComparingTo("3.99");
    }

    @Test
    void emptyOrDisabledRulesNeverManufactureAlarms() {
        var signal = DemoSignal.forParameter("SPEED-001", "speed", "M_PER_MIN");
        var empty = new RuleSnapshot(null, null, null, null, "M_PER_MIN", null, null, true);
        var disabled = new RuleSnapshot(null, null, null, "1", "M_PER_MIN", "IMMEDIATE", null, false);
        assertThat(signal.sample(empty, 1, 0, true).status()).isEqualTo("UNKNOWN");
        assertThat(signal.sample(disabled, 1, 0, true).status()).isEqualTo("UNKNOWN");
        assertThat(DemoSignal.forParameter("TEMP-002", "temperature", "unknown")).isNull();
    }
}
