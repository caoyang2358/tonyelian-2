package cn.copper.phase2.energy;

import cn.copper.phase2.common.DataClock;
import cn.copper.phase2.energy.EnergySourceRepository.OutputFact;
import cn.copper.phase2.energy.MeterReadingRepository.MeterTarget;
import cn.copper.phase2.energy.MeterReadingRepository.Reading;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 生产驱动的模拟抄表口径：有产量才走字，没产量表码不动，倍率和每日总量都要对得上。
 */
class MeterReadingGeneratorTest {

    private static final LocalDate PRODUCTION_DAY = LocalDate.of(2026, 11, 19);

    private static final MeterTarget ROD_ELECTRICITY = new MeterTarget(
            8801L, "EN-WS1-ELEC", "车间1 电总表", BigDecimal.ONE, "ELECTRICITY",
            1L, "WS-ROD", "熔炼");
    private static final MeterTarget WIRE_GAS = new MeterTarget(
            8806L, "EN-WS2-GAS", "车间2 煤气总表", BigDecimal.ONE, "COAL_GAS",
            2L, "WS-WIRE", "拉丝");

    private final MeterReadingRepository readings = mock(MeterReadingRepository.class);
    private final EnergySourceRepository outputs = mock(EnergySourceRepository.class);
    private final DataClock clock = mock(DataClock.class);

    private MeterReadingGenerator generator(LocalDateTime until) {
        when(clock.currentHour()).thenReturn(until);
        return new MeterReadingGenerator(readings, outputs, clock, true, "2026-11-19T00:00:00");
    }

