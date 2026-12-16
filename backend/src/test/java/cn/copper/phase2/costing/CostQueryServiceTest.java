package cn.copper.phase2.costing;

import cn.copper.phase2.common.DataClock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 订单盈亏四道门的判定测试（S2-K03）。
 *
 * <p>纯规则：给定生产结果、金额确认与成本缺项，判断该不该出利润。这四条门是
 * 「不让页面显示一个假的 0 元利润」的唯一保障，所以每道门都要单独验证。</p>
 *
 * <p>其中「生产已结束」这条曾经的写法是 {@code "COMPLETED".equals(productionResult)}，
 * 而 S2-R16 实际写入 {@code NORMAL_COMPLETED} / {@code SHORTFALL_COMPLETED}，
 * 结果所有正常结束的订单都被判成未结束、利润永远为空。这里用真实结果码锁住这个行为。</p>
 */
class CostQueryServiceTest {

    private static final LocalDate DUE = LocalDate.of(2026, 12, 1);
    private static final long ORDER_ID = 9301L;
    private static final long RUN_ID = 19L;

    private static CostRepository repository(String productionResult) {
        CostRepository repo = mock(CostRepository.class);
        CostRepository.RunRow run = new CostRepository.RunRow(RUN_ID, null, "COMPLETED",
                "MANUAL_RECALCULATION", CostModels.RULE_VERSION, "{}", "{}", "[]",
                "联调补算", "E03联调", OffsetDateTime.now(), OffsetDateTime.now(),
                OffsetDateTime.now(), 1L);
        when(repo.latestPublishedRun()).thenReturn(Optional.of(run));
        when(repo.orderCostTotals(RUN_ID)).thenReturn(List.of(
                new CostRepository.OrderCostTotal(ORDER_ID, new BigDecimal("900000.00"), 4, 0)));
        when(repo.ordersWithUncoveredDirectOutput(RUN_ID, List.of())).thenReturn(Set.of());
        when(repo.orders(isNull(), isNull(), anyInt(), anyInt())).thenReturn(List.of(
                new CostRepository.OrderRow(ORDER_ID, "DEMO-R-9301", "联调客户", 2L,
                        new BigDecimal("10.000"), DUE, new BigDecimal("1000000.00"),
                        new BigDecimal("1000000.00"), true, productionResult,
                        "PENDING", "COMPLETED", null, null, 3L)));
        when(repo.countOrders(isNull(), isNull())).thenReturn(1L);
        return repo;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstOrder(CostRepository repo) {
        DataClock clock = mock(DataClock.class);
        when(clock.today()).thenReturn(LocalDate.of(2026, 12, 6));
        Map<String, Object> page = new CostQueryService(repo, mock(MaterialPriceService.class), clock)
                .orders(null, null, 1, 20);
        List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
        assertThat(items).hasSize(1);
        return items.get(0);
    }

    @Test
    @DisplayName("正常结束（NORMAL_COMPLETED）且金额、成本齐全时给出估算盈利")
    void normalCompletedYieldsProfit() {
        Map<String, Object> item = firstOrder(repository("NORMAL_COMPLETED"));

        assertThat(item.get("profitDisplayable")).isEqualTo(true);
        assertThat(item.get("profitBlockedReason")).isNull();
        assertThat(item.get("totalCostAmountYuan")).isEqualTo("900000.00");
        assertThat(item.get("estimatedProfitYuan")).isEqualTo("100000.00");
    }

    @Test
    @DisplayName("不足量结束也是结束：SHORTFALL_COMPLETED 同样给利润")
    void shortfallCompletedYieldsProfit() {
        Map<String, Object> item = firstOrder(repository("SHORTFALL_COMPLETED"));

        assertThat(item.get("profitDisplayable")).isEqualTo(true);
        assertThat(item.get("estimatedProfitYuan")).isEqualTo("100000.00");
    }

    @Test
    @DisplayName("仍在生产（PENDING）时不给利润，并说明是生产未结束")
    void pendingProductionBlocksProfit() {
        Map<String, Object> item = firstOrder(repository("PENDING"));

        assertThat(item.get("profitDisplayable")).isEqualTo(false);
        assertThat(item.get("profitBlockedReason")).isEqualTo("PRODUCTION_NOT_COMPLETED");
        assertThat(item.get("estimatedProfitYuan")).isNull();
        // 已知成本照常展示：拦住的是利润，不是全部数据。
        assertThat(item.get("knownCostAmountYuan")).isEqualTo("900000.00");
    }

    @Test
    @DisplayName("成品直接归属但原料成本没有计费项写入方时，不给完整成本也不给利润")
    @SuppressWarnings("unchecked")
    void uncoveredDirectOutputBlocksCompleteCost() {
        CostRepository repo = repository("NORMAL_COMPLETED");
        when(repo.ordersWithUncoveredDirectOutput(RUN_ID, List.of())).thenReturn(Set.of(ORDER_ID));
        Map<String, Object> item = firstOrder(repo);

        assertThat(item.get("totalCostAmountYuan")).isNull();
        assertThat(item.get("profitDisplayable")).isEqualTo(false);
        assertThat(item.get("profitBlockedReason")).isEqualTo("COST_INCOMPLETE");
        assertThat(item.get("estimatedProfitYuan")).isNull();
        // 拦的是「完整成本」这个结论，已归集的已知金额照常展示。
        assertThat(item.get("knownCostAmountYuan")).isEqualTo("900000.00");
        List<Map<String, Object>> missing = (List<Map<String, Object>>) item.get("missingItems");
        assertThat(missing).extracting(entry -> entry.get("code"))
                .contains(CostModels.CODE_DIRECT_OUTPUT_COST_NOT_COVERED);
    }

    // ---------------------------------------------------------------- K04 成本构成

    private static CostQueryService detailService(String inputSnapshot,
                                                  List<CostRepository.OrderItemRow> items) {
        CostRepository repo = mock(CostRepository.class);
        CostRepository.RunRow run = new CostRepository.RunRow(RUN_ID, null, "COMPLETED",
                "MANUAL_RECALCULATION", CostModels.RULE_VERSION, "{}", inputSnapshot, "[]",
                "联调补算", "E03联调", OffsetDateTime.now(), OffsetDateTime.now(),
                OffsetDateTime.now(), 1L);
        when(repo.latestPublishedRun()).thenReturn(Optional.of(run));
        when(repo.order(ORDER_ID)).thenReturn(Optional.of(new CostRepository.OrderRow(
                ORDER_ID, "DEMO-R-9301", "联调客户", 2L, new BigDecimal("10.000"), DUE,
                new BigDecimal("1000000.00"), new BigDecimal("1000000.00"), true,
                "NORMAL_COMPLETED", "PENDING", "COMPLETED", null, null, 3L)));
        when(repo.orderItems(RUN_ID, ORDER_ID)).thenReturn(items);
        when(repo.ordersWithUncoveredDirectOutput(RUN_ID, List.of())).thenReturn(Set.of());
        DataClock clock = mock(DataClock.class);
        when(clock.today()).thenReturn(LocalDate.of(2026, 12, 6));
        return new CostQueryService(repo, mock(MaterialPriceService.class), clock);
    }

    private static CostRepository.OrderItemRow item(long id, String type, String sourceKey,
                                                    String amount, String missingItems) {
        return new CostRepository.OrderItemRow(id, RUN_ID, ORDER_ID, null, null, null, type, sourceKey,
                LocalDate.of(2026, 11, 19), amount == null ? null : new BigDecimal(amount), missingItems);
    }

    @Test
    @DisplayName("订单能源成本项带上分摊所属车间，供页面从依据跳到当日结算单")
    @SuppressWarnings("unchecked")
    void energyItemCarriesAllocationWorkshop() {
        CostQueryService service = detailService("{}", List.of(
                new CostRepository.OrderItemRow(1L, RUN_ID, ORDER_ID, null, 383L, 2L,
                        CostModels.ITEM_WORKSHOP_ENERGY, "ENERGY:2:2026-11-19:ELECTRICITY",
                        LocalDate.of(2026, 11, 19), new BigDecimal("240.00"), "[]")));

        Map<String, Object> detail = service.orderDetail(ORDER_ID);
        List<Map<String, Object>> items = (List<Map<String, Object>>) detail.get("costItems");

        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("energyAllocationId")).isEqualTo(383L);
        assertThat(items.get(0).get("allocationWorkshopId")).isEqualTo(2L);
    }

