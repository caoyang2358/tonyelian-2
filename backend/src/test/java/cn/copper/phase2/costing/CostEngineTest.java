package cn.copper.phase2.costing;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 成本回放引擎的规则测试。
 *
 * <p>这里全部用构造事实，不连库：一次投料多次产出的分配、领用带出成本、订单计费项、
 * 以及「金额未知时不许编造」这些规则，必须在没有一整套库存的情况下也能验证。</p>
 */
class CostEngineTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 17);

    private static final CostEngine.Material PLATE =
            new CostEngine.Material(1, "COPPER-PLATE", "铜板", "COPPER_PLATE", "");
    private static final CostEngine.Material ROD =
            new CostEngine.Material(2, "COPPER-ROD-PHI8", "Φ8铜杆", "COPPER_ROD", "Φ8");
    private static final CostEngine.Material WIRE =
            new CostEngine.Material(3, "WIRE-3.0", "铜丝 3.0", "FINISHED_WIRE", "3.0");

    @Test
    @DisplayName("一次投料多次产出：材料金额按各次合格量分配，能源未归集时只入已知部分")
    void allocatesMaterialAmountByQualifiedQuantity() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(PLATE, ROD),
                List.of(
                        movement(10, 1, null, null, "PLATE_RECEIPT", "2026-11-17", "10.000"),
                        movement(11, 1, null, 1L, "PRODUCTION_ISSUE", "2026-11-17", "-10.000"),
                        movement(12, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-17", "4.000"),
                        movement(13, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-17", "6.000")),
                List.of(
                        output(101, 2, 1L, "T:1:2026-11-17", "4.000", 12),
                        output(102, 2, 1L, "T:1:2026-11-17", "6.000", 13)),
                List.of(new CostEngine.PlateInputFact(1L, "T:1:2026-11-17", DAY,
                        new BigDecimal("600000.00"))),
                List.of(),
                List.of());

        CostEngine.Outcome outcome = CostEngine.replay(inputs);

        CostEngine.MaterialResult rod = material(outcome, 2);
        assertThat(rod.ledger()).hasSize(2);
        // 4 吨分得 24 万、6 吨分得 36 万：不是把 60 万各记一遍，也不是按吨数平均以外的规则。
        assertThat(rod.ledger().get(0).costDeltaYuan()).isEqualByComparingTo("240000.00");
        assertThat(rod.ledger().get(1).costDeltaYuan()).isEqualByComparingTo("360000.00");
        // 车间一能源还没有归集依据，均价与完整金额一律留空。
        assertThat(rod.ledger().get(0).unitCostYuanPerTon()).isNull();
        assertThat(rod.ledger().get(0).missingItems())
                .containsExactly(CostModels.CODE_WORKSHOP1_ENERGY_MISSING);
        assertThat(outcome.complete()).isFalse();
    }

    @Test
    @DisplayName("铜杆领用按已知成本带出，并生成订单 ROD_ISSUE 计费项（正值）")
    void issuesRodCostToOrder() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(PLATE, ROD),
                List.of(
                        movement(20, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-17", "10.000"),
                        movement(21, 2, 7L, 1L, "PRODUCTION_ISSUE", "2026-11-17", "-4.000")),
                List.of(output(201, 2, 1L, "T:1:2026-11-17", "10.000", 20)),
                List.of(new CostEngine.PlateInputFact(1L, "T:1:2026-11-17", DAY,
                        new BigDecimal("600000.00"))),
                List.of(),
                List.of());

        CostEngine.Outcome outcome = CostEngine.replay(inputs);

        CostEngine.LedgerDraft issue = material(outcome, 2).ledger().get(1);
        assertThat(issue.entryType()).isEqualTo(CostModels.ENTRY_ISSUE);
        // 10 吨已知 60 万 → 每吨 6 万，4 吨带出 24 万（负数减少在库价值）。
        assertThat(issue.costDeltaYuan()).isEqualByComparingTo("-240000.00");
        assertThat(issue.orderId()).isEqualTo(7L);

        assertThat(outcome.orders()).hasSize(1);
        CostEngine.OrderDraft item = outcome.orders().get(0);
        assertThat(item.itemType()).isEqualTo(CostModels.ITEM_ROD_ISSUE);
        // 订单承担的是正的成本金额。
        assertThat(item.amountYuan()).isEqualByComparingTo("240000.00");
        assertThat(item.missingItems()).containsExactly(CostModels.CODE_WORKSHOP1_ENERGY_MISSING);
    }

    @Test
    @DisplayName("期初与到货只有数量：金额按 0 入已知部分并标缺项，不静默当成本为零")
    void openingAndReceiptWithoutAmountStayOpen() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(ROD),
                List.of(
                        movement(30, 2, null, null, "OPENING", "2026-11-01", "10.000"),
                        movement(31, 2, null, null, "PLATE_RECEIPT", "2026-11-02", "5.000")),
                List.of(), List.of(), List.of(), List.of());

        CostEngine.Outcome outcome = CostEngine.replay(inputs);

        CostEngine.MaterialResult rod = material(outcome, 2);
        assertThat(rod.ledger().get(0).entryType()).isEqualTo(CostModels.ENTRY_OPENING);
        assertThat(rod.ledger().get(0).costDeltaYuan()).isEqualByComparingTo("0.00");
        assertThat(rod.ledger().get(0).missingItems())
                .containsExactly(CostModels.CODE_OPENING_COST_MISSING);
        assertThat(rod.ledger().get(1).entryType()).isEqualTo(CostModels.ENTRY_RECEIPT);
        assertThat(rod.ledger().get(1).missingItems())
                .containsExactly(CostModels.CODE_RECEIPT_AMOUNT_MISSING);
        assertThat(rod.complete()).isFalse();
    }

    @Test
    @DisplayName("出库超过实物的物料整体标缺项，不抛异常也不影响其它物料")
    void inconsistentMaterialIsMarkedNotThrown() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(PLATE, ROD),
                List.of(
                        movement(40, 1, null, null, "OPENING", "2026-11-01", "5.000"),
                        movement(41, 1, null, null, "PRODUCTION_ISSUE", "2026-11-02", "-6.000"),
                        movement(42, 2, null, null, "OPENING", "2026-11-01", "3.000")),
                List.of(), List.of(), List.of(), List.of());

        CostEngine.Outcome outcome = CostEngine.replay(inputs);

        CostEngine.MaterialResult plate = material(outcome, 1);
        assertThat(plate.result()).isNull();
        assertThat(plate.ledger()).isEmpty();
        assertThat(plate.missingItems().get(0)).contains("超过事件前实物");

        CostEngine.MaterialResult rod = material(outcome, 2);
        assertThat(rod.ledger()).hasSize(1);
        assertThat(outcome.complete()).isFalse();
    }

    @Test
    @DisplayName("成本流水按实际日排序，补录的较早事实不会排到后面")
    void ledgerFollowsBusinessDate() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(ROD),
                List.of(
                        // 先录的是 11-18，后补的是 11-17：排序必须按业务日而不是录入顺序。
                        movement(52, 2, null, null, "OPENING", "2026-11-18", "2.000"),
                        movement(51, 2, null, null, "OPENING", "2026-11-17", "1.000")),
                List.of(), List.of(), List.of(), List.of());

        CostEngine.MaterialResult rod = material(CostEngine.replay(inputs), 2);
        assertThat(rod.ledger()).extracting(CostEngine.LedgerDraft::movementId)
                .containsExactly(51L, 52L);
    }

    @Test
    @DisplayName("铜丝入库引用交接但上游成本未知：标 ROD_COST_MISSING，不按 0 计")
    void wireReceiptWithoutRodCostStaysOpen() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(ROD, WIRE),
                List.of(
                        movement(60, 2, null, 1L, "PRODUCTION_ISSUE", "2026-11-17", "-5.000"),
                        movement(61, 3, null, 2L, "PRODUCTION_RECEIPT", "2026-11-17", "4.800")),
                List.of(new CostEngine.OutputFact(301, 3, 2L, "T:2:2026-11-17", DAY,
                        new BigDecimal("4.800"), "QUALIFIED_OUTPUT", 61,
                        List.of(new CostEngine.RodUseRef(900, new BigDecimal("5.000"))))),
                List.of(),
                List.of(new CostEngine.HandoverFact(900, 60, new BigDecimal("5.000"))),
                List.of());

        CostEngine.Outcome outcome = CostEngine.replay(inputs);

        CostEngine.MaterialResult wire = material(outcome, 3);
        assertThat(wire.ledger()).hasSize(1);
        assertThat(wire.ledger().get(0).costDeltaYuan()).isEqualByComparingTo("0.00");
        assertThat(wire.ledger().get(0).missingItems())
                .containsExactly(CostModels.CODE_ROD_COST_MISSING,
                        CostModels.CODE_WORKSHOP2_ENERGY_MISSING);
    }

    @Test
    @DisplayName("车间一能源已落库：铜杆入库成本＝材料金额＋能源，能源不再标缺项")
    void rodReceiptIncludesWorkshop1Energy() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(PLATE, ROD),
                List.of(
                        movement(10, 1, null, null, "PLATE_RECEIPT", "2026-11-17", "10.000"),
                        movement(11, 1, null, 1L, "PRODUCTION_ISSUE", "2026-11-17", "-10.000"),
                        movement(12, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-17", "6.000")),
                List.of(output(101, 2, 1L, "T:1:2026-11-17", "6.000", 12)),
                List.of(new CostEngine.PlateInputFact(1L, "T:1:2026-11-17", DAY,
                        new BigDecimal("600000.00"))),
                List.of(),
                List.of(new CostEngine.EnergyFact(501, 1, DAY, "ELECTRICITY", "ROD_STOCK",
                        null, 101L, new BigDecimal("6.000"), new BigDecimal("7260.00"))));

        CostEngine.Outcome outcome = CostEngine.replay(inputs);

        CostEngine.MaterialResult rod = material(outcome, 2);
        // 60 万材料 + 7260 元车间一能源，一次计入；不把能源另记一笔，也不按 0 计。
        assertThat(rod.ledger().get(0).costDeltaYuan()).isEqualByComparingTo("607260.00");
        assertThat(rod.ledger().get(0).unitCostYuanPerTon()).isEqualByComparingTo("101210.00");
        assertThat(rod.ledger().get(0).missingItems()).isEmpty();
        assertThat(rod.complete()).isTrue();
    }

    @Test
    @DisplayName("车间二能源按当日占比摊入铜丝入库，并生成带分摊行引用的订单能源项")
    void wireReceiptIncludesWorkshop2Energy() {
        CostEngine.OutputFact wireOutput = new CostEngine.OutputFact(202, 3, 2L, "T:2:2026-11-17", DAY,
                new BigDecimal("5.900"), "QUALIFIED_OUTPUT", 22,
                List.of(new CostEngine.RodUseRef(900, new BigDecimal("6.000"))));
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(PLATE, ROD, WIRE),
                List.of(
                        movement(10, 1, null, null, "PLATE_RECEIPT", "2026-11-17", "10.000"),
                        movement(11, 1, null, 1L, "PRODUCTION_ISSUE", "2026-11-17", "-10.000"),
                        movement(12, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-17", "6.000"),
                        movement(21, 2, 7L, 1L, "PRODUCTION_ISSUE", "2026-11-17", "-6.000"),
                        movement(22, 3, null, 2L, "PRODUCTION_RECEIPT", "2026-11-17", "5.900")),
                List.of(output(201, 2, 1L, "T:1:2026-11-17", "6.000", 12), wireOutput),
                List.of(new CostEngine.PlateInputFact(1L, "T:1:2026-11-17", DAY,
                        new BigDecimal("600000.00"))),
                List.of(new CostEngine.HandoverFact(900, 21, new BigDecimal("6.000"))),
                List.of(
                        new CostEngine.EnergyFact(601, 2, DAY, "ELECTRICITY", "ORDER", 7L, null,
                                new BigDecimal("5.000"), new BigDecimal("3313.55")),
                        new CostEngine.EnergyFact(602, 2, DAY, "ELECTRICITY", "PUBLIC_FINISHED", null, null,
                                new BigDecimal("0.900"), new BigDecimal("596.45"))));

        CostEngine.Outcome outcome = CostEngine.replay(inputs);

        CostEngine.MaterialResult wire = material(outcome, 3);
        // 领杆 60 万 + 当日车间二能源 3910（订单 3313.55 + 公共 596.45），当天只有这一次称重，全部摊给它。
        assertThat(wire.ledger().get(0).costDeltaYuan()).isEqualByComparingTo("603910.00");
        assertThat(wire.ledger().get(0).missingItems()).isEmpty();

        // 订单侧只认自己那份能源，并且必须回指分摊行——表上的 CHECK 不允许它没有引用。
        assertThat(outcome.orders()).anySatisfy(item -> {
            assertThat(item.itemType()).isEqualTo(CostModels.ITEM_WORKSHOP_ENERGY);
            assertThat(item.amountYuan()).isEqualByComparingTo("3313.55");
            assertThat(item.energyAllocationId()).isEqualTo(601L);
        });
        // 公共份额不进订单，但已经通过入库成本进了库存价值，不重复计。
        assertThat(outcome.orders()).noneSatisfy(item ->
                assertThat(item.amountYuan()).isEqualByComparingTo("596.45"));
    }

    @Test
    @DisplayName("成品直接归属：按归属重量占该次合格量的比例，把产出入库成本写成 PUBLIC_FINISHED 计费项")
    void allocatesWireReceiptCostToDirectOutputOrders() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(PLATE, ROD, WIRE),
                List.of(
                        movement(70, 1, null, 1L, "PLATE_RECEIPT", "2026-11-17", "10.000"),
                        movement(71, 1, null, 1L, "PRODUCTION_ISSUE", "2026-11-17", "-10.000"),
                        movement(72, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-17", "10.000"),
                        movement(73, 2, null, 2L, "PRODUCTION_ISSUE", "2026-11-17", "-10.000"),
                        movement(74, 3, null, 2L, "PRODUCTION_RECEIPT", "2026-11-17", "10.000")),
                List.of(
                        output(801, 2, 1L, "T:1:2026-11-17", "10.000", 72),
                        new CostEngine.OutputFact(802, 3, 2L, "T:2:2026-11-17", DAY,
                                new BigDecimal("10.000"), "QUALIFIED_OUTPUT", 74,
                                List.of(new CostEngine.RodUseRef(910, new BigDecimal("10.000"))))),
                List.of(new CostEngine.PlateInputFact(1L, "T:1:2026-11-17", DAY,
                        new BigDecimal("600000.00"))),
                List.of(new CostEngine.HandoverFact(910, 73, new BigDecimal("10.000"))),
                List.of(
                        // 车间一能源明确为零，铜杆入库成本才能完整，交接才带得出单价。
                        new CostEngine.EnergyFact(701, 1, DAY, "ELECTRICITY", "ROD_STOCK",
                                null, 801L, null, BigDecimal.ZERO),
                        new CostEngine.EnergyFact(702, 2, DAY, "ELECTRICITY", "ORDER",
                                null, null, null, new BigDecimal("1000.00"))));

        CostEngine.Outcome outcome = CostEngine.replay(inputs, List.of(
                new CostEngine.FinishedAllocationFact(1, 9302, 3, 802, new BigDecimal("3.000")),
                new CostEngine.FinishedAllocationFact(2, 9303, 3, 802, new BigDecimal("4.000"))));

        CostEngine.MaterialResult wire = material(outcome, 3);
        assertThat(wire.ledger()).hasSize(1);
        // 领杆 10 吨 × 6 万 = 60 万，加当日车间二能源 1000，铜丝入库成本 601000。
        assertThat(wire.ledger().get(0).costDeltaYuan()).isEqualByComparingTo("601000.00");

        assertThat(outcome.orders())
                .filteredOn(item -> item.itemType().equals(CostModels.ITEM_PUBLIC_FINISHED))
                .hasSize(2)
                .anySatisfy(item -> {
                    assertThat(item.orderId()).isEqualTo(9302L);
                    // 601000 × 3/10
                    assertThat(item.amountYuan()).isEqualByComparingTo("180300.00");
                    // 必须回指产出入库流水：写入端据此回填 stock_cost_ledger_id，表上 CHECK 要求非空。
                    assertThat(item.movementId()).isEqualTo(74L);
                    assertThat(item.missingItems()).isEmpty();
                })
                .anySatisfy(item -> {
                    assertThat(item.orderId()).isEqualTo(9303L);
                    assertThat(item.amountYuan()).isEqualByComparingTo("240400.00");
                });
    }

    @Test
    @DisplayName("期初登记了成本：按登记金额入账，均价可用、不再报期初缺项")
    void openingWithRegisteredCostIsUsable() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(PLATE),
                List.of(movementWithCost(50, 1, null, null, "OPENING", "2026-11-01", "20.000", "1200000.00")),
                List.of(), List.of(), List.of(), List.of());

        CostEngine.Outcome outcome = CostEngine.replay(inputs);

        CostEngine.MaterialResult plate = material(outcome, 1);
        assertThat(plate.ledger().get(0).costDeltaYuan()).isEqualByComparingTo("1200000.00");
        assertThat(plate.ledger().get(0).unitCostYuanPerTon()).isEqualByComparingTo("60000");
        assertThat(plate.ledger().get(0).missingItems()).isEmpty();
        assertThat(plate.complete()).isTrue();
    }

    @Test
    @DisplayName("铜杆领用：能还原出这一笔里含多少车间一能源，期初那部分没有依据只算已知部分")
    void rodIssueRestoresWorkshop1EnergyAsKnownPart() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(ROD),
                List.of(
                        movementWithCost(9313, 2, null, null, "OPENING", "2026-11-19", "4.000", "252506.67"),
                        movement(9315, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-19", "2.400"),
                        movement(9316, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-19", "3.600"),
                        movement(9317, 2, 7L, 1L, "PRODUCTION_ISSUE", "2026-11-19", "-10.000")),
                List.of(output(9213, 2, 1L, "T:1:2026-11-19", "2.400", 9315),
                        output(9214, 2, 1L, "T:1:2026-11-19", "3.600", 9316)),
                List.of(new CostEngine.PlateInputFact(1L, "T:1:2026-11-19", DAY,
                        new BigDecimal("378000.00"))),
                List.of(),
                List.of(new CostEngine.EnergyFact(152, 1, DAY, "ELECTRICITY", "ROD_STOCK",
                                null, 9213L, new BigDecimal("2.400"), new BigDecimal("304.00")),
                        new CostEngine.EnergyFact(153, 1, DAY, "ELECTRICITY", "ROD_STOCK",
                                null, 9214L, new BigDecimal("3.600"), new BigDecimal("456.00"))));

        CostEngine.Outcome outcome = CostEngine.replay(inputs);

        CostEngine.OrderDraft issue = outcome.orders().stream()
                .filter(item -> item.itemType().equals(CostModels.ITEM_ROD_ISSUE))
                .findFirst().orElseThrow();
        // 池子＝期初 4 吨 25.25 万 + 当天 6 吨（材料 37.8 万＋能源 760），10 吨全部领走。
        // 成本仍然完整：不能因为「拆不出期初那部分能源」就把材料成本一起标成缺项。
        assertThat(issue.amountYuan()).isEqualByComparingTo("631266.67");
        assertThat(issue.missingItems()).isEmpty();

        CostEngine.RestoredCost restored = issue.restored();
        assertThat(restored).isNotNull();
        assertThat(restored.code()).isEqualTo(CostModels.RESTORED_WORKSHOP1_ENERGY);
        // 期初 4 吨没有能源依据，已知的 760 元全部来自当天两次称重。
        assertThat(restored.amountYuan()).isEqualByComparingTo("760.00");
        assertThat(restored.complete()).isFalse();
        assertThat(restored.missingItems()).containsExactly(CostModels.CODE_ROD_ENERGY_BASIS_MISSING);
        // 还原额是「其中」，绝不加进成本项：加进去就等于算了两遍。
        assertThat(restored.amountYuan()).isLessThan(issue.amountYuan());
    }

    @Test
    @DisplayName("成品归属订单：车间一能源随铜杆、铜丝一路带到订单，按归属重量占比拆")
    void finishedAllocationCarriesWorkshop1EnergyToOrders() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(ROD, WIRE),
                List.of(
                        movement(72, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-17", "10.000"),
                        movement(73, 2, null, 2L, "PRODUCTION_ISSUE", "2026-11-17", "-10.000"),
                        movement(74, 3, null, 2L, "PRODUCTION_RECEIPT", "2026-11-17", "10.000")),
                List.of(
                        output(801, 2, 1L, "T:1:2026-11-17", "10.000", 72),
                        new CostEngine.OutputFact(802, 3, 2L, "T:2:2026-11-17", DAY,
                                new BigDecimal("10.000"), "QUALIFIED_OUTPUT", 74,
                                List.of(new CostEngine.RodUseRef(910, new BigDecimal("10.000"))))),
                List.of(new CostEngine.PlateInputFact(1L, "T:1:2026-11-17", DAY,
                        new BigDecimal("600000.00"))),
                List.of(new CostEngine.HandoverFact(910, 73, new BigDecimal("10.000"))),
                List.of(
                        new CostEngine.EnergyFact(701, 1, DAY, "ELECTRICITY", "ROD_STOCK",
                                null, 801L, new BigDecimal("10.000"), new BigDecimal("2000.00")),
                        new CostEngine.EnergyFact(702, 2, DAY, "ELECTRICITY", "ORDER",
                                null, null, null, new BigDecimal("1000.00"))));

        CostEngine.Outcome outcome = CostEngine.replay(inputs, List.of(
                new CostEngine.FinishedAllocationFact(1, 9302, 3, 802, new BigDecimal("3.000")),
                new CostEngine.FinishedAllocationFact(2, 9303, 3, 802, new BigDecimal("4.000"))));

        // 铜丝入库 60 万 + 车间一能源 2000 + 车间二能源 1000
        assertThat(material(outcome, 3).ledger().get(0).costDeltaYuan())
                .isEqualByComparingTo("603000.00");

        assertThat(outcome.orders())
                .filteredOn(item -> item.itemType().equals(CostModels.ITEM_PUBLIC_FINISHED))
                .hasSize(2)
                .anySatisfy(item -> {
                    assertThat(item.orderId()).isEqualTo(9302L);
                    // 2000 × 3/10：车间二能源不算在「其中：车间一能源」里，它本来就是独立成本项。
                    assertThat(item.restored().amountYuan()).isEqualByComparingTo("600.00");
                    assertThat(item.restored().complete()).isTrue();
                })
                .anySatisfy(item -> {
                    assertThat(item.orderId()).isEqualTo(9303L);
                    assertThat(item.restored().amountYuan()).isEqualByComparingTo("800.00");
                });
    }

    @Test
    @DisplayName("能源分摊还没落库：还原额整块不给，不写 ¥0.00 冒充「这项成本里没有能源」")
    void restoredEnergyIsOmittedWhenNothingKnown() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(ROD),
                List.of(
                        movement(82, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-17", "10.000"),
                        movement(83, 2, 7L, 1L, "PRODUCTION_ISSUE", "2026-11-17", "-10.000")),
                List.of(output(803, 2, 1L, "T:1:2026-11-17", "10.000", 82)),
                List.of(new CostEngine.PlateInputFact(1L, "T:1:2026-11-17", DAY,
                        new BigDecimal("600000.00"))),
                List.of(),
                List.of());

        CostEngine.Outcome outcome = CostEngine.replay(inputs);

        CostEngine.OrderDraft issue = outcome.orders().get(0);
        assertThat(issue.itemType()).isEqualTo(CostModels.ITEM_ROD_ISSUE);
        assertThat(issue.restored()).isNull();
    }

    // ---------------------------------------------------------------- 能源池去向

    @Test
    @DisplayName("能源池去向：投入 2000 分成进订单 1400 与铜丝在库 600，四去向相加等于投入")
    void energyPoolSplitsInvestmentIntoDestinations() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(ROD, WIRE),
                List.of(
                        movement(72, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-17", "10.000"),
                        movement(73, 2, null, 2L, "PRODUCTION_ISSUE", "2026-11-17", "-10.000"),
                        movement(74, 3, null, 2L, "PRODUCTION_RECEIPT", "2026-11-17", "10.000")),
                List.of(
                        output(801, 2, 1L, "T:1:2026-11-17", "10.000", 72),
                        new CostEngine.OutputFact(802, 3, 2L, "T:2:2026-11-17", DAY,
                                new BigDecimal("10.000"), "QUALIFIED_OUTPUT", 74,
                                List.of(new CostEngine.RodUseRef(910, new BigDecimal("10.000"))))),
                List.of(new CostEngine.PlateInputFact(1L, "T:1:2026-11-17", DAY,
                        new BigDecimal("600000.00"))),
                List.of(new CostEngine.HandoverFact(910, 73, new BigDecimal("10.000"))),
                List.of(new CostEngine.EnergyFact(701, 1, DAY, "ELECTRICITY", "ROD_STOCK",
                        null, 801L, new BigDecimal("10.000"), new BigDecimal("2000.00"))));

        CostEngine.Outcome outcome = CostEngine.replay(inputs, List.of(
                new CostEngine.FinishedAllocationFact(1, 9302, 3, 802, new BigDecimal("3.000")),
                new CostEngine.FinishedAllocationFact(2, 9303, 3, 802, new BigDecimal("4.000"))));

        CostEngine.EnergyPool pool = outcome.energyPool();
        assertThat(pool).isNotNull();
        assertThat(pool.investedYuan()).isEqualByComparingTo("2000.00");
        assertThat(pool.toOrdersYuan()).isEqualByComparingTo("1400.00");
        assertThat(pool.inRodStockYuan()).isEqualByComparingTo("0.00");
        // 10 吨铜丝里只归属掉 7 吨，剩下 3 吨的能源还留在铜丝库存里。
        assertThat(pool.inWireStockYuan()).isEqualByComparingTo("600.00");
        assertThat(pool.inProgressYuan()).isEqualByComparingTo("0.00");
        assertThat(pool.differenceYuan()).isEqualByComparingTo("0.00");
        // 四个去向的金额都对，但这一组数据没有铜杆期初成本，影子流水的第一笔取不到值，
        // 所以整池判为不完整（main 起 complete 要求「进出都取得到值」）。
        // 这里断言的是「拆分正确 + 不自称完整」，后者正是防止把残缺数据当全账用的那道闸。
        assertThat(pool.complete()).isFalse();
    }

    @Test
    @DisplayName("能源池去向：铜杆已领出但铜丝还没入库，这部分算在制而不是算给订单")
    void energyPoolCountsIssuedEnergyAsInProgress() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(ROD),
                List.of(
                        movement(72, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-17", "10.000"),
                        movement(73, 2, null, 2L, "PRODUCTION_ISSUE", "2026-11-17", "-10.000")),
                List.of(output(801, 2, 1L, "T:1:2026-11-17", "10.000", 72)),
                List.of(new CostEngine.PlateInputFact(1L, "T:1:2026-11-17", DAY,
                        new BigDecimal("600000.00"))),
                List.of(),
                List.of(new CostEngine.EnergyFact(701, 1, DAY, "ELECTRICITY", "ROD_STOCK",
                        null, 801L, new BigDecimal("10.000"), new BigDecimal("2000.00"))));

        CostEngine.Outcome outcome = CostEngine.replay(inputs);

        CostEngine.EnergyPool pool = outcome.energyPool();
        assertThat(pool.investedYuan()).isEqualByComparingTo("2000.00");
        assertThat(pool.toOrdersYuan()).isEqualByComparingTo("0.00");
        assertThat(pool.inWireStockYuan()).isEqualByComparingTo("0.00");
        assertThat(pool.inProgressYuan()).isEqualByComparingTo("2000.00");
        assertThat(pool.differenceYuan()).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("整批没有车间一能源时不编一个池子出来：返回空，不返回四个 0")
    void energyPoolIsAbsentWithoutEnergy() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(PLATE),
                List.of(movementWithCost(50, 1, null, null, "OPENING", "2026-11-01", "20.000", "1200000.00")),
                List.of(), List.of(), List.of(), List.of());

        assertThat(CostEngine.replay(inputs).energyPool()).isNull();
    }

    // ---------------------------------------------------------------- 成本来源

    @Test
    @DisplayName("外购成品直接交付：订单只承担采购价，不摊生产能耗")
    void purchasedFinishedCarriesNoProductionEnergy() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(WIRE),
                List.of(
                        movementWithCost(100, 3, null, null, "PURCHASE_RECEIPT", "2026-11-17",
                                "10.000", "800000.00"),
                        movement(101, 3, 9302L, null, "DELIVERY", "2026-11-17", "-5.000")),
                List.of(), List.of(), List.of(), List.of());

        CostEngine.Outcome outcome = CostEngine.replay(inputs, List.of(
                new CostEngine.FinishedAllocationFact(1, 9302, 3, 0,
                        new BigDecimal("5.000"), 101L)));

        CostEngine.OrderDraft finished = outcome.orders().stream()
                .filter(item -> item.itemType().equals(CostModels.ITEM_PUBLIC_FINISHED))
                .findFirst().orElseThrow();
        // 10 吨 80 万 → 5 吨 40 万；这批没有生产过，就不该出现任何能源。
        assertThat(finished.amountYuan()).isEqualByComparingTo("400000.00");
        assertThat(outcome.orders())
                .noneMatch(item -> item.itemType().equals(CostModels.ITEM_WORKSHOP_ENERGY));

        CostEngine.CostOrigin origin = finished.origin();
        assertThat(origin).isNotNull();
        assertThat(origin.purchasedYuan()).isEqualByComparingTo("400000.00");
        assertThat(origin.selfMaterialYuan()).isEqualByComparingTo("0.00");
        assertThat(origin.selfEnergyYuan()).isEqualByComparingTo("0.00");
        assertThat(origin.total()).isEqualByComparingTo("400000.00");
    }

    @Test
    @DisplayName("自产与外购混合：按各池数量比例分别计价，外购份额不被自产能源抬高")
    void mixedOriginSplitsByPoolAtIssue() {
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(PLATE, ROD, WIRE),
                List.of(
                        movement(10, 1, null, 1L, "PLATE_RECEIPT", "2026-11-17", "10.000"),
                        movement(11, 1, null, 1L, "PRODUCTION_ISSUE", "2026-11-17", "-10.000"),
                        movement(12, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-17", "10.000"),
                        movement(13, 2, null, 2L, "PRODUCTION_ISSUE", "2026-11-17", "-10.000"),
                        movement(14, 3, null, 2L, "PRODUCTION_RECEIPT", "2026-11-17", "10.000"),
                        movementWithCost(15, 3, null, null, "PURCHASE_RECEIPT", "2026-11-17",
                                "10.000", "800000.00"),
                        movement(16, 3, 9302L, null, "DELIVERY", "2026-11-17", "-10.000")),
                List.of(
                        output(901, 2, 1L, "T:1:2026-11-17", "10.000", 12),
                        new CostEngine.OutputFact(902, 3, 2L, "T:2:2026-11-17", DAY,
                                new BigDecimal("10.000"), "QUALIFIED_OUTPUT", 14,
                                List.of(new CostEngine.RodUseRef(950, new BigDecimal("10.000"))))),
                List.of(new CostEngine.PlateInputFact(1L, "T:1:2026-11-17", DAY,
                        new BigDecimal("600000.00"))),
                List.of(new CostEngine.HandoverFact(950, 13, new BigDecimal("10.000"))),
                List.of(
                        new CostEngine.EnergyFact(701, 1, DAY, "ELECTRICITY", "ROD_STOCK",
                                null, 901L, new BigDecimal("10.000"), new BigDecimal("1000.00")),
                        new CostEngine.EnergyFact(702, 2, DAY, "ELECTRICITY", "ORDER",
                                9302L, null, new BigDecimal("10.000"), new BigDecimal("1000.00"))));

        CostEngine.Outcome outcome = CostEngine.replay(inputs, List.of(
                new CostEngine.FinishedAllocationFact(1, 9302, 3, 0,
                        new BigDecimal("10.000"), 16L)));

        // 自产 10 吨：材料 60 万 + 车间一能源 1000 + 车间二能源 1000 = 602000；
        // 外购 10 吨：采购 80 万。两池共 20 吨、1402000。
        CostEngine.OrderDraft finished = outcome.orders().stream()
                .filter(item -> item.itemType().equals(CostModels.ITEM_PUBLIC_FINISHED))
                .findFirst().orElseThrow();
        assertThat(finished.amountYuan()).isEqualByComparingTo("701000.00");

        CostEngine.CostOrigin origin = finished.origin();
        assertThat(origin).isNotNull();
        // 交付 10 吨，两池各出一半：自产 301000（材料 300500 + 车间一能源 500），外购 400000。
        assertThat(origin.selfMaterialYuan()).isEqualByComparingTo("300500.00");
        assertThat(origin.selfEnergyYuan()).isEqualByComparingTo("500.00");
        assertThat(origin.purchasedYuan()).isEqualByComparingTo("400000.00");
        assertThat(origin.otherYuan()).isEqualByComparingTo("0.00");
        // 构成之和必须回到成本项本身，否则页面会出现「分项加起来对不上合计」。
        assertThat(origin.total()).isEqualByComparingTo("701000.00");
    }

    @Test
    @DisplayName("归属比例除不尽：分位尾差补进占比最大的项，不凭空长出「其他来源」")
    void roundingGapFallsOnLargestShareNotOtherOrigin() {
        // 自产 10 吨 602000（材料 600000 + 车间一/二能源 2000），外购 2 吨 120000，共 12 吨。
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(WIRE),
                List.of(
                        movement(20, 3, null, null, "PRODUCTION_RECEIPT", "2026-11-17", "10.000"),
                        movementWithCost(21, 3, null, null, "PURCHASE_RECEIPT", "2026-11-17",
                                "2.000", "120000.00"),
                        movement(22, 3, 9302L, null, "DELIVERY", "2026-11-17", "-4.000")),
                List.of(new CostEngine.OutputFact(903, 3, 1L, "T:3:2026-11-17", DAY,
                        new BigDecimal("10.000"), "QUALIFIED_OUTPUT", 20,
                        List.of())),
                List.of(),
                List.of(),
                List.of(new CostEngine.EnergyFact(703, 3, DAY, "ELECTRICITY", "WIRE_STOCK",
                        null, 903L, new BigDecimal("10.000"), new BigDecimal("2000.00"))));

        CostEngine.Outcome outcome = CostEngine.replay(inputs, List.of(
                new CostEngine.FinishedAllocationFact(1, 9302, 3, 0,
                        new BigDecimal("4.000"), 22L)));

        CostEngine.OrderDraft finished = outcome.orders().stream()
                .filter(item -> item.itemType().equals(CostModels.ITEM_PUBLIC_FINISHED))
                .findFirst().orElseThrow();
        CostEngine.CostOrigin origin = finished.origin();
        assertThat(origin).isNotNull();

        // 4/12 除不尽：三项各自舍入后必然差几分钱，这几分钱属于主项，不属于「其他」。
        assertThat(origin.otherYuan()).isEqualByComparingTo("0.00");
        assertThat(origin.purchasedYuan()).isEqualByComparingTo("40000.00");
        assertThat(origin.total()).isEqualByComparingTo(finished.amountYuan());
    }

    @Test
    @DisplayName("铜杆走公共池交付：自产铜杆同样拆得出材料与车间一能源，不因为是铜杆就空着")
    void rodPublicDeliveryCarriesComposition() {
        // 订单与计划侧按铜杆下单、从公共库存交付的单（演示里的 SO-DEMO-0003 就是这种）：
        // 金额来自铜杆公共池。原先只有铜丝分池，这类订单的成本构成永远是空的。
        CostEngine.Inputs inputs = new CostEngine.Inputs(
                List.of(PLATE, ROD),
                List.of(
                        movement(10, 1, null, null, "PLATE_RECEIPT", "2026-11-17", "10.000"),
                        movement(11, 1, null, 1L, "PRODUCTION_ISSUE", "2026-11-17", "-10.000"),
                        movement(12, 2, null, 1L, "PRODUCTION_RECEIPT", "2026-11-17", "10.000"),
                        movement(13, 2, 9304L, null, "DELIVERY", "2026-11-17", "-3.000")),
                List.of(output(301, 2, 1L, "T:1:2026-11-17", "10.000", 12)),
                List.of(new CostEngine.PlateInputFact(1L, "T:1:2026-11-17", DAY,
                        new BigDecimal("600000.00"))),
                List.of(),
                List.of(new CostEngine.EnergyFact(701, 1, DAY, "ELECTRICITY", "ROD_STOCK", null, 301L,
                        new BigDecimal("10.000"), new BigDecimal("3000.00"))));

        CostEngine.Outcome outcome = CostEngine.replay(inputs, List.of(
                new CostEngine.FinishedAllocationFact(1, 9304, 2, 0,
                        new BigDecimal("3.000"), 13L)));

        CostEngine.OrderDraft delivery = outcome.orders().stream()
                .filter(item -> item.itemType().equals(CostModels.ITEM_PUBLIC_FINISHED))
                .findFirst().orElseThrow();
        // 10 吨铜杆入库＝材料 60 万＋车间一能源 3000＝603000，每吨 60300；交付 3 吨带出 180900。
        assertThat(delivery.amountYuan()).isEqualByComparingTo("180900.00");

        CostEngine.CostOrigin origin = delivery.origin();
        assertThat(origin).isNotNull();
        // 拆的比例跟着成本走：60 万材料占 603000 的绝大部分，3000 能源按同一比值带出 900。
        assertThat(origin.selfMaterialYuan()).isEqualByComparingTo("180000.00");
        assertThat(origin.selfEnergyYuan()).isEqualByComparingTo("900.00");
        assertThat(origin.purchasedYuan()).isEqualByComparingTo("0.00");
        assertThat(origin.total()).isEqualByComparingTo("180900.00");
    }

    // ---------------------------------------------------------------- 构造器

    private static CostEngine.Movement movement(long movementId, long materialId, Long orderId, Long taskId,
                                                String type, String date, String delta) {
        return new CostEngine.Movement(movementId, materialId, orderId, taskId, type,
                "TEST", String.valueOf(movementId), LocalDate.parse(date), new BigDecimal(delta), null, null);
    }

    /** 期初/到货带登记的金额；其余字段与 {@link #movement} 一致。 */
    private static CostEngine.Movement movementWithCost(long movementId, long materialId, Long orderId, Long taskId,
                                                        String type, String date, String delta, String cost) {
        return new CostEngine.Movement(movementId, materialId, orderId, taskId, type,
                "TEST", String.valueOf(movementId), LocalDate.parse(date), new BigDecimal(delta), null,
                new BigDecimal(cost));
    }

    private static CostEngine.OutputFact output(long outputId, long materialId, Long taskId, String groupKey,
                                                String qualified, long movementId) {
        return new CostEngine.OutputFact(outputId, materialId, taskId, groupKey, DAY,
                new BigDecimal(qualified), "QUALIFIED_OUTPUT", movementId, List.of());
    }

    private static CostEngine.MaterialResult material(CostEngine.Outcome outcome, long materialId) {
        return outcome.materials().stream()
                .filter(item -> item.materialId() == materialId)
                .findFirst()
                .orElseThrow();
    }
}
