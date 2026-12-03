package cn.copper.phase2.energy;

import cn.copper.phase2.energy.EnergySourceRepository.DayReading;
import cn.copper.phase2.energy.EnergySourceRepository.HourReading;
import cn.copper.phase2.energy.EnergySourceRepository.MeterRow;
import cn.copper.phase2.energy.EnergyStatModels.MissingItem;
import cn.copper.phase2.energy.MeterReadingRepository.Reading;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * 单个统计时段、单种能源的完整性判定。
 *
 * <p>E01 总量、E02 日来源对「这段时间到底算不算完整」必须给出同一答案，
 * 所以判定只写在这一处。规则来自《数据与计算设计》第 2 节的表计选择表，落到代码是五条：</p>
 * <ol>
 *   <li>整天覆盖时，日表有 GOOD 行优先采用，明确零消耗保留为零；</li>
 *   <li>整天覆盖但日表缺行时看小时，且必须 24 个唯一小时桶全部 GOOD 才可回补；</li>
 *   <li>时段只覆盖半天时只用小时读数，<b>不拿日值按比例折算</b>——折算出来的数进了成本
 *       就再也分不清是真测的还是算的；</li>
 *   <li>覆盖范围未与一期核验前，即使数据 GOOD 也只能算部分已知——"有一行数据"不等于
 *       "这段的计量范围完整"；</li>
 *   <li>BAD / NO_DATA 的读数不可采信，但其存在要作为缺项返回，便于追溯。</li>
 * </ol>
 *
 * <p>这个类不查库，输入是已取好的行，因此可以用构造好的边界用例直接验证。</p>
 */
class EnergyUsageResolver {
    static final String GOOD = "GOOD";

    static final String CODE_METER_NOT_CONFIGURED = "METER_NOT_CONFIGURED";
    static final String CODE_MULTI_METER_UNVERIFIED = "MULTI_METER_COVERAGE_UNVERIFIED";
    static final String CODE_QUALITY_NOT_GOOD = "QUALITY_NOT_GOOD";
    static final String CODE_SOURCE_ROW_MISSING = "SOURCE_ROW_MISSING";
    static final String CODE_HOUR_INCOMPLETE = "HOUR_COVERAGE_INCOMPLETE";
    static final String CODE_COVERAGE_UNVERIFIED = "COVERAGE_UNVERIFIED";

    static final String METHOD_HOUR_ROLLUP = "HOUR_ROLLUP";
    /** 由表计累计读数相减得到。这是表计本来的工作方式，其余方法都是它的替代品。 */
    static final String METHOD_READING_DIFF = "READING_DIFF";

    private static final String SOURCE_METER = "ENERGY_METER";
    private static final String SOURCE_READING = "ENERGY_READING";
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");

    /**
     * 质量码翻成业务话。缺项文案是给车间和财务看的，写 {@code PARTIAL} 等于没说；
     * 但也不能只写「异常」——要和「读数质量」列上的词一致，否则同一行两处说法不同。
     */
    private static String qualityText(String quality) {
        return switch (quality == null ? "" : quality) {
            case "GOOD" -> "数据正常";
            case "PARTIAL" -> "部分有效";
            case "BAD" -> "数据异常";
            case "NO_DATA" -> "暂无数据";
            default -> "质量未知";
        };
    }

    /**
     * 覆盖范围是否已与一期核验。默认 false：一期对接尚未完成，无法证明「一行 GOOD 日数据
     * 覆盖了车间全天」。核验完成后由配置打开，E01/E02 才会返回 COMPLETE。
     */
    private final boolean coverageVerified;

    EnergyUsageResolver(boolean coverageVerified) {
        this.coverageVerified = coverageVerified;
    }

    /**
     * 一段时段的判定结果。
     *
     * @param value       仅 COMPLETE 时有值
     * @param known       可追溯已知部分；明确零为 {@code ZERO}，无从追溯为 null
     * @param meters      参与本时段计算的表计，多表计时上层不给单一身份
     */
    record DayUsage(
            BigDecimal value,
            BigDecimal known,
            String completeness,
            String qualityStatus,
            String calculationMethod,
            OffsetDateTime refreshTime,
            List<MeterRow> meters,
            List<MissingItem> missingItems) {}

