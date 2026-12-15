package cn.copper.phase2.costing;

import cn.copper.phase2.common.DataClock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 账龄判定测试（S2-K09）。
 *
 * <p>这一组锁的是「什么算账过期」这条线，因为判错的两个方向都要命：
 * 漏判会让人对着旧账验收；误判（材料价也算过期）则重算完提示仍在，用户会以为重算没生效。
 * 后者不是假设——材料价不进成本流水，本来就不该让账变旧。</p>
 */
class CostStalenessTest {

    private static final long RUN_ID = 8L;
    private static final OffsetDateTime DONE = OffsetDateTime.parse("2026-12-08T16:47:41.256+08:00");

    private static CostRepository repository(List<CostRepository.StalenessRow> rows) {
        CostRepository repo = mock(CostRepository.class);
        CostRepository.RunRow run = new CostRepository.RunRow(RUN_ID, 7L, "COMPLETED",
                "MANUAL_RECALCULATION", CostModels.RULE_VERSION, "{}", "{}", "[]",
                "演示数据核算", "验收", DONE, DONE, DONE, 2L);
        when(repo.latestPublishedRun()).thenReturn(Optional.of(run));
        when(repo.staleness(any())).thenReturn(rows);
        return repo;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> stalenessOf(CostRepository repo) {
        DataClock clock = mock(DataClock.class);
        when(clock.today()).thenReturn(LocalDate.of(2026, 12, 8));
        return new CostQueryService(repo, mock(MaterialPriceService.class), clock).staleness();
    }

    @Test
    @DisplayName("核算之后又录了流水：账过期，且只列真正进核算的那类")
    void stockMovementAfterRunMakesItStale() {
        Map<String, Object> data = stalenessOf(repository(List.of(
                new CostRepository.StalenessRow("STOCK_MOVEMENT", 3, DONE.plusMinutes(30)),
                new CostRepository.StalenessRow("METER_READING", 0, null),
                new CostRepository.StalenessRow("ENERGY_PRICE", 0, null),
                new CostRepository.StalenessRow("MATERIAL_PRICE", 0, null))));

        assertThat(data.get("stale")).isEqualTo(true);
        assertThat(data.get("costRunId")).isEqualTo(RUN_ID);

        List<Map<String, Object>> changes = (List<Map<String, Object>>) data.get("changes");
        assertThat(changes).hasSize(1);
        assertThat(changes.get(0)).containsEntry("kind", "STOCK_MOVEMENT")
                .containsEntry("label", "库存流水")
                .containsEntry("count", 3L);
    }

    @Test
    @DisplayName("只改了材料价：账不过期，但要正面说明为什么不用重算")
    void materialPriceAloneIsNotStale() {
        Map<String, Object> data = stalenessOf(repository(List.of(
                new CostRepository.StalenessRow("STOCK_MOVEMENT", 0, null),
                new CostRepository.StalenessRow("METER_READING", 0, null),
                new CostRepository.StalenessRow("ENERGY_PRICE", 0, null),
                new CostRepository.StalenessRow("MATERIAL_PRICE", 2, DONE.plusHours(1)))));

        // 这是本次最关键的一条：材料价不进成本流水，改了它账一分不动。
        assertThat(data.get("stale")).isEqualTo(false);
        assertThat((List<?>) data.get("changes")).isEmpty();

        List<Map<String, Object>> ignored = (List<Map<String, Object>>) data.get("ignored");
        assertThat(ignored).hasSize(1);
        assertThat(ignored.get(0)).containsEntry("kind", "MATERIAL_PRICE")
                .containsEntry("count", 2L);
        assertThat(ignored.get(0).get("reason")).asString().isNotBlank();
    }

    @Test
    @DisplayName("一条流水都没有：账是新的，提示条不出现")
    void nothingAfterRunIsNotStale() {
        Map<String, Object> data = stalenessOf(repository(List.of(
                new CostRepository.StalenessRow("STOCK_MOVEMENT", 0, null),
                new CostRepository.StalenessRow("METER_READING", 0, null),
                new CostRepository.StalenessRow("ENERGY_PRICE", 0, null),
                new CostRepository.StalenessRow("MATERIAL_PRICE", 0, null))));

        assertThat(data.get("stale")).isEqualTo(false);
        assertThat((List<?>) data.get("changes")).isEmpty();
        assertThat((List<?>) data.get("ignored")).isEmpty();
    }

    @Test
    @DisplayName("从没核算过：按过期处理，不能让人以为账是对的")
    void noRunAtAllCountsAsStale() {
        CostRepository repo = mock(CostRepository.class);
        when(repo.latestPublishedRun()).thenReturn(Optional.empty());

        Map<String, Object> data = stalenessOf(repo);

        assertThat(data.get("stale")).isEqualTo(true);
        assertThat(data.get("costRunId")).isNull();
    }
}
