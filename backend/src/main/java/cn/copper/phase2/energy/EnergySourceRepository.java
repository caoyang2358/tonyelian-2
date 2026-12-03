package cn.copper.phase2.energy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;

/**
 * S2-E01—E02 的来源读取。
 *
 * <p>只读。一期 {@code dim_sensor}、{@code dim_energy_type}、{@code dws_energy_day}、
 * {@code dws_energy_hour} 归一期采集维护，本模块不写一行——源数据的刷新由采集进程负责，
 * 二期只保存核算所需的快照。{@code p2_output_record} 由生产记录模块写入，这里同样只读。</p>
 *
 * <p>表计筛选刻意写得保守：必须同时满足「能源种类已登记、范围类型为车间、有车间归属、
 * 不是别人的子表计」。缺任一条都不进结果，让上层报「缺计量」——按名称相似去猜一台设备表
 * 当车间总表，比报缺测更糟。</p>
 */
@Repository
public class EnergySourceRepository {
    private static final Logger LOG = LoggerFactory.getLogger(EnergySourceRepository.class);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /**
     * 生产车间。先用字典里的类型匹配，再兜一层编码：
     * 一期字典的 {@code workshop_type} 是中文业务名，万一被改成别的写法（如「熔铸」），
     * 还有编码这一层，不至于整个统计页突然没有车间。
     */
    private static final String SELECT_WORKSHOPS = """
            SELECT workshop_id, workshop_code, workshop_name, workshop_type
              FROM dim_workshop
             WHERE enabled = 1
               AND (workshop_type IN ('熔炼', '拉丝') OR workshop_code IN ('WS-ROD', 'WS-WIRE'))
             ORDER BY workshop_id
            """;

    private static final String SELECT_WORKSHOP = """
            SELECT workshop_id, workshop_code, workshop_name, workshop_type
              FROM dim_workshop WHERE workshop_id = ?
            """;

    /**
     * 车间总表。{@code energy_scope_type = 'WORKSHOP'} 与 {@code parent_energy_sensor_id IS NULL}
     * 是「这是车间级总量、不是某台设备的子表」的判据；{@code energy_workshop_id} 必须指到本车间，
     * 防止把别的车间的表算进来。
     */
    private static final String SELECT_METERS = """
            SELECT s.sensor_id, s.sensor_code, s.sensor_name, t.energy_code
              FROM dim_sensor s
              JOIN dim_energy_type t ON t.energy_type_id = s.energy_type_id AND t.enabled = 1
             WHERE s.enabled = 1
               AND s.energy_workshop_id = ?
               AND s.energy_scope_type = 'WORKSHOP'
               AND s.parent_energy_sensor_id IS NULL
               AND t.energy_code IN (%s)
             ORDER BY s.sensor_id
            """;

    private static final String SELECT_DAYS = """
            SELECT sensor_id, statistic_date, consumption, quality_status, refresh_time
              FROM dws_energy_day
             WHERE sensor_id IN (%s) AND statistic_date BETWEEN ? AND ?
            """;

    /**
     * 区间内是否有日读数。筛选条件与 {@link #SELECT_METERS} 同口径：
     * 只有车间级总表（非子表计、已启用）的读数才代表「这个车间这一天真的用了这份能源」。
     */
    private static final String COUNT_CONSUMPTION = """
            SELECT COUNT(*)
              FROM dws_energy_day d
              JOIN dim_sensor s ON s.sensor_id = d.sensor_id
              JOIN dim_energy_type t ON t.energy_type_id = s.energy_type_id
             WHERE t.energy_code IN (%s)
               AND t.enabled = 1
               AND s.enabled = 1
               AND s.energy_scope_type = 'WORKSHOP'
               AND s.parent_energy_sensor_id IS NULL
               AND d.statistic_date >= ?
            """;

    private static final String SELECT_HOURS = """
            SELECT sensor_id, bucket_time, consumption, quality_status, calculation_method, refresh_time
              FROM dws_energy_hour
             WHERE sensor_id IN (%s) AND bucket_time >= ? AND bucket_time < ?
            """;

