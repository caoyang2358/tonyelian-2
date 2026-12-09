package cn.copper.phase2.energy;

import cn.copper.phase2.common.DataClock;
import cn.copper.phase2.energy.MeterReadingRepository.MeterTarget;
import cn.copper.phase2.energy.MeterReadingRepository.Reading;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;

/**
 * 模拟抄表：按固定间隔给每块车间总表追加一笔累计读数。
 *
 * <p>这与「用脚本把用量灌进表里」是两件不同的事。灌进去的是一份结论，跑完就停在那里，
 * 时间往前走数据不会长；这里记的是表码，程序每小时自己往前推一笔，用量由
 * {@link MeterReadingDiff} 相减得出。所以：</p>
 * <ul>
 *   <li>换台机器部署，等一个周期数据自己就长出来，不像以前要先记得跑一遍 SQL；</li>
 *   <li>抄表间隔是数据本身的属性，调成 4 小时或 6 小时只是改配置，不用改算法；</li>
 *   <li>「这个数怎么来的」始终查得到：哪两笔读数、相差多少、乘了多少倍率。</li>
 * </ul>
 *
 * <p>首次启动时若读数表为空，用一期已有的小时用量反推一份累计表码作为起点。
 * 反推只决定读数的绝对值，不改变任何差值，因此页面上的数与切换到读数法之前完全一致。</p>
 */
@Component
public class MeterReadingGenerator {

    private static final Logger LOG = LoggerFactory.getLogger(MeterReadingGenerator.class);
    private static final String SOURCE = "SIMULATED";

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

    /** 没有历史用量时的缺省小时量（车间级总表量级）。 */
    private static final Map<String, BigDecimal> FALLBACK_HOURLY = Map.of(
            "ELECTRICITY", new BigDecimal("600"),
            "WATER", new BigDecimal("20"),
            "GAS", new BigDecimal("50"),
            "COAL_GAS", new BigDecimal("50"));

    private final MeterReadingRepository readings;
    private final JdbcTemplate jdbc;
    private final DataClock clock;
    private final boolean enabled;

    public MeterReadingGenerator(MeterReadingRepository readings, JdbcTemplate jdbc, DataClock clock,
                                 @Value("${phase2.energy.meter-reading.enabled:true}") boolean enabled) {
        this.readings = readings;
        this.jdbc = jdbc;
        this.clock = clock;
        this.enabled = enabled;
    }

    /**
     * 启动时补齐。放在 {@code ApplicationReadyEvent} 而不是构造器里：构造器执行时
     * 数据源可能还没就绪，失败会把整个应用拖起不来。抄表是后台的事，不该挡住服务启动。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!enabled) {
            LOG.info("模拟抄表已关闭（phase2.energy.meter-reading.enabled=false）");
            return;
        }
        try {
            seedIfEmpty();
            catchUp();
        } catch (RuntimeException e) {
            LOG.warn("模拟抄表启动补齐失败：{}", e.getMessage());
        }
    }

    /** 整点后第 5 分钟抄一次，给上游采集留出落数时间。 */
    @Scheduled(cron = "${phase2.energy.meter-reading.cron:0 5 * * * *}")
    public void onSchedule() {
        if (!enabled) return;
        try {
            catchUp();
        } catch (RuntimeException e) {
            LOG.warn("模拟抄表失败：{}", e.getMessage());
        }
    }

    /** 读数表为空时，用一期已有小时用量反推累计表码。 */
    void seedIfEmpty() {
        if (!readings.isEmpty()) return;
        List<MeterTarget> targets = readings.meterTargets();
        List<Reading> rows = new ArrayList<>();
        for (MeterTarget target : targets) {
            rows.addAll(seedFromHistory(target));
        }
        if (rows.isEmpty()) {
            LOG.info("模拟抄表：没有可反推的历史用量，等第一个整点自行开始");
            return;
        }
        int written = readings.insertAll(rows);
        LOG.info("模拟抄表初始化：{} 块表计，写入 {} 笔累计读数", targets.size(), written);
    }

    /**
     * 把一小时一行的用量还原成「只增不减的表码」：{@code 本笔表码 = 起始表码 + 之前所有小时之和}。
     *
     * <p>这样还原出来的读数和一期用量是同一份事实，只换了一种记法。中间若有小时缺口，
     * 表码照样连续，缺口体现为「那一段跨了几小时」，端点差值仍给出真实总量。</p>
     *
     * <p>两处细节：</p>
     * <ul>
     *   <li><b>累加的量要除以倍率</b>。dws 里的用量是已乘过倍率的实耗，而读数存的是表计原始码，
     *       差值出来还要再乘一次倍率。若不除，接上 CT 变比 40 的真表，用量会放大 40 倍。
     *       当前六块表的倍率都是 1，所以这一点在没有真表之前看不出差别，属于提前堵住。</li>
     *   <li><b>只补到「当前时刻」为止</b>。表计不可能有未来的抄表记录，明天的读数一旦存在，
     *       今天的用量就会被算成已完成。</li>
     * </ul>
     */
    private List<Reading> seedFromHistory(MeterTarget target) {
        List<Bucket> buckets = jdbc.query("""
                        SELECT bucket_time, consumption FROM dws_energy_hour
                         WHERE sensor_id = ? AND bucket_time < ? ORDER BY bucket_time
                        """,
                (rs, row) -> new Bucket(rs.getTimestamp("bucket_time").toLocalDateTime(),
                        rs.getBigDecimal("consumption") == null ? BigDecimal.ZERO : rs.getBigDecimal("consumption")),
                target.sensorId(), clock.currentHour());

        BigDecimal multiplier = multiplier(target);
        BigDecimal running = startingCode(target.energyCode());
        List<Reading> rows = new ArrayList<>();
        LocalDateTime last = null;
        for (Bucket bucket : buckets) {
            rows.add(new Reading(target.sensorId(), bucket.at(), running, multiplier, SOURCE, false));
            running = running.add(bucket.consumption().divide(multiplier, 6, RoundingMode.HALF_UP));
            last = bucket.at();
        }
        if (last != null) {
            // 末笔读数：最后一个小时间隔的结束点，否则最后一段永远缺终点。
            rows.add(new Reading(target.sensorId(), last.plusHours(1), running, multiplier, SOURCE, false));
        }
        return rows;
    }

