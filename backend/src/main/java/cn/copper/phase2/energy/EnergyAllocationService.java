package cn.copper.phase2.energy;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.energy.EnergyAllocationModels.AllocationRule;
import cn.copper.phase2.energy.EnergyAllocationModels.AllocationShare;
import cn.copper.phase2.energy.EnergyAllocationModels.CostRun;
import cn.copper.phase2.energy.EnergyAllocationModels.DayConfirmation;
import cn.copper.phase2.energy.EnergyAllocationModels.Denominator;
import cn.copper.phase2.energy.EnergyAllocationModels.EnergyDaySource;
import cn.copper.phase2.energy.EnergyAllocationModels.EnergyReconciliation;
import cn.copper.phase2.energy.EnergyAllocationModels.PriceSnapshot;
import cn.copper.phase2.energy.EnergyAllocationModels.ShareEnergy;
import cn.copper.phase2.energy.EnergyAllocationModels.WorkshopDayAllocation;
import cn.copper.phase2.energy.EnergyModels.PriceMatch;
import cn.copper.phase2.energy.EnergySourceRepository.MeterRow;
import cn.copper.phase2.energy.EnergyAllocationModels.MeterReadingTrace;
import cn.copper.phase2.energy.EnergySourceRepository.OrderAttribution;
import cn.copper.phase2.energy.EnergySourceRepository.OutputFact;
import cn.copper.phase2.energy.EnergySourceRepository.WorkshopRow;
import cn.copper.phase2.energy.EnergyStatModels.MeterIdentity;
import cn.copper.phase2.energy.EnergyStatModels.MissingItem;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * S2-E03 车间某日的来源与分摊。
 *
 * <p>分摊本身是一行除法，难的是决定「什么时候不许除」。所以这个服务的顺序是：
 * 先建立分母，再判断能否分摊，最后才算比例。任一步不成立就停下来返回缺项，
 * 不用已知部分凑一个看起来合理、实际会低估费用的比例。</p>
 *
 * <p>两个车间口径不同：车间二按当日实际合格重量分摊全日消耗（含待机），属于经营估算；
 * 车间一按库存成本归集，需要统一库存服务的成本台账，本版返回缺项而不硬套重量分摊。</p>
 */
@Service
public class EnergyAllocationService {
    /** 分摊比例的内部精度。输出时再降到 {@code RATIO_SCALE}。 */
    private static final int RATIO_INTERNAL_SCALE = 16;
    private static final String WORKSHOP_TYPE_MELTING = "熔炼";
    private static final String SOURCE_PRODUCTION = "PRODUCTION_RECORD";
    private static final String SOURCE_ENERGY_ALLOCATION = "ENERGY_ALLOCATION";

    private final EnergySourceRepository repository;
    private final EnergyRepository priceRepository;
    private final EnergyAllocationRepository allocationRepository;
    private final EnergyUsageResolver resolver;

    public EnergyAllocationService(EnergySourceRepository repository,
                                   EnergyRepository priceRepository,
                                   EnergyAllocationRepository allocationRepository,
                                   @Value("${phase2.energy.coverage-verified:false}") boolean coverageVerified) {
        this.repository = repository;
        this.priceRepository = priceRepository;
        this.allocationRepository = allocationRepository;
        this.resolver = new EnergyUsageResolver(coverageVerified);
    }