    /**
     * 只取两种会影响产量口径的记录：正数称重与明确零产出。
     * {@code EXECUTION} 只有起止时间、没有数量，混进来只会让分母变乱。
     */
    private static final String SELECT_OUTPUT_FACTS = """
            SELECT actual_date, record_type, qualified_quantity_ton
              FROM p2_output_record
             WHERE workshop_id = ? AND actual_date BETWEEN ? AND ?
               AND record_type IN ('QUALIFIED_OUTPUT', 'NO_OUTPUT')
            """;

    /**
     * 当日需要分摊的（车间，日期）组合。零产出日也要参与——那一天的能源不是不存在，
     * 只是不按比例分给订单，需要单独落一行说明。
     */
    private static final String SELECT_OUTPUT_DAYS = """
            SELECT DISTINCT workshop_id, actual_date
              FROM p2_output_record
             WHERE actual_date BETWEEN ? AND ?
               AND record_type IN ('QUALIFIED_OUTPUT', 'NO_OUTPUT')
             ORDER BY actual_date, workshop_id
            """;

    /**
     * 当日逐次称重。车间一按这个明细把能源归集到各次产出入库，
     * 所以必须带 {@code output_id}，不能用按日汇总的数量代替。
     */
    private static final String SELECT_OUTPUT_DETAIL = """
            SELECT output_id, workshop_id, actual_date, qualified_quantity_ton
              FROM p2_output_record
             WHERE workshop_id = ? AND actual_date = ?
               AND record_type = 'QUALIFIED_OUTPUT'
             ORDER BY output_id
            """;

    /**
     * 当日录全确认（S2-R19 写入的日状态）。
     *
     * <p>{@code confirmed_source_revision} 是确认那一刻的来源修订号。补录或更正会把
     * {@code source_revision} 推高，两者一旦不等，这条确认就已失效——不能再拿它当
     * 「当日只生产了这些」的依据。所以判定必须同时看两个字段，只看
     * {@code records_complete} 会把失效的确认当成有效。</p>
     */
    private static final String SELECT_DAY_STATUS = """
            SELECT workshop_id, actual_date, source_revision, confirmed_source_revision,
                   records_complete, confirmed_by, confirmed_at
              FROM p2_production_day_status
             WHERE workshop_id = ? AND actual_date BETWEEN ? AND ?
            """;

    /**
     * 当日订单归属量。关联路径是「成品分配 → 称重记录」，因为归属只记在分配上，
     * 称重记录本身不带订单。{@code output_id IS NULL} 的分配行无法定位日期，不纳入。
     */
    private static final String SELECT_ORDER_ATTRIBUTIONS = """
            SELECT fa.order_id, o.order_no, SUM(fa.allocated_quantity_ton) AS attributed_quantity_ton
              FROM p2_finished_allocation fa
              JOIN p2_output_record r ON r.output_id = fa.output_id
              JOIN p2_customer_order o ON o.order_id = fa.order_id
             WHERE r.workshop_id = ? AND r.actual_date = ?
             GROUP BY fa.order_id, o.order_no
             ORDER BY fa.order_id
            """;

    /**
     * 用量从哪里来。
     *
     * <p>{@code READING}（默认）：二期自己拿表计累计读数相减。这是表计本来的工作方式，
     * 换表、倍率、漏抄都能在这里处理。</p>
     * <p>{@code DWS}：退回读一期算好的差值结果。只在读数层出问题、需要立刻恢复页面时打开，
     * 打开后页面上的数会不经读数差而直接来自一期，届时两个来源的差异要写清楚。</p>
     */
    static final String SOURCE_READING = "READING";
    static final String SOURCE_DWS = "DWS";

    private final JdbcTemplate jdbc;
    private final MeterReadingRepository readingRepository;
    private final String usageSource;

    public EnergySourceRepository(JdbcTemplate jdbc,
                                  MeterReadingRepository readingRepository,
                                  @Value("${phase2.energy.usage-source:READING}") String usageSource) {
        this.jdbc = jdbc;
        this.readingRepository = readingRepository;
        this.usageSource = usageSource == null ? SOURCE_READING : usageSource.trim().toUpperCase();
    }

    public record WorkshopRow(long workshopId, String workshopName, String workshopType) {}

    public record MeterRow(long sensorId, String sensorCode, String sensorName, String energyCode) {}