    private List<Reading> captureInserted() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Reading>> captor = ArgumentCaptor.forClass(List.class);
        verify(readings).insertAll(captor.capture());
        return captor.getValue();
    }

    private void stubOneTarget(MeterTarget target) {
        when(readings.meterTargets()).thenReturn(List.of(target));
        when(readings.nonSimulatedSensors(anyList())).thenReturn(Collections.emptyList());
        when(readings.index(anyList(), any(), any())).thenReturn(Collections.emptyMap());
        when(readings.insertAll(anyList())).thenAnswer(inv -> ((List<?>) inv.getArgument(0)).size());
    }

    @Test
    @DisplayName("只有生产日走字：产出 6 吨对应 600 kWh，次日无产量表码保持不变")
    void writesUsageOnlyForProductionDays() {
        stubOneTarget(ROD_ELECTRICITY);
        when(outputs.outputFacts(eq(1L), any(), any())).thenReturn(List.of(
                new OutputFact(PRODUCTION_DAY, "QUALIFIED_OUTPUT", new BigDecimal("6.000"))));

        generator(LocalDateTime.of(2026, 11, 21, 0, 0)).sync();

        List<Reading> rows = captureInserted();
        BigDecimal beforeDay = readingAt(rows, LocalDateTime.of(2026, 11, 19, 0, 0));
        BigDecimal nextMidnight = readingAt(rows, LocalDateTime.of(2026, 11, 20, 0, 0));
        BigDecimal flatMidnight = readingAt(rows, LocalDateTime.of(2026, 11, 21, 0, 0));

        assertEquals(0, new BigDecimal("128000.000000").compareTo(beforeDay));
        assertEquals(0, new BigDecimal("128600.000000").compareTo(nextMidnight),
                "6 吨 × 100 kWh/吨 = 600 kWh");
        assertEquals(0, nextMidnight.compareTo(flatMidnight),
                "11-20 没有产出记录，表码应保持上一日结束值不再增长");
    }

    @Test
    @DisplayName("一天 24 小时按负荷曲线拆分的用量相加严格等于当日总用量")
    void hourlySharesSumToDailyTotalExactly() {
        stubOneTarget(ROD_ELECTRICITY);
        when(outputs.outputFacts(eq(1L), any(), any())).thenReturn(List.of(
                new OutputFact(PRODUCTION_DAY, "QUALIFIED_OUTPUT", new BigDecimal("6.000"))));

        generator(LocalDateTime.of(2026, 11, 20, 0, 0)).sync();

        List<Reading> rows = captureInserted();
        BigDecimal start = readingAt(rows, LocalDateTime.of(2026, 11, 19, 0, 0));
        BigDecimal end = readingAt(rows, LocalDateTime.of(2026, 11, 20, 0, 0));
        assertEquals(0, new BigDecimal("600.000000").compareTo(end.subtract(start)));

        BigDecimal sumOfHours = BigDecimal.ZERO;
        for (int hour = 0; hour < 24; hour++) {
            BigDecimal from = readingAt(rows, LocalDateTime.of(2026, 11, 19, 0, 0).plusHours(hour));
            BigDecimal to = readingAt(rows, LocalDateTime.of(2026, 11, 19, 0, 0).plusHours(hour + 1L));
            BigDecimal step = to.subtract(from);
            assertTrue(step.signum() >= 0, "累计表码必须只增不减");
            sumOfHours = sumOfHours.add(step);
        }
        assertEquals(0, new BigDecimal("600.000000").compareTo(sumOfHours));
    }

    @Test
    @DisplayName("倍率不是 1 时，表码增量除以倍率，差值再乘倍率仍是真实用量")
    void dividesRawIncrementByMultiplier() {
        MeterTarget multiplied = new MeterTarget(
                8801L, "EN-WS1-ELEC", "车间1 电总表", new BigDecimal("40.000000"), "ELECTRICITY",
                1L, "WS-ROD", "熔炼");
        stubOneTarget(multiplied);
        when(outputs.outputFacts(eq(1L), any(), any())).thenReturn(List.of(
                new OutputFact(PRODUCTION_DAY, "QUALIFIED_OUTPUT", new BigDecimal("6.000"))));

        generator(LocalDateTime.of(2026, 11, 20, 0, 0)).sync();

        List<Reading> rows = captureInserted();
        BigDecimal start = readingAt(rows, LocalDateTime.of(2026, 11, 19, 0, 0));
        BigDecimal end = readingAt(rows, LocalDateTime.of(2026, 11, 20, 0, 0));
        BigDecimal rawDiff = end.subtract(start);
        assertEquals(0, new BigDecimal("15.000000").compareTo(rawDiff),
                "表码增量应为 600 / 40 = 15");
        assertEquals(0, new BigDecimal("600.000000").compareTo(rawDiff.multiply(new BigDecimal("40"))),
                "页面按差值 × 倍率得到用量，必须回到 600");
    }

    @Test
    @DisplayName("铜丝车间拉丝不用煤气：无煤气定额，煤气表码始终不动")
    void wireWorkshopGasConsumptionIsZero() {
        stubOneTarget(WIRE_GAS);
        when(outputs.outputFacts(eq(2L), any(), any())).thenReturn(List.of(
                new OutputFact(PRODUCTION_DAY, "QUALIFIED_OUTPUT", new BigDecimal("10.000"))));

        generator(LocalDateTime.of(2026, 11, 20, 0, 0)).sync();

        List<Reading> rows = captureInserted();
        BigDecimal start = readingAt(rows, LocalDateTime.of(2026, 11, 19, 0, 0));
        BigDecimal end = readingAt(rows, LocalDateTime.of(2026, 11, 20, 0, 0));
        assertEquals(0, start.compareTo(end));
    }

    @Test
    @DisplayName("单位产量能耗按车间工艺取定额：铜杆用水 10/3、煤气 50/6，铜丝用水 10")
    void intensityFollowsWorkshopProcess() {
        MeterTarget wireWater = new MeterTarget(
                8805L, "EN-WS2-WATER", "车间2 水总表", BigDecimal.ONE, "WATER",
                2L, "WS-WIRE", "拉丝");
        MeterTarget rodWater = new MeterTarget(
                8802L, "EN-WS1-WATER", "车间1 水总表", BigDecimal.ONE, "WATER",
                1L, "WS-ROD", "熔炼");

        assertEquals(0, new BigDecimal("100").compareTo(MeterReadingGenerator.intensity(ROD_ELECTRICITY, "ELECTRICITY")));
        assertEquals(0, new BigDecimal("10").compareTo(MeterReadingGenerator.intensity(wireWater, "WATER")));
        assertEquals(0, new BigDecimal("20.000000").compareTo(
                MeterReadingGenerator.intensity(rodWater, "WATER").multiply(new BigDecimal("6"))
                        .setScale(6, java.math.RoundingMode.HALF_UP)),
                "铜杆车间 6 吨用水 20 m³");
        assertEquals(0, new BigDecimal("50.000000").compareTo(
                MeterReadingGenerator.intensity(ROD_ELECTRICITY, "COAL_GAS").multiply(new BigDecimal("6"))
                        .setScale(6, java.math.RoundingMode.HALF_UP)),
                "铜杆车间 6 吨煤气 50 Nm³");
        assertEquals(0, BigDecimal.ZERO.compareTo(MeterReadingGenerator.intensity(WIRE_GAS, "COAL_GAS")));
    }

    @Test
    @DisplayName("没有任何产出记录时，整段模拟区间的表码保持起点不变")
    void noProductionKeepsMeterFlat() {
        stubOneTarget(ROD_ELECTRICITY);
        when(outputs.outputFacts(eq(1L), any(), any())).thenReturn(Collections.emptyList());

        generator(LocalDateTime.of(2026, 11, 21, 0, 0)).sync();

        List<Reading> rows = captureInserted();
        for (Reading row : rows) {
            assertEquals(0, new BigDecimal("128000.000000").compareTo(row.cumulative()),
                    "没有产量不应生成用量：" + row.readingAt());
        }
    }

    @Test
    @DisplayName("表计已有非模拟读数时整块跳过，不覆盖真实采集或手工抄表")
    void skipsSensorWithNonSimulatedReadings() {
        when(readings.meterTargets()).thenReturn(List.of(ROD_ELECTRICITY));
        when(readings.nonSimulatedSensors(anyList())).thenReturn(List.of(8801L));
        when(outputs.outputFacts(eq(1L), any(), any())).thenReturn(List.of(
                new OutputFact(PRODUCTION_DAY, "QUALIFIED_OUTPUT", new BigDecimal("6.000"))));

        generator(LocalDateTime.of(2026, 11, 20, 0, 0)).sync();

        verify(readings, never()).insertAll(anyList());
    }

    private static BigDecimal readingAt(List<Reading> rows, LocalDateTime at) {
        return rows.stream().filter(row -> row.readingAt().equals(at)).findFirst()
                .map(Reading::cumulative)
                .orElseThrow(() -> new AssertionError("缺少 " + at + " 的读数"));
    }

    @Test
    @DisplayName("默认从元旦连续抄表：十月无产出日为零，上一年不补造读数")
    void defaultStartCoversEarlierNonProductionDaysForEveryEnergy() {
        List<MeterTarget> targets = List.of(ROD_ELECTRICITY,
                new MeterTarget(8802L, "WATER", "水总表", BigDecimal.ONE, "WATER", 1L, "WS-ROD", "熔炼"),
                new MeterTarget(8803L, "GAS", "煤气总表", BigDecimal.ONE, "COAL_GAS", 1L, "WS-ROD", "熔炼"));
        when(readings.meterTargets()).thenReturn(targets);
        when(readings.nonSimulatedSensors(anyList())).thenReturn(List.of());
        when(clock.currentHour()).thenReturn(LocalDateTime.of(2026, 10, 11, 0, 0));
        var saved = new java.util.HashMap<Long, java.util.NavigableMap<LocalDateTime, Reading>>();
        when(readings.index(anyList(), any(), any())).thenAnswer(inv -> saved);
        when(readings.insertAll(anyList())).thenAnswer(inv -> {
            List<Reading> rows = inv.getArgument(0);
            for (Reading row : rows) {
                saved.computeIfAbsent(row.sensorId(), key -> new java.util.TreeMap<>()).put(row.readingAt(), row);
            }
            return rows.size();
        });
        var generator = new MeterReadingGenerator(readings, outputs, clock, true, "");
        generator.sync();
        for (MeterTarget target : targets) {
            var rows = saved.get(target.sensorId());
            assertEquals(LocalDateTime.of(2026, 1, 1, 0, 0), rows.firstKey());
            assertEquals(24 * 283 + 1, rows.size(), "每个整点都要有累计读数");
            var start = rows.get(LocalDateTime.of(2026, 10, 10, 0, 0));
            var end = rows.get(LocalDateTime.of(2026, 10, 11, 0, 0));
            assertEquals(0, end.cumulative().subtract(start.cumulative()).signum());
            assertTrue(rows.keySet().stream().noneMatch(at -> at.getYear() < 2026));
            assertTrue(rows.values().stream().allMatch(row -> "SIMULATED".equals(row.readingSource())));
        }
        generator.sync();
        verify(readings, org.mockito.Mockito.times(3)).insertAll(anyList());
    }
}