    public WorkshopDayAllocation dayAllocation(String workshopIdText, String actualDateText) {
        long workshopId = parseId(workshopIdText);
        LocalDate date = parseDate(actualDateText);
        WorkshopRow workshop = repository.workshop(workshopId)
                .orElseThrow(() -> BusinessException.notFound("车间不存在：" + workshopIdText));

        String workshopText = String.valueOf(workshopId);
        // 两个问题要分开答：这天被哪一次核算写过（分摊行按车间 + 日期查，只有它算数），
        // 与整个库有没有跑过核算（用来区分「从没算过」和「算过但这天没生成分摊行」）。
        // 只拿后者当「这天的批次」会让没算过的日子也印着同一个运行号，与旁边「暂不可用」的金额打架。
        EnergyAllocationRepository.PersistedRun persisted =
                allocationRepository.currentByDay(workshopId, date).orElse(null);
        EnergyRepository.PublishedCostRun published = priceRepository.latestPublishedCostRun().orElse(null);
        List<MissingItem> missing = new ArrayList<>();
        EnergySourceRepository.DayStatusRow dayStatus = repository.dayStatus(workshopId, date).orElse(null);
        boolean dayConfirmed = dayStatus != null && dayStatus.confirmed();

        // ---------- 1. 分母：当日全部合格量 ----------
        BigDecimal qualified = null;
        boolean zeroConfirmed = false;
        for (OutputFact fact : repository.outputFacts(workshopId, date, date)) {
            if ("NO_OUTPUT".equals(fact.recordType())) {
                zeroConfirmed = true;
            } else if (fact.quantityTon() != null) {
                qualified = (qualified == null ? BigDecimal.ZERO : qualified).add(fact.quantityTon());
            }
        }

        Denominator denominator;
        if (qualified != null) {
            denominator = new Denominator(format(qualified, EnergyStatModels.TON_SCALE), dayConfirmed,
                    dayConfirmed ? "该日记录已确认完整，按当日全部合格称重分摊"
                            : "该日记录尚未确认完整，当前按已称重部分合计分摊，补录后比例会变动");
            if (!dayConfirmed) {
                missing.add(new MissingItem(EnergyAllocationModels.CODE_DAY_RECORDS_UNCONFIRMED,
                        SOURCE_PRODUCTION, null, workshopText, date, "denominator",
                        "该日生产记录尚未确认完整，分摊比例可能随补录变动，暂不作为最终结果。请在「生产记录」确认当日记录"));
            }
            if (zeroConfirmed) {
                missing.add(new MissingItem(EnergyTotalsService.CODE_ZERO_CONFLICT_WITH_OUTPUT,
                        SOURCE_PRODUCTION, null, workshopText, date, "denominator",
                        "该日同时存在「当天未生产」确认与称重记录，当前按称重计算。请核对后在「生产记录」作废其中一条"));
            }
        } else if (zeroConfirmed) {
            denominator = new Denominator("0.000", dayConfirmed,
                    "该日已确认没有生产，能源计入车间费用，不按比例分摊");
            if (!dayConfirmed) {
                missing.add(new MissingItem(EnergyAllocationModels.CODE_DAY_RECORDS_UNCONFIRMED,
                        SOURCE_PRODUCTION, null, workshopText, date, "denominator",
                        "该日「当天未生产」登记尚未随当日记录一并确认，补录后可能产生产量。请在「生产记录」确认当日记录"));
            }
        } else {
            denominator = new Denominator(null, false,
                    "该日无称重记录，也未确认「当天未生产」，无法确定分摊依据");
            missing.add(new MissingItem(EnergyAllocationModels.CODE_DAY_RECORDS_UNCONFIRMED,
                    SOURCE_PRODUCTION, null, workshopText, date, "denominator",
                    "该日未登记称重，也未登记「当天未生产」，不能按零产量处理，分摊暂缓。请到「生产记录」补登"));
        }

        // ---------- 2. 三类能源的来源、价格与费用 ----------
        List<EnergyDaySource> sources = new ArrayList<>();
        BigDecimal amountTotal = BigDecimal.ZERO;
        boolean amountTotalComplete = true;
        for (String energyType : EnergyModels.ENERGY_TYPES) {
            EnergyDaySource source = buildSource(workshopId, date, energyType);
            sources.add(source);
            if (EnergyStatModels.COMPLETE.equals(source.completeness()) && source.amountYuan() != null) {
                amountTotal = amountTotal.add(new BigDecimal(source.amountYuan()));
            } else {
                amountTotalComplete = false;
            }
        }

        // ---------- 3. 分摊 ----------
        boolean melting = WORKSHOP_TYPE_MELTING.equals(workshop.workshopType());
        String basis = melting ? EnergyAllocationModels.BASIS_STOCK_COST
                : EnergyAllocationModels.BASIS_OUTPUT_WEIGHT;
        List<AllocationShare> allocations = new ArrayList<>();
        AllocationShare publicShare = null;
        boolean sourcesComplete = sources.stream()
                .allMatch(item -> EnergyStatModels.COMPLETE.equals(item.completeness()));
        String status;
        String statusNote;

        if (!melting && zeroConfirmed && qualified == null) {
            status = EnergyAllocationModels.STATUS_NO_OUTPUT;
            statusNote = "该日已确认没有生产，能源费用计入车间费用，不产生订单份额";
        } else if (qualified == null || qualified.signum() <= 0) {
            status = EnergyAllocationModels.STATUS_PENDING_INPUT;
            statusNote = melting
                    ? "该日没有称重记录，能源费用暂无法分摊到具体入库批次"
                    : "该日没有称重记录，暂无可用的分摊依据";
        } else {
            if (melting) {
                // 车间一按库存成本归集：把当日能源按各次合格铜杆重量分到产出入库，
                // 随后随入库进入铜杆成本，再由领用带到下游，不按订单直接计费。
                for (EnergySourceRepository.OutputRow output : repository.qualifiedOutputs(workshopId, date)) {
                    BigDecimal quantity = output.quantityTon();
                    if (quantity == null || quantity.signum() <= 0) continue;
                    BigDecimal ratio = quantity.divide(qualified, RATIO_INTERNAL_SCALE, RoundingMode.HALF_UP);
                    List<ShareEnergy> energies = shareEnergies(sources, ratio);
                    allocations.add(new AllocationShare(EnergyAllocationModels.TARGET_ROD_STOCK,
                            String.valueOf(output.outputId()), null, null,
                            format(quantity, EnergyStatModels.TON_SCALE),
                            format(ratio, EnergyAllocationModels.RATIO_SCALE),
                            energies, sumAmount(energies), List.of()));
                }
            } else {
                List<OrderAttribution> attributions = repository.orderAttributions(workshopId, date);
                if (!attributions.isEmpty()) {
                    BigDecimal attributed = attributions.stream()
                            .map(OrderAttribution::attributedQuantityTon)
                            .filter(java.util.Objects::nonNull)
                            .reduce(BigDecimal.ZERO, BigDecimal::add);
                    if (attributed.compareTo(qualified) > 0) {
                        missing.add(new MissingItem(EnergyAllocationModels.CODE_ATTRIBUTION_EXCEEDS_OUTPUT,
                                SOURCE_PRODUCTION, null, workshopText, date, "orderAllocation",
                                "分到订单的量 " + format(attributed, EnergyStatModels.TON_SCALE)
                                        + " 吨已超过当天合格产量 " + format(qualified, EnergyStatModels.TON_SCALE)
                                        + " 吨，无法按订单分摊。请核对「生产记录」中的订单归属数量"));
                        attributions = List.of();
                    } else {
                        for (OrderAttribution attribution : attributions) {
                            BigDecimal quantity = attribution.attributedQuantityTon();
                            if (quantity == null || quantity.signum() <= 0) continue;
                            BigDecimal ratio = quantity.divide(qualified, RATIO_INTERNAL_SCALE,
                                    RoundingMode.HALF_UP);
                            List<ShareEnergy> energies = shareEnergies(sources, ratio);
                            allocations.add(new AllocationShare(EnergyAllocationModels.TARGET_ORDER,
                                    String.valueOf(attribution.orderId()),
                                    String.valueOf(attribution.orderId()), attribution.orderNo(),
                                    format(quantity, EnergyStatModels.TON_SCALE),
                                    format(ratio, EnergyAllocationModels.RATIO_SCALE),
                                    energies, sumAmount(energies), List.of()));
                        }
                        BigDecimal publicQuantity = qualified.subtract(attributed);
                        if (publicQuantity.signum() > 0) {
                            BigDecimal ratio = publicQuantity.divide(qualified, RATIO_INTERNAL_SCALE,
                                    RoundingMode.HALF_UP);
                            List<ShareEnergy> energies = shareEnergies(sources, ratio);
                            publicShare = new AllocationShare(EnergyAllocationModels.TARGET_PUBLIC,
                                    EnergyAllocationModels.TARGET_PUBLIC, null, null,
                                    format(publicQuantity, EnergyStatModels.TON_SCALE),
                                    format(ratio, EnergyAllocationModels.RATIO_SCALE),
                                    energies, sumAmount(energies), List.of());
                        }
                    }
                } else {
                    missing.add(new MissingItem(EnergyAllocationModels.CODE_ORDER_ATTRIBUTION_MISSING,
                            SOURCE_PRODUCTION, null, workshopText, date, "orderAllocation",
                            "该日称重记录尚未归属订单，完成归属后才能按订单分摊。请在「生产记录」完成订单归属"));
                }
            }

            if (allocations.isEmpty() && publicShare == null) {
                status = EnergyAllocationModels.STATUS_PENDING_INPUT;
                statusNote = melting
                        ? "该日有合格产量，但缺少逐次称重明细，能源费用无法分摊到具体入库批次"
                        : "该日有合格产量，但称重记录尚未归属订单，只能算出车间总量，无法分摊到各订单";
            } else if (persisted != null) {
                status = EnergyAllocationModels.STATUS_ALLOCATED;
                statusNote = "分摊结果已记入第 " + persisted.costRunId()
                        + " 次核算，共 " + persisted.rowCount() + " 行，费用已计入成本台账";
            } else if (sourcesComplete && dayConfirmed) {
                status = EnergyAllocationModels.STATUS_PENDING_COSTING;
                statusNote = published == null
                        ? "该日数据齐全，等待核算落账并生成成本版本"
                        : "该日数据齐全，核算已跑过（第 " + published.costRunId() + " 次），但这一天还没有生成分摊行";
            } else {
                status = EnergyAllocationModels.STATUS_PENDING_INPUT;
                statusNote = "分摊比例已按现有称重记录算出，但能源读数或当天记录尚不完整，费用暂不作为最终结果";
            }

            if (persisted == null) {
                missing.add(new MissingItem(
                        published == null
                                ? EnergyAllocationModels.CODE_COST_RUN_MISSING
                                : "ALLOCATION_NOT_PERSISTED",
                        SOURCE_ENERGY_ALLOCATION, null, workshopText, date, "costRun",
                        published == null
                                ? "该日尚未核算，分摊的用量与费用未写入成本台账。请执行核算后查看成本版本"
                                : "核算已跑过（第 " + published.costRunId()
                                + " 次），但这一天没有生成分摊行，费用仍在成本台账之外。请重新执行核算"));
            }
        }

        List<EnergyReconciliation> reconciliation = reconcile(sources, allocations, publicShare);
        // 批次指着这一天实际写下的分摊行：没有行就是「尚未核算」，不借用别的运行号。
        CostRun costRun = persisted == null
                ? new CostRun(null, null, "NOT_RUN")
                : new CostRun(String.valueOf(persisted.costRunId()), persisted.version(), persisted.status());
        String totalAmount = amountTotalComplete ? format(amountTotal, EnergyAllocationModels.AMOUNT_SCALE) : null;
        AllocationRule rule = allocationRule(basis, status);

        return new WorkshopDayAllocation(
                workshopText, workshop.workshopName(), workshop.workshopType(), date,
                basis, status, statusNote,
                dayConfirmed
                        ? new DayConfirmation(true, dayStatus.confirmedBy(), dayStatus.confirmedAt(), false,
                        "当日生产记录已确认完整，分摊比例为最终依据")
                        : new DayConfirmation(false, null, null,
                        dayStatus != null && dayStatus.invalidated(),
                        dayStatus != null && dayStatus.invalidated()
                                ? "当日曾确认完整，其后发生补录或更正，确认已失效，分摊比例需重新核对"
                                : "当日生产记录尚未确认完整，分摊比例均基于现有记录，为临时结果"),
                denominator, sources, totalAmount, allocations, publicShare,
                reconciliation, costRun, rule, missing);
    }

