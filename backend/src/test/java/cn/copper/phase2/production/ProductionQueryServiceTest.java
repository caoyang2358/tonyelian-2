package cn.copper.phase2.production;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ChangeLogRepository;
import cn.copper.phase2.common.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 生产查询侧口径：分页兜底、待核对不改完成率、已核对才给完成百分比。 */
@ExtendWith(MockitoExtension.class)
class ProductionQueryServiceTest {

    @Mock private ProductionRepository repo;
    @Mock private StockService stock;
    @Mock private ChangeLogRepository changeLogs;
    @InjectMocks private ProductionQueryService service;

    private static final LocalDate DAY = LocalDate.parse("2026-11-30");

    @Test
    void paginationFallsBackToPageOneAndTwentyItems() {
        when(repo.listTasks(any())).thenReturn(List.of());
        when(repo.countTasks(any())).thenReturn(0L);
        stubShortfall(0, "0.000", 0);

        service.listTasks(null, null, null, null, null, null, null, 0, 0);

        ArgumentCaptor<ProductionRepository.TaskFilter> captor =
                ArgumentCaptor.forClass(ProductionRepository.TaskFilter.class);
        verify(repo).listTasks(captor.capture());
        assertEquals(1, captor.getValue().page());
        assertEquals(20, captor.getValue().pageSize());
    }

    @Test
    void paginationCapsPageSizeAtOneHundred() {
        when(repo.listTasks(any())).thenReturn(List.of());
        when(repo.countTasks(any())).thenReturn(0L);
        stubShortfall(0, "0.000", 0);

        service.listTasks(null, null, null, null, null, null, null, -3, 500);

        ArgumentCaptor<ProductionRepository.TaskFilter> captor =
                ArgumentCaptor.forClass(ProductionRepository.TaskFilter.class);
        verify(repo).listTasks(captor.capture());
        assertEquals(1, captor.getValue().page());
        assertEquals(100, captor.getValue().pageSize());
    }

    @Test
    void pendingWeighingDoesNotTurnCompletedPercentIntoZero() {
        stubTaskRow(new BigDecimal("6.000"));
        when(repo.taskHasConfirmedOutput(1L)).thenReturn(false);
        when(repo.taskHasNoOutput(1L)).thenReturn(false);
        when(repo.taskPendingTon(1L)).thenReturn(new BigDecimal("1.200"));
        when(repo.taskPendingDates(1L)).thenReturn(List.of(DAY));

        Map<String, Object> item = firstItem();

        assertNull(item.get("actualQualifiedTon"));
        assertNull(item.get("completedPercent"));
        assertEquals(true, item.get("hasPendingReview"));
        assertEquals("1.200", item.get("pendingQualifiedTon"));
        assertEquals(List.of(DAY.toString()), item.get("pendingDates"));
    }

    @Test
    void confirmedWeighingDrivesCompletedPercentAndVariance() {
        stubTaskRow(new BigDecimal("6.000"));
        when(repo.taskHasConfirmedOutput(1L)).thenReturn(true);
        when(repo.taskQualifiedTon(1L)).thenReturn(new BigDecimal("5.900"));
        when(repo.taskPendingTon(1L)).thenReturn(BigDecimal.ZERO);

        Map<String, Object> item = firstItem();

        assertEquals("5.900", item.get("actualQualifiedTon"));
        assertEquals("98.3", item.get("completedPercent"));
        assertEquals("-0.100", item.get("varianceTon"));
    }

    @Test
    void illegalDateIsRejectedInsteadOfIgnored() {
        BusinessException error = assertThrows(BusinessException.class,
                () -> service.listTasks(null, null, "2026-13-40", null, null, null, null, 1, 20));
        assertEquals(ErrorCode.VALIDATION_ERROR, error.errorCode());
    }

    /** 欠产汇总要随列表一起返回：翻页不该改变这个数，所以单独查一次、挂在分页信封上。 */
    @Test
    @SuppressWarnings("unchecked")
    void shortfallSummaryIsReturnedAlongsideThePage() {
        when(repo.listTasks(any())).thenReturn(List.of());
        when(repo.countTasks(any())).thenReturn(3L);
        stubShortfall(1, "0.100", 2);

        Map<String, Object> page = service.listTasks(null, null, null, null, null, null, null, 1, 20);

        Map<String, Object> shortfall = (Map<String, Object>) page.get("shortfall");
        assertEquals(1L, shortfall.get("shortfallTaskCount"));
        assertEquals("0.100", shortfall.get("shortfallTon"));
        assertEquals(2L, shortfall.get("pendingTaskCount"));
    }

    private void stubTaskRow(BigDecimal planned) {
        ProductionRepository.TaskRow task = new ProductionRepository.TaskRow(1L, 0L, 1L, 2L, DAY, 1,
                ProductionTypes.ORIGIN_UNPLANNED, planned, null, null,
                "PLANNED", 3L);
        when(repo.listTasks(any())).thenReturn(List.of(
                new ProductionRepository.TaskListRow(task, "NOT_STARTED", "Φ8铜杆", "Φ8")));
        when(repo.countTasks(any())).thenReturn(1L);
        when(repo.taskOrders(1L)).thenReturn(List.of());
        when(repo.taskHasWeighing(1L)).thenReturn(true);
        stubShortfall(0, "0.000", 0);
    }

    /** 列表每次都会取欠产汇总，默认给全零，避免 record 返回 null 触发 NPE。 */
    private void stubShortfall(long taskCount, String ton, long pendingCount) {
        when(repo.shortfallSummary(any())).thenReturn(new ProductionRepository.ShortfallSummary(
                taskCount, new BigDecimal(ton), pendingCount));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> firstItem() {
        Map<String, Object> page = service.listTasks(null, null, null, null, null, null, null, 1, 20);
        List<Map<String, Object>> items = (List<Map<String, Object>>) page.get("items");
        return items.get(0);
    }
}
