package cn.copper.phase2.energy;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ErrorCode;
import cn.copper.phase2.energy.EnergyAllocationModels.AllocationShare;
import cn.copper.phase2.energy.EnergyAllocationModels.EnergyDaySource;
import cn.copper.phase2.energy.EnergyAllocationModels.EnergyReconciliation;
import cn.copper.phase2.energy.EnergyAllocationModels.WorkshopDayAllocation;
import cn.copper.phase2.energy.EnergyModels.PriceMatch;
import cn.copper.phase2.energy.EnergySourceRepository.DayReading;
import cn.copper.phase2.energy.EnergySourceRepository.MeterRow;
import cn.copper.phase2.energy.EnergyAllocationModels.MeterReadingTrace;
import cn.copper.phase2.energy.EnergySourceRepository.OrderAttribution;
import cn.copper.phase2.energy.EnergySourceRepository.OutputFact;
import cn.copper.phase2.energy.EnergySourceRepository.WorkshopRow;
import cn.copper.phase2.energy.EnergyStatModels.MissingItem;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S2-E03 当日分摊。
 *
 * <p>这里守的是第二条底线：<b>分母不成立就不许除</b>。用一半的依据算出一个精确到六位小数的比例，
 * 比直接说「还差什么」危险得多——数字看起来是算过的，没人会再回头怀疑它。</p>
 */
class EnergyAllocationServiceTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDate DAY = LocalDate.parse("2026-11-10");

    private final EnergySourceRepository repository = mock(EnergySourceRepository.class);
    private final EnergyRepository priceRepository = mock(EnergyRepository.class);
    private final EnergyAllocationRepository allocationRepository = mock(EnergyAllocationRepository.class);
    private final WorkshopRow wireWorkshop = new WorkshopRow(2L, "车间2 · 铜丝拉制", "拉丝");
    private final WorkshopRow rodWorkshop = new WorkshopRow(1L, "车间1 · 铜杆生产", "熔炼");

    private EnergyAllocationService service(boolean coverageVerified) {
        return new EnergyAllocationService(repository, priceRepository, allocationRepository, coverageVerified);
    }

    @Test
    void 没有总表也没有称重时分母不成立且三项均缺测() {
        when(repository.workshop(2L)).thenReturn(Optional.of(wireWorkshop));
        when(repository.outputFacts(anyLong(), any(), any())).thenReturn(List.of());

        WorkshopDayAllocation result = service(false).dayAllocation("2", "2026-11-10");

        assertEquals(EnergyAllocationModels.STATUS_PENDING_INPUT, result.status());
        assertNull(result.denominator().quantityTon());
        assertFalse(result.denominator().complete());
        assertEquals(3, result.sources().size());
        for (EnergyDaySource source : result.sources()) {
            assertEquals(EnergyStatModels.MISSING, source.completeness());
            assertNull(source.meter());
            assertTrue(codes(source).contains(EnergyUsageResolver.CODE_METER_NOT_CONFIGURED));
        }
        assertTrue(result.allocations().isEmpty());
        assertNull(result.publicShare());
        assertNull(result.totalAmountYuan());
        assertNotNull(result.costRun());
        assertNull(result.costRun().costRunId());
    }

    @Test
    void 有合格产出但没有订单归属时只给分母不算比例() {
        when(repository.workshop(2L)).thenReturn(Optional.of(wireWorkshop));
        when(repository.outputFacts(anyLong(), any(), any())).thenReturn(List.of(
                new OutputFact(DAY, "QUALIFIED_OUTPUT", new BigDecimal("10.000"))));
        when(repository.orderAttributions(anyLong(), any())).thenReturn(List.of());

        WorkshopDayAllocation result = service(false).dayAllocation("2", "2026-11-10");

        assertEquals("10.000", result.denominator().quantityTon());
        assertEquals(EnergyAllocationModels.STATUS_PENDING_INPUT, result.status());
        assertTrue(result.allocations().isEmpty());
        assertTrue(result.missingItems().stream()
                .anyMatch(item -> EnergyAllocationModels.CODE_ORDER_ATTRIBUTION_MISSING.equals(item.code())));
    }

    /**
     * 契约里的例子：A 3 吨、B 4 吨、公共 3 吨，当日 1000 kWh。
     * 正确结果是 300 / 400 / 300，公共部分也要进分母。
     */
    @Test
    void 按当日实际合格量拆分并把公共部分单独列出() {
        when(repository.workshop(2L)).thenReturn(Optional.of(wireWorkshop));
        when(repository.outputFacts(anyLong(), any(), any())).thenReturn(List.of(
                new OutputFact(DAY, "QUALIFIED_OUTPUT", new BigDecimal("10.000"))));
        when(repository.orderAttributions(2L, DAY)).thenReturn(List.of(
                new OrderAttribution(1L, "SO-2026-001", new BigDecimal("3.000")),
                new OrderAttribution(2L, "SO-2026-002", new BigDecimal("4.000"))));

        MeterRow electricity = new MeterRow(11L, "EM-01", "车间二电总表", "ELECTRICITY");
        MeterRow water = new MeterRow(12L, "WM-01", "车间二水总表", "WATER");
        MeterRow gas = new MeterRow(13L, "GM-01", "车间二煤气总表", "GAS");
        when(repository.meters(2L, "ELECTRICITY")).thenReturn(List.of(electricity));
        when(repository.meters(2L, "WATER")).thenReturn(List.of(water));
        when(repository.meters(2L, "GAS")).thenReturn(List.of(gas));
        when(repository.dayReadings(any(), any(), any()))
                .thenReturn(List.of(reading(11L, "1000.000000")))
                .thenReturn(List.of(reading(12L, "100.000000")))
                .thenReturn(List.of(reading(13L, "50.000000")));
        when(priceRepository.matchPrice("ELECTRICITY", 2L, DAY)).thenReturn(Optional.of(
                new PriceMatch("1", EnergyModels.SCOPE_WORKSHOP, DAY, "元/kWh", "1.0000000000", 3L)));
        when(priceRepository.matchPrice("WATER", 2L, DAY)).thenReturn(Optional.of(
                new PriceMatch("2", EnergyModels.SCOPE_GENERAL, DAY, "元/m³", "2.0000000000", 1L)));
        when(priceRepository.matchPrice("GAS", 2L, DAY)).thenReturn(Optional.of(
                new PriceMatch("3", EnergyModels.SCOPE_GENERAL, DAY, "元/Nm³", "3.0000000000", 1L)));

        WorkshopDayAllocation result = service(true).dayAllocation("2", "2026-11-10");

        assertEquals("0.300000", result.allocations().get(0).ratio());
        assertEquals("0.400000", result.allocations().get(1).ratio());
        assertEquals("300.000000", allocated(result.allocations().get(0), "ELECTRICITY"));
        assertEquals("400.000000", allocated(result.allocations().get(1), "ELECTRICITY"));

        assertNotNull(result.publicShare());
        assertEquals("PUBLIC", result.publicShare().targetType());
        assertEquals("3.000", result.publicShare().qualifiedQuantityTon());
        assertEquals("0.300000", result.publicShare().ratio());
        assertEquals("300.000000", allocated(result.publicShare(), "ELECTRICITY"));

        assertEquals("1350.00", result.totalAmountYuan());
        // 一个订单份额的费用是三项能源之和：0.3×1000×1 + 0.3×100×2 + 0.3×50×3 = 405
        assertEquals("405.00", result.allocations().get(0).amountYuan());
        assertEquals("540.00", result.allocations().get(1).amountYuan());
        assertEquals("405.00", result.publicShare().amountYuan());

        EnergyReconciliation electricityRow = result.reconciliation().get(0);
        assertEquals("1000.000000", electricityRow.sourceConsumption());
        assertEquals("700.000000", electricityRow.allocatedConsumption());
        assertEquals("300.000000", electricityRow.publicConsumption());
        assertEquals("0.000000", electricityRow.difference());

        // 金额也要平：用量对得上、钱对不上，最后进台账的却是钱。
        assertEquals("1000.00", electricityRow.sourceAmountYuan());
        assertEquals("700.00", electricityRow.allocatedAmountYuan());
        assertEquals("300.00", electricityRow.publicAmountYuan());
        assertEquals("0.00", electricityRow.amountDifferenceYuan());

        // 规则要能自述来历：按订单归属量分，余额进公共份额，且带版本号。
        assertEquals("ORDER_ATTRIBUTED_WEIGHT", result.allocationRule().code());
        assertEquals(1, result.allocationRule().version());
        assertEquals("订单归属量", result.allocationRule().params().get("分子"));

        // 来源齐全但当日录全未确认，仍然不能说「等核算运行」——那是依据确定的说法。
        assertEquals(EnergyAllocationModels.STATUS_PENDING_INPUT, result.status());
        assertTrue(result.statusNote().contains("尚不完整"));
        assertNull(result.costRun().costRunId());
        assertTrue(result.missingItems().stream()
                .anyMatch(item -> EnergyAllocationModels.CODE_COST_RUN_MISSING.equals(item.code())));
    }

    @Test
    void 订单归属量超过当日合格量时拒绝分摊() {
        when(repository.workshop(2L)).thenReturn(Optional.of(wireWorkshop));
        when(repository.outputFacts(anyLong(), any(), any())).thenReturn(List.of(
                new OutputFact(DAY, "QUALIFIED_OUTPUT", new BigDecimal("10.000"))));
        when(repository.orderAttributions(2L, DAY)).thenReturn(List.of(
                new OrderAttribution(1L, "SO-2026-001", new BigDecimal("12.000"))));

        WorkshopDayAllocation result = service(false).dayAllocation("2", "2026-11-10");

        assertEquals(EnergyAllocationModels.STATUS_PENDING_INPUT, result.status());
        assertTrue(result.allocations().isEmpty());
        assertTrue(result.reconciliation().isEmpty());
        assertTrue(result.missingItems().stream()
                .anyMatch(item -> EnergyAllocationModels.CODE_ATTRIBUTION_EXCEEDS_OUTPUT.equals(item.code())));
    }

    @Test
    void 确认零产出时能源单列车间费用且不产生份额() {
        when(repository.workshop(2L)).thenReturn(Optional.of(wireWorkshop));
        when(repository.outputFacts(anyLong(), any(), any())).thenReturn(List.of(
                new OutputFact(DAY, "NO_OUTPUT", BigDecimal.ZERO)));

        WorkshopDayAllocation result = service(false).dayAllocation("2", "2026-11-10");

        assertEquals(EnergyAllocationModels.STATUS_NO_OUTPUT, result.status());
        assertEquals("0.000", result.denominator().quantityTon());
        assertTrue(result.allocations().isEmpty());
        assertNull(result.publicShare());
    }

    @Test
    void 分摊已落库时状态为已分摊且不再报未落库() {
        when(repository.workshop(2L)).thenReturn(Optional.of(wireWorkshop));
        when(repository.outputFacts(anyLong(), any(), any())).thenReturn(List.of(
                new OutputFact(DAY, "QUALIFIED_OUTPUT", new BigDecimal("10.000"))));
        when(repository.orderAttributions(anyLong(), any())).thenReturn(List.of(
                new OrderAttribution(7L, "DEMO-R-7", new BigDecimal("10.000"))));
        when(allocationRepository.currentByDay(2L, DAY)).thenReturn(Optional.of(
                new EnergyAllocationRepository.PersistedRun(19L, 6, new BigDecimal("3910.00"), 1L, "COMPLETED")));

        WorkshopDayAllocation result = service(false).dayAllocation("2", "2026-11-10");

        assertEquals(EnergyAllocationModels.STATUS_ALLOCATED, result.status());
        assertTrue(result.statusNote().contains("19"));
        // 批次要指着这一天实际落下的分摊行，而不是全库最近一次运行。
        assertEquals("19", result.costRun().costRunId());
        assertEquals("COMPLETED", result.costRun().status());
        assertTrue(result.missingItems().stream()
                .noneMatch(item -> "ALLOCATION_NOT_PERSISTED".equals(item.code())));
        assertTrue(result.missingItems().stream()
                .noneMatch(item -> EnergyAllocationModels.CODE_COST_RUN_MISSING.equals(item.code())));
    }

    @Test
    void 车间一按各次称重把能源归集到产出入库() {
        when(repository.workshop(1L)).thenReturn(Optional.of(rodWorkshop));
        when(repository.outputFacts(anyLong(), any(), any())).thenReturn(List.of(
                new OutputFact(DAY, "QUALIFIED_OUTPUT", new BigDecimal("8.000"))));
        when(repository.qualifiedOutputs(1L, DAY)).thenReturn(List.of(
                new EnergySourceRepository.OutputRow(701, 1L, DAY, new BigDecimal("8.000"))));

        WorkshopDayAllocation result = service(false).dayAllocation("1", "2026-11-10");

        assertEquals(EnergyAllocationModels.BASIS_STOCK_COST, result.allocationBasis());
        // 车间一不再直接按订单计费，而是把能源归集到每一次产出入库，随入库进入铜杆成本。
        assertEquals(1, result.allocations().size());
        assertEquals(EnergyAllocationModels.TARGET_ROD_STOCK, result.allocations().get(0).targetType());
        assertEquals("701", result.allocations().get(0).targetKey());
        assertEquals("1.000000", result.allocations().get(0).ratio());
        assertNull(result.publicShare());
        assertTrue(result.missingItems().stream()
                .noneMatch(item -> "ALLOCATION_BASIS_UNSUPPORTED".equals(item.code())));
    }

    @Test
    void 缺单价时费用留空但保留消耗与价格缺项() {
        when(repository.workshop(2L)).thenReturn(Optional.of(wireWorkshop));
        when(repository.outputFacts(anyLong(), any(), any())).thenReturn(List.of());
        when(repository.meters(2L, "ELECTRICITY")).thenReturn(List.of(
                new MeterRow(11L, "EM-01", "车间二电总表", "ELECTRICITY")));
        when(repository.dayReadings(any(), any(), any()))
                .thenReturn(List.of(reading(11L, "1000.000000")))
                .thenReturn(List.of())
                .thenReturn(List.of());

        WorkshopDayAllocation result = service(true).dayAllocation("2", "2026-11-10");

        EnergyDaySource electricity = result.sources().get(0);
        assertEquals("1000.000000", electricity.consumption());
        assertNull(electricity.price());
        assertNull(electricity.amountYuan());
        assertTrue(codes(electricity).contains(EnergyAllocationModels.CODE_PRICE_MISSING));
        assertNull(result.totalAmountYuan());
    }

    @Test
    void 缺一类能源单价时份额金额留空而不是只加已知项() {
        when(repository.workshop(2L)).thenReturn(Optional.of(wireWorkshop));
        when(repository.outputFacts(anyLong(), any(), any())).thenReturn(List.of(
                new OutputFact(DAY, "QUALIFIED_OUTPUT", new BigDecimal("10.000"))));
        when(repository.orderAttributions(2L, DAY)).thenReturn(List.of(
                new OrderAttribution(1L, "SO-2026-001", new BigDecimal("5.000"))));

        MeterRow electricity = new MeterRow(11L, "EM-01", "车间二电总表", "ELECTRICITY");
        MeterRow water = new MeterRow(12L, "WM-01", "车间二水总表", "WATER");
        when(repository.meters(2L, "ELECTRICITY")).thenReturn(List.of(electricity));
        when(repository.meters(2L, "WATER")).thenReturn(List.of(water));
        when(repository.dayReadings(any(), any(), any()))
                .thenReturn(List.of(reading(11L, "1000.000000")))
                .thenReturn(List.of(reading(12L, "100.000000")));
        when(priceRepository.matchPrice("ELECTRICITY", 2L, DAY)).thenReturn(Optional.of(
                new PriceMatch("1", EnergyModels.SCOPE_WORKSHOP, DAY, "元/kWh", "1.0000000000", 3L)));
        when(priceRepository.matchPrice("WATER", 2L, DAY)).thenReturn(Optional.of(
                new PriceMatch("2", EnergyModels.SCOPE_GENERAL, DAY, "元/m³", "2.0000000000", 1L)));
        when(priceRepository.matchPrice("GAS", 2L, DAY)).thenReturn(Optional.empty());

        WorkshopDayAllocation result = service(true).dayAllocation("2", "2026-11-10");

        AllocationShare order = result.allocations().get(0);
        // 消耗照常拆分，但煤气无价 → 该订单成本不拿「电+水」凑一个偏小的数。
        assertEquals("500.000000", allocated(order, "ELECTRICITY"));
        assertNull(order.amountYuan());
        assertNull(result.publicShare().amountYuan());
        assertNull(result.totalAmountYuan());
    }

    @Test
    void 车间不存在与日期格式错误分别返回404和400() {
        when(repository.workshop(anyLong())).thenReturn(Optional.empty());

        BusinessException notFound = assertThrows(BusinessException.class,
                () -> service(false).dayAllocation("99", "2026-11-10"));
        assertEquals(ErrorCode.NOT_FOUND, notFound.errorCode());

        BusinessException invalid = assertThrows(BusinessException.class,
                () -> service(false).dayAllocation("2", "2026/11/10"));
        assertEquals(ErrorCode.VALIDATION_ERROR, invalid.errorCode());
    }

    /**
     * 已经有核算运行时，不能再报「尚未产生核算运行」。
     *
     * <p>这两件事经常被混为一谈：核算运行存在，但这次分摊还没写进成本台账，费用依然不可用。
     * 缺项码要能区分，否则现场按「去点一次补算」处理，点完还是同一个缺项。</p>
     */
    @Test
    void 已有核算运行时缺项改为分摊未落库而不是没有运行() {
        when(repository.workshop(2L)).thenReturn(Optional.of(wireWorkshop));
        when(repository.outputFacts(anyLong(), any(), any())).thenReturn(List.of(
                new OutputFact(DAY, "QUALIFIED_OUTPUT", new BigDecimal("10.000"))));
        when(repository.orderAttributions(2L, DAY)).thenReturn(List.of(
                new OrderAttribution(1L, "SO-2026-001", new BigDecimal("10.000"))));

        MeterRow electricity = new MeterRow(11L, "EM-01", "车间二电总表", "ELECTRICITY");
        when(repository.meters(2L, "ELECTRICITY")).thenReturn(List.of(electricity));
        when(repository.dayReadings(any(), any(), any()))
                .thenReturn(List.of(reading(11L, "1000.000000")));
        when(priceRepository.matchPrice("ELECTRICITY", 2L, DAY)).thenReturn(Optional.of(
                new PriceMatch("1", EnergyModels.SCOPE_WORKSHOP, DAY, "元/kWh", "1.0000000000", 3L)));
        when(priceRepository.latestPublishedCostRun()).thenReturn(Optional.of(
                new EnergyRepository.PublishedCostRun(9L, 2L, "S2-COST-1.0", "INCOMPLETE")));

        WorkshopDayAllocation result = service(true).dayAllocation("2", "2026-11-10");

        // 全库跑过 #9（未完成），但这一天没落下分摊行：抽屉上的批次必须报「未核算」，
        // 不能借用别的运行号——否则会出现「第 9 次 · 进行中」配「暂不可用」的矛盾。
        assertNull(result.costRun().costRunId());
        assertEquals("NOT_RUN", result.costRun().status());
        List<String> codes = result.missingItems().stream().map(MissingItem::code).toList();
        assertTrue(codes.contains("ALLOCATION_NOT_PERSISTED"), codes.toString());
        assertFalse(codes.contains(EnergyAllocationModels.CODE_COST_RUN_MISSING), codes.toString());
    }

    private static DayReading reading(long sensorId, String consumption) {
        return new DayReading(sensorId, DAY, new BigDecimal(consumption), "GOOD",
                OffsetDateTime.now(ZONE));
    }

    /**
     * 抽屉里的「起 → 止」必须能对出用量：止码 − 起码 = 用量。
     *
     * 工业现场对账时只报「用了多少度」是说不清的，要能指出从哪一笔读到哪一笔。
     */
    @Test
    void 单表当天给出起止表码且差额等于用量() {
        when(repository.workshop(2L)).thenReturn(Optional.of(wireWorkshop));
        when(repository.outputFacts(anyLong(), any(), any())).thenReturn(List.of(
                new OutputFact(DAY, "QUALIFIED_OUTPUT", new BigDecimal("10.000"))));
        when(repository.orderAttributions(2L, DAY)).thenReturn(List.of(
                new OrderAttribution(1L, "SO-2026-001", new BigDecimal("10.000"))));

        MeterRow electricity = new MeterRow(11L, "EM-01", "车间二电总表", "ELECTRICITY");
        when(repository.meters(2L, "ELECTRICITY")).thenReturn(List.of(electricity));
        when(repository.dayReadings(any(), any(), any())).thenReturn(List.of(
                new DayReading(11L, DAY, new BigDecimal("500.000000"), "GOOD",
                        OffsetDateTime.now(ZONE),
                        new cn.copper.phase2.energy.EnergySourceRepository.MeterSpan(new BigDecimal("10000.000000"), new BigDecimal("10500.000000"),
                                BigDecimal.ONE, 1))));
        when(priceRepository.matchPrice("ELECTRICITY", 2L, DAY)).thenReturn(Optional.of(
                new PriceMatch("1", EnergyModels.SCOPE_WORKSHOP, DAY, "元/kWh", "1.0000000000", 3L)));

        WorkshopDayAllocation result = service(true).dayAllocation("2", "2026-11-10");

        EnergyDaySource source = result.sources().stream()
                .filter(item -> item.energyType().equals("ELECTRICITY")).findFirst().orElseThrow();
        MeterReadingTrace span = source.meterSpan();
        assertNotNull(span, "单表当天应带回起止表码");
        assertEquals(0, new BigDecimal(source.consumption()).compareTo(
                new BigDecimal(span.endCode()).subtract(new BigDecimal(span.startCode()))
                        .multiply(new BigDecimal(span.multiplier()))),
                "止码 − 起码 × 倍率 应当正好等于用量");
        assertEquals("10000.000000", span.startCode(), "表码按六位小数下发，不吃浮点误差");
        assertEquals(1, span.segments());
    }

    /** 多表并行计量时起止码分属不同的表，相减没有意义，宁可不给。 */
    @Test
    void 多表车间不给起止表码() {
        when(repository.workshop(2L)).thenReturn(Optional.of(wireWorkshop));
        when(repository.outputFacts(anyLong(), any(), any())).thenReturn(List.of(
                new OutputFact(DAY, "QUALIFIED_OUTPUT", new BigDecimal("10.000"))));
        when(repository.orderAttributions(2L, DAY)).thenReturn(List.of(
                new OrderAttribution(1L, "SO-2026-001", new BigDecimal("10.000"))));

        MeterRow first = new MeterRow(11L, "EM-01", "车间二电总表A", "ELECTRICITY");
        MeterRow second = new MeterRow(12L, "EM-02", "车间二电总表B", "ELECTRICITY");
        when(repository.meters(2L, "ELECTRICITY")).thenReturn(List.of(first, second));
        when(repository.dayReadings(any(), any(), any())).thenReturn(List.of(
                new DayReading(11L, DAY, new BigDecimal("300.000000"), "GOOD",
                        OffsetDateTime.now(ZONE),
                        new cn.copper.phase2.energy.EnergySourceRepository.MeterSpan(new BigDecimal("100.000000"), new BigDecimal("400.000000"),
                                BigDecimal.ONE, 1)),
                new DayReading(12L, DAY, new BigDecimal("200.000000"), "GOOD",
                        OffsetDateTime.now(ZONE),
                        new cn.copper.phase2.energy.EnergySourceRepository.MeterSpan(new BigDecimal("900.000000"), new BigDecimal("1100.000000"),
                                BigDecimal.ONE, 1))));
        when(priceRepository.matchPrice("ELECTRICITY", 2L, DAY)).thenReturn(Optional.of(
                new PriceMatch("1", EnergyModels.SCOPE_WORKSHOP, DAY, "元/kWh", "1.0000000000", 3L)));

        EnergyDaySource source = service(true).dayAllocation("2", "2026-11-10").sources().stream()
                .filter(item -> item.energyType().equals("ELECTRICITY")).findFirst().orElseThrow();

        assertNull(source.meterSpan(), "两块表各自的起止码不能拼成一组");
        assertEquals(0, new BigDecimal("500.000000").compareTo(new BigDecimal(source.consumption())));
    }

    private static String allocated(AllocationShare share, String energyType) {
        return share.energies().stream()
                .filter(item -> item.energyType().equals(energyType))
                .map(EnergyAllocationModels.ShareEnergy::allocatedConsumption)
                .findFirst().orElse(null);
    }

    private static List<String> codes(EnergyDaySource source) {
        return source.missingItems().stream().map(MissingItem::code).toList();
    }
}