    /** 规则码与版本。改口径必须改版本号——历史批次要能自述「当时是按哪条规则算的」。 */
    private static final int RULE_VERSION = 1;

    /** 包内共用：落库端要把同一条规则写进分摊行的来源快照。 */
    static AllocationRule allocationRule(String basis, String status) {        if (EnergyAllocationModels.STATUS_NO_OUTPUT.equals(status)) {
            return new AllocationRule("NO_OUTPUT_DAY_COST", RULE_VERSION,
                    java.util.Map.of("目标", "车间费用", "说明", "当日确认无产出，能源不向订单分摊"));
        }
        if (EnergyAllocationModels.BASIS_STOCK_COST.equals(basis)) {
            return new AllocationRule("QUALIFIED_OUTPUT_WEIGHT", RULE_VERSION,
                    java.util.Map.of("分母", "当日全部合格量", "目标", "各次产出入库",
                            "说明", "能源随入库计入铜杆成本，再由领用带到下游"));
        }
        return new AllocationRule("ORDER_ATTRIBUTED_WEIGHT", RULE_VERSION,
                java.util.Map.of("分母", "当日全部合格量", "分子", "订单归属量",
                        "余额", "计入公共份额", "说明", "未归属订单的产量对应能源留在公共成本"));
    }

    /**
     * 一类能源的当日来源。表计缺失时仍保留价格——
     * 「装了表但没有读数的车间」和「连表都没有的车间」是两种问题，价格信息对两者都有用。
     */
    private EnergyDaySource buildSource(long workshopId, LocalDate date, String energyType) {
        String energyName = EnergyModels.ENERGY_TYPE_NAMES.get(energyType);
        String unit = EnergyModels.UNIT_BY_TYPE.get(energyType);
        String workshopText = String.valueOf(workshopId);
        List<MeterRow> meters = repository.meters(workshopId, energyType);
        PriceSnapshot price = priceRepository.matchPrice(energyType, workshopId, date)
                .map(EnergyAllocationService::toSnapshot)
                .orElse(null);

        List<MissingItem> missing = new ArrayList<>();
        if (price == null) {
            missing.add(new MissingItem(EnergyAllocationModels.CODE_PRICE_MISSING,
                    "ENERGY_PRICE", null, workshopText, date, energyType,
                    "该日没有生效单价，费用无法计算。请到「能源价格」补录"));
        }

        if (meters.isEmpty()) {
            missing.add(new MissingItem(EnergyUsageResolver.CODE_METER_NOT_CONFIGURED,
                    "ENERGY_METER", null, workshopText, date, energyType,
                    "本车间未配置" + energyName + "总表，当日该项用量无法统计。设备分表不作为车间用量顶替，请确认是否需新增总表"));
            return new EnergyDaySource(energyType, energyName, unit, null, null, null,
                    EnergyStatModels.MISSING, null, null, null, price, null, null, missing);
        }

        List<Long> sensorIds = meters.stream().map(MeterRow::sensorId).toList();
        Map<Long, Map<LocalDate, EnergySourceRepository.DayReading>> dayIndex =
                EnergyUsageResolver.indexDays(repository.dayReadings(sensorIds, date, date));
        Map<Long, Map<LocalDate, List<EnergySourceRepository.HourReading>>> hourIndex =
                EnergyUsageResolver.indexHours(repository.hourReadings(sensorIds, date, date));
        EnergyUsageResolver.DayUsage usage = resolver.resolve(energyType, energyName, unit, meters,
                dayIndex, hourIndex, workshopId, date);
        missing.addAll(usage.missingItems());

        MeterIdentity meter = usage.meters().size() == 1
                ? new MeterIdentity(String.valueOf(usage.meters().get(0).sensorId()),
                        usage.meters().get(0).sensorCode(), usage.meters().get(0).sensorName())
                : null;

        String amount = null;
        if (EnergyStatModels.COMPLETE.equals(usage.completeness()) && price != null) {
            amount = format(new BigDecimal(price.unitPriceYuanPerUnit())
                    .multiply(usage.value()), EnergyAllocationModels.AMOUNT_SCALE);
        }

        // 起止表码只在「一台表、一整个天、两端读数都在」时才有意义：多表并行计量时，
        // 起止两个表码分属不同的表，相减没有意义，宁可不显示也不给一组会对不上账的数字。
        EnergySourceRepository.DayReading singleDay = meters.size() == 1
                ? dayIndex.getOrDefault(meters.get(0).sensorId(), Map.of()).get(date)
                : null;
        MeterReadingTrace span = singleDay == null || singleDay.span() == null ? null
                : new MeterReadingTrace(
                        format(singleDay.span().startCode(), EnergyStatModels.CONSUMPTION_SCALE),
                        format(singleDay.span().endCode(), EnergyStatModels.CONSUMPTION_SCALE),
                        format(singleDay.span().multiplier(), EnergyStatModels.CONSUMPTION_SCALE),
                        singleDay.span().segments());

        return new EnergyDaySource(energyType, energyName, unit, meter,
                format(usage.value(), EnergyStatModels.CONSUMPTION_SCALE),
                format(usage.known(), EnergyStatModels.CONSUMPTION_SCALE),
                usage.completeness(), usage.qualityStatus(), usage.calculationMethod(),
                usage.refreshTime(), price, amount, span, missing);
    }