    DayUsage resolve(String energyType, String energyName, String unit, List<MeterRow> meters,
                     Map<Long, Map<LocalDate, DayReading>> dayIndex,
                     Map<Long, Map<LocalDate, List<HourReading>>> hourIndex,
                     long workshopId, LocalDate date) {
        String workshopText = String.valueOf(workshopId);
        return combine(meters, workshopId, energyType, energyName, date, meter -> singleMeter(meter,
                dayIndex.getOrDefault(meter.sensorId(), Map.of()).get(date),
                hourIndex.getOrDefault(meter.sensorId(), Map.of()).getOrDefault(date, List.of()),
                energyType, energyName, unit, workshopText, date));
    }

    /**
     * 统计时间窗落在某个自然日内的判定。
     *
     * <p>整天覆盖时与 {@link #resolve} 完全同口径，保证「选整日」和「选到 23:00」得到同一个数；
     * 只覆盖半天时改用小时读数，绝不用日值按小时比例折算。</p>
     */
    DayUsage resolveWindow(String energyType, String energyName, String unit, List<MeterRow> meters,
                           Map<Long, Map<LocalDate, DayReading>> dayIndex,
                           Map<Long, Map<LocalDate, List<HourReading>>> hourIndex,
                           Map<Long, NavigableMap<LocalDateTime, Reading>> readingIndex,
                           long workshopId, LocalDate date,
                           LocalDateTime windowStart, LocalDateTime windowEnd) {
        boolean fullDay = windowStart.equals(date.atStartOfDay())
                && windowEnd.equals(date.plusDays(1).atStartOfDay());
        if (fullDay) {
            return resolve(energyType, energyName, unit, meters, dayIndex, hourIndex, workshopId, date);
        }
        String workshopText = String.valueOf(workshopId);
        return combine(meters, workshopId, energyType, energyName, date, meter -> {
            Single byReadings = readingWindow(meter, readingIndex.get(meter.sensorId()),
                    energyType, energyName, workshopText, date, windowStart, windowEnd);
            if (byReadings != null) return byReadings;
            return singleMeterWindow(meter,
                    hourIndex.getOrDefault(meter.sensorId(), Map.of()).getOrDefault(date, List.of()),
                    energyType, energyName, unit, workshopText, date, windowStart, windowEnd);
        });
    }

    /**
     * 时段用量直接由两端表码相减。
     *
     * <p>只要窗口两端各有读数，就能算出这段的用量——哪怕中间半小时读数都没有。
     * 这比「把小时用量加起来」更贴表计的真实工作方式：加法一旦漏抄就缺一格，
     * 减法只看两端。</p>
     *
     * <p>端点不齐时返回 null，交回按小时判定，让缺项说明落在「哪几个小时没有读数」上，
     * 而不是笼统一句「算不出来」。</p>
     */
    private Single readingWindow(MeterRow meter, NavigableMap<LocalDateTime, Reading> readings,
                                 String energyType, String energyName, String workshopText,
                                 LocalDate date, LocalDateTime windowStart, LocalDateTime windowEnd) {
        if (readings == null || readings.isEmpty()) return null;
        Optional<MeterReadingDiff.Usage> usage = MeterReadingDiff.between(readings, windowStart, windowEnd);
        if (usage.isEmpty()) return null;
        MeterReadingDiff.Usage hit = usage.get();
        OffsetDateTime refresh = hit.end().readingAt().atZone(MeterReadingRepository.ZONE).toOffsetDateTime();
        String sensorText = String.valueOf(meter.sensorId());
        if (coverageVerified) {
            return new Single(hit.value(), hit.value(), EnergyStatModels.COMPLETE,
                    GOOD, METHOD_READING_DIFF, refresh, List.of());
        }
        return new Single(null, hit.value(), EnergyStatModels.PARTIAL,
                GOOD, METHOD_READING_DIFF, refresh, List.of(new MissingItem(CODE_COVERAGE_UNVERIFIED,
                SOURCE_READING, sensorText, workshopText, date, energyType,
                "表码差值已算出，但该表计的计量范围尚未与一期台账核对，暂按已知用量显示。请核对覆盖范围后重新统计")));
    }

