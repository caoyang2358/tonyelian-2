package cn.copper.phase2.energy;

import cn.copper.phase2.common.DataClock;
import cn.copper.phase2.energy.EnergySourceRepository.OutputFact;
import cn.copper.phase2.energy.MeterReadingRepository.MeterTarget;
import cn.copper.phase2.energy.MeterReadingRepository.Reading;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;

/**
 * 模拟抄表：按实际生产记录推算车间总表的累计读数。
 *
 * <p>模拟不等于随便造数。能源统计最终要和产量放在一起看，若生产记录只有一天、总表却天天走字，
 * 能耗强度就会随日期忽高忽低，甚至出现「没生产的车间也在大量用能」。所以这里改为：</p>
 * <ul>
 *   <li><b>只在有实际合格产出的日期、按产出吨数计算当日总用量</b>：单位产量能耗取车间工艺
 *       与设备构成对应的定额（见 {@link #intensity}），没有产量记录或零产出的日期当日用量为 0，
 *       表码保持不变；</li>
 *   <li><b>有产量时再把当日总量按班次负荷曲线拆到 24 小时</b>，每小时写一笔只增不减的累计表码；
 *       按小时前缀比例分配并做末位取整，保证 24 小时相加严格等于当日总用量；</li>
 *   <li><b>表码是原始码，增量要除以倍率</b>；差值再乘回倍率才得到用量，倍率不是 1 也不会放大用量；</li>
 *   <li><b>每次同步重算整个模拟区间</b>（只做增量 upsert）：生产记录补录或更正后，历史用量
 *       随之修正；已存在非模拟读数的表计跳过，不覆盖真实采集或手工抄表。</li>
 * </ul>
 *
 * <p>读数表的配置来自 {@code dim_sensor}（车间级总表、已启用），与 {@link EnergySourceRepository#meters}
 * 同一口径，避免出现「统计认得这块表、抄表不给它记数」。真实采集接通后关闭本组件的模拟开关即可。</p>
 */
@Component
public class MeterReadingGenerator {

    private static final Logger LOG = LoggerFactory.getLogger(MeterReadingGenerator.class);
    private static final String SOURCE = "SIMULATED";
    /** 没有配置起点时的缺省模拟起点，与其他演示数据的 2026-11-01 口径一致。 */
    private static final LocalDateTime DEFAULT_SIM_START = LocalDateTime.of(2026, 11, 1, 0, 0);

    /**
     * 三班负荷曲线（千分位）。夜班低、白班两个高峰；水与煤气平得多，
     * 否则一天里的水曲线比电还陡，一眼就假。
     */
    private static final int[] CURVE_ELECTRICITY = {720, 700, 680, 670, 700, 740, 780, 820, 1300, 1380, 1420, 1400,
            1240, 1120, 1260, 1360, 1180, 1100, 1040, 980, 920, 860, 800, 760};
    private static final int[] CURVE_WATER = {860, 850, 840, 840, 850, 870, 900, 940, 1080, 1120, 1140, 1130,
            1060, 1000, 1040, 1080, 1020, 980, 950, 930, 900, 890, 880, 870};
    private static final int[] CURVE_GAS = {780, 760, 750, 745, 760, 790, 830, 880, 1200, 1260, 1290, 1270,
            1150, 1050, 1160, 1240, 1100, 1040, 990, 950, 900, 860, 820, 790};

    /** 起始表码：只影响读数的绝对值，不影响任何差值。 */
    private static final Map<String, BigDecimal> STARTING_CODE = Map.of(
            "ELECTRICITY", new BigDecimal("128000.000000"),
            "WATER", new BigDecimal("42600.000000"),
            "GAS", new BigDecimal("9120.000000"),
            "COAL_GAS", new BigDecimal("9120.000000"));

