package cn.copper.phase2.production;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ErrorCode;
import cn.copper.phase2.common.ChangeLogModels.ChangeLogItem;
import cn.copper.phase2.common.ChangeLogRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 生产记录查询侧：S2-R01 任务列表、R02 任务详情、R03 实际时间线、R04 记录详情。
 * 全部只读；未称重与明确零产出在投影中分开表达。
 */
@Service
public class ProductionQueryService {

    private final ProductionRepository repo;
    private final StockService stock;
    private final ChangeLogRepository changeLogs;

    public ProductionQueryService(ProductionRepository repo, StockService stock,
                                  ChangeLogRepository changeLogs) {
        this.repo = repo;
        this.stock = stock;
        this.changeLogs = changeLogs;
    }

    /** 页码从 1 开始，默认 20 条，最多 100 条。 */
    record PageSpec(int page, int pageSize) {
    }

    private static PageSpec normalizePage(Integer page, Integer pageSize) {
        int p = page == null || page < 1 ? 1 : page;
        int size = pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 100);
        return new PageSpec(p, size);
    }

    // ---------------------------------------------------------------- 计划外任务产能预览

    /**
     * 车间当日产能占用（只读）：建计划外任务前先告诉用户还能排多少，
     * 而不是提交后才从报错里知道。真正提交时后端仍会加锁重新校验。
     */
    public Map<String, Object> dayCapacity(long workshopId, String date) {
        LocalDate productionDate = ProductionTypes.parseDate("date", date, true);
        BigDecimal planned = repo.workshopDayPlannedTon(workshopId, productionDate);
        BigDecimal capacity = repo.findWorkshopCapacity(workshopId, productionDate);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("workshopId", ProductionTypes.id(workshopId));
        data.put("productionDate", productionDate.toString());
        data.put("plannedTon", ProductionTypes.ton(planned));
        data.put("capacityTon", capacity == null ? null : ProductionTypes.ton(capacity));
        data.put("remainingTon", capacity == null ? null
                : ProductionTypes.ton(capacity.subtract(planned).max(BigDecimal.ZERO)));
        return data;
    }

    // ---------------------------------------------------------------- R01

    /** 兼容旧调用（无 taskState 筛选）：等价于 taskState = null。 */
    public Map<String, Object> listTasks(Long workshopId, Long orderId, String plannedFrom,
                                         String plannedTo, String actualFrom, String actualTo,
                                         String executionState, Integer page, Integer pageSize) {
        return listTasks(workshopId, orderId, plannedFrom, plannedTo, actualFrom, actualTo,
                executionState, null, page, pageSize);
    }

    public Map<String, Object> listTasks(Long workshopId, Long orderId, String plannedFrom,
                                         String plannedTo, String actualFrom, String actualTo,
                                         String executionState, String taskState,
                                         Integer page, Integer pageSize) {
        LocalDate plannedStart = ProductionTypes.parseDate("plannedFrom", plannedFrom, false);
        LocalDate plannedEnd = ProductionTypes.parseDate("plannedTo", plannedTo, false);
        LocalDate actualStart = ProductionTypes.parseDate("actualFrom", actualFrom, false);
        LocalDate actualEnd = ProductionTypes.parseDate("actualTo", actualTo, false);
        // 起止填反时不静默查空：对调成合法区间，结果与页面钳制后的区间一致。
        if (plannedStart != null && plannedEnd != null && plannedStart.isAfter(plannedEnd)) {
            LocalDate swap = plannedStart; plannedStart = plannedEnd; plannedEnd = swap;
        }
        if (actualStart != null && actualEnd != null && actualStart.isAfter(actualEnd)) {
            LocalDate swap = actualStart; actualStart = actualEnd; actualEnd = swap;
        }
        PageSpec pageSpec = normalizePage(page, pageSize);
        // 产量状态：与前端四档一致（PENDING/SHORTFALL/DONE/UNRECORDED），空/非法按不过滤处理，
        // 由 repo.appendTaskConditions 统一下推筛选（列表/计数/欠产汇总共用同一条件）。
        String normalizedTaskState = taskState == null || taskState.isBlank() ? null : taskState.trim();
        ProductionRepository.TaskFilter filter = new ProductionRepository.TaskFilter(
                workshopId, orderId, plannedStart, plannedEnd, actualStart, actualEnd,
                executionState, normalizedTaskState, pageSpec.page(), pageSpec.pageSize());
        List<ProductionRepository.TaskListRow> rows = repo.listTasks(filter);
        long total = repo.countTasks(filter);
        List<Map<String, Object>> items = new ArrayList<>();
        for (ProductionRepository.TaskListRow row : rows) {
            items.add(taskSummary(row));
        }
        Map<String, Object> envelope = PageResultEnvelope.of(items, pageSpec.page(),
                pageSpec.pageSize(), total);
        // 欠产汇总整段算：前端只显示「有几个任务欠产、合计多少吨」，不跟着翻页变。
        ProductionRepository.ShortfallSummary shortfall = repo.shortfallSummary(filter);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("shortfallTaskCount", shortfall.shortfallTaskCount());
        summary.put("shortfallTon", ProductionTypes.ton(shortfall.shortfallTon()));
        summary.put("pendingTaskCount", shortfall.pendingTaskCount());
        envelope.put("shortfall", summary);
        return envelope;
    }

    private Map<String, Object> taskSummary(ProductionRepository.TaskListRow listRow) {
        ProductionRepository.TaskRow row = listRow.task();
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("taskId", ProductionTypes.id(row.taskId()));
        item.put("workshopId", ProductionTypes.id(row.workshopId()));
        item.put("materialId", ProductionTypes.id(row.materialId()));
        item.put("materialName", listRow.materialName());
        item.put("materialSpec", listRow.materialSpec());
        item.put("origin", row.origin());
        item.put("plannedDate", row.productionDate().toString());
        item.put("sequenceNo", row.sequenceNo());
        List<ProductionRepository.TaskOrderRow> taskOrders = repo.taskOrders(row.taskId());
        item.put("orderIds", taskOrders.stream()
                .map(o -> ProductionTypes.id(o.orderId())).distinct().toList());
        item.put("orderNos", taskOrders.stream()
                .map(ProductionRepository.TaskOrderRow::orderNo).distinct().toList());
        item.put("version", row.version());
        item.put("plannedQualifiedTon", ProductionTypes.ton(row.plannedQualifiedTon()));
        BigDecimal actual = qualifiedOrNull(row);
        item.put("actualQualifiedTon", ProductionTypes.ton(actual));
        // 待核对产量：已登记但未确认，不计入完成进度（会议口径：以核对后数值为准）。
        BigDecimal pendingTon = repo.taskPendingTon(row.taskId());
        item.put("pendingQualifiedTon", ProductionTypes.ton(pendingTon));
        item.put("hasPendingReview", pendingTon.compareTo(BigDecimal.ZERO) > 0);
        // 待核对记录可能落在别的日期（同一任务跨天继续称重），把日期一并给出，
        // 否则任务页只看到「待核对 7 吨」会误以为当天那条没核对。
        item.put("pendingDates", pendingTon.compareTo(BigDecimal.ZERO) > 0
                ? repo.taskPendingDates(row.taskId()).stream().map(LocalDate::toString).toList()
                : List.of());
        item.put("varianceTon", actual == null ? null : ProductionTypes.ton(
                actual.subtract(row.plannedQualifiedTon())));
        // 完成进度：实际合格量占计划合格量的比例，保留一位小数；未称重时为 null 表示待统计。
        BigDecimal planned = row.plannedQualifiedTon();
        if (actual == null || planned == null || planned.compareTo(BigDecimal.ZERO) <= 0) {
            item.put("completedPercent", null);
        } else {
            item.put("completedPercent", actual.multiply(BigDecimal.valueOf(100))
                    .divide(planned, 1, RoundingMode.HALF_UP).toPlainString());
        }
        item.put("executionState", listRow.execState());
        item.put("weighingState", weighingState(row));
        return item;
    }

    /** 未称重且未确认零产出时实际量为 null（待统计）。 */
    private BigDecimal qualifiedOrNull(ProductionRepository.TaskRow row) {
        // 只有待核对的称重时仍按「待统计」：未核对的数不得改变完成量与完成比例，
        // 否则登记一条待核对称重就会把「待统计」变成 0.0%。
        if (repo.taskHasConfirmedOutput(row.taskId())) {
            return repo.taskQualifiedTon(row.taskId());
        }
        if (repo.taskHasNoOutput(row.taskId())) {
            return BigDecimal.ZERO.setScale(3, RoundingMode.HALF_UP);
        }
        return null;
    }

    private String weighingState(ProductionRepository.TaskRow row) {
        if (repo.taskHasWeighing(row.taskId())) {
            return ProductionTypes.WEIGH_RECORDED;
        }
        if (repo.taskHasNoOutput(row.taskId())) {
            return ProductionTypes.WEIGH_CONFIRMED_ZERO;
        }
        return ProductionTypes.WEIGH_PENDING;
    }

    // ---------------------------------------------------------------- R02

    public Map<String, Object> taskDetail(long taskId) {
        ProductionRepository.TaskRow task = repo.findTask(taskId);
        if (task == null) {
            throw BusinessException.notFound("任务不存在或已失效。");
        }
        ProductionRepository.MaterialRow material = repo.findMaterial(task.materialId());
        Map<String, Object> data = taskSummary(new ProductionRepository.TaskListRow(task,
                repo.taskExecState(taskId),
                material == null ? null : material.name(),
                material == null ? null : material.specification()));
        data.put("planId", task.planId() == 0 ? null : ProductionTypes.id(task.planId()));
        data.put("plannedPlateTon", ProductionTypes.ton(task.plannedPlateTon()));
        data.put("plannedRodUseTon", ProductionTypes.ton(task.plannedRodUseTon()));

        List<Map<String, Object>> orders = new ArrayList<>();
        for (ProductionRepository.TaskOrderRow link : repo.taskOrders(taskId)) {
            ProductionRepository.OrderRow order = repo.findOrder(link.orderId());
            if (order == null) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("orderId", ProductionTypes.id(order.orderId()));
            entry.put("orderNo", order.orderNo());
            entry.put("customerName", order.customerName());
            entry.put("demandKey", link.demandKey());
            entry.put("quantityKind", link.quantityKind());
            entry.put("quantityTon", ProductionTypes.ton(link.quantityTon()));
            entry.put("version", order.version());
            entry.put("productionResult", order.productionResult());
            orders.add(entry);
        }
        data.put("orders", orders);

        List<ProductionRepository.PlateInputRow> inputs = jdbcPlateInputs(taskId);
        BigDecimal inputTon = inputs.stream().map(ProductionRepository.PlateInputRow::inputTon)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        data.put("plateInputSummaryTon", ProductionTypes.ton(inputTon));
        data.put("plateInputCount", inputs.size());

        List<ProductionRepository.ExecutionRow> executions = repo.taskExecutions(taskId);
        data.put("executions", executions.stream().map(e -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("recordId", ProductionTypes.id(e.outputId()));
            entry.put("actualDate", e.actualDate().toString());
            entry.put("startedAt", ProductionTypes.time(e.startedAt()));
            entry.put("stoppedAt", ProductionTypes.time(e.stoppedAt()));
            entry.put("operatorName", e.operatorName());
            entry.put("version", e.version());
            return entry;
        }).toList());

        List<ProductionRepository.HandoverRow> handovers = jdbcTaskHandovers(taskId);
        data.put("handoverCount", handovers.size());

        List<Map<String, Object>> reservations = new ArrayList<>();
        for (StockService.ReservationRow r : stock.lockReservationsByTask(taskId)) {
            BigDecimal remaining = r.reservedTon().subtract(r.consumedTon()).subtract(r.releasedTon());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("reservationId", ProductionTypes.id(r.reservationId()));
            entry.put("materialId", ProductionTypes.id(r.materialId()));
            entry.put("reservedTon", ProductionTypes.ton(r.reservedTon()));
            entry.put("remainingTon", ProductionTypes.ton(remaining));
            reservations.add(entry);
        }
        data.put("reservations", reservations);

        StockService.BalanceSnapshot plate = stock.readBalance(plateMaterialId());
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("materialId", ProductionTypes.id(plate.materialId()));
        snapshot.put("physicalTon", ProductionTypes.ton(plate.physicalTon()));
        snapshot.put("version", plate.version());
        data.put("inventory", snapshot);

        List<String> missing = new ArrayList<>();
        if (!repo.taskHasWeighing(taskId) && !repo.taskHasNoOutput(taskId)) {
            missing.add("尚未登记合格产量称重，也未确认零产出。");
        }
        for (ProductionRepository.PlateInputRow input : inputs) {
            if (input.materialAmountYuan() == null) {
                missing.add("有投料记录的材料金额未登记，成本核算待补。");
            }
        }
        for (ProductionRepository.HandoverRow handover : handovers) {
            if (handover.receivedTon() == null) {
                missing.add("有交接记录尚待对方确认接收。");
            }
        }
        data.put("missingItems", missing);
        // 执行状态已在上面 taskSummary 里算好（STOPPED=有已核对产出或已停工），复用同一值避免两处口径漂移。
        data.put("availableActions", availableActions(task, (String) data.get("executionState")));
        return data;
    }

    private List<String> availableActions(ProductionRepository.TaskRow task, String executionState) {
        List<String> actions = new ArrayList<>();
        if ("COMPLETED".equals(task.status())) {
            return actions;
        }
        // 已核对/已停止的任务（executionState=STOPPED）不再挂“登记生产实际”那一排按钮：
        // 这些动作后端都只认未结束且未被核对定稿的任务，挂着纯属误导（点了被拒）。
        boolean stopped = "STOPPED".equals(executionState);
        if (!stopped) {
            actions.add("EXECUTION_RECORD");
            if (task.workshopId() == workshopRod()) {
                actions.add("PLATE_INPUT");
                actions.add("ROD_OUTPUT");
            } else {
                actions.add("ROD_HANDOVER");
                actions.add("WIRE_OUTPUT");
            }
            actions.add("NO_OUTPUT_CONFIRMATION");
        } else {
            // 已停止但未结束：只保留“把任务收尾”的动作（结束本任务）；
            // 零产出确认属于“当天没生产”的登记，放在未开始/进行中阶段更合适。
            actions.add("TASK_COMPLETION");
        }
        // 计划外且还没产生任何事实的空任务：给一个「撤销」出口（建错了能撤回）。
        if (ProductionTypes.ORIGIN_UNPLANNED.equals(task.origin()) && !repo.taskHasAnyFacts(task.taskId())) {
            actions.add("CANCEL_TASK");
        }
        return actions;
    }

    private long workshopRod() {
        return workshopIdByCode("WS-ROD");
    }

    long workshopIdByCode(String code) {
        Long id = repo.workshopIdByCode(code);
        if (id == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "车间字典缺少 " + code + "。");
        }
        return id;
    }

    long plateMaterialId() {
        return materialIdByCode("COPPER-PLATE");
    }

    long rodMaterialId() {
        return materialIdByCode("COPPER-ROD-PHI8");
    }

    long materialIdByCode(String code) {
        Long id = repo.materialIdByCode(code);
        if (id == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "物料字典缺少 " + code + "。");
        }
        return id;
    }

    private List<ProductionRepository.PlateInputRow> jdbcPlateInputs(long taskId) {
        return repo.plateInputsByTask(taskId);
    }

    private List<ProductionRepository.HandoverRow> jdbcTaskHandovers(long taskId) {
        return repo.handoversByTask(taskId);
    }

    // ---------------------------------------------------------------- R03

    public Map<String, Object> listRecords(String recordType, Long taskId, Long productionGroupId,
                                           Long workshopId, Long orderId, String actualFrom,
                                           String actualTo, String source, Integer page,
                                           Integer pageSize) {
        validateRecordType(recordType);
        recordType = recordType == null || recordType.isBlank() ? null : recordType;
        if (source != null && !source.isBlank()
                && !ProductionTypes.SOURCE_PLANNED.equals(source)
                && !ProductionTypes.SOURCE_UNPLANNED.equals(source)) {
            throw BusinessException.invalid("source", "来源只允许 PLANNED 或 UNPLANNED。");
        }
        PageSpec pageSpec = normalizePage(page, pageSize);
        LocalDate actualStart = ProductionTypes.parseDate("actualFrom", actualFrom, false);
        LocalDate actualEnd = ProductionTypes.parseDate("actualTo", actualTo, false);
        // 起止填反时不静默查空：对调成合法区间。
        if (actualStart != null && actualEnd != null && actualStart.isAfter(actualEnd)) {
            LocalDate swap = actualStart; actualStart = actualEnd; actualEnd = swap;
        }
        ProductionRepository.RecordFilter filter = new ProductionRepository.RecordFilter(
                recordType, taskId, productionGroupId, workshopId, orderId,
                actualStart, actualEnd,
                source == null || source.isBlank() ? null : source, pageSpec.page(), pageSpec.pageSize());
        List<ProductionRepository.TimelineRow> rows = repo.timeline(filter,
                pageSpec.pageSize(), (int) ((pageSpec.page() - 1) * pageSpec.pageSize()));
        long total = repo.countTimeline(filter);
        List<Map<String, Object>> items = new ArrayList<>();
        // 已结束任务的记录不能再改：前端据此隐藏「更正数量」，不用点进去才撞拦截。
        java.util.List<Long> taskIds = rows.stream().map(ProductionRepository.TimelineRow::taskId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        java.util.Map<Long, String> taskStatuses = repo.taskStatuses(taskIds);
        for (ProductionRepository.TimelineRow row : rows) {
            Map<String, Object> item = timelineItem(row);
            item.put("taskCompleted", row.taskId() != null
                    && "COMPLETED".equals(taskStatuses.get(row.taskId())));
            items.add(item);
        }
        return PageResultEnvelope.of(items, pageSpec.page(), pageSpec.pageSize(), total);
    }

    private void validateRecordType(String recordType) {
        if (recordType == null || recordType.isBlank()) {
            return;
        }
        List<String> allowed = List.of(ProductionTypes.RT_EXECUTION, ProductionTypes.RT_PLATE_INPUT,
                ProductionTypes.RT_ROD_HANDOVER, ProductionTypes.RT_ROD_OUTPUT,
                ProductionTypes.RT_WIRE_OUTPUT, ProductionTypes.RT_NO_OUTPUT);
        if (!allowed.contains(recordType)) {
            throw BusinessException.invalid("recordType", "记录类型不在白名单内。");
        }
    }

    private Map<String, Object> timelineItem(ProductionRepository.TimelineRow row) {
        Map<String, Object> item = new LinkedHashMap<>();
        // 合格产出按实际物料对外区分铜杆/铜丝称重。
        String externalType = row.recordType();
        if (ProductionTypes.ROW_QUALIFIED_OUTPUT.equals(row.recordType())) {
            externalType = row.materialId() != null && row.materialId() == rodMaterialId()
                    ? ProductionTypes.RT_ROD_OUTPUT : ProductionTypes.RT_WIRE_OUTPUT;
        }
        item.put("recordType", externalType);
        item.put("recordId", ProductionTypes.id(row.recordId()));
        item.put("actualDate", row.actualDate().toString());
        item.put("recordedAt", ProductionTypes.time(row.recordedAt()));
        item.put("workshopId", ProductionTypes.id(row.workshopId()));
        item.put("materialId", ProductionTypes.id(row.materialId()));
        item.put("taskId", row.taskId() == null ? null
                : ProductionTypes.id(row.taskId()));
        item.put("operatorName", row.operatorName());
        item.put("startedAt", ProductionTypes.time(row.startedAt()));
        item.put("stoppedAt", ProductionTypes.time(row.stoppedAt()));
        item.put("source", row.unplanned() ? ProductionTypes.SOURCE_UNPLANNED
                : ProductionTypes.SOURCE_PLANNED);
        if (row.groupId() != null) {
            ProductionRepository.GroupRow group = repo.findGroup(row.groupId());
            item.put("productionGroupId", ProductionTypes.id(row.groupId()));
            item.put("groupVersion", group == null ? null : group.version());
            item.put("anchorActualDate", group == null ? null : group.anchorActualDate().toString());
        }
        switch (externalType) {
            case ProductionTypes.RT_ROD_HANDOVER -> {
                item.put("sentQuantityTon", ProductionTypes.ton(row.sentTon()));
                item.put("receivedQuantityTon", ProductionTypes.ton(row.receivedTon()));
                item.put("orderId", ProductionTypes.id(row.orderId()));
            }
            case ProductionTypes.RT_NO_OUTPUT -> item.put("qualifiedQuantityTon", "0.000");
            case ProductionTypes.RT_EXECUTION -> { /* 执行片段无数量 */ }
            default -> {
                item.put("quantityTon", ProductionTypes.ton(row.quantityTon()));
                // 不合格量与合格量同一条称重记录，列表据此显示「其中不合格 X 吨」。
                item.put("rejectedQuantityTon", ProductionTypes.ton(row.rejectedTon()));
                item.put("inputQuantityTon", ProductionTypes.ton(row.inputTon()));
                // 待核对：还没入库，页面要提示「待核对」而不是当作已入库数据。
                String reviewState = row.reviewState();
                item.put("reviewState", reviewState);
                item.put("pendingReview", "PENDING".equals(reviewState));
                if ("PENDING".equals(reviewState) && row.inputTon() != null
                        && row.quantityTon() != null) {
                    BigDecimal expected = row.inputTon().subtract(row.quantityTon())
                            .max(BigDecimal.ZERO);
                    item.put("expectedRejectedQuantityTon", ProductionTypes.ton(expected));
                }
            }
        }
        if (row.voidedAt() != null) {
            item.put("voidedAt", ProductionTypes.time(row.voidedAt()));
        }
        return item;
    }

    // ---------------------------------------------------------------- R04

    public Map<String, Object> recordDetail(String recordType, long recordId) {
        validateRecordType(recordType);
        if (recordType == null || recordType.isBlank()) {
            throw BusinessException.invalid("recordType", "查看记录详情必须指定记录类型。");
        }
        return switch (recordType) {
            case ProductionTypes.RT_EXECUTION, ProductionTypes.RT_ROD_OUTPUT,
                 ProductionTypes.RT_WIRE_OUTPUT, ProductionTypes.RT_NO_OUTPUT ->
                    outputDetail(recordType, recordId);
            case ProductionTypes.RT_PLATE_INPUT -> plateInputDetail(recordId);
            case ProductionTypes.RT_ROD_HANDOVER -> handoverDetail(recordId);
            default -> throw BusinessException.invalid("recordType", "记录类型不在白名单内。");
        };
    }

    private Map<String, Object> outputDetail(String recordType, long outputId) {
        ProductionRepository.OutputRow row = repo.findOutput(outputId);
        if (row == null) {
            throw BusinessException.notFound("产出记录不存在。");
        }
        String actualType = switch (row.recordType()) {
            case ProductionTypes.ROW_EXECUTION -> ProductionTypes.RT_EXECUTION;
            case ProductionTypes.ROW_NO_OUTPUT -> ProductionTypes.RT_NO_OUTPUT;
            default -> isRodMaterial(row.materialId()) ? ProductionTypes.RT_ROD_OUTPUT
                    : ProductionTypes.RT_WIRE_OUTPUT;
        };
        if (!actualType.equals(recordType)) {
            throw BusinessException.notFound("记录类型与该记录不符。");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("recordType", actualType);
        data.put("recordId", ProductionTypes.id(outputId));
        data.put("original", originalSnapshot("P2_OUTPUT_RECORD", outputId, factSnapshot(row)));
        data.put("current", factSnapshot(row));
        data.put("version", row.version());
        data.put("voidedAt", ProductionTypes.time(row.voidedAt()));
        data.put("reviewState", row.reviewState());
        data.put("reviewedBy", row.reviewedBy());
        data.put("reviewedAt", ProductionTypes.time(row.reviewedAt()));
        data.put("corrections", changeLogs("P2_OUTPUT_RECORD", outputId));
        if (row.movementId() != null) {
            data.put("movement", movementSnapshot(row.movementId()));
        }
        // 不合格品回库流水：单独给出，说明不合格品进了哪个原料、进了多少。
        if (row.rejectedMovementId() != null) {
            data.put("rejectedMovement", movementSnapshot(row.rejectedMovementId()));
        }
        data.put("taskShares", repo.outputShares(outputId).stream().map(s -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("taskId", ProductionTypes.id(s.taskId()));
            entry.put("quantityTon", ProductionTypes.ton(s.quantityTon()));
            return entry;
        }).toList());
        data.put("inputReferences", parseJsonArray(row.inputReferences()));
        data.put("allocations", repo.allocationsByOutput(outputId));
        data.put("missingItems", outputMissingItems(row));
        return data;
    }

    private boolean isRodMaterial(Long materialId) {
        return materialId != null && materialId == rodMaterialId();
    }

    private Map<String, Object> plateInputDetail(long inputId) {
        ProductionRepository.PlateInputRow row = repo.findPlateInput(inputId);
        if (row == null) {
            throw BusinessException.notFound("投料记录不存在。");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("recordId", ProductionTypes.id(inputId));
        snapshot.put("taskId", ProductionTypes.id(row.taskId()));
        snapshot.put("actualDate", row.actualDate().toString());
        snapshot.put("inputQuantityTon", ProductionTypes.ton(row.inputTon()));
        snapshot.put("materialAmountYuan", ProductionTypes.yuan(row.materialAmountYuan()));
        snapshot.put("operatorName", row.operatorName());
        data.put("original", originalSnapshot("P2_PLATE_INPUT", inputId, snapshot));
        data.put("current", snapshot);
        data.put("version", row.version());
        data.put("corrections", changeLogs("P2_PLATE_INPUT", inputId));
        data.put("movement", movementSnapshot(row.movementId()));
        List<String> missing = new ArrayList<>();
        if (row.materialAmountYuan() == null) {
            missing.add("材料金额未登记，成本核算待补。");
        }
        data.put("missingItems", missing);
        return data;
    }

    private Map<String, Object> handoverDetail(long handoverId) {
        ProductionRepository.HandoverRow row = repo.findHandover(handoverId);
        if (row == null) {
            throw BusinessException.notFound("交接记录不存在。");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("recordId", ProductionTypes.id(handoverId));
        snapshot.put("taskId", ProductionTypes.id(row.taskId()));
        snapshot.put("orderId", ProductionTypes.id(row.orderId()));
        snapshot.put("actualDate", row.actualDate() == null ? null : row.actualDate().toString());
        snapshot.put("sentQuantityTon", ProductionTypes.ton(row.sentTon()));
        snapshot.put("receivedQuantityTon", ProductionTypes.ton(row.receivedTon()));
        snapshot.put("sentAt", ProductionTypes.time(row.sentAt()));
        snapshot.put("receivedAt", ProductionTypes.time(row.receivedAt()));
        snapshot.put("releaseReason", row.releaseReason());
        snapshot.put("operatorName", row.operatorName());
        data.put("original", originalSnapshot("P2_ROD_HANDOVER", handoverId, snapshot));
        data.put("current", snapshot);
        data.put("version", row.version());
        data.put("handoverState", handoverState(row));
        data.put("errorRate", errorRate(row));
        data.put("corrections", changeLogs("P2_ROD_HANDOVER", handoverId));
        data.put("movement", movementSnapshot(row.movementId()));
        List<String> missing = new ArrayList<>();
        if (row.receivedTon() == null) {
            missing.add("对方尚未确认接收，等待补录实收重量与接收时间。");
        }
        data.put("missingItems", missing);
        return data;
    }

    private String handoverState(ProductionRepository.HandoverRow row) {
        if (row.receivedTon() == null) {
            return ProductionTypes.HANDOVER_PENDING_RECEIPT;
        }
        BigDecimal sent = row.sentTon();
        if (sent.compareTo(BigDecimal.ZERO) > 0 && row.releaseReason() != null
                && row.receivedTon().subtract(sent).abs().multiply(BigDecimal.valueOf(100))
                .compareTo(sent.multiply(BigDecimal.valueOf(5))) > 0) {
            return ProductionTypes.HANDOVER_RELEASED;
        }
        return ProductionTypes.HANDOVER_CONFIRMED;
    }

    private String errorRate(ProductionRepository.HandoverRow row) {
        if (row.receivedTon() == null || row.sentTon().compareTo(BigDecimal.ZERO) == 0) {
            return null;
        }
        BigDecimal rate = row.receivedTon().subtract(row.sentTon()).abs()
                .divide(row.sentTon(), 6, RoundingMode.HALF_UP);
        return rate.toPlainString();
    }

    // ---------------------------------------------------------------- 组装辅助

    private Map<String, Object> factSnapshot(ProductionRepository.OutputRow row) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("recordId", ProductionTypes.id(row.outputId()));
        snapshot.put("recordType", row.recordType());
        snapshot.put("workshopId", ProductionTypes.id(row.workshopId()));
        snapshot.put("taskId", ProductionTypes.id(row.taskId()));
        snapshot.put("materialId", ProductionTypes.id(row.materialId()));
        snapshot.put("actualDate", row.actualDate().toString());
        snapshot.put("startedAt", ProductionTypes.time(row.startedAt()));
        snapshot.put("stoppedAt", ProductionTypes.time(row.stoppedAt()));
        snapshot.put("qualifiedQuantityTon", ProductionTypes.ton(row.qualifiedTon()));
        snapshot.put("rejectedQuantityTon", ProductionTypes.ton(row.rejectedTon()));
        snapshot.put("inputQuantityTon", ProductionTypes.ton(row.inputTon()));
        snapshot.put("reviewState", row.reviewState());
        snapshot.put("reason", row.reason());
        snapshot.put("operatorName", row.operatorName());
        return snapshot;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> originalSnapshot(String objectType, long objectId,
                                                  Map<String, Object> current) {
        List<Map<String, Object>> logs = changeLogs(objectType, objectId);
        for (int index = logs.size() - 1; index >= 0; index--) {
            Object before = logs.get(index).get("before");
            if (before instanceof Map<?, ?>) {
                return new LinkedHashMap<>((Map<String, Object>) before);
            }
        }
        return current;
    }

    private List<Map<String, Object>> changeLogs(String objectType, long objectId) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (ChangeLogItem item : changeLogs.page(objectType, String.valueOf(objectId), 1, 50)) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("changeLogId", item.id());
            entry.put("action", item.operation());
            entry.put("before", item.before());
            entry.put("after", item.after());
            entry.put("reason", item.reason());
            entry.put("operatorName", item.operatorName());
            entry.put("recordedAt", item.recordedAt());
            items.add(entry);
        }
        return items;
    }

    private Map<String, Object> movementSnapshot(long movementId) {
        return repo.movementSnapshot(movementId);
    }

    private List<String> outputMissingItems(ProductionRepository.OutputRow row) {
        List<String> missing = new ArrayList<>();
        if (ProductionTypes.ROW_QUALIFIED_OUTPUT.equals(row.recordType())) {
            List<Map<String, Object>> allocations = repo.allocationsByOutput(row.outputId());
            BigDecimal allocated = allocations.stream()
                    .map(a -> new BigDecimal(String.valueOf(a.get("quantityTon"))))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            if (row.qualifiedTon() != null && allocated.compareTo(row.qualifiedTon()) < 0) {
                missing.add("部分产量尚未归属到订单，剩余部分进入公共份额。");
            }
        }
        return missing;
    }

    private List<Map<String, Object>> parseJsonArray(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = cn.copper.phase2.common.Json.MAPPER.readTree(json);
            List<Map<String, Object>> items = new ArrayList<>();
            if (node.isArray()) {
                node.forEach(child -> items.add(cn.copper.phase2.common.Json.MAPPER.convertValue(child,
                        Map.class)));
            }
            return items;
        } catch (Exception error) {
            return List.of();
        }
    }

    /** 简单分页信封。 */
    static final class PageResultEnvelope {
        private PageResultEnvelope() {
        }

        static Map<String, Object> of(List<Map<String, Object>> items, int page, int pageSize,
                                      long total) {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("items", items);
            envelope.put("page", page);
            envelope.put("pageSize", pageSize);
            envelope.put("total", total);
            return envelope;
        }
    }
}