    /** 把每块表从最后一笔读数补到当前整点。已经追平的直接跳过。 */
    void catchUp() {
        LocalDateTime until = clock.currentHour();
        List<Reading> rows = new ArrayList<>();
        for (MeterTarget target : readings.meterTargets()) {
            Optional<Reading> last = readings.latest(target.sensorId());
            LocalDateTime cursor;
            BigDecimal cumulative;
            if (last.isEmpty()) {
                cursor = until.minusHours(24);
                cumulative = startingCode(target.energyCode());
            } else {
                cursor = last.get().readingAt();
                cumulative = last.get().cumulative();
            }
            if (!cursor.isBefore(until)) continue;

            BigDecimal average = averageHourly(target, cursor);
            BigDecimal multiplier = multiplier(target);
            while (cursor.isBefore(until)) {
                BigDecimal step = hourlyAmount(target.energyCode(), average, cursor);
                cursor = cursor.plusHours(1);
                cumulative = cumulative.add(step);
                rows.add(new Reading(target.sensorId(), cursor, cumulative, multiplier, SOURCE, false));
            }
        }
        if (rows.isEmpty()) return;
        readings.insertAll(rows);
        LOG.info("模拟抄表：新增 {} 笔累计读数，追到 {}", rows.size(), until);
    }

    /**
     * 近 24 小时的平均小时用量，作为继续外推的基准。
     *
     * <p>用最近的历史而不是写死一个数：车间减产后，模拟读数跟着降下来；
     * 写死的基准会让模拟数据越来越不像这个车间。</p>
     */
    private BigDecimal averageHourly(MeterTarget target, LocalDateTime reference) {
        NavigableMap<LocalDateTime, Reading> history =
                readings.index(List.of(target.sensorId()), reference.minusHours(25), reference)
                        .get(target.sensorId());
        if (history == null || history.size() < 2) return fallbackHourly(target.energyCode());
        BigDecimal total = BigDecimal.ZERO;
        int hours = 0;
        LocalDateTime from = history.firstKey();
        while (from.plusHours(1).compareTo(history.lastKey()) <= 0) {
            Optional<MeterReadingDiff.Usage> usage = MeterReadingDiff.between(history, from, from.plusHours(1));
            if (usage.isPresent()) {
                total = total.add(usage.get().value());
                hours++;
            }
            from = from.plusHours(1);
        }
        if (hours == 0) return fallbackHourly(target.energyCode());
        return total.divide(BigDecimal.valueOf(hours), 6, RoundingMode.HALF_UP);
    }

    /**
     * 某小时的模拟用量：基准 × 该小时的负荷权重，再叠一点抖动。
     *
     * <p>抖动按「表计 + 时刻」定种子，同一小时重跑得到同一个数——补数和重算不会互相打架。</p>
     */
    BigDecimal hourlyAmount(String energyCode, BigDecimal average, LocalDateTime hour) {
        int[] curve = curve(energyCode);
        int weight = curve[hour.getHour()];
        BigDecimal scaled = average.multiply(BigDecimal.valueOf(weight))
                .divide(BigDecimal.valueOf(1000), 6, RoundingMode.HALF_UP);
        long seed = (long) hour.getDayOfYear() * 100003L + hour.getHour() * 7919L + energyCode.hashCode();
        double jitter = 0.96 + (Math.abs(seed % 81) / 1000.0); // 0.960—1.040
        return scaled.multiply(BigDecimal.valueOf(jitter)).setScale(6, RoundingMode.HALF_UP);
    }

    private static int[] curve(String energyCode) {
        return switch (energyCode) {
            case "WATER" -> CURVE_WATER;
            case "GAS", "COAL_GAS" -> CURVE_GAS;
            default -> CURVE_ELECTRICITY;
        };
    }

    private static BigDecimal startingCode(String energyCode) {
        return STARTING_CODE.getOrDefault(energyCode, new BigDecimal("10000.000000"));
    }

    private static BigDecimal fallbackHourly(String energyCode) {
        return FALLBACK_HOURLY.getOrDefault(energyCode, new BigDecimal("10"));
    }

    private static BigDecimal multiplier(MeterTarget target) {
        return target.multiplier() == null || target.multiplier().signum() <= 0
                ? BigDecimal.ONE : target.multiplier();
    }

    private record Bucket(LocalDateTime at, BigDecimal consumption) {}
}
