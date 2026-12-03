package cn.copper.phase2.energy;

import cn.copper.phase2.energy.MeterReadingRepository.Reading;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 读数差值的边界。这些用例对应现场真会遇到的情形：漏抄、换表、倍率、表码回落。
 */
class MeterReadingDiffTest {

    private static final long METER = 8801L;
    private static final LocalDateTime DAY = LocalDateTime.of(2026, 11, 16, 0, 0);

    private static NavigableMap<LocalDateTime, Reading> readings(Object[]... entries) {
        NavigableMap<LocalDateTime, Reading> map = new TreeMap<>();
        for (Object[] entry : entries) {
            LocalDateTime at = (LocalDateTime) entry[0];
            BigDecimal value = new BigDecimal((String) entry[1]);
            BigDecimal multiplier = entry.length > 2 ? new BigDecimal((String) entry[2]) : BigDecimal.ONE;
            boolean replaced = entry.length > 3 && (Boolean) entry[3];
            map.put(at, new Reading(METER, at, value, multiplier, "SIMULATED", replaced));
        }
        return map;
    }

    private static LocalDateTime at(int hour) {
        return DAY.plusHours(hour);
    }

    @Test
    @DisplayName("两端读数相减就是这段用量：12 点的表码减 8 点的表码")
    void subtractsTwoReadings() {
        NavigableMap<LocalDateTime, Reading> map = readings(
                new Object[]{at(8), "128500.000000"},
                new Object[]{at(12), "129000.000000"});

        Optional<MeterReadingDiff.Usage> usage = MeterReadingDiff.between(map, at(8), at(12));

        assertTrue(usage.isPresent());
        assertEquals(0, new BigDecimal("500.000000").compareTo(usage.get().value()));
        assertEquals(1, usage.get().segments());
    }

    @Test
    @DisplayName("中间漏抄不影响这段总量：只在两个端点有读数时照样算得出来")
    void toleratesMissingIntermediateReadings() {
        NavigableMap<LocalDateTime, Reading> map = readings(
                new Object[]{at(8), "128500.000000"},
                new Object[]{at(18), "130200.000000"});

        Optional<MeterReadingDiff.Usage> usage = MeterReadingDiff.between(map, at(8), at(18));

        assertTrue(usage.isPresent(), "端点都在，中间空着不该妨碍相减");
        assertEquals(0, new BigDecimal("1700.000000").compareTo(usage.get().value()));
    }

    @Test
    @DisplayName("起点没有读数就不算，不往前找最近一笔")
    void refusesWhenStartMissing() {
        NavigableMap<LocalDateTime, Reading> map = readings(
                new Object[]{at(7), "128000.000000"},
                new Object[]{at(12), "129000.000000"});

        assertTrue(MeterReadingDiff.between(map, at(8), at(12)).isEmpty(),
                "往前借一笔会把 07:00—08:00 的用量算进这段");
    }

    @Test
    @DisplayName("终点缺读数就不算，不给出算到一半的数")
    void refusesWhenEndMissing() {
        NavigableMap<LocalDateTime, Reading> map = readings(
                new Object[]{at(8), "128500.000000"},
                new Object[]{at(11), "128900.000000"});

        assertTrue(MeterReadingDiff.between(map, at(8), at(12)).isEmpty());
    }

    @Test
    @DisplayName("换表：按换表点分段相减再相加，不跨表硬减")
    void splitsAtMeterReplacement() {
        NavigableMap<LocalDateTime, Reading> map = readings(
                new Object[]{at(8), "128500.000000"},
                new Object[]{at(10), "128900.000000"},
                // 11:00 起换了新表，表码从 0 开始，这一笔标了 meter_replaced
                new Object[]{at(11), "0.000000", "1", true},
                new Object[]{at(12), "300.000000"});

        Optional<MeterReadingDiff.Usage> usage = MeterReadingDiff.between(map, at(8), at(12));

        assertTrue(usage.isPresent());
        assertEquals(0, new BigDecimal("700.000000").compareTo(usage.get().value()),
                "旧表 128900-128500=400，新表 300-0=300，合计 700");
        assertEquals(2, usage.get().segments());
    }

    @Test
    @DisplayName("倍率乘进去：互感器表读数差 25、倍率 40，实际用了 1000")
    void appliesMultiplier() {
        NavigableMap<LocalDateTime, Reading> map = readings(
                new Object[]{at(8), "100.000000", "40"},
                new Object[]{at(9), "125.000000", "40"});

        Optional<MeterReadingDiff.Usage> usage = MeterReadingDiff.between(map, at(8), at(9));

        assertTrue(usage.isPresent());
        assertEquals(0, new BigDecimal("1000").compareTo(usage.get().value()));
    }

    @Test
    @DisplayName("表码回落且没有换表标记：宁可不算，也不给负数用量")
    void refusesOnImplausibleDrop() {
        NavigableMap<LocalDateTime, Reading> map = readings(
                new Object[]{at(8), "128500.000000"},
                new Object[]{at(9), "12.000000"});

        assertTrue(MeterReadingDiff.between(map, at(8), at(9)).isEmpty());
    }

    @Test
    @DisplayName("起止相同不产生用量")
    void emptyWindow() {
        NavigableMap<LocalDateTime, Reading> map = readings(new Object[]{at(8), "128500.000000"});
        assertTrue(MeterReadingDiff.between(map, at(8), at(8)).isEmpty());
    }

    @Test
    @DisplayName("明确零消耗保留为零，不被当成没有数据")
    void keepsExplicitZero() {
        NavigableMap<LocalDateTime, Reading> map = readings(
                new Object[]{at(8), "9120.000000"},
                new Object[]{at(9), "9120.000000"});

        Optional<MeterReadingDiff.Usage> usage = MeterReadingDiff.between(map, at(8), at(9));

        assertTrue(usage.isPresent());
        assertEquals(0, BigDecimal.ZERO.compareTo(usage.get().value()));
    }
}