    /** 把各表计的判定合并成一个车间的结果。单表与多表、日读与小时读都在这里收口。 */
    private DayUsage combine(List<MeterRow> meters, long workshopId, String energyType, String energyName,
                             LocalDate date, Function<MeterRow, Single> judge) {
        String workshopText = String.valueOf(workshopId);
        if (meters.isEmpty()) {
            return new DayUsage(null, null, EnergyStatModels.MISSING, null, null, null, List.of(),
                    List.of(new MissingItem(CODE_METER_NOT_CONFIGURED, SOURCE_METER, null, workshopText, date,
                            energyType, "本车间未配置" + energyName + "总表，该车间" + energyName
                                    + "用量无法统计。设备分表不作为车间用量顶替，请确认是否需新增总表")));
        }

        List<MissingItem> missing = new ArrayList<>();
        List<MeterRow> used = new ArrayList<>();
        List<BigDecimal> knownParts = new ArrayList<>();
        List<BigDecimal> valueParts = new ArrayList<>();
        boolean allComplete = true;
        String quality = null;
        String method = null;
        OffsetDateTime refresh = null;

        for (MeterRow meter : meters) {
            Single single = judge.apply(meter);
            used.add(meter);
            missing.addAll(single.missingItems());

            if (single.known() != null) knownParts.add(single.known());
            if (EnergyStatModels.COMPLETE.equals(single.completeness())) valueParts.add(single.value());
            else allComplete = false;

            if (quality == null) quality = single.qualityStatus();
            if (method == null) method = single.calculationMethod();
            if (refresh == null || (single.refreshTime() != null && single.refreshTime().isAfter(refresh))) {
                refresh = single.refreshTime();
            }
        }

        if (meters.size() > 1) {
            missing.add(new MissingItem(CODE_MULTI_METER_UNVERIFIED, SOURCE_METER, null, workshopText, date,
                    energyType, "本车间有 " + meters.size() + " 块" + energyName
                            + "总表，各自的计量范围尚未核实，当前按合计显示。请核对总表配置后重新统计"));
        }

        BigDecimal known = knownParts.isEmpty() ? null : knownParts.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        if (allComplete) {
            BigDecimal value = valueParts.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
            return new DayUsage(value, known == null ? value : known, EnergyStatModels.COMPLETE,
                    quality, method, refresh, used, missing);
        }
        String completeness = known == null ? EnergyStatModels.MISSING : EnergyStatModels.PARTIAL;
        return new DayUsage(null, known, completeness, quality, method, refresh, used, missing);
    }