    private static final String ORIGIN_SNAPSHOT = """
            {"costOrigin":{"rule":{"code":"COST_BY_MATERIAL_ORIGIN","basis":"自产按投入材料与能源计价",
             "version":"S2-COST-1.0"},"items":[
             {"orderId":9301,"sourceKey":"ALLOC:3","selfMaterialYuan":"189452.00",
              "selfEnergyYuan":"228.00","purchasedYuan":"0.00","otherYuan":"0.00",
              "complete":true,"missingItems":[]}]}}
            """;

    @Test
    @DisplayName("成本构成：直接归属订单的车间能源也要算进自产能源，否则几行加起来比成本合计少")
    @SuppressWarnings("unchecked")
    void compositionCountsDirectWorkshopEnergy() {
        // 真实情形（SO-DEMO-0001）：成品归属 189,680 里含 228 能源，另有 240+60 能源直接归属本单。
        // 漏掉后者，构成就是 189,680，比成本合计 189,980 少 300——读者只会以为算错了。
        CostQueryService service = detailService(ORIGIN_SNAPSHOT, List.of(
                item(1, CostModels.ITEM_PUBLIC_FINISHED, "ALLOC:3", "189680.00", "[]"),
                item(2, CostModels.ITEM_WORKSHOP_ENERGY, "ENERGY:2:2026-11-19:ELECTRICITY", "240.00", "[]"),
                item(3, CostModels.ITEM_WORKSHOP_ENERGY, "ENERGY:2:2026-11-19:WATER", "60.00", "[]")));

        Map<String, Object> detail = service.orderDetail(ORDER_ID);
        Map<String, Object> composition = (Map<String, Object>) detail.get("costComposition");
        Map<String, Object> cost = (Map<String, Object>) detail.get("cost");

        assertThat(composition.get("selfEnergyYuan")).isEqualTo("528.00");
        assertThat(composition.get("totalYuan")).isEqualTo("189980.00");
        assertThat(composition.get("totalYuan")).isEqualTo(cost.get("totalCostAmountYuan"));
    }

