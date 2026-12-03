package cn.copper.phase2.costing;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * 核算写入失败时的收尾动作。
 *
 * <p>类注释写着「要么整套结果可见，要么一行都没有」，但 persist 是多表顺序写入
 * （分摊行 → 成本流水 → 订单计费项），原先既没有事务也没有兜底：中途抛异常会留下
 * 半批数据，和一条永远 {@code RUNNING} 的运行记录——而页面只认 COMPLETED/INCOMPLETE，
 * 这条脏记录既不出现在结果里、也没人知道该清。</p>
 *
 * <p>这里盯三件事：撤销本次写入、留下失败痕迹、清理失败时不盖住原始错误。</p>
 */
class CostRunFailureTest {

    @Test
    @DisplayName("失败时先撤销本次结果，再把运行标为失败")
    void rollsBackThenMarksFailed() {
        CostRepository repo = mock(CostRepository.class);

        CostRunService.rollbackRun(repo, 42L, new IllegalStateException("模拟写入失败"));

        // 顺序：先删干净再标状态。反过来标完再删，中途断掉会留下「已失败但仍有数据」。
        InOrder order = inOrder(repo);
        order.verify(repo).deleteRunResults(42L);
        order.verify(repo).finishRun(eq(42L), eq(CostModels.RUN_FAILED), any());
    }

    @Test
    @DisplayName("撤销失败也要把运行标成失败，不能停在 RUNNING")
    void stillMarksFailedWhenDeleteFails() {
        CostRepository repo = mock(CostRepository.class);
        doThrow(new RuntimeException("删不掉")).when(repo).deleteRunResults(43L);

        // 不抛异常：收尾阶段再抛只会盖住原始错误。
        CostRunService.rollbackRun(repo, 43L, new IllegalStateException("原始错误"));

        verify(repo).finishRun(eq(43L), eq(CostModels.RUN_FAILED), any());
    }
}