    /**
     * 一台表计一整天的判定。
     *
     * <p>日行存在就不再叠加小时：两者是同一消费范围的两种粒度，相加会把耗电量算成两倍。
     * 只有日行缺失时才用完整 24 小时回补。</p>
     */
    private Single singleMeter(MeterRow meter, DayReading day, List<HourReading> hours,
                               String energyType, String energyName, String unit,
                               String workshopText, LocalDate date) {
        String sensorText = String.valueOf(meter.sensorId());
        if (day != null) {
            String quality = day.qualityStatus();
            if (!GOOD.equals(quality)) {
                // PARTIAL 的读数可作已知部分；BAD / NO_DATA 不可采信，连已知部分都不给。
                BigDecimal known = "PARTIAL".equals(quality) ? day.consumption() : null;
                return new Single(null, known,
                        known == null ? EnergyStatModels.MISSING : EnergyStatModels.PARTIAL,
                        quality, day.calculationMethod(), day.refreshTime(), List.of(new MissingItem(CODE_QUALITY_NOT_GOOD,
                        SOURCE_READING, sensorText, workshopText, date, energyType,
                        "该日读数为" + qualityText(quality) + "，表计当日用量不能作为完整值。请核实采集是否中断后重新统计")));
            }
            BigDecimal consumption = day.consumption() == null ? BigDecimal.ZERO : day.consumption();
            if (coverageVerified) {
                return new Single(consumption, consumption, EnergyStatModels.COMPLETE,
                        quality, day.calculationMethod(), day.refreshTime(), List.of());
            }
            return new Single(null, consumption, EnergyStatModels.PARTIAL,
                    quality, day.calculationMethod(), day.refreshTime(), List.of(new MissingItem(CODE_COVERAGE_UNVERIFIED,
                    SOURCE_READING, sensorText, workshopText, date, energyType,
                    "该日读数正常，但该表计的计量范围尚未与一期台账核对，暂按已知用量显示。请核对覆盖范围后重新统计")));
        }

        if (hours.isEmpty()) {
            return new Single(null, null, EnergyStatModels.MISSING, null, null, null,
                    List.of(new MissingItem(CODE_SOURCE_ROW_MISSING, SOURCE_READING, sensorText, workshopText, date,
                            energyType, "该日未采到" + energyName + "表读数，当天用量无法给出。请核实表计在线状态，恢复采集后重新统计")));
        }

        HourScan scan = scanHours(hours, date.atStartOfDay(), date.plusDays(1).atStartOfDay());
        if (scan.usableHours() == 24) {
            if (coverageVerified) {
                return new Single(scan.consumption(), scan.consumption(), EnergyStatModels.COMPLETE,
                        GOOD, METHOD_HOUR_ROLLUP, scan.latest(), List.of());
            }
            return new Single(null, scan.consumption(), EnergyStatModels.PARTIAL,
                    GOOD, METHOD_HOUR_ROLLUP, scan.latest(), List.of(new MissingItem(CODE_COVERAGE_UNVERIFIED,
                    SOURCE_READING, sensorText, workshopText, date, energyType,
                    "当天用量由 24 个小时读数合计得出，但该表计的计量范围尚未与一期台账核对，暂按已知用量显示。请核对覆盖范围后重新统计")));
        }

        BigDecimal known = scan.usableHours() > 0 ? scan.consumption() : null;
        return new Single(null, known, known == null ? EnergyStatModels.MISSING : EnergyStatModels.PARTIAL,
                known == null ? null : EnergyStatModels.PARTIAL, METHOD_HOUR_ROLLUP, scan.latest(),
                List.of(new MissingItem(CODE_HOUR_INCOMPLETE, SOURCE_READING, sensorText, workshopText, date,
                        energyType, "当天仅采到 " + scan.usableHours() + " 个小时的可用读数（应为 24 个），无法合计为整天用量。缺失时段不补数，请核实采集是否中断")));
    }

