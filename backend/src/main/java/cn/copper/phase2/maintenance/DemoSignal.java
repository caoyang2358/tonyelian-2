package cn.copper.phase2.maintenance;

import cn.copper.phase2.sensor.SensorModels.RuleSnapshot;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** 隔离开发库的演示量程，不能作为现场报警依据。 */
record DemoSignal(BigDecimal center, BigDecimal swing) {
    static DemoSignal forParameter(String sensor, String code, String unit) {
        return switch (code + ":" + unit) {
            case "temperature:C" -> of("1090", "15");
            case "pressure:Pa" -> of("120", "10");
            case "level:PCT" -> of("55", "8");
            case "speed:M_PER_MIN" -> of("1.2", "0.2");
            case "speed:M_PER_SEC" -> of("12", "2");
            case "diameter:MM" -> of("DIAM-ROD-001".equals(sensor) ? "8" : "2.8", "0.05");
            case "tension:N" -> of("22", "4");
            default -> null;
        };
    }

    static DemoSignal of(String center, String swing) {
        return new DemoSignal(new BigDecimal(center), new BigDecimal(swing));
    }

    RuleSnapshot initialRule(String unit) {
        var band = swing.add(swing);
        return new RuleSnapshot(center.subtract(swing).toPlainString(), center.add(swing).toPlainString(),
                center.subtract(band).toPlainString(), center.add(band).toPlainString(),
                unit, "IMMEDIATE", null, true);
    }

    record Sample(BigDecimal value, String status) {}

    /** 脉冲仅改变输入数值。是否报警始终取决于按参数精度舍入后的读数与有效规则。 */
    Sample sample(RuleSnapshot rule, int places, double wave, boolean pulse) {
        var step = BigDecimal.ONE.movePointLeft(places);
        var lo = decimal(rule.alarmLower());
        var hi = decimal(rule.alarmUpper());
        var normalLo = decimal(rule.normalLower());
        var normalHi = decimal(rule.normalUpper());
        var value = center.add(swing.multiply(BigDecimal.valueOf(wave * 0.75)));
        if (normalLo != null && normalHi != null) {
            var width = normalHi.subtract(normalLo);
            value = normalLo.add(width.multiply(BigDecimal.valueOf(0.5 + 0.32 * wave)));
        }
        if (rule.enabled()) {
            if (lo != null) value = value.max(lo);
            if (hi != null) value = value.min(hi);
            if (pulse && hi != null) value = hi.add(step);
            else if (pulse && lo != null) value = lo.subtract(step);
        }
        value = value.setScale(places, RoundingMode.HALF_UP);
        String status = !rule.enabled() || (hi == null && lo == null) ? "UNKNOWN"
                : outside(value, lo, hi) ? "ALARM"
                : outside(value, normalLo, normalHi) ? "WARNING" : "NORMAL";
        return new Sample(value, status);
    }

    private static boolean outside(BigDecimal value, BigDecimal lo, BigDecimal hi) {
        return (hi != null && value.compareTo(hi) > 0) || (lo != null && value.compareTo(lo) < 0);
    }

    private static BigDecimal decimal(String value) {
        return value == null ? null : new BigDecimal(value);
    }
}
