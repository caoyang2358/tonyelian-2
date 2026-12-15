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
 * <p>这一组锁的是「什么算账过期」以及「过期原因怎么讲清楚」两条线：
 * 漏判会让人对着旧账验收；误判（材料价也算过期）则重算完提示仍在，用户会以为重算没生效；
 * 原因只写表名（库存流水、能源价格）用户看不出哪件事触发的，所以也要锁住业务说法。</p>
 */
class CostStalenessTest {

    private static final long RUN_ID = 8L;
    private static final OffsetDateTime DONE = OffsetDateTime.parse("2026-12-08T16:47:41.256+08:00");

    private static CostRepository.StalenessRow row(String kind, String detail, long count, OffsetDateTime latest) {
        return new CostRepository.StalenessRow(kind, detail, count, latest);
    }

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
    @DisplayName("核算之后又录了生产记录：账过期，按「生产记录变动」说清原因")
    void productionRecordAfterRunMakesItStale() {
        Map<String, Object> data = stalenessOf(repository(List.of(
                row("PRODUCTION_RECORD", null, 3, DONE.plusMinutes(30)),
                row("METER_READING", null, 0, null),
                row("ENERGY_PRICE", "ELECTRICITY", 0, null),
                row("MATERIAL_PRICE", null, 0, null))));

        assertThat(data.get("stale")).isEqualTo(true);
        assertThat(data.get("costRunId")).isEqualTo(RUN_ID);

        List<Map<String, Object>> changes = (List<Map<String, Object>>) data.get("changes");
        assertThat(changes).hasSize(1);
        assertThat(changes.get(0)).containsEntry("kind", "PRODUCTION_RECORD")
                .containsEntry("label", "生产记录变动")
                .containsEntry("count", 3L);
        assertThat((String) changes.get(0).get("cause"))
                .asString().contains("产出").contains("库存流水");
    }

    @Test
    @DisplayName("订单交付、订单归属与电价：都翻成用户说得出口的业务动作")
    void businessCausesAreNamedInPlainWords() {
        Map<String, Object> data = stalenessOf(repository(List.of(
                row("ORDER_DELIVERY", null, 1, DONE.plusMinutes(5)),
                row("FINISHED_ALLOCATION", null, 2, DONE.plusMinutes(6)),
                row("ENERGY_PRICE", "ELECTRICITY", 1, DONE.plusMinutes(7)))));

        List<Map<String, Object>> changes = (List<Map<String, Object>>) data.get("changes");
        assertThat(changes).hasSize(3);
        assertThat(changes).extracting(item -> item.get("kind"))
                .containsExactly("ORDER_DELIVERY", "FINISHED_ALLOCATION", "ENERGY_PRICE");
        assertThat(changes).extracting(item -> item.get("label"))
                .containsExactly("订单交付", "订单归属变更", "电价调整");
        assertThat((String) changes.get(2).get("cause")).asString().contains("电价");
    }

    @Test
    @DisplayName("认不出的能源种类仍有兜底说明，不把内部枚举印到页面")
    void unknownEnergyTypeFallsBackToGenericLabel() {
        Map<String, Object> data = stalenessOf(repository(List.of(
                row("ENERGY_PRICE", "STEAM", 1, DONE.plusMinutes(7)))));

        List<Map<String, Object>> changes = (List<Map<String, Object>>) data.get("changes");
        assertThat(changes).hasSize(1);
        assertThat(changes.get(0)).containsEntry("label", "能源价格调整");
        assertThat((String) changes.get(0).get("cause")).asString().contains("能源价格");
    }

    @Test
    @DisplayName("只改了材料价：账不过期，但要正面说明为什么不用重算")
    void materialPriceAloneIsNotStale() {
        Map<String, Object> data = stalenessOf(repository(List.of(
                row("PRODUCTION_RECORD", null, 0, null),
                row("METER_READING", null, 0, null),
                row("ENERGY_PRICE", "ELECTRICITY", 0, null),
                row("MATERIAL_PRICE", null, 2, DONE.plusHours(1)))));

        // 这是本次最关键的一条：材料价不进成本流水，改了它账一分不动。
        assertThat(data.get("stale")).isEqualTo(false);
        assertThat((List<?>) data.get("changes")).isEmpty();

        List<Map<String, Object>> ignored = (List<Map<String, Object>>) data.get("ignored");
        assertThat(ignored).hasSize(1);
        assertThat(ignored.get(0)).containsEntry("kind", "MATERIAL_PRICE")
                .containsEntry("count", 2L);
        assertThat(ignored.get(0).get("reason")).asString().isNotBlank();
        assertThat(ignored.get(0).get("cause")).asString().contains("不参与核算");
    }

    @Test
    @DisplayName("一条流水都没有：账是新的，提示条不出现")
    void nothingAfterRunIsNotStale() {
        Map<String, Object> data = stalenessOf(repository(List.of(
                row("PRODUCTION_RECORD", null, 0, null),
                row("METER_READING", null, 0, null),
                row("ENERGY_PRICE", "ELECTRICITY", 0, null),
                row("MATERIAL_PRICE", null, 0, null))));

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