    /**
     * 一台表计在一个时段内的判定（时段不足整天时才走这里）。
     *
     * <p>应有小时数与可用小时数必须一起看：8 小时里只有 6 小时可用，这段就是部分已知，
     * 剩下 2 小时既不推算也不按比例补。</p>
     */
    private Single singleMeterWindow(MeterRow meter, List<HourReading> hours, String energyType,
                                     String energyName, String unit, String workshopText,
                                     LocalDate date, LocalDateTime windowStart, LocalDateTime windowEnd) {
        String sensorText = String.valueOf(meter.sensorId());
        int expected = (int) ChronoUnit.HOURS.between(windowStart, windowEnd);
        HourScan scan = scanHours(hours, windowStart, windowEnd);

        if (scan.usableHours() == expected) {
            if (coverageVerified) {
                return new Single(scan.consumption(), scan.consumption(), EnergyStatModels.COMPLETE,
                        scan.quality(), scan.method(), scan.latest(), List.of());
            }
            return new Single(null, scan.consumption(), EnergyStatModels.PARTIAL,
                    scan.quality(), scan.method(), scan.latest(), List.of(new MissingItem(CODE_COVERAGE_UNVERIFIED,
                    SOURCE_READING, sensorText, workshopText, date, energyType,
                    "该时段用量由 " + expected + " 个小时读数合计得出，但该表计的计量范围尚未与一期台账核对，暂按已知用量显示。请核对覆盖范围后重新统计")));
        }

        BigDecimal known = scan.usableHours() > 0 ? scan.consumption() : null;
        return new Single(null, known, known == null ? EnergyStatModels.MISSING : EnergyStatModels.PARTIAL,
                known == null ? null : EnergyStatModels.PARTIAL, scan.method(), scan.latest(),
                List.of(new MissingItem(CODE_HOUR_INCOMPLETE, SOURCE_READING, sensorText, workshopText, date,
                        energyType, "统计时段 " + windowLabel(date, windowStart, windowEnd) + " 应采 " + expected
                        + " 个小时读数，实际可用 " + scan.usableHours() + " 个。缺失时段不补数、不按比例折算，请核实采集是否中断")));
    }

    /**
     * 扫一个左闭右开时段内的小时读数。
     *
     * <p>同一个小时桶出现多行时只认刷新时间最新的那行：采集重跑会在同一桶写出多行，
     * 全加进来等于把那一小时的耗电算成两倍。</p>
     */
    private HourScan scanHours(List<HourReading> hours, LocalDateTime start, LocalDateTime end) {
        Map<LocalDateTime, HourReading> buckets = new LinkedHashMap<>();
        for (HourReading hour : hours) {
            LocalDateTime key = hour.bucketTime().atZoneSameInstant(java.time.ZoneId.of("Asia/Shanghai"))
                    .toLocalDateTime().truncatedTo(ChronoUnit.HOURS);
            if (key.isBefore(start) || !key.isBefore(end)) continue;
            HourReading existing = buckets.get(key);
            if (existing == null || isNewer(hour, existing)) buckets.put(key, hour);
        }

        BigDecimal consumption = BigDecimal.ZERO;
        int usable = 0;
        int nonGood = 0;
        Set<String> methods = new LinkedHashSet<>();
        OffsetDateTime latest = null;
        for (HourReading hour : buckets.values()) {
            boolean good = GOOD.equals(hour.qualityStatus());
            boolean usableHour = good
                    && hour.consumption() != null && hour.consumption().signum() >= 0
                    && hour.calculationMethod() != null && !"NO_DATA".equals(hour.calculationMethod());
            if (usableHour) {
                consumption = consumption.add(hour.consumption());
                usable++;
                methods.add(hour.calculationMethod());
            } else if (!good) {
                nonGood++;
            }
            if (hour.refreshTime() != null && (latest == null || hour.refreshTime().isAfter(latest))) {
                latest = hour.refreshTime();
            }
        }
        String method = methods.size() == 1 ? methods.iterator().next()
                : (methods.isEmpty() ? null : EnergyStatModels.METHOD_MIXED);
        String quality = usable == 0 ? null : (nonGood > 0 ? EnergyStatModels.PARTIAL : GOOD);
        return new HourScan(buckets.size(), usable, nonGood, consumption, quality, method, latest);
    }

    /** 时段的展示写法：{@code 08:00—18:00}，覆盖到当日末尾时写 {@code 24:00}。 */
    private static String windowLabel(LocalDate date, LocalDateTime start, LocalDateTime end) {
        String endText = end.equals(date.plusDays(1).atStartOfDay()) ? "24:00" : end.toLocalTime().format(CLOCK);
        return start.toLocalTime().format(CLOCK) + "—" + endText;
    }

    private static boolean isNewer(HourReading candidate, HourReading existing) {
        if (candidate.refreshTime() == null) return false;
        if (existing.refreshTime() == null) return true;
        return candidate.refreshTime().isAfter(existing.refreshTime());
    }