    @Test
    @DisplayName("成本构成：有金额却查不到来源的项不硬摊，标成不完整而不是装作已经加平")
    @SuppressWarnings("unchecked")
    void compositionMarksUntraceableItemIncomplete() {
        CostQueryService service = detailService(ORIGIN_SNAPSHOT, List.of(
                item(1, CostModels.ITEM_PUBLIC_FINISHED, "ALLOC:3", "189680.00", "[]"),
                item(2, CostModels.ITEM_PUBLIC_FINISHED, "DELIVERY:99", "1000.00", "[]")));

        Map<String, Object> detail = service.orderDetail(ORDER_ID);
        Map<String, Object> composition = (Map<String, Object>) detail.get("costComposition");
        Map<String, Object> cost = (Map<String, Object>) detail.get("cost");

        assertThat(composition.get("complete")).isEqualTo(false);
        // 拆不出来源的那 1,000 留在成本合计里，构成只列能拆开的——差额由页面说出来，不倒挤。
        assertThat(composition.get("totalYuan")).isEqualTo("189680.00");
        assertThat(cost.get("totalCostAmountYuan")).isEqualTo("190680.00");
    }

    // ---------------------------------------------------------------- K04 未生成成本明细的原因

    /** 详情里「没有成本项」时，缺失项要说清缺的是哪一环，而不是一句通用话。 */
    @SuppressWarnings("unchecked")
    private static String notCoveredMessage(boolean amountConfirmed, long planned, long completed, long allocations) {
        CostRepository repo = mock(CostRepository.class);
        CostRepository.RunRow run = new CostRepository.RunRow(RUN_ID, null, "COMPLETED",
                "MANUAL_RECALCULATION", CostModels.RULE_VERSION, "{}", "{}", "[]",
                "联调补算", "E03联调", OffsetDateTime.now(), OffsetDateTime.now(),
                OffsetDateTime.now(), 1L);
        when(repo.latestPublishedRun()).thenReturn(Optional.of(run));
        when(repo.order(ORDER_ID)).thenReturn(Optional.of(new CostRepository.OrderRow(
                ORDER_ID, "DEMO-R-9301", "联调客户", 2L, new BigDecimal("10.000"), DUE,
                new BigDecimal("1000000.00"), new BigDecimal("1000000.00"), amountConfirmed,
                "PENDING", "PENDING", "PENDING", null, null, 3L)));
        when(repo.orderItems(RUN_ID, ORDER_ID)).thenReturn(List.of());
        when(repo.ordersWithUncoveredDirectOutput(RUN_ID, List.of())).thenReturn(Set.of());
        when(repo.orderFacts(ORDER_ID)).thenReturn(new CostRepository.OrderFacts(planned, completed, allocations, 0, null, null));
        DataClock clock = mock(DataClock.class);
        when(clock.today()).thenReturn(LocalDate.of(2026, 12, 6));
        Map<String, Object> detail = new CostQueryService(repo, mock(MaterialPriceService.class), clock)
                .orderDetail(ORDER_ID);
        List<Map<String, Object>> missing = (List<Map<String, Object>>) detail.get("missingItems");
        return missing.stream().filter(m -> "ORDER_COST_NOT_COVERED".equals(m.get("code")))
                .map(m -> String.valueOf(m.get("message"))).findFirst().orElse(null);
    }

