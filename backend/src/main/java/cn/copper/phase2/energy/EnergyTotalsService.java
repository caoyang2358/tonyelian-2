package cn.copper.phase2.energy;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.DataClock;
import cn.copper.phase2.energy.EnergySourceRepository.MeterRow;
import cn.copper.phase2.energy.EnergySourceRepository.OutputFact;
import cn.copper.phase2.energy.EnergySourceRepository.WorkshopRow;
import cn.copper.phase2.energy.EnergyStatModels.EnergyQuantity;
import cn.copper.phase2.energy.EnergyStatModels.EnergyTotals;
import cn.copper.phase2.energy.EnergyStatModels.MissingItem;
import cn.copper.phase2.energy.EnergyStatModels.WorkshopTotals;
import cn.copper.phase2.energy.MeterReadingRepository.Reading;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;

/**
 * S2-E01 分车间四项总量。
 *
 * <p>这个接口的价值不在于把数字加起来，而在于<b>敢说哪一项不知道</b>。所以三项判定刻意写死：</p>
 * <ul>
 *   <li>没有车间总表 → MISSING 并指出缺哪台表，不拿设备分表凑数；</li>
 *   <li>有读数但覆盖未核验 → PARTIAL，{@code value} 为 null；</li>
 *   <li>产量必须等当日录全确认才可能完整，未确认时永远 PARTIAL/MISSING。</li>
 * </ul>
 *
 * <p>统计范围精确到整点（见 {@link EnergyTimeWindow}）：覆盖整天的日期用日读数，
 * 首尾不足整天的日期只用小时读数，不拿日值按比例折算。</p>
 */
@Service
public class EnergyTotalsService {
    /**
     * 当日录全确认的判定口径。
     *
     * <p>只认 {@code p2_production_day_status} 里「确认来源修订号仍等于当前来源修订号」的
     * 记录：S2-R19 落库之后，任何补录或更正都会把来源修订号推高，使旧的确认自动失效。
     * 不能用「当天有称重就当录全」抄近路——那会把"还没录完"当成"确实只生产了这些"。</p>
     */
    static final String CODE_DAY_RECORDS_UNCONFIRMED = "DAY_RECORDS_UNCONFIRMED";
    static final String CODE_ZERO_CONFLICT_WITH_OUTPUT = "ZERO_CONFLICT_WITH_OUTPUT";
    /** 产量只有日粒度：所选时段首尾不足整天时，那一天无法拆到小时。 */
    static final String CODE_OUTPUT_DAY_GRANULARITY = "OUTPUT_DAY_GRANULARITY";
    static final String SOURCE_PRODUCTION = "PRODUCTION_RECORD";

    /** 单项缺项最多逐条列出多少条；超过的部分汇总成一条，避免长区间响应过大。 */
    private static final int MISSING_LIMIT = 50;

    private final EnergySourceRepository repository;
    private final EnergyUsageResolver resolver;
    private final DataClock clock;

    public EnergyTotalsService(EnergySourceRepository repository,
                               @Value("${phase2.energy.coverage-verified:false}") boolean coverageVerified,
                               DataClock clock) {
        this.repository = repository;
        this.clock = clock;
        this.resolver = new EnergyUsageResolver(coverageVerified);
    }

    public EnergyTotals totals(String fromText, String toText, String workshopIdText) {
        EnergyTimeWindow window = EnergyTimeWindow.parse(fromText, toText);
        List<WorkshopRow> workshops = resolveWorkshops(workshopIdText);
        List<WorkshopTotals> result = new ArrayList<>();
        for (WorkshopRow workshop : workshops) {
            result.add(new WorkshopTotals(
                    String.valueOf(workshop.workshopId()),
                    workshop.workshopName(),
                    energyQuantity(workshop.workshopId(), "ELECTRICITY", "电", window),
                    energyQuantity(workshop.workshopId(), "WATER", "水", window),
                    energyQuantity(workshop.workshopId(), "GAS", "煤气", window),
                    qualifiedOutput(workshop.workshopId(), window)));
        }
        return new EnergyTotals(window.from(), window.to(), window.hours(), clock.now(), result);
    }

