package cn.copper.phase2.energy;

import cn.copper.phase2.common.DataClock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 待补算判定的测试。
 *
 * <p>这些用例守的是一个判断：<b>该不该提示重算，看的是「已核算用的价」和「现在该用的价」
 * 是否一致，不是「有没有耗用」</b>。判错的两种代价——误报让人做无用功，漏报让人忘记更新。</p>
 */
class EnergyRecalcScanServiceTest {

    private static final LocalDate DAY = LocalDate.parse("2026-11-19");

    private static DataClock clock() {
        // 钉在今天，避免用例随真实日期漂移。
        return new DataClock("2026-12-08T23:59");
    }

    private static EnergyModels.PriceMatch match(String price) {
        return new EnergyModels.PriceMatch("19", EnergyModels.SCOPE_WORKSHOP, LocalDate.parse("2026-11-01"),
                "kWh", price, 0);
    }

    private static EnergyAllocationRepository.AllocatedDay day(BigDecimal daily, BigDecimal applied) {
        return new EnergyAllocationRepository.AllocatedDay(1L, DAY, daily, applied, "kWh");
    }

    @Test
    @DisplayName("已核算用的价与当日应适用价不同：算待补算，并给出差额")
    void stalePriceIsPending() {
        EnergyAllocationRepository allocations = mock(EnergyAllocationRepository.class);
        EnergyRepository prices = mock(EnergyRepository.class);
        when(allocations.latestPublishedRun()).thenReturn(Optional.of(5L));
        when(allocations.allocatedDays(eq(5L), eq("ELECTRICITY"), any(), any(), any()))
                .thenReturn(List.of(day(new BigDecimal("1000"), new BigDecimal("0.8500000000"))));
        when(prices.matchPrice(eq("ELECTRICITY"), eq(1L), eq(DAY)))
                .thenReturn(Optional.of(match("0.9000000000")));

        var service = new EnergyRecalcScanService(allocations, prices, clock());
        var pending = service.pendingOf("ELECTRICITY", null, LocalDate.parse("2026-11-01"), null);

        assertThat(pending).isPresent();
        assertThat(pending.get().staleDays()).isEqualTo(1);
        assertThat(pending.get().oldUnitPrice()).isEqualTo("0.85");
        assertThat(pending.get().newUnitPrice()).isEqualTo("0.9");
        // 1000 kWh × (0.90 − 0.85)
        assertThat(pending.get().estimatedDeltaYuan()).isEqualTo("50.00");
        assertThat(pending.get().workshopIds()).containsExactly("1");
    }

    @Test
    @DisplayName("价没变：不算待补算，重算一次结果也不会变")
    void samePriceIsNotPending() {
        EnergyAllocationRepository allocations = mock(EnergyAllocationRepository.class);
        EnergyRepository prices = mock(EnergyRepository.class);
        when(allocations.latestPublishedRun()).thenReturn(Optional.of(5L));
        when(allocations.allocatedDays(anyLong(), anyString(), any(), any(), any()))
                .thenReturn(List.of(day(new BigDecimal("1000"), new BigDecimal("0.9000000000"))));
        when(prices.matchPrice(anyString(), eq(1L), eq(DAY)))
                .thenReturn(Optional.of(match("0.9000000000")));

        var service = new EnergyRecalcScanService(allocations, prices, clock());

        assertThat(service.pendingOf("ELECTRICITY", null, LocalDate.parse("2026-11-01"), null))
                .isEmpty();
        assertThat(service.scan()).isEmpty();
    }

    @Test
    @DisplayName("生效日在未来：不影响任何已核算区间，不提示")
    void futurePriceIsNotPending() {
        EnergyAllocationRepository allocations = mock(EnergyAllocationRepository.class);
        EnergyRepository prices = mock(EnergyRepository.class);
        when(allocations.latestPublishedRun()).thenReturn(Optional.of(5L));

        var service = new EnergyRecalcScanService(allocations, prices, clock());

        assertThat(service.pendingOf("ELECTRICITY", null, LocalDate.parse("2027-01-01"), null))
                .isEmpty();
    }

    @Test
    @DisplayName("当时没有价、现在有价：算待补算，但不编差额")
    void missingAppliedPriceIsPendingWithoutDelta() {
        EnergyAllocationRepository allocations = mock(EnergyAllocationRepository.class);
        EnergyRepository prices = mock(EnergyRepository.class);
        when(allocations.latestPublishedRun()).thenReturn(Optional.of(5L));
        when(allocations.allocatedDays(anyLong(), anyString(), any(), any(), any()))
                .thenReturn(List.of(day(new BigDecimal("1000"), null)));
        when(prices.matchPrice(anyString(), eq(1L), eq(DAY)))
                .thenReturn(Optional.of(match("0.9000000000")));

        var service = new EnergyRecalcScanService(allocations, prices, clock());
        var pending = service.pendingOf("ELECTRICITY", null, LocalDate.parse("2026-11-01"), null);

        assertThat(pending).isPresent();
        assertThat(pending.get().oldUnitPrice()).isNull();
        // 旧价未知时不把差额当 0：那会让人以为补算只改了几分钱。
        assertThat(pending.get().estimatedDeltaYuan()).isNull();
    }

    @Test
    @DisplayName("还没核算过：谈不上重算，清单为空")
    void noRunMeansNoPending() {
        EnergyAllocationRepository allocations = mock(EnergyAllocationRepository.class);
        EnergyRepository prices = mock(EnergyRepository.class);
        when(allocations.latestPublishedRun()).thenReturn(Optional.empty());

        var service = new EnergyRecalcScanService(allocations, prices, clock());

        assertThat(service.scan()).isEmpty();
        assertThat(service.page().costRunId()).isNull();
    }

    @Test
    @DisplayName("现在查不到价：不是待重算，是没价可用，不进清单")
    void noApplicablePriceTodayIsNotPending() {
        EnergyAllocationRepository allocations = mock(EnergyAllocationRepository.class);
        EnergyRepository prices = mock(EnergyRepository.class);
        when(allocations.latestPublishedRun()).thenReturn(Optional.of(5L));
        when(allocations.allocatedDays(anyLong(), anyString(), any(), any(), any()))
                .thenReturn(List.of(day(new BigDecimal("1000"), new BigDecimal("0.8500000000"))));
        when(prices.matchPrice(anyString(), eq(1L), eq(DAY))).thenReturn(Optional.empty());

        var service = new EnergyRecalcScanService(allocations, prices, clock());

        assertThat(service.pendingOf("ELECTRICITY", null, LocalDate.parse("2026-11-01"), null))
                .isEmpty();
    }
}