    /**
     * 每吨合格产量的单位能耗定额，按车间工艺与设备构成取：
     * <ul>
     *   <li>电：铜杆与铜丝车间均按 100 kWh/t（现有 2026-11-19 演示基线：6 t → 600 kWh，10 t → 1000 kWh）；</li>
     *   <li>水：铜杆车间 10/3 m³/t（6 t → 20 m³）；铜丝拉拔冷却用水更大，按 10 m³/t（10 t → 100 m³）；</li>
     *   <li>煤气：仅铜杆熔铸/保温工序使用，50/6 Nm³/t（6 t → 50 Nm³）；铜丝拉丝不用煤气，为 0。</li>
     * </ul>
     * 这些是演示阶段的模拟定额，不是设备铭牌实测值；接入真实采集后整块模拟关闭。
     */
    private static final BigDecimal ELECTRICITY_PER_TON = new BigDecimal("100.000000");
    private static final BigDecimal WATER_PER_TON_ROD = new BigDecimal("3.3333333333");
    private static final BigDecimal WATER_PER_TON_WIRE = new BigDecimal("10.000000");
    private static final BigDecimal GAS_PER_TON_ROD = new BigDecimal("8.3333333333");

    private static final Map<String, LoadCurve> CURVES = Map.of(
            "ELECTRICITY", LoadCurve.of(CURVE_ELECTRICITY),
            "WATER", LoadCurve.of(CURVE_WATER),
            "GAS", LoadCurve.of(CURVE_GAS),
            "COAL_GAS", LoadCurve.of(CURVE_GAS));

    private final MeterReadingRepository readings;
    private final EnergySourceRepository outputs;
    private final DataClock clock;
    private final boolean enabled;
    private final LocalDateTime simStart;

    public MeterReadingGenerator(MeterReadingRepository readings, EnergySourceRepository outputs,
                                 DataClock clock,
                                 @Value("${phase2.energy.meter-reading.enabled:true}") boolean enabled,
                                 @Value("${phase2.energy.meter-reading.sim-start:}") String simStart) {
        this.readings = readings;
        this.outputs = outputs;
        this.clock = clock;
        this.enabled = enabled;
        this.simStart = parseStart(simStart);
    }

    /**
     * 启动时同步一次。放在 {@code ApplicationReadyEvent} 而不是构造器里：构造器执行时
     * 数据源可能还没就绪，失败会把整个应用拖起不来。抄表是后台的事，不该挡住服务启动。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!enabled) {
            LOG.info("模拟抄表已关闭（phase2.energy.meter-reading.enabled=false）");
            return;
        }
        try {
            sync();
        } catch (RuntimeException e) {
            LOG.warn("模拟抄表启动同步失败：{}", e.getMessage());
        }
    }

    /** 整点后第 5 分钟同步一次，给上游采集留出落数时间。 */
    @Scheduled(cron = "${phase2.energy.meter-reading.cron:0 5 * * * *}")
    public void onSchedule() {
        if (!enabled) return;
        try {
            sync();
        } catch (RuntimeException e) {
            LOG.warn("模拟抄表失败：{}", e.getMessage());
        }
    }

    /**
     * 按生产记录重算从模拟起点到当前整点的累计表码，只写有变化或新增的行。
     *
     * <p>每次同步都重算全区间而不是只在末尾追加：生产记录事后补录或更正时，已生成的
     * 表码必须一起回改，否则错误用量会永久留在历史里。读数总量是六块表、几千行，
     * 全量比对的开销可以忽略。</p>
     */
    void sync() {
        LocalDateTime until = clock.currentHour();
        if (!until.isAfter(simStart)) return;

        List<MeterTarget> targets = readings.meterTargets();
        if (targets.isEmpty()) return;

        Map<Long, Map<LocalDate, BigDecimal>> production =
                qualifiedOutputByWorkshop(targets, simStart.toLocalDate(), until.toLocalDate());
        Set<Long> protectedSensors = new HashSet<>(readings.nonSimulatedSensors(
                targets.stream().map(MeterTarget::sensorId).toList()));

        int changedRows = 0;
        int changedSensors = 0;
        for (MeterTarget target : targets) {
            if (protectedSensors.contains(target.sensorId())) {
                LOG.warn("模拟抄表跳过表计 {}（{}）：已存在非模拟读数，避免覆盖真实采集或手工抄表",
                        target.sensorCode(), target.sensorName());
                continue;
            }
            List<Reading> desired = series(target, production, until);
            List<Reading> changed = changedRows(target, desired);
            if (changed.isEmpty()) continue;
            readings.insertAll(changed);
            changedRows += changed.size();
            changedSensors++;
        }
        if (changedRows > 0) {
            LOG.info("模拟抄表：{} 块表计按实际生产记录写入/更新 {} 笔累计读数，截至 {}",
                    changedSensors, changedRows, until);
        } else {
            LOG.info("模拟抄表：{} 块表计累计读数已与生产记录一致，无需写入（截至 {}）",
                    targets.size() - protectedSensors.size(), until);
        }
    }