    /**
     * 省略车间时返回全部生产车间。车间一、车间二的产量分别返回，不合并成"全厂合格产量"——
     * 铜杆和铜丝是两个工序的产出，相加会得到一个没有业务含义的数。
     */
    private List<WorkshopRow> resolveWorkshops(String workshopIdText) {
        if (workshopIdText == null || workshopIdText.isBlank()) {
            return repository.productionWorkshops();
        }
        long workshopId = parseId(workshopIdText, "workshopId");
        WorkshopRow workshop = repository.workshop(workshopId)
                .orElseThrow(() -> BusinessException.notFound("车间不存在：" + workshopIdText));
        return List.of(workshop);
    }

    private EnergyQuantity energyQuantity(long workshopId, String energyType, String energyName,
                                          EnergyTimeWindow window) {
        String unit = EnergyModels.UNIT_BY_TYPE.get(energyType);
        List<MeterRow> meters = repository.meters(workshopId, energyType);

        // 没有总表就直接给结论，不下去逐日查一期表：查了也只能得到一堆"当日无读数"，
        // 反而把"这台车间根本没装表"这个真正的缺口埋在几百条重复缺项里。
        if (meters.isEmpty()) {
            return new EnergyQuantity(unit, null, null, null, null, EnergyStatModels.MISSING,
                    List.of(new MissingItem(EnergyUsageResolver.CODE_METER_NOT_CONFIGURED,
                            "ENERGY_METER", null, String.valueOf(workshopId), null, energyType,
                            "本车间未配置" + energyName + "总表，该项用量无法统计。设备分表不作为车间用量顶替，请确认是否需新增总表")));
        }

        LocalDate from = window.startDate();
        LocalDate to = window.endDate();
        List<Long> sensorIds = meters.stream().map(MeterRow::sensorId).toList();
        Map<Long, Map<LocalDate, EnergySourceRepository.DayReading>> dayIndex =
                EnergyUsageResolver.indexDays(repository.dayReadings(sensorIds, from, to));
        Map<Long, Map<LocalDate, List<EnergySourceRepository.HourReading>>> hourIndex =
                EnergyUsageResolver.indexHours(repository.hourReadings(sensorIds, from, to));
        Map<Long, NavigableMap<LocalDateTime, Reading>> readingIndex =
                repository.readingIndex(sensorIds, from.atStartOfDay(), to.plusDays(1).atStartOfDay());

        List<EnergyUsageResolver.DayUsage> days = new ArrayList<>();
        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            days.add(resolver.resolveWindow(energyType, energyName, unit, meters, dayIndex, hourIndex,
                    readingIndex, workshopId, date, window.windowStart(date), window.windowEnd(date)));
        }
        EnergyQuantity quantity = EnergyUsageResolver.aggregate(unit, days,
                EnergyStatModels.CONSUMPTION_SCALE, MISSING_LIMIT);
        return withAmount(quantity, energyType, workshopId, from, days);
    }

    /**
     * 给用量结论补上费用。
     *
     * <p>价格按天取，不拿整段用一次单价：区间跨过改价日时（例如 11-14 是 1.00 元、
     * 11-15 起 0.80 元），用最后一天的价乘整段用量会把前面几天一起算错。</p>
     *
     * <p>缺一天价就不给完整金额。少算一天看着像"这个月花得少"，比空着更容易被误读；
     * 而"已知部分合计"在缺价时也不给——漏掉的那天值多少钱不知道，给出部分合计等于低估。</p>
     */
    private EnergyQuantity withAmount(EnergyQuantity quantity, String energyType,
                                      long workshopId, LocalDate from,
                                      List<EnergyUsageResolver.DayUsage> days) {
        BigDecimal completeSum = BigDecimal.ZERO;
        BigDecimal knownSum = BigDecimal.ZERO;
        boolean allComplete = true;
        boolean priceMissing = false;
        boolean anyPriced = false;
        List<MissingItem> missing = new ArrayList<>(quantity.missingItems());

        for (int index = 0; index < days.size(); index++) {
            LocalDate date = from.plusDays(index);
            EnergyUsageResolver.DayUsage day = days.get(index);
            Optional<EnergySourceRepository.PriceHit> price =
                    repository.matchPrice(energyType, workshopId, date);
            if (price.isEmpty()) {
                priceMissing = true;
                allComplete = false;
                // 说「没有生效单价」而不是「未配置」：可能根本没录，也可能录了但生效区间没覆盖到这一天，
                // 两种都得去能源价格处理。日期由 MissingItem.actualDate 携带，不写在文案里。
                missing.add(new MissingItem(EnergyAllocationModels.CODE_PRICE_MISSING,
                        "ENERGY_PRICE", null, String.valueOf(workshopId), date, energyType,
                        "该日没有生效单价，费用无法计算。请到「能源价格」补录"));
                continue;
            }
            BigDecimal unitPrice = price.get().unitPrice();
            anyPriced = true;
            if (EnergyStatModels.COMPLETE.equals(day.completeness()) && day.value() != null) {
                completeSum = completeSum.add(unitPrice.multiply(day.value()));
                knownSum = knownSum.add(unitPrice.multiply(day.value()));
            } else {
                allComplete = false;
                if (day.known() != null) knownSum = knownSum.add(unitPrice.multiply(day.known()));
            }
        }

        String amount = allComplete
                ? EnergyUsageResolver.format(completeSum, EnergyAllocationModels.AMOUNT_SCALE) : null;
        String knownAmount = (!priceMissing && anyPriced)
                ? EnergyUsageResolver.format(knownSum, EnergyAllocationModels.AMOUNT_SCALE) : null;
        return new EnergyQuantity(quantity.unit(), quantity.value(), quantity.knownValue(),
                amount, knownAmount, quantity.completeness(), truncate(missing));
    }

    /**
     * 合格产量。来源是二期真实称重与明确零产出事实，不用一期日表里的 {@code production_quantity}。
     *
     * <p>三种日状态必须分开：有正称重、只有明确零产出、两者都没有。第三种不能说成零——
     * "没有查询到称重行"可能只是还没录。</p>
     *
     * <p>产量是日粒度事实，拆不到小时。所选时段首尾不足整天的那几天<b>不计入产量</b>，
     * 并逐日给出缺项——把整天的产量挂到半天时段上，会让"每吨能耗"凭空变好或变差。</p>
     */
    private EnergyQuantity qualifiedOutput(long workshopId, EnergyTimeWindow window) {
        LocalDate from = window.startDate();
        LocalDate to = window.endDate();
        Map<LocalDate, BigDecimal> qualifiedByDate = new HashMap<>();
        Set<LocalDate> zeroDays = new HashSet<>();
        for (OutputFact fact : repository.outputFacts(workshopId, from, to)) {
            if ("NO_OUTPUT".equals(fact.recordType())) {
                zeroDays.add(fact.actualDate());
            } else if (fact.quantityTon() != null) {
                qualifiedByDate.merge(fact.actualDate(), fact.quantityTon(), BigDecimal::add);
            }
        }
        Map<LocalDate, EnergySourceRepository.DayStatusRow> dayStatus =
                repository.dayStatuses(workshopId, from, to);

        List<MissingItem> missing = new ArrayList<>();
        List<BigDecimal> knownParts = new ArrayList<>();
        boolean allComplete = true;

        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            if (!window.fullDay(date)) {
                allComplete = false;
                // 首末日都可能不足整天，但原因不同：末日频繁是「还没干完」，首日是「只截了半段」。
                // 混成一句会把已经称过重的日子说成尚未结束，让人白等一天。
                // 「产量按日核算」说的是口径，不是能力——旧文案「按天记录、拆不到小时」把口径写成了缺陷，
                // 读着像系统算不出来，而实际是规矩不允许按小时折算。
                missing.add(new MissingItem(CODE_OUTPUT_DAY_GRANULARITY, SOURCE_PRODUCTION, null,
                        String.valueOf(workshopId), date, "qualifiedOutput",
                        date.equals(clock.today())
                                ? "该日生产尚未结束，暂无完整的全天产量，该日暂不计入本次统计"
                                : "该日仅选取部分时段，由于产量按日核算，该日暂不计入本次统计"));
                continue;
            }
            BigDecimal qualified = qualifiedByDate.get(date);
            boolean zero = zeroDays.contains(date);
            EnergySourceRepository.DayStatusRow status = dayStatus.get(date);
            boolean confirmed = status != null && status.confirmed();
            if (qualified == null && !zero) {
                allComplete = false;
                // 这里只说明「没登记」，接一句去哪儿补；日期由前端右侧单独显示，不在文案里重复。
                missing.add(unconfirmed(workshopId, date, status,
                        "该日未登记产量。请到「生产记录」补登称重或登记零产出，并确认当天记录；未登记前不按零计算"));
                continue;
            }
            knownParts.add(qualified == null ? BigDecimal.ZERO : qualified);
            if (qualified != null && zero) {
                // 零产出确认与正称重互斥。以正称重为准（不能抹掉已发生的产量），但把冲突暴露出来。
                missing.add(new MissingItem(CODE_ZERO_CONFLICT_WITH_OUTPUT, SOURCE_PRODUCTION, null,
                        String.valueOf(workshopId), date, "qualifiedOutput",
                        "该日同时存在「当天未生产」确认与称重记录，当前按称重计算。请核对后在「生产记录」作废其中一条"));
            }
            if (!confirmed) {
                allComplete = false;
                missing.add(unconfirmed(workshopId, date, status,
                        status != null && status.invalidated()
                                ? "该日曾确认完整，其后发生补录或更正，确认已失效，产量需重新核对。请在「生产记录」重新确认当日记录"
                                : "该日生产记录尚未确认完整，当前产量仅为已称重部分的合计，不作为完整产量。请在「生产记录」确认当日记录"));
            }
        }

        BigDecimal known = knownParts.isEmpty() ? null
                : knownParts.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        List<MissingItem> shown = truncate(missing);
        if (allComplete && known != null) {
            return new EnergyQuantity(EnergyStatModels.UNIT_TON,
                    EnergyUsageResolver.format(known, EnergyStatModels.TON_SCALE),
                    EnergyUsageResolver.format(known, EnergyStatModels.TON_SCALE),
                    null, null, EnergyStatModels.COMPLETE, List.of());
        }
        if (known == null) {
            return new EnergyQuantity(EnergyStatModels.UNIT_TON, null, null, null, null,
                    EnergyStatModels.MISSING, shown);
        }
        return new EnergyQuantity(EnergyStatModels.UNIT_TON, null,
                EnergyUsageResolver.format(known, EnergyStatModels.TON_SCALE), null, null,
                EnergyStatModels.PARTIAL, shown);
    }

    private static MissingItem unconfirmed(long workshopId, LocalDate date,
                                          EnergySourceRepository.DayStatusRow status, String message) {
        return new MissingItem(CODE_DAY_RECORDS_UNCONFIRMED, SOURCE_PRODUCTION, null,
                String.valueOf(workshopId), date, "qualifiedOutput", message);
    }

    private static List<MissingItem> truncate(List<MissingItem> missing) {
        if (missing.size() <= MISSING_LIMIT) return missing;
        List<MissingItem> shown = new ArrayList<>(missing.subList(0, MISSING_LIMIT));
        shown.add(new MissingItem("MISSING_ITEMS_TRUNCATED", null, null, null, null, null,
                "另有 " + (missing.size() - MISSING_LIMIT) + " 项未逐条列出"));
        return shown;
    }

    private static long parseId(String text, String field) {
        try {
            long value = Long.parseLong(text.trim());
            if (value <= 0) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException ex) {
            throw BusinessException.invalid(field, "车间 ID 必须是正整数字符串。");
        }
    }
}