    /** 按比例拆一项能源的消耗与费用；源值不完整时整项留空，不用已知部分估算。 */
    private List<ShareEnergy> shareEnergies(List<EnergyDaySource> sources, BigDecimal ratio) {
        List<ShareEnergy> shares = new ArrayList<>();
        for (EnergyDaySource source : sources) {
            if (source.consumption() == null) {
                shares.add(new ShareEnergy(source.energyType(), source.unit(), null, null));
                continue;
            }
            BigDecimal allocated = new BigDecimal(source.consumption()).multiply(ratio);
            String amount = source.price() == null ? null
                    : format(allocated.multiply(new BigDecimal(source.price().unitPriceYuanPerUnit())),
                    EnergyAllocationModels.AMOUNT_SCALE);
            shares.add(new ShareEnergy(source.energyType(), source.unit(),
                    format(allocated, EnergyStatModels.CONSUMPTION_SCALE), amount));
        }
        return shares;
    }

    /**
     * 份额金额：三类能源都算得出来才给合计。
     *
     * <p>缺一类就整项留空，而不是把另两类加起来——那个和看起来是这个订单的真实成本，
     * 实际低了一截，比空着更容易被当成结论用。</p>
     */
    private static String sumAmount(List<ShareEnergy> shares) {
        if (shares.isEmpty()) return null;
        BigDecimal total = BigDecimal.ZERO;
        for (ShareEnergy share : shares) {
            if (share.amountYuan() == null) return null;
            total = total.add(new BigDecimal(share.amountYuan()));
        }
        return format(total, EnergyAllocationModels.AMOUNT_SCALE);
    }