    /**
     * 一天用量与它的来路。
     *
     * @param span 这一天的用量由哪两笔表码相减得来的；没有读数来路（走一期日值时）为 null
     * @param calculationMethod 这一天是怎么算出来的。由表码两端相减得来就是
     *        {@code READING_DIFF}，页面据此在用量旁印出「表码相减」；走一期日汇总时无从判断，留 null
     */
    public record DayReading(long sensorId, LocalDate statisticDate, BigDecimal consumption,
                             String qualityStatus, OffsetDateTime refreshTime, MeterSpan span,
                             String calculationMethod) {

        /** 没有表码来路的构造：只用已知用量，页面不显示起止码。 */
        public DayReading(long sensorId, LocalDate statisticDate, BigDecimal consumption,
                          String qualityStatus, OffsetDateTime refreshTime) {
            this(sensorId, statisticDate, consumption, qualityStatus, refreshTime, null, null);
        }

        /** 有表码来路、但没有口径标注的构造（走一期日值，算不出「哪两笔相减」）。 */
        public DayReading(long sensorId, LocalDate statisticDate, BigDecimal consumption,
                          String qualityStatus, OffsetDateTime refreshTime, MeterSpan span) {
            this(sensorId, statisticDate, consumption, qualityStatus, refreshTime, span, null);
        }
    }

    /**
     * 一段用量在表计上的取数位置：起止表码、差值与倍率。
     *
     * <p>工业现场对账时，只报「用了多少度」是说不清的，要能指出「从哪一笔读到哪一笔」。
     * {@code segments} 大于 1 表示期间换过表，用量是几块表分段相减后累加的，
     * 此时起止两个表码属于不同的表，不能直接相减，页面需要说明。</p>
     */
    public record MeterSpan(BigDecimal startCode, BigDecimal endCode, BigDecimal multiplier, int segments) {}

    public record HourReading(long sensorId, OffsetDateTime bucketTime, BigDecimal consumption,
                              String qualityStatus, String calculationMethod, OffsetDateTime refreshTime) {}

    /**
     * @param recordType QUALIFIED_OUTPUT 或 NO_OUTPUT
     * @param quantityTon 正数称重为实际吨数，零产出为 0
     */
    public record OutputFact(LocalDate actualDate, String recordType, BigDecimal quantityTon) {}

    public List<WorkshopRow> productionWorkshops() {
        return jdbc.query(SELECT_WORKSHOPS, (rs, row) -> new WorkshopRow(
                rs.getLong("workshop_id"), rs.getString("workshop_name"), rs.getString("workshop_type")));
    }

    public Optional<WorkshopRow> workshop(long workshopId) {
        return jdbc.query(SELECT_WORKSHOP,
                (rs, row) -> new WorkshopRow(rs.getLong("workshop_id"), rs.getString("workshop_name"),
                        rs.getString("workshop_type")),
                workshopId).stream().findFirst();
    }