    @Test
    @DisplayName("未生成成本明细：未排产时说还没安排生产，并指到订单与计划排产")
    void notCoveredWithoutPlanSaysNotScheduled() {
        String message = notCoveredMessage(true, 0, 0, 0);
        assertThat(message).contains("还没有为它安排生产").contains("排产");
    }

    @Test
    @DisplayName("未生成成本明细：已排产但没生产完时说生产还没产出")
    void notCoveredPlannedNotCompletedSaysNotProduced() {
        String message = notCoveredMessage(true, 2, 0, 0);
        assertThat(message).contains("已排产").contains("生产还没有产出");
    }

    @Test
    @DisplayName("未生成成本明细：生产完成但没归属时指到生产记录完成归属")
    void notCoveredCompletedWithoutAllocationSaysNotAttributed() {
        String message = notCoveredMessage(true, 2, 2, 0);
        assertThat(message).contains("产出已完成").contains("归属");
    }

    @Test
    @DisplayName("未生成成本明细：金额未确认时先说金额，且不再追加一条重复的 AMOUNT_UNCONFIRMED")
    @SuppressWarnings("unchecked")
    void notCoveredWithUnconfirmedAmountLeadsWithAmount() {
        String message = notCoveredMessage(false, 0, 0, 0);
        assertThat(message).contains("约定金额尚未确认");
    }

    @Test
    @DisplayName("未生成成本明细且金额未确认：缺失项只有一条，不重复报金额未确认")
    @SuppressWarnings("unchecked")
    void notCoveredWithUnconfirmedAmountDoesNotDuplicate() {
        CostRepository repo = mock(CostRepository.class);
        CostRepository.RunRow run = new CostRepository.RunRow(RUN_ID, null, "COMPLETED",
                "MANUAL_RECALCULATION", CostModels.RULE_VERSION, "{}", "{}", "[]",
                "联调补算", "E03联调", OffsetDateTime.now(), OffsetDateTime.now(),
                OffsetDateTime.now(), 1L);
        when(repo.latestPublishedRun()).thenReturn(Optional.of(run));
        when(repo.order(ORDER_ID)).thenReturn(Optional.of(new CostRepository.OrderRow(
                ORDER_ID, "DEMO-R-9301", "联调客户", 2L, new BigDecimal("10.000"), DUE,
                new BigDecimal("1000000.00"), new BigDecimal("1000000.00"), false,
                "PENDING", "PENDING", "PENDING", null, null, 3L)));
        when(repo.orderItems(RUN_ID, ORDER_ID)).thenReturn(List.of());
        when(repo.ordersWithUncoveredDirectOutput(RUN_ID, List.of())).thenReturn(Set.of());
        when(repo.orderFacts(ORDER_ID)).thenReturn(new CostRepository.OrderFacts(0, 0, 0, 0, null, null));
        DataClock clock = mock(DataClock.class);
        when(clock.today()).thenReturn(LocalDate.of(2026, 12, 6));
        List<Map<String, Object>> missing = (List<Map<String, Object>>) new CostQueryService(repo,
                mock(MaterialPriceService.class), clock).orderDetail(ORDER_ID).get("missingItems");
        assertThat(missing).extracting(entry -> entry.get("code"))
                .containsExactly("ORDER_COST_NOT_COVERED");
    }