    /**
     * 合计校验：源总量应等于各订单份额加公共份额。任一项算不出来就整张表留空，
     * 用缺测数据算出的「差 0」会让人误以为账对上了。
     */
    private static List<EnergyReconciliation> reconcile(List<EnergyDaySource> sources,
                                                        List<AllocationShare> allocations,
                                                        AllocationShare publicShare) {
        if (allocations.isEmpty() && publicShare == null) return List.of();
        List<EnergyReconciliation> rows = new ArrayList<>();
        for (EnergyDaySource source : sources) {
            if (source.consumption() == null) continue;
            BigDecimal allocated = sumShare(source.energyType(), allocations);
            BigDecimal shared = publicShare == null ? BigDecimal.ZERO : shareOf(source.energyType(), publicShare);
            if (allocated == null || shared == null) continue;
            BigDecimal difference = new BigDecimal(source.consumption()).subtract(allocated).subtract(shared);

            // 金额同口径再核一次：用量平不代表金额平，而金额才是进成本台账的那个数。
            // 任一项算不出来就整行金额留空，不用缺测数据凑一个「差 0.00」。
            String sourceAmount = source.amountYuan();
            BigDecimal allocatedAmount = sumShareAmount(source.energyType(), allocations);
            BigDecimal sharedAmount = publicShare == null ? BigDecimal.ZERO
                    : shareAmountOf(source.energyType(), publicShare);
            String allocatedAmountText = null;
            String sharedAmountText = null;
            String amountDifference = null;
            if (sourceAmount != null && allocatedAmount != null && sharedAmount != null) {
                allocatedAmountText = format(allocatedAmount, EnergyAllocationModels.AMOUNT_SCALE);
                sharedAmountText = format(sharedAmount, EnergyAllocationModels.AMOUNT_SCALE);
                amountDifference = format(new BigDecimal(sourceAmount)
                        .subtract(allocatedAmount).subtract(sharedAmount), EnergyAllocationModels.AMOUNT_SCALE);
            }

            rows.add(new EnergyReconciliation(source.energyType(), source.unit(),
                    source.consumption(), format(allocated, EnergyStatModels.CONSUMPTION_SCALE),
                    format(shared, EnergyStatModels.CONSUMPTION_SCALE),
                    format(difference, EnergyStatModels.CONSUMPTION_SCALE),
                    sourceAmount, allocatedAmountText, sharedAmountText, amountDifference));
        }
        return rows;
    }