    /** 从起点到当前整点的完整表码序列；非生产时段表码不变。 */
    private List<Reading> series(MeterTarget target,
                                 Map<Long, Map<LocalDate, BigDecimal>> production,
                                 LocalDateTime until) {
        BigDecimal multiplier = multiplier(target);
        LoadCurve curve = curveFor(target.energyCode());
        BigDecimal starting = startingCode(target.energyCode());
        List<Reading> rows = new ArrayList<>();
        rows.add(new Reading(target.sensorId(), simStart, starting, multiplier, SOURCE, false));

        LocalDateTime lastDayStart = until.toLocalDate().atStartOfDay();
        BigDecimal dayBase = starting;
        for (LocalDate date = simStart.toLocalDate(); !date.isAfter(until.toLocalDate()); date = date.plusDays(1)) {
            int endHour = date.atStartOfDay().equals(lastDayStart) ? until.getHour() : 24;
            if (endHour == 0) break;
            BigDecimal daily = dailyUsage(target, date, production);
            for (int hour = 0; hour < endHour; hour++) {
                BigDecimal usedSoFar = curve.consumedThrough(daily, hour + 1);
                BigDecimal rawIncrement = usedSoFar.divide(multiplier, 6, RoundingMode.HALF_UP);
                rows.add(new Reading(target.sensorId(), date.atStartOfDay().plusHours(hour + 1L),
                        dayBase.add(rawIncrement), multiplier, SOURCE, false));
            }
            dayBase = dayBase.add(daily.divide(multiplier, 6, RoundingMode.HALF_UP));
        }
        return rows;
    }

    /** 只挑出与库里已有读数的表码/倍率不同的行，避免每小时重写不变的历史。 */
    private List<Reading> changedRows(MeterTarget target, List<Reading> desired) {
        if (desired.isEmpty()) return List.of();
        LocalDateTime to = desired.get(desired.size() - 1).readingAt();
        NavigableMap<LocalDateTime, Reading> existing =
                readings.index(List.of(target.sensorId()), simStart, to).get(target.sensorId());
        if (existing == null || existing.isEmpty()) return desired;
        List<Reading> changed = new ArrayList<>();
        for (Reading row : desired) {
            Reading old = existing.get(row.readingAt());
            if (old == null || old.cumulative().compareTo(row.cumulative()) != 0
                    || old.multiplier().compareTo(row.multiplier()) != 0) {
                changed.add(row);
            }
        }
        return changed;
    }