    /** 单台表计的中间结果，合并多表计前不留痕。 */
    private record Single(BigDecimal value, BigDecimal known, String completeness, String qualityStatus,
                          String calculationMethod, OffsetDateTime refreshTime, List<MissingItem> missingItems) {}

    /** 小时扫描结果：桶数、可用小时数、非 GOOD 小时数、已用量的和。 */
    private record HourScan(int hours, int usableHours, int nonGoodHours, BigDecimal consumption,
                            String quality, String method, OffsetDateTime latest) {}

    /**
     * 把一段时间的判定合并成一个汇总。
     *
     * <p>只有每一段都完整才叫完整；任一段缺测，整段就是部分已知——跨月总量最容易被
     * 「大部分天数有数」掩盖掉其中一天的缺口。缺项超过 {@code limit} 条时截断，
     * 并明确告知还有多少条未列出，而不是静默丢弃。</p>
     */
    static EnergyStatModels.EnergyQuantity aggregate(String unit, List<DayUsage> days, int scale, int limit) {
        List<MissingItem> missing = new ArrayList<>();
        boolean allComplete = !days.isEmpty();
        List<BigDecimal> knownParts = new ArrayList<>();

        for (DayUsage day : days) {
            if (day.known() != null) knownParts.add(day.known());
            if (!EnergyStatModels.COMPLETE.equals(day.completeness())) allComplete = false;
            missing.addAll(day.missingItems());
        }

        BigDecimal known = knownParts.isEmpty() ? null
                : knownParts.stream().reduce(BigDecimal.ZERO, BigDecimal::add);

        List<MissingItem> shown = missing;
        if (missing.size() > limit) {
            shown = new ArrayList<>(missing.subList(0, limit));
            shown.add(new MissingItem("MISSING_ITEMS_TRUNCATED", null, null, null, null, null,
                    "另有 " + (missing.size() - limit) + " 条缺项未逐条列出"));
        }

        if (allComplete && known != null) {
            return new EnergyStatModels.EnergyQuantity(unit, format(known, scale), format(known, scale),
                    null, null, EnergyStatModels.COMPLETE, List.of());
        }
        if (known == null) {
            return new EnergyStatModels.EnergyQuantity(unit, null, null, null, null,
                    EnergyStatModels.MISSING, shown);
        }
        return new EnergyStatModels.EnergyQuantity(unit, null, format(known, scale), null, null,
                EnergyStatModels.PARTIAL, shown);
    }

    static String format(BigDecimal value, int scale) {
        return value == null ? null : value.setScale(scale, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    /** 按表计、日期索引日读数。同表计同日多行时保留刷新时间最新的一行。 */
    static Map<Long, Map<LocalDate, DayReading>> indexDays(List<DayReading> rows) {
        Map<Long, Map<LocalDate, DayReading>> index = new HashMap<>();
        for (DayReading row : rows) {
            Map<LocalDate, DayReading> byDate = index.computeIfAbsent(row.sensorId(), key -> new HashMap<>());
            DayReading existing = byDate.get(row.statisticDate());
            if (existing == null || isNewerDay(row, existing)) byDate.put(row.statisticDate(), row);
        }
        return index;
    }

    private static boolean isNewerDay(DayReading candidate, DayReading existing) {
        if (candidate.refreshTime() == null) return false;
        if (existing.refreshTime() == null) return true;
        return candidate.refreshTime().isAfter(existing.refreshTime());
    }

    /** 按表计、日期索引小时读数；同一小时桶的多行留给具体判定时再挑。 */
    static Map<Long, Map<LocalDate, List<HourReading>>> indexHours(List<HourReading> rows) {
        Map<Long, Map<LocalDate, List<HourReading>>> index = new HashMap<>();
        for (HourReading row : rows) {
            LocalDate date = row.bucketTime().atZoneSameInstant(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
            index.computeIfAbsent(row.sensorId(), key -> new HashMap<>())
                    .computeIfAbsent(date, key -> new ArrayList<>()).add(row);
        }
        return index;
    }

}