    private static BigDecimal sumShareAmount(String energyType, List<AllocationShare> allocations) {
        BigDecimal total = BigDecimal.ZERO;
        for (AllocationShare share : allocations) {
            BigDecimal value = shareAmountOf(energyType, share);
            if (value == null) return null;
            total = total.add(value);
        }
        return total;
    }

    private static BigDecimal shareAmountOf(String energyType, AllocationShare share) {
        for (ShareEnergy energy : share.energies()) {
            if (energy.energyType().equals(energyType)) {
                return energy.amountYuan() == null ? null : new BigDecimal(energy.amountYuan());
            }
        }
        return null;
    }

    private static BigDecimal sumShare(String energyType, List<AllocationShare> allocations) {
        BigDecimal total = BigDecimal.ZERO;
        for (AllocationShare share : allocations) {
            BigDecimal value = shareOf(energyType, share);
            if (value == null) return null;
            total = total.add(value);
        }
        return total;
    }

    private static BigDecimal shareOf(String energyType, AllocationShare share) {
        for (ShareEnergy energy : share.energies()) {
            if (energy.energyType().equals(energyType)) {
                return energy.allocatedConsumption() == null ? null
                        : new BigDecimal(energy.allocatedConsumption());
            }
        }
        return null;
    }

    private static PriceSnapshot toSnapshot(PriceMatch match) {
        return new PriceSnapshot(match.priceId(), match.scope(), match.effectiveDate(),
                match.unitCode(), match.unitPriceYuanPerUnit(), match.version());
    }

    private static String format(BigDecimal value, int scale) {
        return value == null ? null : value.setScale(scale, RoundingMode.HALF_UP).toPlainString();
    }

    private static long parseId(String text) {
        try {
            long value = Long.parseLong(text.trim());
            if (value <= 0) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException | NullPointerException ex) {
            throw BusinessException.invalid("workshopId", "车间 ID 必须是正整数字符串。");
        }
    }

    private static LocalDate parseDate(String text) {
        if (text == null || text.isBlank()) {
            throw BusinessException.invalid("actualDate", "实际日不能为空。");
        }
        try {
            return LocalDate.parse(text.trim());
        } catch (DateTimeParseException ex) {
            throw BusinessException.invalid("actualDate", "实际日格式应为 yyyy-MM-dd，例如 2026-11-17。");
        }
    }
}
