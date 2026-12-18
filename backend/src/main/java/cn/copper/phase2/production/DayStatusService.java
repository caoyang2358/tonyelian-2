package cn.copper.phase2.production;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ErrorCode;
import cn.copper.phase2.common.IdempotencyService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按车间实际日的录全状态与确认（S2-R18/R19）。
 * GET 无写入：无日根行时返回初始版本 0 与未确认状态。
 */
@Service
public class DayStatusService {

    private final JdbcTemplate jdbc;
    private final ProductionRepository repo;
    private final IdempotencyService idempotency;
    private final StockService stock;

    public DayStatusService(JdbcTemplate jdbc, ProductionRepository repo,
                            IdempotencyService idempotency, StockService stock) {
        this.jdbc = jdbc;
        this.repo = repo;
        this.idempotency = idempotency;
        this.stock = stock;
    }

    // ---------------------------------------------------------------- R18

    public Map<String, Object> dayStatus(long workshopId, String actualDateParam) {
        LocalDate actualDate = ProductionTypes.parseDate("actualDate", actualDateParam, true);
        ProductionRepository.DayStatusRow status = repo.findDayStatus(workshopId, actualDate);
        BigDecimal knownQualified = repo.workshopDayQualifiedTon(workshopId, actualDate);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("workshopId", ProductionTypes.id(workshopId));
        data.put("actualDate", actualDate.toString());
        data.put("version", status == null ? 0L : status.version());
        data.put("sourceRevision", status == null ? 0L : status.sourceRevision());
        data.put("confirmedSourceRevision", status == null || status.confirmedSourceRevision() == null
                ? null : status.confirmedSourceRevision());
        data.put("recordsComplete", status != null && status.recordsComplete());
        data.put("confirmedBy", status == null ? null : status.confirmedBy());
        data.put("confirmedAt", ProductionTypes.time(status == null ? null : status.confirmedAt()));
        data.put("knownQualifiedQuantityTon", ProductionTypes.ton(knownQualified));
        // 待核对的产量：已登记但未确认，尚未入库存、也未计入计划完成量。
        BigDecimal pendingQualified = repo.workshopDayPendingTon(workshopId, actualDate);
        data.put("pendingQualifiedQuantityTon", ProductionTypes.ton(pendingQualified));
        data.put("hasPendingReview", pendingQualified.compareTo(BigDecimal.ZERO) > 0);
        // 核对时一并给出不合格回库量与产出库存，确认后库存以这里的数为准。
        data.put("rejectedQuantityTon", ProductionTypes.ton(rejectedTon(workshopId, actualDate)));
        data.put("expectedRejectedQuantityTon", ProductionTypes.ton(
                expectedRejectedTon(workshopId, actualDate)));
        data.put("inventory", inventorySnapshot(workshopId, actualDate));
        data.put("blockingItems", blockingItems(workshopId, actualDate));
        data.put("missingItems", costMissingItems(workshopId, actualDate));
        // 核对历史：核对过几次、每次谁核的、核成多少、比上一次推动了多少。
        data.put("reviewHistory", repo.reviewLogs(workshopId, actualDate, 20).stream()
                .map(this::reviewLog).toList());
        return data;
    }