    /**
     * 某车间某日的总用量：合格产量（吨）× 单位能耗定额。无产量记录或零产出时为 0，
     * 当日表码不变——不能把「这天没生产」继续按前一天的规模抄出用量。
     */
    BigDecimal dailyUsage(MeterTarget target, LocalDate date,
                          Map<Long, Map<LocalDate, BigDecimal>> production) {
        Map<LocalDate, BigDecimal> byDate = production.get(target.workshopId());
        BigDecimal ton = byDate == null ? null : byDate.get(date);
        if (ton == null || ton.signum() <= 0) return BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP);
        return ton.multiply(intensity(target, target.energyCode())).setScale(6, RoundingMode.HALF_UP);
    }

    /**
     * 单位产量能耗（每吨）。铜丝车间（拉丝）没有煤气消耗，冷却水单耗也高于铜杆车间；
     * 铜杆车间的煤气与电对应熔炼、保温、连铸、轧制设备，水对应冷却。
     */
    static BigDecimal intensity(MeterTarget target, String energyCode) {
        boolean wire = isWireWorkshop(target);
        return switch (energyCode) {
            case "ELECTRICITY" -> ELECTRICITY_PER_TON;
            case "WATER" -> wire ? WATER_PER_TON_WIRE : WATER_PER_TON_ROD;
            case "GAS", "COAL_GAS" -> wire ? BigDecimal.ZERO : GAS_PER_TON_ROD;
            default -> BigDecimal.ZERO;
        };
    }

    private static boolean isWireWorkshop(MeterTarget target) {
        String code = target.workshopCode();
        String type = target.workshopType();
        return "WS-WIRE".equalsIgnoreCase(code == null ? "" : code.trim())
                || (type != null && type.contains("拉丝"));
    }

    private Map<Long, Map<LocalDate, BigDecimal>> qualifiedOutputByWorkshop(
            List<MeterTarget> targets, LocalDate from, LocalDate to) {
        Map<Long, Map<LocalDate, BigDecimal>> index = new HashMap<>();
        Set<Long> workshopIds = new HashSet<>();
        for (MeterTarget target : targets) workshopIds.add(target.workshopId());
        for (long workshopId : workshopIds) {
            Map<LocalDate, BigDecimal> byDate = new HashMap<>();
            for (OutputFact fact : outputs.outputFacts(workshopId, from, to)) {
                if (!"QUALIFIED_OUTPUT".equals(fact.recordType())
                        || fact.quantityTon() == null || fact.quantityTon().signum() <= 0) {
                    continue;
                }
                byDate.merge(fact.actualDate(), fact.quantityTon(), BigDecimal::add);
            }
            index.put(workshopId, byDate);
        }
        return index;
    }

    private static LoadCurve curveFor(String energyCode) {
        return CURVES.getOrDefault(energyCode, CURVES.get("ELECTRICITY"));
    }

    private static BigDecimal startingCode(String energyCode) {
        return STARTING_CODE.getOrDefault(energyCode, new BigDecimal("10000.000000"));
    }

    private static BigDecimal multiplier(MeterTarget target) {
        return target.multiplier() == null || target.multiplier().signum() <= 0
                ? BigDecimal.ONE : target.multiplier();
    }

    private static LocalDateTime parseStart(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_SIM_START;
        try {
            return LocalDateTime.parse(raw.trim()).truncatedTo(ChronoUnit.HOURS).toLocalDate().atStartOfDay();
        } catch (DateTimeParseException e) {
            LOG.warn("phase2.energy.meter-reading.sim-start 无法解析为日期时间（{}），已用缺省起点 {}",
                    raw, DEFAULT_SIM_START);
            return DEFAULT_SIM_START;
        }
    }

    /**
     * 一天的负荷曲线：前缀和用于把当日总量按小时累计分配。
     * 第 h 小时结束时的累计占比 = prefix[h+1] / total，相邻两个累计值相减就是该小时用量，
     * 最后第 24 小时正好落在 100%，整日相加不因四舍五入丢量。
     */
    private static final class LoadCurve {
        private final int[] prefix;
        private final int total;

        private LoadCurve(int[] prefix) {
            this.prefix = prefix;
            this.total = prefix[prefix.length - 1];
        }

        static LoadCurve of(int[] weights) {
            int[] prefix = new int[weights.length + 1];
            for (int i = 0; i < weights.length; i++) prefix[i + 1] = prefix[i] + weights[i];
            return new LoadCurve(prefix);
        }

        BigDecimal consumedThrough(BigDecimal daily, int hour) {
            if (daily.signum() == 0) return BigDecimal.ZERO.setScale(6, RoundingMode.HALF_UP);
            int through = prefix[Math.min(Math.max(hour, 0), 24)];
            return daily.multiply(BigDecimal.valueOf(through))
                    .divide(BigDecimal.valueOf(total), 6, RoundingMode.HALF_UP);
        }
    }
}
