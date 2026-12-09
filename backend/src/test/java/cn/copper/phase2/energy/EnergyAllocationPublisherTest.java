package cn.copper.phase2.energy;

import cn.copper.phase2.energy.EnergyAllocationModels.AllocationShare;
import cn.copper.phase2.energy.EnergyAllocationModels.EnergyDaySource;
import cn.copper.phase2.energy.EnergyAllocationModels.ShareEnergy;
import cn.copper.phase2.energy.EnergyAllocationModels.WorkshopDayAllocation;
import cn.copper.phase2.energy.EnergyStatModels.MissingItem;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * S2-E03 落库端：分摊行里每一列都得是「算出来的那个数」。
 *
 * <p>{@code allocated_consumption}（分摊量）曾长期被写成 {@code null}：金额算得对、比例算得对，
 * 只有这一列空着。它不影响任何一个金额，所以接口、页面、成本汇总全都看不出来，
 * 但只要有人拿台账去核「这个订单分到多少度电」，就无据可查。这个测试守的是这类
 * <b>不改变金额、只丢依据</b>的漏写。</p>
 */
class EnergyAllocationPublisherTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 19);

    private final EnergyAllocationPublisher publisher = new EnergyAllocationPublisher(null, null, null);

    /** 车间二按订单分摊：电 1000 kWh × 0.8 元，订单 9302 占 30%。 */
    @Test
    void 订单份额同时写下分摊量与金额() {
        EnergyDaySource electricity = source("ELECTRICITY", "kWh", "1000.000000", "0.8000000000", "800.00");
        AllocationShare share = new AllocationShare("ORDER", "9302", "9302", "SO-DEMO-0002",
                "3.000", "0.3000000000000000",
                List.of(new ShareEnergy("ELECTRICITY", "kWh", "300.000000", "240.00")),
                "240.00", List.of());

        List<EnergyAllocationRepository.Draft> drafts = publisher.drafts(
                allocation("ALLOCATED", List.of(electricity), List.of(share), null));

        assertEquals(1, drafts.size());
        EnergyAllocationRepository.Draft row = drafts.get(0);
        assertEquals(0, new BigDecimal("300.000000").compareTo(row.allocatedConsumption()),
                "分摊量应等于当日用量 × 分摊比例");
        assertEquals(0, new BigDecimal("1000.000000").compareTo(row.dailyConsumption()));
        assertEquals(0, new BigDecimal("0.3000000000000000").compareTo(row.allocationRatio()));
        assertEquals(0, new BigDecimal("240.00").compareTo(row.amountYuan()));
    }

    /** 零产出日：能源是车间费用，不分给订单，分摊量记 0 而不是空着。 */
    @Test
    void 零产出日的分摊量记为零而不是空值() {
        EnergyDaySource gas = source("GAS", "Nm³", "50.000000", "3.2000000000", "160.00");

        List<EnergyAllocationRepository.Draft> drafts = publisher.drafts(
                allocation("NO_OUTPUT_CONFIRMED", List.of(gas), List.of(), null));

        assertEquals(1, drafts.size());
        EnergyAllocationRepository.Draft row = drafts.get(0);
        assertEquals("NO_OUTPUT", row.targetType());
        assertEquals(0, BigDecimal.ZERO.compareTo(row.allocatedConsumption()), "零产出的分摊量应为 0");
        assertEquals(0, new BigDecimal("160.00").compareTo(row.amountYuan()),
                "整日费用仍要记下来，它是车间成本");
    }

    /** 用量本身没测出来时，分摊量跟着留空——不能写 0 冒充「分到 0」。 */
    @Test
    void 用量未知时分摊量留空() {
        EnergyDaySource water = source("WATER", "m³", null, "2.0000000000", null);
        AllocationShare share = new AllocationShare("ORDER", "9302", "9302", "SO-DEMO-0002",
                "3.000", "0.3000000000000000",
                List.of(new ShareEnergy("WATER", "m³", null, null)),
                null, List.of());

        List<EnergyAllocationRepository.Draft> drafts = publisher.drafts(
                allocation("ALLOCATED", List.of(water), List.of(share), null));

        assertEquals(1, drafts.size());
        assertNull(drafts.get(0).allocatedConsumption(), "用量未知时分摊量应为空，不能是 0");
        assertNull(drafts.get(0).amountYuan());
    }

    private static EnergyDaySource source(String type, String unit, String consumption,
                                          String price, String amount) {
        return new EnergyDaySource(type, type, unit, null, consumption, consumption,
                "COMPLETE", "GOOD", "READING_DIFF", OffsetDateTime.now(),
                price == null ? null : new EnergyAllocationModels.PriceSnapshot(
                        "19", "车间二", DAY, unit, price, 0L),
                amount, null, List.of());
    }

    private static WorkshopDayAllocation allocation(String status, List<EnergyDaySource> sources,
                                                    List<AllocationShare> shares,
                                                    AllocationShare publicShare) {
        BigDecimal denominator = new BigDecimal("10.000");
        return new WorkshopDayAllocation(
                "2", "车间二", "WIRE", DAY, "QUALIFIED_OUTPUT", status, null, null,
                new EnergyAllocationModels.Denominator("10.000", true, null),
                sources, "800.00", shares, publicShare, List.of(), null, null,
                List.<MissingItem>of());
    }
}