    /**
     * 一期编码映射：煤气在部分表里叫 {@code COAL_GAS}，二期统一为 {@code GAS}。
     * 只在这里映射，上层一律使用二期编码，避免同一个能源在系统里出现两套名字。
     */
    public List<MeterRow> meters(long workshopId, String energyType) {
        List<String> codes = energyCodes(energyType);
        String placeholders = String.join(",", Collections.nCopies(codes.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(workshopId);
        args.addAll(codes);
        return jdbc.query(SELECT_METERS.formatted(placeholders), (rs, row) -> new MeterRow(
                rs.getLong("sensor_id"), rs.getString("sensor_code"), rs.getString("sensor_name"),
                rs.getString("energy_code")), args.toArray());
    }

    /**
     * 该能源（可选限定车间）在区间内是否真有日读数。
     *
     * <p>用来判断一次价格变更是否涉及已发生的核算区间：区间内一天读数都没有，
     * 说明这个价格还没有被任何分摊用到，状态应是「未涉及核算区间」而不是「待补算」——
     * 后者会让人去找一个根本不存在的待办。</p>
     *
     * <p>表计口径与 {@link #meters} 完全一致（车间级总表、非子表计、已启用），
     * 否则会把设备分表的读数误当成「用得上这个价格」。</p>
     *
     * @param workshopId 为 null 表示不限车间（通用价对全部车间生效）
     * @param to         为 null 表示不设终点（价格一直生效到下次调价）
     */
    public boolean hasConsumption(String energyType, Long workshopId, LocalDate from, LocalDate to) {
        List<String> codes = energyCodes(energyType);
        String placeholders = String.join(",", Collections.nCopies(codes.size(), "?"));
        StringBuilder sql = new StringBuilder(COUNT_CONSUMPTION.formatted(placeholders));
        List<Object> args = new ArrayList<>(codes);
        args.add(Date.valueOf(from));
        if (to != null) {
            sql.append(" AND d.statistic_date <= ?");
            args.add(Date.valueOf(to));
        }
        if (workshopId != null) {
            sql.append(" AND s.energy_workshop_id = ?");
            args.add(workshopId);
        }
        Integer count = jdbc.queryForObject(sql.toString(), Integer.class, args.toArray());
        return count != null && count > 0;
    }

    /**
     * 一期编码映射：煤气在部分表里叫 {@code COAL_GAS}，二期统一为 {@code GAS}。
     * 只在这里映射，上层一律使用二期编码，避免同一个能源在系统里出现两套名字。
     */
    private static List<String> energyCodes(String energyType) {
        return switch (energyType) {
            case "GAS" -> List.of("GAS", "COAL_GAS");
            default -> List.of(energyType);
        };
    }

    /**
     * 日用量：一天两端的表码相减。
     *
     * <p>这里刻意不用「24 个小时用量相加」。加法只有在每小时都恰好有读数时才成立，
     * 中间漏抄一次就永远缺一格；减法只看当天 00:00 与次日 00:00 两笔读数，漏抄不影响总量。
     * 端点缺任一笔就<b>不产生行</b>，由上层报「无读数」，而不是拿半天的小时数顶上。</p>
     */
    public List<DayReading> dayReadings(List<Long> sensorIds, LocalDate from, LocalDate to) {
        if (sensorIds.isEmpty()) return List.of();
        if (SOURCE_DWS.equals(usageSource)) return dwsDayReadings(sensorIds, from, to);

        Map<Long, NavigableMap<LocalDateTime, MeterReadingRepository.Reading>> index =
                readingRepository.index(sensorIds, from.atStartOfDay(), to.plusDays(1).atStartOfDay());
        List<DayReading> out = new ArrayList<>();
        for (Map.Entry<Long, NavigableMap<LocalDateTime, MeterReadingRepository.Reading>> entry : index.entrySet()) {
            for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
                LocalDate day = date;
                MeterReadingDiff.between(entry.getValue(), day.atStartOfDay(), day.plusDays(1).atStartOfDay())
                        .ifPresent(usage -> out.add(new DayReading(entry.getKey(), day, usage.value(),
                                EnergyUsageResolver.GOOD, readingRepository.recordedAt(usage.end()),
                                new MeterSpan(usage.start().cumulative(), usage.end().cumulative(),
                                        usage.end().multiplier(), usage.segments()),
                                EnergyUsageResolver.METHOD_READING_DIFF)));
            }
        }
        return out;
    }

    /** 区间取 [from 00:00, to+1 00:00)，避免把 to 之后的小时误算进来。 */
    public List<HourReading> hourReadings(List<Long> sensorIds, LocalDate from, LocalDate to) {
        if (sensorIds.isEmpty()) return List.of();
        if (SOURCE_DWS.equals(usageSource)) return dwsHourReadings(sensorIds, from, to);

        LocalDateTime start = from.atStartOfDay();
        LocalDateTime end = to.plusDays(1).atStartOfDay();
        Map<Long, NavigableMap<LocalDateTime, MeterReadingRepository.Reading>> index =
                readingRepository.index(sensorIds, start, end);
        List<HourReading> out = new ArrayList<>();
        for (Map.Entry<Long, NavigableMap<LocalDateTime, MeterReadingRepository.Reading>> entry : index.entrySet()) {
            for (LocalDateTime hour = start; hour.isBefore(end); hour = hour.plusHours(1)) {
                LocalDateTime bucket = hour;
                MeterReadingDiff.between(entry.getValue(), bucket, bucket.plusHours(1))
                        .ifPresent(usage -> out.add(new HourReading(entry.getKey(),
                                bucket.atZone(ZONE).toOffsetDateTime(), usage.value(),
                                EnergyUsageResolver.GOOD, EnergyUsageResolver.METHOD_READING_DIFF,
                                readingRepository.recordedAt(usage.end()))));
            }
        }
        return out;
    }

    /**
     * 读数索引，供「窗口两端直接相减」使用。
     *
     * <p>时段统计不该依赖小时行：08:00 与 18:00 两端读数都在，就能直接算出这 10 小时；
     * 哪怕抄表间隔是 4 小时、中间根本没有小时读数，也一样算得出。</p>
     */
    public Map<Long, NavigableMap<LocalDateTime, MeterReadingRepository.Reading>> readingIndex(
            List<Long> sensorIds, LocalDateTime from, LocalDateTime to) {
        if (sensorIds.isEmpty() || SOURCE_DWS.equals(usageSource)) return Map.of();
        return readingRepository.index(sensorIds, from, to);
    }

    private List<DayReading> dwsDayReadings(List<Long> sensorIds, LocalDate from, LocalDate to) {
        List<Object> args = new ArrayList<>(sensorIds);
        args.add(from);
        args.add(to);
        return jdbc.query(SELECT_DAYS.formatted(placeholders(sensorIds.size())), (rs, row) -> new DayReading(
                        rs.getLong("sensor_id"),
                        rs.getDate("statistic_date").toLocalDate(),
                        rs.getBigDecimal("consumption"),
                        rs.getString("quality_status"),
                        toOffset(rs.getTimestamp("refresh_time"))),
                args.toArray());
    }

    private List<HourReading> dwsHourReadings(List<Long> sensorIds, LocalDate from, LocalDate to) {
        List<Object> args = new ArrayList<>(sensorIds);
        args.add(from.atStartOfDay(ZONE).toOffsetDateTime());
        args.add(to.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime());
        return jdbc.query(SELECT_HOURS.formatted(placeholders(sensorIds.size())), (rs, row) -> new HourReading(
                        rs.getLong("sensor_id"),
                        toOffset(rs.getTimestamp("bucket_time")),
                        rs.getBigDecimal("consumption"),
                        rs.getString("quality_status"),
                        rs.getString("calculation_method"),
                        toOffset(rs.getTimestamp("refresh_time"))),
                args.toArray());
    }

    public List<OutputFact> outputFacts(long workshopId, LocalDate from, LocalDate to) {
        return jdbc.query(SELECT_OUTPUT_FACTS, (rs, row) -> new OutputFact(
                        rs.getDate("actual_date").toLocalDate(),
                        rs.getString("record_type"),
                        rs.getBigDecimal("qualified_quantity_ton")),
                workshopId, from, to);
    }

    /**
     * 当日该车间的订单归属量。
     *
     * <p>{@code p2_output_record} 本身没有订单字段——归属只写在成品分配上，所以这里的
     * 口径是「按output_id 关联到当天的称重记录，再按订单汇总分配量」。没有这一层，
     * 任何按订单分摊的权重都只能靠猜。{@code output_id} 为空的分配行无从判断属于哪一天，
     * 本查询不纳入，避免把它们挪到某一天上凑数。</p>
     */
    public List<OrderAttribution> orderAttributions(long workshopId, LocalDate actualDate) {
        return jdbc.query(SELECT_ORDER_ATTRIBUTIONS, (rs, row) -> new OrderAttribution(
                        rs.getLong("order_id"),
                        rs.getString("order_no"),
                        rs.getBigDecimal("attributed_quantity_ton")),
                workshopId, actualDate);
    }

    /**
     * @param attributedQuantityTon 该订单当日归属的合格量合计（吨）
     */
    public record OrderAttribution(long orderId, String orderNo, BigDecimal attributedQuantityTon) {}

    /**
     * 当日录全确认状态。
     *
     * <p>{@link #confirmed()} 要求 {@code confirmed_source_revision} 等于当前
     * {@code source_revision}：确认之后只要又补录或更正过，来源修订号就会被推高，
     * 这条确认自动失效。{@link #invalidated()} 正是这种「曾经确认过、现在不作数」的状态，
     * 页面需要区分它和「从没确认过」——前者是补录导致的，后者是还没录完。</p>
     */
    public record DayStatusRow(long workshopId, LocalDate actualDate, long sourceRevision,
                               Long confirmedSourceRevision, boolean recordsComplete,
                               String confirmedBy, OffsetDateTime confirmedAt) {

        public boolean confirmed() {
            return recordsComplete && confirmedSourceRevision != null
                    && confirmedSourceRevision == sourceRevision;
        }

        public boolean invalidated() {
            return confirmedSourceRevision != null && confirmedSourceRevision != sourceRevision;
        }
    }

    /**
     * 按日读取录全确认。区间内没有状态行的日期不会出现在结果里——「没有这行」本身就是
     * 「没确认过」，调用方据此报未确认，而不是当成确认。
     *
     * <p>日状态表由 V18 引入。库还没升到 V18 时这里返回空表并记一条告警：
     * 没有这张表等于没有任何确认，退化成「未确认」是正确语义，不是把故障藏起来。</p>
     */
    public Map<LocalDate, DayStatusRow> dayStatuses(long workshopId, LocalDate from, LocalDate to) {
        try {
            List<DayStatusRow> rows = jdbc.query(SELECT_DAY_STATUS, (rs, row) -> new DayStatusRow(
                            rs.getLong("workshop_id"),
                            rs.getDate("actual_date").toLocalDate(),
                            rs.getLong("source_revision"),
                            (Long) rs.getObject("confirmed_source_revision", Long.class),
                            rs.getBoolean("records_complete"),
                            rs.getString("confirmed_by"),
                            toOffset(rs.getTimestamp("confirmed_at"))),
                    workshopId, from, to);
            Map<LocalDate, DayStatusRow> index = new HashMap<>();
            for (DayStatusRow row : rows) {
                index.put(row.actualDate(), row);
            }
            return index;
        } catch (DataAccessException unavailable) {
            LOG.warn("读取当日录全确认失败，按未确认处理（车间 {}，{} 至 {}）：{}",
                    workshopId, from, to, unavailable.getMessage());
            return Map.of();
        }
    }

    public Optional<DayStatusRow> dayStatus(long workshopId, LocalDate date) {
        return Optional.ofNullable(dayStatuses(workshopId, date, date).get(date));
    }

    /** 区间内所有有产出（正称重或明确零产出）的车间日，分摊按这个清单逐日落库。 */
    public List<OutputDay> outputDays(LocalDate from, LocalDate to) {
        return jdbc.query(SELECT_OUTPUT_DAYS, (rs, row) -> new OutputDay(
                        rs.getLong("workshop_id"),
                        rs.getDate("actual_date").toLocalDate()),
                from, to);
    }

    /** 当日逐次合格称重，带产出 ID 与重量。 */
    public List<OutputRow> qualifiedOutputs(long workshopId, LocalDate date) {
        return jdbc.query(SELECT_OUTPUT_DETAIL, (rs, row) -> new OutputRow(
                        rs.getLong("output_id"),
                        rs.getLong("workshop_id"),
                        rs.getDate("actual_date").toLocalDate(),
                        rs.getBigDecimal("qualified_quantity_ton")),
                workshopId, date);
    }

    /**
     * 某一能源在某车间某天的适用单价。
     *
     * <p>车间价优先，没有车间价才回退通用价，再按生效日取最新一条——和当日分摊、
     * 订单成本取的是同一条价。总量统计若另写一套取价，两个页面就会对不上账，
     * 而且没人能说清哪个才算数。</p>
     */
    private static final String MATCH_PRICE = """
            SELECT unit_code, unit_price_yuan_per_unit
              FROM p2_energy_price
             WHERE energy_type = ? AND is_current = 1 AND effective_date <= ?
               AND (workshop_id = ? OR workshop_id IS NULL)
             ORDER BY (workshop_id IS NULL) ASC, effective_date DESC, energy_price_id DESC
             LIMIT 1
            """;

    /** 当日适用单价；没有可用价时返回空，由上层明确说「费用算不出来」，不按 0 计。 */
    public Optional<PriceHit> matchPrice(String energyType, long workshopId, LocalDate actualDate) {
        return jdbc.query(MATCH_PRICE, (rs, row) -> new PriceHit(
                        rs.getString("unit_code"),
                        rs.getBigDecimal("unit_price_yuan_per_unit")),
                energyType, Date.valueOf(actualDate), workshopId).stream().findFirst();
    }

    public record PriceHit(String unitCode, BigDecimal unitPrice) {}

    public record OutputDay(long workshopId, LocalDate actualDate) {}

    public record OutputRow(long outputId, long workshopId, LocalDate actualDate, BigDecimal quantityTon) {}

    private static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    private static OffsetDateTime toOffset(java.sql.Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant().atZone(ZONE).toOffsetDateTime();
    }
}