    // ---------------------------------------------------------------- K08 能源去向

    private static CostQueryService poolService(String inputSnapshot) {
        CostRepository repo = mock(CostRepository.class);
        CostRepository.RunRow run = new CostRepository.RunRow(RUN_ID, null, "COMPLETED",
                "MANUAL_RECALCULATION", CostModels.RULE_VERSION, "{}", inputSnapshot, "[]",
                "联调补算", "E03联调", OffsetDateTime.now(), OffsetDateTime.now(),
                OffsetDateTime.now(), 1L);
        when(repo.latestPublishedRun()).thenReturn(Optional.of(run));
        when(repo.run(RUN_ID)).thenReturn(Optional.of(run));
        DataClock clock = mock(DataClock.class);
        when(clock.today()).thenReturn(LocalDate.of(2026, 12, 6));
        return new CostQueryService(repo, mock(MaterialPriceService.class), clock);
    }

    @Test
    @DisplayName("能源去向：投入与四个去向原样下发，差额为零时 balanced 为 true")
    void energyPoolReadsRunSnapshot() {
        Map<String, Object> pool = poolService("""
                {"workshop1EnergyPool":{"rule":{"code":"WORKSHOP1_ENERGY","version":1},
                 "investedYuan":"760.00","toOrdersYuan":"532.00","inRodStockYuan":"0.00",
                 "inWireStockYuan":"228.00","inProgressYuan":"0.00","differenceYuan":"0.00",
                 "complete":true,"missingItems":[]}}
                """).energyPool(null);

        assertThat(pool.get("available")).isEqualTo(true);
        assertThat(pool.get("costRunId")).isEqualTo(String.valueOf(RUN_ID));
        assertThat(pool.get("investedYuan")).isEqualTo("760.00");
        assertThat(pool.get("toOrdersYuan")).isEqualTo("532.00");
        assertThat(pool.get("inWireStockYuan")).isEqualTo("228.00");
        assertThat(pool.get("balanced")).isEqualTo(true);
        assertThat(pool.get("complete")).isEqualTo(true);
    }

    @Test
    @DisplayName("能源去向：差额不为零时 balanced 为 false，不把它抹平")
    void energyPoolReportsUnbalancedDifference() {
        Map<String, Object> pool = poolService("""
                {"workshop1EnergyPool":{"investedYuan":"760.00","toOrdersYuan":"500.00",
                 "inRodStockYuan":"0.00","inWireStockYuan":"228.00","inProgressYuan":"0.00",
                 "differenceYuan":"32.00","complete":true,"missingItems":[]}}
                """).energyPool(null);

        assertThat(pool.get("balanced")).isEqualTo(false);
        assertThat(pool.get("differenceYuan")).isEqualTo("32.00");
    }

    @Test
    @DisplayName("能源去向：批次里没有去向快照时返回不可用，不给四个 0 冒充「没有能源」")
    void energyPoolAbsentWithoutSnapshot() {
        Map<String, Object> pool = poolService("{}").energyPool(null);

        assertThat(pool.get("available")).isEqualTo(false);
        assertThat(pool.get("reason")).isEqualTo("COST_RUN_WITHOUT_ENERGY_POOL");
        assertThat(pool.get("investedYuan")).isNull();
    }
}