    /** 影响产量分母的阻塞项：已发生执行/投料/交接但缺称重且无零确认。 */
    private List<Map<String, Object>> blockingItems(long workshopId, LocalDate actualDate) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (ProductionRepository.PendingWeighingTask pending : repo.dayPendingWeighings(workshopId,
                actualDate)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", "WEIGHING_PENDING");
            item.put("taskId", ProductionTypes.id(pending.taskId()));
            item.put("message", "有任务当天已经产生生产记录，但还没登记合格产量，也未确认零产出。");
            items.add(item);
        }
        boolean hasFact = hasAnyFact(workshopId, actualDate);
        boolean hasZero = repo.workshopDayHasValidZero(workshopId, actualDate, null);
        boolean hasWeighing = repo.workshopDayHasPositiveOutput(workshopId, actualDate);
        if (!hasFact && !hasZero) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", "NO_EVIDENCE");
            item.put("message", "当天还没有任何生产记录，也未曾确认整日停产，暂时不能确认。");
            items.add(item);
        }
        if (hasFact && !hasWeighing && !hasZero) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", "ZERO_CONFIRMATION_MISSING");
            item.put("message", "当天已有生产记录但没有合格产量，请先登记称重或确认零产出。");
            items.add(item);
        }
        return items;
    }

    private boolean hasAnyFact(long workshopId, LocalDate actualDate) {
        Long outputs = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_output_record
                WHERE workshop_id = ? AND actual_date = ? AND voided_at IS NULL
                """, Long.class, workshopId, Date.valueOf(actualDate));
        if (outputs != null && outputs > 0) {
            return true;
        }
        Long inputs = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_plate_input i
                LEFT JOIN p2_plan_task t ON t.task_id = i.task_id
                LEFT JOIN p2_production_group g ON g.production_group_id = i.production_group_id
                WHERE COALESCE(t.workshop_id, g.workshop_id) = ? AND i.actual_date = ?
                """, Long.class, workshopId, Date.valueOf(actualDate));
        if (inputs != null && inputs > 0) {
            return true;
        }
        Long handovers = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_rod_handover h
                LEFT JOIN p2_plan_task t ON t.task_id = h.task_id
                LEFT JOIN p2_production_group g ON g.production_group_id = h.production_group_id
                WHERE COALESCE(t.workshop_id, g.workshop_id) = ? AND DATE(h.sent_at) = ?
                """, Long.class, workshopId, Date.valueOf(actualDate));
        return handovers != null && handovers > 0;
    }

    /** 成本类缺项不阻塞录全，仅提示。 */
    private List<Map<String, Object>> costMissingItems(long workshopId, LocalDate actualDate) {
        List<Map<String, Object>> items = new ArrayList<>();
        Long pendingAmounts = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_plate_input i
                LEFT JOIN p2_plan_task t ON t.task_id = i.task_id
                LEFT JOIN p2_production_group g ON g.production_group_id = i.production_group_id
                WHERE COALESCE(t.workshop_id, g.workshop_id) = ? AND i.actual_date = ?
                  AND i.material_amount_yuan IS NULL
                """, Long.class, workshopId, Date.valueOf(actualDate));
        if (pendingAmounts != null && pendingAmounts > 0) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", "MATERIAL_AMOUNT_MISSING");
            item.put("message", "材料金额未登记");
            items.add(item);
        }
        return items;
    }

    // ---------------------------------------------------------------- R19

    public Map<String, Object> confirmDay(long workshopId, String actualDateParam,
                                          Map<String, Object> body) {
        if (body.get("requestId") == null || String.valueOf(body.get("requestId")).isBlank()) {
            throw BusinessException.invalid("requestId", "请求编号为必填项。");
        }
        Map<String, Object> targeted = new java.util.LinkedHashMap<>(body);
        targeted.put("_target:workshopDay", workshopId + ":" + actualDateParam);
        return idempotency.execute(String.valueOf(body.get("requestId")),
                "PRODUCTION_DAY_RECORD_COMPLETION", targeted, Map.class,
                () -> confirmDayTx(workshopId, actualDateParam, body));
    }

    private Map<String, Object> confirmDayTx(long workshopId, String actualDateParam,
                                             Map<String, Object> body) {
        LocalDate actualDate = ProductionTypes.parseDate("actualDate", actualDateParam, true);
        if (actualDate.isAfter(LocalDate.now(ProductionTypes.ZONE))) {
            throw BusinessException.invalid("actualDate", "未来日期不能确认录全。");
        }
        String operatorName = String.valueOf(body.get("operatorName"));
        if (operatorName == null || operatorName.isBlank() || "null".equals(operatorName)) {
            throw BusinessException.invalid("operatorName", "确认经办人为必填项。");
        }
        long expectedVersion = requiredLong(body, "expectedVersion");
        long expectedRevision = requiredLong(body, "expectedSourceRevision");

        // 车间日锁：锁定既有状态行并重新读取事实。
        ProductionRepository.DayStatusRow status = repo.lockDayStatus(workshopId, actualDate);
        if (status == null) {
            repo.insertDayStatus(workshopId, actualDate);
            status = repo.lockDayStatus(workshopId, actualDate);
        }
        if (expectedVersion != status.version() || expectedRevision != status.sourceRevision()) {
            throw BusinessException.versionConflict(expectedVersion, status.version());
        }

        List<Map<String, Object>> blocking = blockingItems(workshopId, actualDate);
        if (!blocking.isEmpty()) {
            throw new BusinessException(ErrorCode.MISSING_REQUIRED_DATA,
                    "当日仍有影响产量分母的事实未核实，不能确认录全。",
                    Map.of("blockingItems", blocking));
        }

        // 源数据没变、又没有待核对产量：再点一次确认只会改写"谁确认的"并多记一条空历史，
        // 台账上看不出任何实质变化，属于无意义重复操作，直接拒绝。
        if (status.confirmedSourceRevision() != null
                && status.confirmedSourceRevision() == status.sourceRevision()
                && repo.workshopDayPendingTon(workshopId, actualDate).compareTo(BigDecimal.ZERO) == 0) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "该日已核对确认，之后没有新增或修改的产量，无需重复核对。");
        }

        long sourceRevision = status.sourceRevision();
        // 上一次核定的合格量：用来算这次核对把当日产量推动了多少。
        BigDecimal previousReviewed = repo.lastReviewedTon(workshopId, actualDate);
        // 核对即入库：待核对产出在这一步才写库存流水、才计入计划完成量。
        int postedCount = postPendingOutputs(workshopId, actualDate, operatorName);
        // 核对即定稿：有已核对产出的任务，作业时间就此收口。只登记了开工、没补停工时间的片段
        // 不补的话，任务卡片显示「已停止」但开工/停工记录里结束时间仍是「未登记」，对不上；
        // 这里用核对时间补齐，与任务卡片状态保持一致。
        closeOpenExecutionsForReviewedTasks(workshopId, actualDate);
        ProductionRepository.DayStatusRow refresh = repo.findDayStatus(workshopId, actualDate);
        repo.confirmDay(workshopId, actualDate, refresh.sourceRevision(), operatorName,
                StockService.now(), refresh.version());
        ProductionRepository.DayStatusRow after = repo.findDayStatus(workshopId, actualDate);

        BigDecimal dayQualified = repo.workshopDayQualifiedTon(workshopId, actualDate);
        BigDecimal dayPending = repo.workshopDayPendingTon(workshopId, actualDate);
        BigDecimal dayRejected = rejectedTon(workshopId, actualDate);
        // 相对上一次核定的增减：第一次核定时为本次核定值，之后为重新核对推动的差额。
        BigDecimal changedTon = previousReviewed == null
                ? dayQualified : dayQualified.subtract(previousReviewed);
        ProductionRepository.ReviewLogRow reviewLog = repo.insertReviewLog(workshopId, actualDate,
                after.sourceRevision(), postedCount, dayQualified, dayPending, dayRejected,
                changedTon, operatorName, after.confirmedAt(),
                String.valueOf(body.get("requestId")));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("workshopId", ProductionTypes.id(workshopId));
        data.put("actualDate", actualDate.toString());
        data.put("version", after.version());
        data.put("sourceRevision", after.sourceRevision());
        data.put("confirmedSourceRevision", after.confirmedSourceRevision());
        data.put("recordsComplete", after.recordsComplete());
        data.put("confirmedBy", after.confirmedBy());
        data.put("confirmedAt", ProductionTypes.time(after.confirmedAt()));
        data.put("reviewedOutputs", postedCount);
        data.put("knownQualifiedQuantityTon", ProductionTypes.ton(dayQualified));
        data.put("pendingQualifiedQuantityTon", ProductionTypes.ton(dayPending));
        // 确认即代表核对完成：把核对后的不合格回库量与产出库存一并返回，库存已按核对后数值同步。
        data.put("rejectedQuantityTon", ProductionTypes.ton(dayRejected));
        data.put("inventory", inventorySnapshot(workshopId, actualDate));
        data.put("blockingItems", List.of());
        data.put("missingItems", costMissingItems(workshopId, actualDate));
        data.put("reviewLog", reviewLog(reviewLog));
        data.put("reviewHistory", repo.reviewLogs(workshopId, actualDate, 20).stream()
                .map(this::reviewLog).toList());
        return data;
    }

    /**
     * 核对即定稿：把「有已核对产出、但开工片段还没填停工时间」的任务收口。
     *
     * <p>只补该车间当天有已核对产出的任务，停工期取核对时刻（不早于开工时间），
     * 与任务卡片「已停止」的判定口径一致；不会碰其他车间/日期的片段。</p>
     */
    private void closeOpenExecutionsForReviewedTasks(long workshopId, LocalDate actualDate) {
        List<Long> taskIds = jdbc.query("""
                SELECT DISTINCT o.task_id FROM p2_output_record o
                WHERE o.workshop_id = ? AND o.actual_date = ?
                  AND o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                  AND o.review_state = 'CONFIRMED' AND o.task_id IS NOT NULL
                """, (rs, n) -> rs.getLong(1), workshopId, Date.valueOf(actualDate));
        if (taskIds.isEmpty()) {
            return;
        }
        java.time.LocalDateTime reviewedAt = StockService.now();
        for (Long taskId : taskIds) {
            // 每个未停工片段各自收口：开工晚于核对时刻的（如提前登记的未来片段）顺延一分钟，避免停早于开。
            jdbc.update("""
                    UPDATE p2_output_record
                    SET stopped_at = CASE
                            WHEN started_at IS NULL OR started_at <= ? THEN ?
                            ELSE DATE_ADD(started_at, INTERVAL 1 MINUTE) END,
                        version = version + 1
                    WHERE task_id = ? AND record_type = 'EXECUTION'
                      AND started_at IS NOT NULL AND stopped_at IS NULL AND voided_at IS NULL
                    """, reviewedAt, reviewedAt, taskId);
        }
    }

    private Map<String, Object> reviewLog(ProductionRepository.ReviewLogRow row) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("sequenceNo", row.sequenceNo());
        item.put("reviewedOutputs", row.reviewedOutputs());
        item.put("qualifiedQuantityTon", ProductionTypes.ton(row.qualifiedTon()));
        item.put("pendingQuantityTon", ProductionTypes.ton(row.pendingTon()));
        item.put("rejectedQuantityTon", ProductionTypes.ton(row.rejectedTon()));
        item.put("changedQuantityTon", ProductionTypes.ton(row.changedTon()));
        item.put("sourceRevision", row.sourceRevision());
        item.put("reviewedBy", row.reviewedBy());
        item.put("reviewedAt", ProductionTypes.time(row.reviewedAt()));
        return item;
    }

    /**
     * 核对确认：把车间当日「待核对」的产量记录正式入账。
     *
     * <p>会议口径：只有核对确认后才更新库存与计划完成量。这里逐条写成品入库流水，
     * 并按「投入量 − 合格产量」自动算出不合格量、入回对应的原材料库存
     * （车间一入铜板、车间二入铜杆），最后把记录置为已核对。</p>
     */
    private int postPendingOutputs(long workshopId, LocalDate actualDate, String operatorName) {
        List<ProductionRepository.OutputRow> pending = repo.lockPendingOutputs(workshopId, actualDate);
        if (pending.isEmpty()) {
            return 0;
        }
        // 同一任务/补产组当天可能有多条称重：不合格量按合格量占比分摊，最后一条吸收尾差。
        Map<String, List<ProductionRepository.OutputRow>> byKey = new LinkedHashMap<>();
        for (ProductionRepository.OutputRow row : pending) {
            byKey.computeIfAbsent(inputKey(row), key -> new ArrayList<>()).add(row);
        }
        int posted = 0;
        // 补产归属：本次核对确认里如果有「补产任务」（带 source_task_id）的产出，
        // 入库后把这些补产事实整体改挂到原任务（见 rebindReplenishedTasks）。
        java.util.Set<Long> replenishedTaskIds = new java.util.LinkedHashSet<>();
        for (Map.Entry<String, List<ProductionRepository.OutputRow>> entry : byKey.entrySet()) {
            List<ProductionRepository.OutputRow> rows = entry.getValue();
            ProductionRepository.OutputRow first = rows.get(0);
            BigDecimal inputTon = inputTon(first, actualDate);
            BigDecimal qualifiedTotal = keyQualifiedTon(first, actualDate);
            // 同一天已经核对过的产出已经把不合格品回过库：应回库总量按「投入 − 全部合格」重算，
            // 只补差额。不减这一块，第二次核对新称重时会把整天的回库量再算一遍，原料库存凭空多出一批；
            // 反过来，后来多称了合格量、使应回库量变小时，多回的那部分要冲销，否则同样账实不符。
            BigDecimal alreadyRejected = alreadyPostedRejected(first, actualDate);
            BigDecimal target = inputTon.subtract(qualifiedTotal).max(BigDecimal.ZERO)
                    .setScale(3, RoundingMode.HALF_UP);
            BigDecimal rejectedTotal = target.subtract(alreadyRejected);
            if (rejectedTotal.compareTo(BigDecimal.ZERO) < 0) {
                clawBackRejected(first, actualDate, rejectedTotal.negate(), operatorName);
                rejectedTotal = BigDecimal.ZERO.setScale(3);
            }
            BigDecimal allocated = BigDecimal.ZERO;
            for (int index = 0; index < rows.size(); index++) {
                ProductionRepository.OutputRow row = rows.get(index);
                BigDecimal qualified = row.qualifiedTon() == null
                        ? BigDecimal.ZERO.setScale(3) : row.qualifiedTon();
                BigDecimal rejected;
                if (index == rows.size() - 1) {
                    rejected = rejectedTotal.subtract(allocated).max(BigDecimal.ZERO);
                } else if (qualifiedTotal.compareTo(BigDecimal.ZERO) > 0) {
                    rejected = rejectedTotal.multiply(qualified)
                            .divide(qualifiedTotal, 3, RoundingMode.DOWN);
                    allocated = allocated.add(rejected);
                } else {
                    rejected = BigDecimal.ZERO.setScale(3);
                }
                postOne(row, actualDate, qualified, rejected, inputTon, operatorName);
                posted++;
                if (row.taskId() != null && repo.sourceTaskIdOf(row.taskId()) != null) {
                    replenishedTaskIds.add(row.taskId());
                }
            }
        }
        rebindReplenishedTasks(replenishedTaskIds, operatorName);
        return posted;
    }

    /**
     * 补产闭环：补产任务的产出入库后，把它的事实（产出、投料、开工、库存流水）
     * 整体改挂到被补的原任务上，原任务欠产随之归零、卡片上「补产」按钮消失，
     * 再把已空的补产任务删掉（写变更日志留痕）。
     *
     * <p>目的：系统原本没有「补产任务 → 原任务」的关联，补产入库后原任务仍显示欠产，
     * 容易重复补产。这里按补产任务记录的 source_task_id 自动核销。</p>
     */
    private void rebindReplenishedTasks(java.util.Set<Long> replenishedTaskIds, String operatorName) {
        for (Long replenishedTaskId : replenishedTaskIds) {
            Long sourceTaskId = repo.sourceTaskIdOf(replenishedTaskId);
            if (sourceTaskId == null) {
                continue;
            }
            ProductionRepository.TaskRow source = repo.findTask(sourceTaskId);
            ProductionRepository.TaskRow replenish = repo.findTask(replenishedTaskId);
            if (source == null || replenish == null || source.workshopId() != replenish.workshopId()) {
                continue;
            }
            // 1) 产出、投料、铜杆交接、库存流水全部改挂到原任务（开工记录存在 output_record 里同表改）。
            //    铜杆交接也外键指向任务：漏改它，第 2 步删补产空壳任务会撞外键约束，整次核对回滚。
            jdbc.update("UPDATE p2_output_record SET task_id = ? WHERE task_id = ?",
                    sourceTaskId, replenishedTaskId);
            jdbc.update("UPDATE p2_plate_input SET task_id = ? WHERE task_id = ?",
                    sourceTaskId, replenishedTaskId);
            jdbc.update("UPDATE p2_rod_handover SET task_id = ? WHERE task_id = ?",
                    sourceTaskId, replenishedTaskId);
            jdbc.update("UPDATE p2_stock_movement SET task_id = ? WHERE task_id = ?",
                    sourceTaskId, replenishedTaskId);
            // 2) 删空壳补产任务（产出/投料/流水已全部归到原任务）
            jdbc.update("DELETE FROM p2_plan_task WHERE task_id = ? AND origin = 'UNPLANNED' AND plan_id IS NULL",
                    replenishedTaskId);
            // 3) 原任务版本推进
            repo.bumpTaskVersion(sourceTaskId);
            // 4) 留痕：哪条补产任务被核销进了哪条原任务
            // 变更日志约束要求 before/after 至少有一个非空，这里把「并入原任务」写入 after_value
            jdbc.update("INSERT INTO p2_change_log "
                    + "(object_type, object_id, action, before_value, after_value, reason, operator_name, recorded_at) "
                    + "VALUES ('P2_PLAN_TASK', ?, 'REBIND', NULL, CAST(? AS JSON), ?, ?, ?)",
                    String.valueOf(replenishedTaskId),
                    "{\"mergedIntoTaskId\":\"" + sourceTaskId + "\"}",
                    "补产任务 " + replenishedTaskId + " 的产出入库后并入原任务 " + sourceTaskId + "，原任务差额核销",
                    operatorName, StockService.now());
        }
    }

    private void postOne(ProductionRepository.OutputRow row, LocalDate actualDate,
                         BigDecimal qualified, BigDecimal rejected, BigDecimal inputTon,
                         String operatorName) {
        Long qualifiedMovementId = null;
        if (qualified.compareTo(BigDecimal.ZERO) > 0) {
            qualifiedMovementId = stock.postMovement(row.materialId(), "PRODUCTION_RECEIPT", null,
                    row.taskId(), row.recordType(), "REVIEW:" + row.outputId(), 1,
                    "REVIEW:" + row.outputId(), actualDate, qualified, operatorName,
                    "核对确认入库", null).movementId();
        }
        Long rejectedMovementId = null;
        if (rejected.compareTo(BigDecimal.ZERO) > 0) {
            long inputMaterialId = row.materialId() == materialIdByCode("COPPER-ROD-PHI8")
                    ? materialIdByCode("COPPER-PLATE") : materialIdByCode("COPPER-ROD-PHI8");
            rejectedMovementId = stock.postMovement(inputMaterialId, "REJECT_RETURN", null,
                    row.taskId(), "REJECT_RETURN", "REVIEW:" + row.outputId(), 1,
                    "REVIEW:" + row.outputId(), actualDate, rejected, operatorName,
                    "不合格品回炉作原料（核对确认）", null).movementId();
        }
        // 条件更新必须命中一行：命中 0 行说明这条产出已被别人核对过（或已作废），
        // 此时若继续写归属与承诺，就会把同一批产量重复记到订单上。
        int updated = jdbc.update("""
                UPDATE p2_output_record
                SET movement_id = ?, rejected_movement_id = ?, rejected_quantity_ton = ?,
                    input_quantity_ton = ?, review_state = 'CONFIRMED', reviewed_by = ?,
                    reviewed_at = ?, version = version + 1
                WHERE output_id = ? AND review_state = 'PENDING'
                """, qualifiedMovementId, rejectedMovementId, rejected, inputTon, operatorName,
                StockService.now(), row.outputId());
        if (updated != 1) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "该条产出已被核对或已作废，请刷新后重试。");
        }
        if (row.materialId() != null && row.materialId() != materialIdByCode("COPPER-ROD-PHI8")
                && qualified.compareTo(BigDecimal.ZERO) > 0) {
            allocatePendingWireAllocations(row, qualified, operatorName);
        }
        if (row.taskId() != null && qualified.compareTo(BigDecimal.ZERO) > 0) {
            allocateDirectOutputOrder(row, qualified, operatorName);
            BigDecimal fulfilled = BigDecimal.ZERO;
            for (StockService.CommitmentRow commitment : stock.lockCommitmentsBySourceTask(row.taskId())) {
                fulfilled = fulfilled.add(stock.fulfillCommitment(commitment, qualified.subtract(fulfilled)));
                if (fulfilled.compareTo(qualified) >= 0) {
                    break;
                }
            }
        }
    }

    /**
     * 铜杆产出核对通过后占用订单余量：写库存预留与成品归属。
     *
     * <p>这一步原先在称重时执行，改为核对确认时执行。未确认的产出还没进库存，
     * 也就不应先占用订单余量，否则订单账面会早于实物入账；顺带避免了
     * 「称重后又作废」需要回滚订单占用的麻烦。</p>
     */
    private void allocateDirectOutputOrder(ProductionRepository.OutputRow row, BigDecimal qualified,
                                           String operatorName) {
        ProductionRepository.TaskOrderRow directRod = repo.taskOrders(row.taskId()).stream()
                .filter(link -> "ROD_OUTPUT".equals(link.quantityKind()))
                .findFirst().orElse(null);
        if (directRod == null) {
            return;
        }
        ProductionRepository.OrderRow order = repo.lockOrder(directRod.orderId());
        if (order == null || !"PENDING".equals(order.deliveryResult())) {
            return;
        }
        BigDecimal allocated = qualified.min(repo.orderRemainingTon(order));
        if (allocated.signum() <= 0) {
            return;
        }
        jdbc.update("""
                INSERT INTO p2_stock_reservation(material_id,order_id,task_id,source_type,source_id,reserved_quantity_ton)
                VALUES(?,?,?,'DIRECT_OUTPUT',?,?)
                """, row.materialId(), order.orderId(), row.taskId(),
                "ROD_OUTPUT:" + row.outputId(), allocated);
        long reservation = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("""
                INSERT INTO p2_finished_allocation(order_id,material_id,output_id,reservation_id,source_type,
                    original_quantity_ton,allocated_quantity_ton,operator_name)
                VALUES(?,?,?,?,'DIRECT_OUTPUT',?,?,?)
                """, order.orderId(), row.materialId(), row.outputId(), reservation,
                allocated, allocated, operatorName);
    }

    /** 核对铜丝称重时按称重阶段保存的意图写订单归属，并受订单剩余量限制。 */
    private void allocatePendingWireAllocations(ProductionRepository.OutputRow row,
                                                BigDecimal qualified, String operatorName) {
        if (row.allocationReferences() == null || row.allocationReferences().isBlank()) {
            return;
        }
        try {
            var nodes = cn.copper.phase2.common.Json.MAPPER.readTree(row.allocationReferences());
            BigDecimal total = BigDecimal.ZERO;
            for (var node : nodes) {
                long orderId = Long.parseLong(node.path("orderId").asText());
                long taskId = Long.parseLong(node.path("taskId").asText());
                BigDecimal requested = new BigDecimal(node.path("quantityTon").asText());
                ProductionRepository.OrderRow order = repo.lockOrder(orderId);
                if (order == null || !"PENDING".equals(order.deliveryResult())
                        || order.wireMaterialId() != row.materialId()) {
                    continue;
                }
                BigDecimal applied = requested.min(repo.orderRemainingTon(order))
                        .min(qualified.subtract(total).max(BigDecimal.ZERO));
                if (applied.signum() <= 0) {
                    continue;
                }
                jdbc.update("""
                        INSERT INTO p2_stock_reservation
                            (material_id, order_id, task_id, source_type, source_id, reserved_quantity_ton)
                        VALUES (?, ?, ?, 'DIRECT_OUTPUT', ?, ?)
                        """, row.materialId(), orderId, taskId, "WIRE_OUTPUT:" + row.outputId(), applied);
                long reservation = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                jdbc.update("""
                        INSERT INTO p2_finished_allocation
                            (order_id, material_id, output_id, reservation_id, source_type,
                             original_quantity_ton, allocated_quantity_ton, operator_name)
                        VALUES (?, ?, ?, ?, 'DIRECT_OUTPUT', ?, ?, ?)
                        """, orderId, row.materialId(), row.outputId(), reservation,
                        applied, applied, operatorName);
                total = total.add(applied);
            }
        } catch (Exception error) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR,
                    "待核对归属意图格式错误，无法完成订单归属。");
        }
    }

    /**
     * 重新核对后应回库的不合格量变小时，冲销多回的部分：从最近一条已核对产出往前扣，
     * 并对原回库流水写负数更正，保证「不合格量 = 投入 − 合格」在重新核对后仍然成立。
     */
    private void clawBackRejected(ProductionRepository.OutputRow row, LocalDate actualDate,
                                  BigDecimal amount, String operatorName) {
        boolean shared = row.taskId() == null && row.groupId() == null;
        String owner = row.taskId() != null ? "task_id" : "production_group_id";
        Object ownerValue = row.taskId() != null ? row.taskId() : row.groupId();
        long inputMaterialId = row.materialId() != null
                && row.materialId() == materialIdByCode("COPPER-ROD-PHI8")
                ? materialIdByCode("COPPER-PLATE") : materialIdByCode("COPPER-ROD-PHI8");
        record Posted(long outputId, BigDecimal rejected, Long movementId) {
        }
        List<Object> args = new ArrayList<>();
        String scope = shared ? sharedOutputScope("o", sharedTaskIds(row), args) : "o." + owner + " = ?";
        if (!shared) {
            args.add(ownerValue);
        }
        args.add(Date.valueOf(actualDate));
        List<Posted> rows = jdbc.query("SELECT o.output_id, o.rejected_quantity_ton, o.rejected_movement_id"
                        + " FROM p2_output_record o WHERE " + scope
                        + " AND o.actual_date = ? AND o.voided_at IS NULL"
                        + " AND o.record_type = 'QUALIFIED_OUTPUT' AND o.review_state = 'CONFIRMED'"
                        + " ORDER BY o.output_id DESC",
                (rs, n) -> new Posted(rs.getLong(1), rs.getBigDecimal(2) == null
                        ? BigDecimal.ZERO.setScale(3) : rs.getBigDecimal(2),
                        rs.getObject(3, Long.class)), args.toArray());
        BigDecimal left = amount;
        for (Posted posted : rows) {
            if (left.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
            BigDecimal take = posted.rejected().min(left);
            if (take.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            jdbc.update("UPDATE p2_output_record SET rejected_quantity_ton = ? WHERE output_id = ?",
                    posted.rejected().subtract(take), posted.outputId());
            if (posted.movementId() != null) {
                // 冲销要指向真正被扣的那条产出：跨界扣减时 first 未必是它。
                String sourceId = "REVIEW:" + posted.outputId();
                stock.postMovement(inputMaterialId, "CORRECTION", null, row.taskId(),
                        "REJECT_CORRECTION", sourceId, nextCorrectionLine(sourceId),
                        sourceId, actualDate, take.negate(), operatorName,
                        "重新核对后不合格量减少，冲销多回库部分", posted.movementId(), row.workshopId());
            }
            left = left.subtract(take);
        }
    }

    /**
     * 同一产出当天可能被冲销多次（每次多称一条合格量都可能把应回库量压小），
     * 流水行号按已用条数往后顺延，避开 (source_type, source_id, source_line_no) 唯一键。
     */
    private int nextCorrectionLine(String sourceId) {
        Integer used = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_stock_movement
                WHERE source_type = 'REJECT_CORRECTION' AND source_id = ?
                """, Integer.class, sourceId);
        return 2 + (used == null ? 0 : used);
    }

    private String inputKey(ProductionRepository.OutputRow row) {
        if (row.taskId() != null) {
            return "T" + row.taskId();
        }
        if (row.groupId() != null) {
            return "G" + row.groupId();
        }
        return "S:" + String.join(",", sharedTaskIds(row).stream().map(String::valueOf).toList());
    }

    private List<Long> sharedTaskIds(ProductionRepository.OutputRow row) {
        return repo.outputShares(row.outputId()).stream()
                .map(ProductionRepository.ShareRow::taskId).sorted().toList();
    }

    private String sharedOutputScope(String alias, List<Long> taskIds, List<Object> args) {
        if (taskIds.isEmpty()) {
            return "1 = 0";
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(taskIds.size(), "?"));
        args.addAll(taskIds);
        args.add(taskIds.size());
        return alias + ".output_id IN (SELECT s.output_id FROM p2_output_task_share s"
                + " WHERE s.task_id IN (" + placeholders + ") GROUP BY s.output_id HAVING COUNT(*) = ?)";
    }

    /** 投入量：车间一取铜板投料、车间二取铜杆领用量（同一任务/补产组当天合计）。 */
    private BigDecimal inputTon(ProductionRepository.OutputRow row, LocalDate actualDate) {
        boolean rodOutput = row.materialId() != null
                && row.materialId() == materialIdByCode("COPPER-ROD-PHI8");
        String table = rodOutput ? "p2_plate_input" : "p2_rod_handover";
        String quantity = rodOutput ? "input_quantity_ton"
                : "COALESCE(received_quantity_ton, sent_quantity_ton)";
        String dateColumn = rodOutput ? "actual_date" : "DATE(sent_at)";
        if (row.taskId() == null && row.groupId() == null) {
            List<Long> taskIds = sharedTaskIds(row);
            if (taskIds.isEmpty()) {
                return BigDecimal.ZERO;
            }
            String placeholders = String.join(",", java.util.Collections.nCopies(taskIds.size(), "?"));
            List<Object> args = new ArrayList<>(taskIds);
            args.add(Date.valueOf(actualDate));
            BigDecimal total = jdbc.queryForObject("SELECT COALESCE(SUM(" + quantity + "), 0) FROM "
                            + table + " WHERE task_id IN (" + placeholders + ") AND " + dateColumn + " = ?",
                    BigDecimal.class, args.toArray());
            return total == null ? BigDecimal.ZERO : total;
        }
        String owner = row.taskId() != null ? "task_id" : "production_group_id";
        Object ownerValue = row.taskId() != null ? row.taskId() : row.groupId();
        BigDecimal total = jdbc.queryForObject("SELECT COALESCE(SUM(" + quantity + "), 0) FROM "
                        + table + " WHERE " + owner + " = ? AND " + dateColumn + " = ?",
                BigDecimal.class, ownerValue, Date.valueOf(actualDate));
        return total == null ? BigDecimal.ZERO : total;
    }

    /** 同一任务/补产组当天已经核对入账的不合格回库量。 */
    private BigDecimal alreadyPostedRejected(ProductionRepository.OutputRow row, LocalDate actualDate) {
        if (row.taskId() == null && row.groupId() == null) {
            List<Object> args = new ArrayList<>();
            String scope = sharedOutputScope("o", sharedTaskIds(row), args);
            args.add(Date.valueOf(actualDate));
            BigDecimal total = jdbc.queryForObject("SELECT COALESCE(SUM(o.rejected_quantity_ton), 0)"
                    + " FROM p2_output_record o WHERE " + scope
                    + " AND o.actual_date = ? AND o.voided_at IS NULL"
                    + " AND o.record_type = 'QUALIFIED_OUTPUT' AND o.review_state = 'CONFIRMED'",
                    BigDecimal.class, args.toArray());
            return total == null ? BigDecimal.ZERO.setScale(3) : total;
        }
        String owner = row.taskId() != null ? "task_id" : "production_group_id";
        Object ownerValue = row.taskId() != null ? row.taskId() : row.groupId();
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(rejected_quantity_ton), 0) FROM p2_output_record
                WHERE""" + " " + owner + " = ? AND actual_date = ? AND voided_at IS NULL"
                        + " AND record_type = 'QUALIFIED_OUTPUT' AND review_state = 'CONFIRMED'",
                BigDecimal.class, ownerValue, Date.valueOf(actualDate));
        return total == null ? BigDecimal.ZERO.setScale(3) : total;
    }

    /** 同一任务/补产组当天的合格产量合计（含待核对与已核对）。 */
    private BigDecimal keyQualifiedTon(ProductionRepository.OutputRow row, LocalDate actualDate) {
        if (row.taskId() == null && row.groupId() == null) {
            List<Object> args = new ArrayList<>();
            String scope = sharedOutputScope("o", sharedTaskIds(row), args);
            args.add(Date.valueOf(actualDate));
            BigDecimal total = jdbc.queryForObject("SELECT COALESCE(SUM(o.qualified_quantity_ton), 0)"
                    + " FROM p2_output_record o WHERE " + scope
                    + " AND o.actual_date = ? AND o.voided_at IS NULL"
                    + " AND o.record_type = 'QUALIFIED_OUTPUT'", BigDecimal.class, args.toArray());
            return total == null ? BigDecimal.ZERO : total;
        }
        String owner = row.taskId() != null ? "task_id" : "production_group_id";
        Object ownerValue = row.taskId() != null ? row.taskId() : row.groupId();
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(qualified_quantity_ton), 0) FROM p2_output_record
                WHERE """ + " " + owner + " = ? AND actual_date = ? AND voided_at IS NULL"
                        + " AND record_type = 'QUALIFIED_OUTPUT'",
                BigDecimal.class, ownerValue, Date.valueOf(actualDate));
        return total == null ? BigDecimal.ZERO : total;
    }

    /** 已核对产出更正后，按整个任务/合并任务集合的守恒式重算该条应承担的不合格量。 */
    BigDecimal rejectedTonForConfirmedOutput(ProductionRepository.OutputRow row) {
        BigDecimal target = inputTon(row, row.actualDate())
                .subtract(keyQualifiedTon(row, row.actualDate())).max(BigDecimal.ZERO)
                .setScale(3, RoundingMode.HALF_UP);
        BigDecimal oldRejected = row.rejectedTon() == null ? BigDecimal.ZERO.setScale(3) : row.rejectedTon();
        BigDecimal others = alreadyPostedRejected(row, row.actualDate()).subtract(oldRejected)
                .max(BigDecimal.ZERO);
        return target.subtract(others).max(BigDecimal.ZERO).setScale(3, RoundingMode.HALF_UP);
    }

    /** 预计不合格量：待核对记录按「投入 − 合格」算出的量，供核对人员确认前查看。 */
    private BigDecimal expectedRejectedTon(long workshopId, LocalDate actualDate) {
        BigDecimal total = BigDecimal.ZERO.setScale(3);
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (ProductionRepository.OutputRow row : repo.pendingOutputs(workshopId, actualDate)) {
            if (!seen.add(inputKey(row))) {
                continue;
            }
            BigDecimal inputTon = inputTon(row, actualDate);
            BigDecimal qualified = keyQualifiedTon(row, actualDate);
            // 已核对的部分已经回过库，预计值只算还没入账的那部分。
            BigDecimal expected = inputTon.subtract(qualified).max(BigDecimal.ZERO)
                    .subtract(alreadyPostedRejected(row, actualDate));
            total = total.add(expected.max(BigDecimal.ZERO));
        }
        return total;
    }

    /** 当日不合格回库量：不合格品按原料入回库存的数量合计。 */
    private BigDecimal rejectedTon(long workshopId, LocalDate actualDate) {
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(rejected_quantity_ton), 0) FROM p2_output_record
                WHERE workshop_id = ? AND actual_date = ? AND voided_at IS NULL
                """, BigDecimal.class, workshopId, Date.valueOf(actualDate));
        return total == null ? BigDecimal.ZERO.setScale(3) : total;
    }

    /** 当日产出物料的库存快照：核对确认后页面直接显示核对后的库存。 */
    private List<Map<String, Object>> inventorySnapshot(long workshopId, LocalDate actualDate) {
        return jdbc.query("""
                SELECT DISTINCT o.material_id, m.material_name, m.material_code,
                       b.physical_quantity_ton
                FROM p2_output_record o
                JOIN p2_material m ON m.material_id = o.material_id
                JOIN p2_stock_balance b ON b.material_id = o.material_id
                WHERE o.workshop_id = ? AND o.actual_date = ? AND o.voided_at IS NULL
                  AND o.record_type = 'QUALIFIED_OUTPUT'
                ORDER BY o.material_id
                """, (rs, n) -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("materialId", ProductionTypes.id(rs.getLong("material_id")));
            item.put("materialCode", rs.getString("material_code"));
            item.put("materialName", rs.getString("material_name"));
            item.put("physicalTon", ProductionTypes.ton(rs.getBigDecimal("physical_quantity_ton")));
            return item;
        }, workshopId, Date.valueOf(actualDate));
    }

    private long materialIdByCode(String code) {
        Long id = repo.materialIdByCode(code);
        if (id == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "物料字典缺少 " + code + "。");
        }
        return id;
    }

    private long requiredLong(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            throw BusinessException.invalid(key, "该项为必填的版本号。");
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException error) {
            throw BusinessException.invalid(key, "版本号必须是非负整数。");
        }
    }

    // 保留精度口径引用，避免误改。

    @SuppressWarnings("unused")
    private static BigDecimal scale3(BigDecimal value) {
        return value.setScale(3, RoundingMode.HALF_UP);
    }
}
