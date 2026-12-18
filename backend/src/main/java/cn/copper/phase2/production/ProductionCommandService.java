package cn.copper.phase2.production;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ErrorCode;
import cn.copper.phase2.common.IdempotencyService;
import cn.copper.phase2.common.Json;
import cn.copper.phase2.common.ChangeLogModels.ChangeLogWrite;
import cn.copper.phase2.common.ChangeLogRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 生产记录命令侧：S2-R05–R17。全部命令经统一幂等执行器；
 * 事实、库存流水、预留、归属与日状态失效在同一事务提交。
 */
@Service
public class ProductionCommandService {

    /** 提示里展示"几号几点"的格式。 */
    private static final DateTimeFormatter TIME_LABEL = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    private final JdbcTemplate jdbc;
    private final ProductionRepository repo;
    private final StockService stock;
    private final IdempotencyService idempotency;
    private final ChangeLogRepository changeLogs;
    private final ProductionQueryService queries;
    private final DayStatusService dayStatus;

    public ProductionCommandService(JdbcTemplate jdbc, ProductionRepository repo, StockService stock,
                                    IdempotencyService idempotency, ChangeLogRepository changeLogs,
                                    ProductionQueryService queries, DayStatusService dayStatus) {
        this.jdbc = jdbc;
        this.repo = repo;
        this.stock = stock;
        this.idempotency = idempotency;
        this.changeLogs = changeLogs;
        this.queries = queries;
        this.dayStatus = dayStatus;
    }

    // ---------------------------------------------------------------- 公共校验

    private void requireNotFuture(LocalDate actualDate) {
        if (actualDate.isAfter(LocalDate.now(ProductionTypes.ZONE))) {
            throw BusinessException.invalid("actualDate", "尚未发生的实际不能登记。");
        }
    }

    /**
     * 实际日不得早于计划日：计划日在未来的任务，不能现在就登记它已经发生了。
     * 否则会出现「明天/后天的任务今天就在称重入库」，计划日与实际日对不上，看板和演示口径都乱。
     * 刚建完计划外任务再马上登记时，任务行与登记行在同一批输入里，需要前端重新拉取任务版本后再提交。
     */
    private void requireNotBeforePlanned(LocalDate actualDate, ProductionRepository.TaskRow task) {
        if (task != null && task.productionDate() != null
                && actualDate.isBefore(task.productionDate())) {
            throw BusinessException.invalid("actualDate",
                    "实际日期不能早于任务计划日 " + task.productionDate() + "。");
        }
    }

    /** 按任务 ID 查计划日；记录行只存 taskId，更正时用。 */
    private void requireDateNotBeforeTaskPlan(LocalDate actualDate, Long taskId) {
        if (taskId == null || actualDate == null) {
            return;
        }
        ProductionRepository.TaskRow task = repo.findTask(taskId);
        if (task == null) {
            return;
        }
        requireNotBeforePlanned(actualDate, task);
    }

    private void requireOperator(String operatorName) {
        if (operatorName == null || operatorName.isBlank()) {
            throw BusinessException.invalid("operatorName", "实际经办人为必填项。");
        }
    }

    private void requireReason(String reason, String what) {
        if (reason == null || reason.isBlank()) {
            throw BusinessException.invalid("reason", what + "必须填写原因。");
        }
    }

    private void requireRequestId(String requestId) {
        if (requestId == null || requestId.isBlank()) {
            throw BusinessException.invalid("requestId", "请求编号为必填项。");
        }
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Json.MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("引用集合无法序列化。");
        }
    }

    // ---------------------------------------------------------------- R05/R06 实际起止

    public Map<String, Object> recordExecution(Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_EXECUTION_RECORD", body,
                Map.class, () -> recordExecutionTx(body));
    }

    private Map<String, Object> recordExecutionTx(Map<String, Object> body) {
        long taskId = requireId(body, "taskId");
        ProductionRepository.TaskRow task = repo.lockTask(taskId);
        if (task == null) {
            throw BusinessException.notFound("任务不存在或已失效。");
        }
        stock.checkVersion(requireVersion(body, "expectedVersion"), task.version(), "任务版本");
        LocalDate actualDate = ProductionTypes.parseDate("actualDate", str(body, "actualDate"), true);
        requireNotFuture(actualDate);
        requireNotBeforePlanned(actualDate, task);
        LocalDateTime startedAt = ProductionTypes.toDbTime(
                ProductionTypes.parseTime("startedAt", str(body, "startedAt"), false));
        LocalDateTime stoppedAt = ProductionTypes.toDbTime(
                ProductionTypes.parseTime("stoppedAt", str(body, "stoppedAt"), false));
        if (startedAt == null && stoppedAt == null) {
            throw BusinessException.invalid("startedAt", "起止时间至少登记一项。");
        }
        if (startedAt != null && stoppedAt != null && stoppedAt.isBefore(startedAt)) {
            throw BusinessException.invalid("stoppedAt", "结束时间不得早于开始时间。");
        }
        if ("COMPLETED".equals(task.status())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "任务已登记结束，不能再补充执行片段。");
        }
        // 只登记停工时间：补到该任务还没填停工的片段上，形成完整一段，不另起一条。
        if (startedAt == null) {
            Long closedId = closeOpenExecution(taskId, stoppedAt);
            if (closedId == null) {
                throw BusinessException.invalid("startedAt",
                        "没有找到这条任务尚未停工的开工登记，请先登记开工时间。");
            }
            repo.bumpTaskVersion(taskId);
            repo.bumpDayRevision(task.workshopId(), actualDate);
            return executionResult(closedId, task.workshopId());
        }
        // 已有"开了工还没停工"的片段时，不允许再登记新片段：一天可以有多段作业，
        // 但不能同时有两段在跑，否则时间线会出现两个"还没填停工"。
        LocalDateTime openingStart = openExecutionStart(taskId);
        if (openingStart != null) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, String.format(
                    "该任务已有未填停工的开工时间（%s），请先补填停工时间，再登记下一段。",
                    openingStart.format(TIME_LABEL)));
        }
        jdbc.update("""
                INSERT INTO p2_output_record
                    (record_type, workshop_id, task_id, actual_date, started_at, stopped_at,
                     reason, operator_name)
                VALUES ('EXECUTION', ?, ?, ?, ?, ?, ?, ?)
                """, task.workshopId(), taskId, Date.valueOf(actualDate), startedAt, stoppedAt,
                str(body, "notes"), str(body, "operatorName"));
        long recordId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        repo.bumpTaskVersion(taskId);
        repo.bumpDayRevision(task.workshopId(), actualDate);
        return executionResult(recordId, task.workshopId());
    }

    /**
     * 把停工时间补到该任务尚未填停工的作业片段上；没有可补的片段返回 null。
     * 同一天的开工、停工应该是一段完整作业，不是两条各自缺一半的记录。
     */
    private Long closeOpenExecution(long taskId, LocalDateTime stoppedAt) {
        record Open(long outputId, LocalDateTime startedAt) {}
        List<Open> open = jdbc.query("""
                SELECT output_id, started_at FROM p2_output_record
                WHERE task_id = ? AND record_type = 'EXECUTION'
                  AND started_at IS NOT NULL AND stopped_at IS NULL AND voided_at IS NULL
                ORDER BY started_at DESC
                """, (rs, n) -> new Open(rs.getLong("output_id"),
                rs.getTimestamp("started_at").toLocalDateTime()), taskId);
        if (open.isEmpty()) {
            return null;
        }
        if (open.get(0).startedAt().isAfter(stoppedAt)) {
            throw BusinessException.invalid("stoppedAt", "停工时间不能早于开工时间。");
        }
        jdbc.update("""
                UPDATE p2_output_record SET stopped_at = ?, version = version + 1
                WHERE output_id = ?
                """, stoppedAt, open.get(0).outputId());
        return open.get(0).outputId();
    }

    /**
     * 结束任务时收口：把该任务所有「开工了还没填停工」的片段一次性补上同一个停工时间。
     *
     * <p>以前结束任务只补最近一段（{@link #closeOpenExecution}），若历史数据里还有别的
     * 未停工片段，任务结束后它们仍挂在「进行中」，页面就会「已结束却还显示进行中」。
     * 结束即定稿，这些遗留片段按结束时的停工时间收口；返回补了几段。</p>
     */
    private int closeAllOpenExecutions(long taskId, LocalDateTime stoppedAt) {
        List<Long> openIds = jdbc.query("""
                SELECT output_id FROM p2_output_record
                WHERE task_id = ? AND record_type = 'EXECUTION'
                  AND started_at IS NOT NULL AND stopped_at IS NULL AND voided_at IS NULL
                """, (rs, n) -> rs.getLong(1), taskId);
        if (openIds.isEmpty()) {
            return 0;
        }
        jdbc.update("""
                UPDATE p2_output_record SET stopped_at = ?, version = version + 1
                WHERE task_id = ? AND record_type = 'EXECUTION'
                  AND started_at IS NOT NULL AND stopped_at IS NULL AND voided_at IS NULL
                """, stoppedAt, taskId);
        return openIds.size();
    }

    /** 该任务是否已有过开工/停工片段（含只登记停工时间的片段，不含作废）。 */
    private boolean hasAnyExecution(long taskId) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_output_record
                WHERE task_id = ? AND record_type = 'EXECUTION' AND voided_at IS NULL
                """, Long.class, taskId);
        return count != null && count > 0;
    }

    /** 该任务当前是否有"开了工还没停工"的片段；有则返回其开工时间。 */
    private LocalDateTime openExecutionStart(long taskId) {
        return jdbc.query("""
                SELECT started_at FROM p2_output_record
                WHERE task_id = ? AND record_type = 'EXECUTION'
                  AND started_at IS NOT NULL AND stopped_at IS NULL AND voided_at IS NULL
                ORDER BY started_at DESC LIMIT 1
                """, (rs, n) -> rs.getTimestamp("started_at").toLocalDateTime(), taskId)
                .stream().findFirst().orElse(null);
    }

    private Map<String, Object> executionResult(long recordId, long workshopId) {
        ProductionRepository.OutputRow row = repo.findOutput(recordId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("recordId", ProductionTypes.id(recordId));
        data.put("version", row.version());
        data.put("actualDate", row.actualDate().toString());
        data.put("startedAt", ProductionTypes.time(row.startedAt()));
        data.put("stoppedAt", ProductionTypes.time(row.stoppedAt()));
        data.put("workshopId", ProductionTypes.id(workshopId));
        return data;
    }

    public Map<String, Object> correctExecution(long recordId, Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_EXECUTION_CORRECTION",
                targetedBody(body, "recordId", recordId), Map.class, () -> correctExecutionTx(recordId, body));
    }

    private Map<String, Object> correctExecutionTx(long recordId, Map<String, Object> body) {
        ProductionRepository.OutputRow row = repo.lockOutput(recordId);
        if (row == null || !ProductionTypes.ROW_EXECUTION.equals(row.recordType())) {
            throw BusinessException.notFound("执行记录不存在。");
        }
        stock.checkVersion(requireVersion(body, "expectedVersion"), row.version(), "执行记录版本");
        requireReason(str(body, "reason"), "更正执行记录");
        LocalDateTime startedAt = row.startedAt();
        LocalDateTime stoppedAt = row.stoppedAt();
        if (body.containsKey("startedAt")) {
            startedAt = ProductionTypes.toDbTime(
                    ProductionTypes.parseTime("startedAt", str(body, "startedAt"), false));
        }
        if (body.containsKey("stoppedAt")) {
            stoppedAt = ProductionTypes.toDbTime(
                    ProductionTypes.parseTime("stoppedAt", str(body, "stoppedAt"), false));
        }
        if (startedAt != null && stoppedAt != null && stoppedAt.isBefore(startedAt)) {
            throw BusinessException.invalid("stoppedAt", "结束时间不得早于开始时间。");
        }
        LocalDate newDate = row.actualDate();
        if (body.containsKey("actualDate")) {
            newDate = ProductionTypes.parseDate("actualDate", str(body, "actualDate"), true);
            requireNotFuture(newDate);
            requireDateNotBeforeTaskPlan(newDate, row.taskId());
        }
        jdbc.update("""
                UPDATE p2_output_record SET actual_date = ?, started_at = ?, stopped_at = ?,
                    version = version + 1 WHERE output_id = ?
                """, Date.valueOf(newDate), startedAt, stoppedAt, recordId);
        changeLogs.insert(new ChangeLogWrite("P2_OUTPUT_RECORD", String.valueOf(recordId), "UPDATE",
                snapshotOf(row), snapshotOf(repo.findOutput(recordId)), str(body, "reason"),
                str(body, "operatorName"), (int) row.version(), (int) (row.version() + 1),
                str(body, "requestId")));
        if (!newDate.equals(row.actualDate())) {
            repo.bumpDayRevision(row.workshopId(), row.actualDate());
            repo.bumpDayRevision(row.workshopId(), newDate);
        } else {
            repo.bumpDayRevision(row.workshopId(), newDate);
        }
        if (row.taskId() != null) {
            repo.bumpTaskVersion(row.taskId());
        }
        bumpGroupIfPresent(row.groupId());
        return executionResult(recordId, row.workshopId());
    }

    // ---------------------------------------------------------------- R07/R08 铜板投料

    public Map<String, Object> recordPlateInput(long taskId, Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_PLATE_INPUT",
                targetedBody(body, "taskId", taskId), Map.class, () -> recordPlateInputTx(taskId, body));
    }

    private Map<String, Object> recordPlateInputTx(long taskId, Map<String, Object> body) {
        ProductionRepository.TaskRow task = repo.lockTask(taskId);
        if (task == null) {
            throw BusinessException.notFound("任务不存在或已失效。");
        }
        stock.checkVersion(requireVersion(body, "expectedVersion"), task.version(), "任务版本");
        if (task.workshopId() != queries.workshopIdByCode("WS-ROD")) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "铜板投料只属于车间一（铜杆生产）。");
        }
        if ("COMPLETED".equals(task.status())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "任务已登记结束，不能再登记投料。");
        }
        LocalDate actualDate = ProductionTypes.parseDate("actualDate", str(body, "actualDate"), true);
        requireNotFuture(actualDate);
        requireNotBeforePlanned(actualDate, task);
        BigDecimal inputTon = ProductionTypes.parseTon("inputQuantityTon",
                str(body, "inputQuantityTon"), true);
        if (inputTon.compareTo(BigDecimal.ZERO) <= 0) {
            throw BusinessException.invalid("inputQuantityTon", "本次投入量必须大于零。");
        }
        BigDecimal amountYuan = ProductionTypes.parseYuan("materialAmountYuan",
                str(body, "materialAmountYuan"), false);
        requireOperator(str(body, "operatorName"));

        long plateMaterial = queries.plateMaterialId();
        // 先过账流水（来源键=请求编号防重复），再落事实行。
        StockService.MovementResult movement = stock.postMovement(plateMaterial, "PRODUCTION_ISSUE",
                null, taskId, "PLATE_INPUT", String.valueOf(str(body, "requestId")), 1,
                str(body, "requestId"), actualDate, inputTon.negate(), str(body, "operatorName"),
                null, null);
        jdbc.update("""
                INSERT INTO p2_plate_input
                    (task_id, material_id, movement_id, actual_date, input_quantity_ton,
                     material_amount_yuan, operator_name)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, taskId, plateMaterial, movement.movementId(), Date.valueOf(actualDate),
                inputTon, amountYuan, str(body, "operatorName"));
        long inputId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);

        // 核销本任务的铜板预留（按需求键匹配，不足部分保持缺项）。
        BigDecimal consumed = BigDecimal.ZERO;
        for (StockService.ReservationRow reservation : stock.lockReservationsByTask(taskId)) {
            if (reservation.materialId() != plateMaterial) {
                continue;
            }
            BigDecimal remaining = inputTon.subtract(consumed);
            if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
            consumed = consumed.add(stock.consumeReservation(reservation, remaining));
        }

        // 可随真实事实同时登记已经发生的实际开始。
        Long executionRecordId = null;
        if (body.get("execution") instanceof Map<?, ?> execution) {
            @SuppressWarnings("unchecked")
            Map<String, Object> exec = (Map<String, Object>) execution;
            executionRecordId = insertExecutionFragment(task, actualDate, exec);
        }

        repo.bumpTaskVersion(taskId);
        repo.bumpDayRevision(task.workshopId(), actualDate);
        return plateInputResult(inputId, movement.movementId(), consumed, executionRecordId);
    }

    private long insertExecutionFragment(ProductionRepository.TaskRow task, LocalDate actualDate,
                                         Map<String, Object> exec) {
        LocalDateTime startedAt = ProductionTypes.toDbTime(
                ProductionTypes.parseTime("startedAt", str(exec, "startedAt"), false));
        LocalDateTime stoppedAt = ProductionTypes.toDbTime(
                ProductionTypes.parseTime("stoppedAt", str(exec, "stoppedAt"), false));
        if (startedAt == null && stoppedAt == null) {
            throw BusinessException.invalid("execution.startedAt", "随附执行片段至少要有起或止时间。");
        }
        jdbc.update("""
                INSERT INTO p2_output_record
                    (record_type, workshop_id, task_id, actual_date, started_at, stopped_at,
                     reason, operator_name)
                VALUES ('EXECUTION', ?, ?, ?, ?, ?, ?, ?)
                """, task.workshopId(), task.taskId(),
                Date.valueOf(actualDate), startedAt, stoppedAt, str(exec, "notes"),
                str(exec, "operatorName"));
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    /** 路径参数也进入幂等摘要，避免同一 requestId 在不同任务/记录间错误回放。 */
    private static Map<String, Object> targetedBody(Map<String, Object> body, String key, Object value) {
        Map<String, Object> targeted = new LinkedHashMap<>(body);
        targeted.put("_target:" + key, String.valueOf(value));
        return targeted;
    }

    /**
     * 记录来源：挂在计划外任务上的登记同样是「计划外」，不能一律标成计划内，
     * 否则任务页与记录页对同一条数据的来源会互相矛盾。
     */
    private String sourceOfTask(Long taskId) {
        if (taskId == null) {
            return ProductionTypes.SOURCE_UNPLANNED;
        }
        ProductionRepository.TaskRow task = repo.findTask(taskId);
        return task != null && ProductionTypes.ORIGIN_UNPLANNED.equals(task.origin())
                ? ProductionTypes.SOURCE_UNPLANNED : ProductionTypes.SOURCE_PLANNED;
    }

    private Map<String, Object> plateInputResult(long inputId, long movementId, BigDecimal consumed,
                                                 Long executionRecordId) {
        ProductionRepository.PlateInputRow row = repo.findPlateInput(inputId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("source", sourceOfTask(row.taskId()));
        data.put("recordType", ProductionTypes.RT_PLATE_INPUT);
        data.put("inputId", ProductionTypes.id(inputId));
        data.put("recordId", ProductionTypes.id(inputId));
        data.put("version", row.version());
        data.put("inputQuantityTon", ProductionTypes.ton(row.inputTon()));
        data.put("movementId", ProductionTypes.id(movementId));
        data.put("stockDeductedTon", ProductionTypes.ton(row.inputTon()));
        data.put("reservationConsumedTon", ProductionTypes.ton(consumed));
        data.put("accountingState", row.materialAmountYuan() == null ? "PENDING" : "READY");
        List<String> missing = new ArrayList<>();
        if (row.materialAmountYuan() == null) {
            missing.add("materialAmountYuan");
        }
        data.put("missingItems", missing);
        if (executionRecordId != null) {
            data.put("executionRecordId", ProductionTypes.id(executionRecordId));
        }
        return data;
    }

    public Map<String, Object> correctPlateInput(long inputId, Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_PLATE_INPUT_CORRECTION",
                targetedBody(body, "inputId", inputId), Map.class, () -> correctPlateInputTx(inputId, body));
    }

    private Map<String, Object> correctPlateInputTx(long inputId, Map<String, Object> body) {
        ProductionRepository.PlateInputRow row = repo.lockPlateInput(inputId);
        if (row == null) {
            throw BusinessException.notFound("投料记录不存在。");
        }
        stock.checkVersion(requireVersion(body, "expectedVersion"), row.version(), "投料记录版本");
        requireReason(str(body, "reason"), "更正投料记录");

        // 仅补材料金额：无数量流水。
        if (body.containsKey("materialAmountYuan") && !body.containsKey("inputQuantityTon")) {
            BigDecimal amount = ProductionTypes.parseYuan("materialAmountYuan",
                    str(body, "materialAmountYuan"), false);
            jdbc.update("UPDATE p2_plate_input SET material_amount_yuan = ?, version = version + 1 "
                    + "WHERE input_id = ?", amount, inputId);
            changeLogs.insert(new ChangeLogWrite("P2_PLATE_INPUT", String.valueOf(inputId), "UPDATE",
                    Map.of("materialAmountYuan", ProductionTypes.yuan(row.materialAmountYuan())),
                    Map.of("materialAmountYuan", ProductionTypes.yuan(amount)), str(body, "reason"),
                    str(body, "operatorName"), (int) row.version(), (int) (row.version() + 1),
                    str(body, "requestId")));
            bumpDayForPlate(row);
            return plateInputResult(inputId, row.movementId(), BigDecimal.ZERO, null);
        }

        BigDecimal newTon = ProductionTypes.parseTon("inputQuantityTon",
                str(body, "inputQuantityTon"), true);
        if (newTon.compareTo(BigDecimal.ZERO) <= 0) {
            throw BusinessException.invalid("inputQuantityTon", "更正后的投入量必须大于零。");
        }
        // 实际日也可更正：投料日决定不合格量按哪天的产出去算，必须真正落到事实行上，
        // 只改流水日期会让「按实际日查投料」和库存流水对不上。
        LocalDate oldDate = row.actualDate();
        LocalDate newDate = oldDate;
        if (body.containsKey("actualDate")) {
            newDate = ProductionTypes.parseDate("actualDate", str(body, "actualDate"), true);
            requireNotFuture(newDate);
            requireDateNotBeforeTaskPlan(newDate, row.taskId());
        }
        boolean dateChanged = !newDate.equals(oldDate);
        // 结束即定稿：投入量决定当日不合格回库量，事后改会让已归档的产量与库存对不上。
        requireTaskNotCompleted(row.taskId(), "投入量");
        BigDecimal delta = newTon.subtract(row.inputTon());
        long correctsMovementId = row.movementId();
        jdbc.update("UPDATE p2_plate_input SET input_quantity_ton = ?, actual_date = ?, "
                + "version = version + 1 WHERE input_id = ?", newTon, Date.valueOf(newDate), inputId);
        if (dateChanged) {
            jdbc.update("UPDATE p2_stock_movement SET business_date = ? WHERE movement_id = ?",
                    Date.valueOf(newDate), row.movementId());
        }
        if (delta.compareTo(BigDecimal.ZERO) != 0) {
            stock.postMovement(row.materialId(), "CORRECTION", null, row.taskId(),
                    "PLATE_INPUT_CORRECTION", String.valueOf(str(body, "requestId")), 1,
                    str(body, "requestId"), newDate, delta.negate(), str(body, "operatorName"),
                    str(body, "reason"), correctsMovementId, resolvePlateWorkshop(row));
        }
        if (body.containsKey("materialAmountYuan")) {
            jdbc.update("UPDATE p2_plate_input SET material_amount_yuan = ? WHERE input_id = ?",
                    ProductionTypes.parseYuan("materialAmountYuan", str(body, "materialAmountYuan"),
                            false), inputId);
        }
        changeLogs.insert(new ChangeLogWrite("P2_PLATE_INPUT", String.valueOf(inputId), "UPDATE",
                snapshotOf(row), snapshotOf(repo.findPlateInput(inputId)), str(body, "reason"),
                str(body, "operatorName"), (int) row.version(), (int) (row.version() + 1),
                str(body, "requestId")));
        // 投入量变了，当日「投入 − 合格」算出的不合格量跟着变：已核对的部分要补差，否则回库量挂在旧数上。
        if (delta.compareTo(BigDecimal.ZERO) != 0) {
            repostRejectedAfterInputChange(row.taskId(), row.groupId(), newDate,
                    str(body, "operatorName"), str(body, "requestId"), str(body, "reason"));
            if (dateChanged) {
                // 投入搬到了新日期：旧日期的投入基数归零，之前多回的不合格品要撤回。
                repostRejectedAfterInputChange(row.taskId(), row.groupId(), oldDate,
                        str(body, "operatorName"), str(body, "requestId"), str(body, "reason"));
            }
        }
        long plateWorkshop = resolvePlateWorkshop(row);
        if (dateChanged) {
            repo.bumpDayRevision(plateWorkshop, oldDate);
        }
        repo.bumpDayRevision(plateWorkshop, newDate);
        if (row.taskId() != null) {
            repo.bumpTaskVersion(row.taskId());
        }
        return plateInputResult(inputId, row.movementId(), BigDecimal.ZERO, null);
    }

    private void bumpDayForPlate(ProductionRepository.PlateInputRow row) {
        repo.bumpDayRevision(resolvePlateWorkshop(row), row.actualDate());
    }

    private long resolvePlateWorkshop(ProductionRepository.PlateInputRow row) {
        if (row.taskId() != null) {
            ProductionRepository.TaskRow task = repo.findTask(row.taskId());
            if (task != null) {
                return task.workshopId();
            }
        }
        // 计划外投料没有任务，只能靠归集组定位车间；取全表最小组成员会把别组的车间当成自己的。
        if (row.groupId() != null) {
            ProductionRepository.GroupRow group = repo.findGroup(row.groupId());
            if (group != null) {
                return group.workshopId();
            }
        }
        return queries.workshopIdByCode("WS-ROD");
    }

    // ---------------------------------------------------------------- R09 铜杆称重

    public Map<String, Object> recordRodOutput(long taskId, Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_ROD_OUTPUT",
                targetedBody(body, "taskId", taskId), Map.class, () -> recordRodOutputTx(taskId, body));
    }

    private Map<String, Object> recordRodOutputTx(long taskId, Map<String, Object> body) {
        ProductionRepository.TaskRow task = repo.lockTask(taskId);
        if (task == null) {
            throw BusinessException.notFound("任务不存在或已失效。");
        }
        stock.checkVersion(requireVersion(body, "expectedVersion"), task.version(), "任务版本");
        if (task.workshopId() != queries.workshopIdByCode("WS-ROD")) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "Φ8 铜杆称重只属于车间一。");
        }
        if ("COMPLETED".equals(task.status())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "任务 " + task.taskId() + " 已登记结束，不能再登记称重。");
        }
        LocalDate actualDate = ProductionTypes.parseDate("actualDate", str(body, "actualDate"), true);
        requireNotFuture(actualDate);
        requireNotBeforePlanned(actualDate, task);
        BigDecimal qualified = ProductionTypes.parseTon("qualifiedQuantityTon",
                str(body, "qualifiedQuantityTon"), true);
        if (qualified.compareTo(BigDecimal.ZERO) <= 0) {
            throw BusinessException.invalid("qualifiedQuantityTon", "新增称重必须大于零。");
        }
        // 不合格量不再由生产人员填写：核对确认时按「投入量 − 合格产量」自动计算。
        BigDecimal rejected = BigDecimal.ZERO.setScale(3);
        long rodMaterial = queries.rodMaterialId();

        List<Map<String, Object>> inputRefs = new ArrayList<>();
        if (body.get("inputIds") instanceof List<?> inputIds) {
            for (Object raw : inputIds) {
                long inputId = Long.parseLong(String.valueOf(raw));
                ProductionRepository.PlateInputRow input = repo.findPlateInput(inputId);
                if (input == null || !Long.valueOf(taskId).equals(input.taskId())) {
                    throw BusinessException.invalid("inputIds", "投料依据必须属于本任务。");
                }
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("inputId", inputId);
                ref.put("inputQuantityTon", ProductionTypes.ton(input.inputTon()));
                inputRefs.add(ref);
            }
        }

        // 产量先登记为「待核对」：不入库存、不计入计划完成量，等核对确认才过账。
        // 订单分摊与供料承诺兑现同样后移到核对确认环节（DayStatusService.postOne），
        // 避免「未入库先占用订单」造成账面重复计入。
        BigDecimal inputSnapshot = plateInputTonOfTask(taskId, actualDate);
        assertQualifiedWithinInput(taskId, null, task.workshopId(), actualDate, qualified, null, null);
        jdbc.update("""
                INSERT INTO p2_output_record
                    (record_type, workshop_id, task_id, material_id, actual_date,
                     qualified_quantity_ton, rejected_quantity_ton, input_quantity_ton,
                     review_state, operator_name)
                VALUES ('QUALIFIED_OUTPUT', ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?)
                """, task.workshopId(), taskId, rodMaterial, Date.valueOf(actualDate),
                qualified, rejected, inputSnapshot, str(body, "operatorName"));
        long outputId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("UPDATE p2_output_record SET input_references = CAST(? AS JSON) "
                + "WHERE output_id = ?", toJson(inputRefs), outputId);

        // 订单分摊（p2_stock_reservation / p2_finished_allocation）与供料承诺兑现
        // 已后移到核对确认环节，见 DayStatusService.postOne。
        Long executionRecordId = null;
        if (body.get("execution") instanceof Map<?, ?> execution) {
            @SuppressWarnings("unchecked")
            Map<String, Object> exec = (Map<String, Object>) execution;
            executionRecordId = insertExecutionFragment(task, actualDate, exec);
        }

        repo.bumpTaskVersion(taskId);
        repo.bumpDayRevision(task.workshopId(), actualDate);
        return rodOutputResult(outputId, task, qualified, rejected, inputSnapshot, null, BigDecimal.ZERO,
                executionRecordId);
    }

    /** 任务当日铜板投料合计：登记时快照，作为核对时计算不合格量的投入基数。 */
    private BigDecimal plateInputTonOfTask(long taskId, LocalDate actualDate) {
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(input_quantity_ton), 0) FROM p2_plate_input
                WHERE task_id = ? AND actual_date = ?
                """, BigDecimal.class, taskId, Date.valueOf(actualDate));
        return total == null ? BigDecimal.ZERO.setScale(3) : total;
    }

    /** 计划外补产组当日铜板投料合计。 */
    private BigDecimal plateInputTonOfGroup(long groupId, LocalDate actualDate) {
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(input_quantity_ton), 0) FROM p2_plate_input
                WHERE production_group_id = ? AND actual_date = ?
                """, BigDecimal.class, groupId, Date.valueOf(actualDate));
        return total == null ? BigDecimal.ZERO.setScale(3) : total;
    }

    /**
     * 物料守恒：同一任务/归集组当日的合格产出合计不得超过投入合计。
     * 缺这道校验时，称重或更正能把合格量写得比投料还多，库存凭空增长、不合格量被夹成 0。
     *
     * <p>当天没有投入依据时分两种情况：该任务/组已有产出（历史数据或跨日生产）或本次是把
     * 原数改小，放行；全新登记产出且从来没有登记过任何投入，直接拒绝——先称产后补投料
     * 会让库存凭空多出一批成品，事后也解释不清这批料是哪来的。</p>
     *
     * @param previousTon 更正前的合格量；新增登记传 null。只有往上改才拦，改小一律放行，
     *                    避免历史已超投料的记录被锁死改不回来。
     */
    private void assertQualifiedWithinInput(Long taskId, Long groupId, long workshopId,
                                            LocalDate date, BigDecimal newTon,
                                            Long excludeOutputId, BigDecimal previousTon) {
        if (taskId == null && groupId == null) {
            return;
        }
        boolean rodWorkshop = workshopId == queries.workshopIdByCode("WS-ROD");
        BigDecimal input;
        BigDecimal existing;
        if (groupId != null) {
            input = rodWorkshop ? plateInputTonOfGroup(groupId, date) : rodUseTonOfGroup(groupId, date);
            existing = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(qualified_quantity_ton), 0) FROM p2_output_record
                    WHERE production_group_id = ? AND actual_date = ?
                      AND record_type = 'QUALIFIED_OUTPUT' AND voided_at IS NULL
                      AND (? IS NULL OR output_id <> ?)
                    """, BigDecimal.class, groupId, Date.valueOf(date), excludeOutputId, excludeOutputId);
        } else {
            input = rodWorkshop ? plateInputTonOfTask(taskId, date)
                    : rodUseTonOfTasks(List.of(taskId), date);
            existing = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(qualified_quantity_ton), 0) FROM p2_output_record
                    WHERE task_id = ? AND actual_date = ?
                      AND record_type = 'QUALIFIED_OUTPUT' AND voided_at IS NULL
                      AND (? IS NULL OR output_id <> ?)
                    """, BigDecimal.class, taskId, Date.valueOf(date), excludeOutputId, excludeOutputId);
        }
        BigDecimal existingTotal = existing == null ? BigDecimal.ZERO : existing;
        if (input == null || input.compareTo(BigDecimal.ZERO) <= 0) {
            // 跨日生产：投料发生在别的日期，仍算有投入依据。
            boolean hasInput = hasAnyInput(taskId, groupId, rodWorkshop);
            boolean legacyRow = existingTotal.compareTo(BigDecimal.ZERO) > 0
                    || (previousTon != null && newTon.compareTo(previousTon) <= 0);
            if (hasInput || legacyRow) {
                return;
            }
            String feed = rodWorkshop ? "铜板投料" : "铜杆交接";
            throw new BusinessException(ErrorCode.MISSING_REQUIRED_DATA,
                    "当日还没有登记" + feed + "，不能先登记产出：请先补登记投入，再称重。");
        }
        boolean increasing = previousTon == null || newTon.compareTo(previousTon) > 0;
        BigDecimal total = existingTotal.add(newTon);
        if (increasing && total.compareTo(input) > 0) {
            String feed = rodWorkshop ? "铜板投料" : "铜杆领用";
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "合格产出合计 " + ProductionTypes.ton(total) + " 吨超过当日" + feed + " "
                            + ProductionTypes.ton(input) + " 吨：产出不可能大于投入，请先核实投料或称重数量。");
        }
    }

    /** 该任务/组是否登记过投入（不限日期，用于允许跨日生产）。 */
    private boolean hasAnyInput(Long taskId, Long groupId, boolean rodWorkshop) {
        String table = rodWorkshop ? "p2_plate_input" : "p2_rod_handover";
        String owner = taskId != null ? "task_id" : "production_group_id";
        Object value = taskId != null ? taskId : groupId;
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + owner + " = ?",
                Long.class, value);
        return count != null && count > 0;
    }

    /** 多任务合并称重的守恒校验：这些任务当日领杆合计不得小于本次及已登记合格量合计。 */
    private void assertCombinedQualifiedWithinInput(List<Long> taskIds, LocalDate actualDate,
                                                    BigDecimal newTon, BigDecimal inputTotal) {
        BigDecimal picked = BigDecimal.ZERO;
        boolean hasInput = false;
        for (long taskId : taskIds) {
            BigDecimal done = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(qualified_quantity_ton), 0) FROM p2_output_record
                    WHERE task_id = ? AND actual_date = ?
                      AND record_type = 'QUALIFIED_OUTPUT' AND voided_at IS NULL
                    """, BigDecimal.class, taskId, Date.valueOf(actualDate));
            picked = picked.add(done == null ? BigDecimal.ZERO : done);
            hasInput = hasInput || hasAnyInput(taskId, null, false);
        }
        if (inputTotal.compareTo(BigDecimal.ZERO) <= 0) {
            if (picked.compareTo(BigDecimal.ZERO) > 0 || hasInput) {
                return;
            }
            throw new BusinessException(ErrorCode.MISSING_REQUIRED_DATA,
                    "当日还没有登记铜杆交接，不能先登记产出：请先登记领杆交接，再称重。");
        }
        BigDecimal total = picked.add(newTon);
        if (total.compareTo(inputTotal) > 0) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "合格产出合计 " + ProductionTypes.ton(total) + " 吨超过当日铜杆领用 "
                            + ProductionTypes.ton(inputTotal)
                            + " 吨：产出不可能大于投入，请先核实领杆或称重数量。");
        }
    }

    /** 计划外补产组当日领用铜杆合计。 */
    private BigDecimal rodUseTonOfGroup(long groupId, LocalDate actualDate) {
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(COALESCE(received_quantity_ton, sent_quantity_ton)), 0)
                FROM p2_rod_handover WHERE production_group_id = ? AND DATE(sent_at) = ?
                """, BigDecimal.class, groupId, Date.valueOf(actualDate));
        return total == null ? BigDecimal.ZERO.setScale(3) : total;
    }

    /** 任务当日领用铜杆合计（含未确认接收的发出量），作为铜丝不合格量的投入基数。 */
    private BigDecimal rodUseTonOfTasks(List<Long> taskIds, LocalDate actualDate) {
        if (taskIds.isEmpty()) {
            return BigDecimal.ZERO.setScale(3);
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(taskIds.size(), "?"));
        List<Object> args = new ArrayList<>(taskIds);
        args.add(Date.valueOf(actualDate));
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(COALESCE(received_quantity_ton, sent_quantity_ton)), 0)
                FROM p2_rod_handover
                WHERE task_id IN (""" + " " + placeholders + ") AND DATE(sent_at) = ?",
                BigDecimal.class, args.toArray());
        return total == null ? BigDecimal.ZERO.setScale(3) : total;
    }

    private Map<String, Object> rodOutputResult(long outputId, ProductionRepository.TaskRow task,
                                                BigDecimal qualified, BigDecimal rejected,
                                                BigDecimal inputTon, Long movementId,
                                                BigDecimal fulfilled, Long executionRecordId) {
        BigDecimal confirmed = repo.taskQualifiedTon(task.taskId());
        BigDecimal pending = repo.taskPendingTon(task.taskId());
        BigDecimal cumulative = confirmed.add(pending);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("source", sourceOfTask(task.taskId()));
        data.put("recordType", ProductionTypes.RT_ROD_OUTPUT);
        data.put("outputId", ProductionTypes.id(outputId));
        data.put("recordId", ProductionTypes.id(outputId));
        data.put("version", repo.findOutput(outputId).version());
        data.put("qualifiedQuantityTon", ProductionTypes.ton(qualified));
        data.put("rejectedQuantityTon", ProductionTypes.ton(rejected));
        data.put("inputQuantityTon", ProductionTypes.ton(inputTon));
        data.put("reviewState", "PENDING");
        data.put("pendingReview", true);
        data.put("taskCumulativeTon", ProductionTypes.ton(cumulative));
        data.put("taskConfirmedTon", ProductionTypes.ton(confirmed));
        data.put("varianceTon", ProductionTypes.ton(cumulative.subtract(task.plannedQualifiedTon())));
        BigDecimal variance = cumulative.subtract(task.plannedQualifiedTon());
        if (variance.compareTo(BigDecimal.ZERO) > 0) {
            data.put("overPlanWarning", "注意：本任务实际合格量 " + ProductionTypes.ton(cumulative)
                    + " 吨已超出计划 " + ProductionTypes.ton(task.plannedQualifiedTon())
                    + " 吨（超出 " + ProductionTypes.ton(variance) + " 吨）。");
        }
        data.put("supplyFulfilledTon", ProductionTypes.ton(fulfilled));
        data.put("accountingState", "PENDING_REVIEW");
        data.put("reviewTip", "产量已登记为待核对：核对确认后才入库，并更新任务完成进度。");
        if (movementId != null) {
            data.put("movementId", ProductionTypes.id(movementId));
        }
        if (executionRecordId != null) {
            data.put("executionRecordId", ProductionTypes.id(executionRecordId));
        }
        return data;
    }

    /**
     * 不合格品回库：不合格品按本任务投入的原料入回库存，而不是混进成品。
     * 车间一投铜板产杆，不合格杆回铜板；车间二投铜杆产丝，不合格丝回铜杆。
     *
     * <p>数量为 0 时不写流水，返回 null，产出记录上也不挂回库依据。</p>
     */
    private Long returnRejected(long workshopId, Long taskId, LocalDate actualDate, BigDecimal rejected,
                                String requestId, String operatorName, String reason) {
        if (rejected == null || rejected.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        long materialId = workshopId == queries.workshopIdByCode("WS-ROD")
                ? queries.plateMaterialId() : queries.rodMaterialId();
        StockService.MovementResult movement = stock.postMovement(materialId, "REJECT_RETURN", null,
                taskId, "REJECT_RETURN", requestId, 1, requestId, actualDate, rejected, operatorName,
                reason, null);
        return movement.movementId();
    }

    /** 不合格量：不填按 0 处理，负数直接拒绝；不要求必填，避免老表单失效。 */
    private static BigDecimal parseRejected(Map<String, Object> body, String key) {
        BigDecimal rejected = ProductionTypes.parseTon(key, str(body, key), false);
        if (rejected == null) {
            return BigDecimal.ZERO.setScale(3);
        }
        if (rejected.compareTo(BigDecimal.ZERO) < 0) {
            throw BusinessException.invalid(key, "不合格数量不能为负数。");
        }
        return rejected;
    }

    // ---------------------------------------------------------------- R10/R11 领杆交接

    public Map<String, Object> recordHandover(long taskId, Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_ROD_HANDOVER",
                targetedBody(body, "taskId", taskId), Map.class, () -> recordHandoverTx(taskId, body));
    }

    private Map<String, Object> recordHandoverTx(long taskId, Map<String, Object> body) {
        ProductionRepository.TaskRow task = repo.lockTask(taskId);
        if (task == null) {
            throw BusinessException.notFound("任务不存在或已失效。");
        }
        stock.checkVersion(requireVersion(body, "expectedVersion"), task.version(), "任务版本");
        if (task.workshopId() != queries.workshopIdByCode("WS-WIRE")) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "领杆交出只属于车间二（铜丝拉制）。");
        }
        if ("COMPLETED".equals(task.status())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "任务已登记结束，不能再登记交接。");
        }
        LocalDate actualDate = ProductionTypes.parseDate("actualDate", str(body, "actualDate"), true);
        requireNotFuture(actualDate);
        requireNotBeforePlanned(actualDate, task);
        BigDecimal sentTon = ProductionTypes.parseTon("sentQuantityTon", str(body, "sentQuantityTon"),
                true);
        if (sentTon.compareTo(BigDecimal.ZERO) <= 0) {
            throw BusinessException.invalid("sentQuantityTon", "实际交出量必须大于零。");
        }
        LocalDateTime sentAt = ProductionTypes.toDbTime(
                ProductionTypes.parseTime("sentAt", str(body, "sentAt"), true));
        if (!actualDate.equals(sentAt.toLocalDate())) {
            throw BusinessException.invalid("actualDate", "实际日期必须与交出时刻的日期一致。");
        }
        BigDecimal receivedTon = ProductionTypes.parseTon("receivedQuantityTon",
                str(body, "receivedQuantityTon"), false);
        LocalDateTime receivedAt = ProductionTypes.toDbTime(
                ProductionTypes.parseTime("receivedAt", str(body, "receivedAt"), false));
        validateReceivedPair(receivedTon, receivedAt, sentAt);

        Long orderId = optionalId(body, "orderId");
        if (orderId != null && repo.findOrder(orderId) == null) {
            throw BusinessException.notFound("关联订单不存在。");
        }

        long rodMaterial = queries.rodMaterialId();
        // 铜杆按交出量扣库一次，并核销本任务适用的杆预留。
        StockService.MovementResult movement = stock.postMovement(rodMaterial, "PRODUCTION_ISSUE",
                orderId, taskId, "ROD_HANDOVER", String.valueOf(str(body, "requestId")), 1,
                str(body, "requestId"), actualDate, sentTon.negate(), str(body, "operatorName"),
                null, null);
        BigDecimal consumed = BigDecimal.ZERO;
        for (StockService.ReservationRow reservation : stock.lockReservationsByTask(taskId)) {
            if (reservation.materialId() != rodMaterial) {
                continue;
            }
            BigDecimal remaining = sentTon.subtract(consumed);
            if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
            consumed = consumed.add(stock.consumeReservation(reservation, remaining));
        }

        ReleaseDecision release = checkRelease(sentTon, receivedTon, body, str(body, "operatorName"));
        jdbc.update("""
                INSERT INTO p2_rod_handover
                    (task_id, order_id, movement_id, sent_quantity_ton, received_quantity_ton,
                     sent_at, received_at, release_reason, released_by, released_at, operator_name)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, taskId, orderId, movement.movementId(), sentTon, receivedTon, sentAt, receivedAt,
                release.reason(), release.releasedBy(), release.releasedAt(), str(body, "operatorName"));
        long handoverId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        repo.bumpTaskVersion(taskId);
        repo.bumpDayRevision(task.workshopId(), actualDate);
        return handoverResult(handoverId, movement.movementId(), sentTon, consumed);
    }

    private void validateReceivedPair(BigDecimal receivedTon, LocalDateTime receivedAt,
                                      LocalDateTime sentAt) {
        boolean hasQty = receivedTon != null;
        boolean hasTime = receivedAt != null;
        if (hasQty != hasTime) {
            throw BusinessException.invalid("receivedQuantityTon", "实际接收数量和接收时刻必须成对出现。");
        }
        if (hasTime && sentAt != null && receivedAt.isBefore(sentAt)) {
            throw BusinessException.invalid("receivedAt", "接收时刻不得早于交出。");
        }
    }

    private record ReleaseDecision(String reason, String releasedBy, LocalDateTime releasedAt) {
        static final ReleaseDecision NONE = new ReleaseDecision(null, null, null);
    }

    private ReleaseDecision checkRelease(BigDecimal sentTon, BigDecimal receivedTon,
                                         Map<String, Object> body, String operatorName) {
        if (receivedTon == null) {
            return ReleaseDecision.NONE;
        }
        BigDecimal error = receivedTon.subtract(sentTon).abs();
        boolean overTolerance = error.multiply(BigDecimal.valueOf(100))
                .compareTo(sentTon.multiply(BigDecimal.valueOf(5))) > 0;
        if (!overTolerance) {
            return ReleaseDecision.NONE;
        }
        boolean confirmed = Boolean.TRUE.equals(body.get("releaseConfirmed"));
        String reason = str(body, "releaseReason");
        if (!confirmed || reason == null || reason.isBlank()) {
            throw new BusinessException(ErrorCode.HANDOVER_REASON_REQUIRED,
                    "交接误差超过 5%，请在「超差放行原因」里写明原因。",
                    Map.of("errorRate", errorRateString(sentTon, receivedTon)));
        }
        return new ReleaseDecision(reason, operatorName, StockService.now());
    }

    private String errorRateString(BigDecimal sentTon, BigDecimal receivedTon) {
        if (sentTon == null || receivedTon == null || sentTon.compareTo(BigDecimal.ZERO) == 0) {
            return null;
        }
        return receivedTon.subtract(sentTon).abs()
                .divide(sentTon, 6, RoundingMode.HALF_UP).toPlainString();
    }

    private Map<String, Object> handoverResult(long handoverId, long movementId, BigDecimal sentTon,
                                               BigDecimal consumed) {
        ProductionRepository.HandoverRow row = repo.findHandover(handoverId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("handoverId", ProductionTypes.id(handoverId));
        data.put("version", row.version());
        data.put("taskId", ProductionTypes.id(row.taskId()));
        data.put("sentQuantityTon", ProductionTypes.ton(sentTon));
        data.put("receivedQuantityTon", ProductionTypes.ton(row.receivedTon()));
        data.put("errorRate", errorRateString(row.sentTon(), row.receivedTon()));
        data.put("handoverState", row.receivedTon() == null
                ? ProductionTypes.HANDOVER_PENDING_RECEIPT
                : (row.releaseReason() == null ? ProductionTypes.HANDOVER_CONFIRMED
                : ProductionTypes.HANDOVER_RELEASED));
        data.put("movementId", ProductionTypes.id(movementId));
        data.put("stockDeductedTon", ProductionTypes.ton(sentTon));
        data.put("reservationConsumedTon", ProductionTypes.ton(consumed));
        data.put("accountingState", "PENDING");
        List<String> missing = new ArrayList<>();
        if (row.receivedTon() == null) {
            missing.add("receivedQuantityTon");
            missing.add("receivedAt");
        }
        missing.add("rodUnitCost");
        data.put("missingItems", missing);
        if (row.taskId() != null) {
            ProductionRepository.TaskRow task = repo.findTask(row.taskId());
            if (task != null) {
                data.put("taskVersion", task.version());
            }
        }
        return data;
    }

    public Map<String, Object> correctHandover(long handoverId, Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_ROD_HANDOVER_CORRECTION",
                targetedBody(body, "handoverId", handoverId), Map.class,
                () -> correctHandoverTx(handoverId, body));
    }

    private Map<String, Object> correctHandoverTx(long handoverId, Map<String, Object> body) {
        ProductionRepository.HandoverRow row = repo.lockHandover(handoverId);
        if (row == null) {
            throw BusinessException.notFound("交接记录不存在。");
        }
        stock.checkVersion(requireVersion(body, "expectedVersion"), row.version(), "交接记录版本");
        requireReason(str(body, "reason"), "更正交接记录");

        BigDecimal newSent = row.sentTon();
        if (body.containsKey("sentQuantityTon")) {
            newSent = ProductionTypes.parseTon("sentQuantityTon", str(body, "sentQuantityTon"), true);
            if (newSent.compareTo(BigDecimal.ZERO) <= 0) {
                throw BusinessException.invalid("sentQuantityTon", "交出量必须大于零。");
            }
        }
        BigDecimal newReceived = row.receivedTon();
        LocalDateTime newReceivedAt = row.receivedAt();
        if (body.containsKey("receivedQuantityTon") || body.containsKey("receivedAt")) {
            newReceived = ProductionTypes.parseTon("receivedQuantityTon",
                    str(body, "receivedQuantityTon"), false);
            newReceivedAt = ProductionTypes.toDbTime(
                    ProductionTypes.parseTime("receivedAt", str(body, "receivedAt"), false));
            validateReceivedPair(newReceived, newReceivedAt, row.sentAt());
        }

        // 结束即定稿：交接数量是当日不合格量的投入基数，任务结束后不允许再改。
        if (body.containsKey("sentQuantityTon") || body.containsKey("receivedQuantityTon")) {
            requireTaskNotCompleted(row.taskId(), "交接数量");
        }
        // 已被铜丝产出引用的交出份额不得超过新交出量。
        BigDecimal referenced = repo.referencedRodUseTon(handoverId);        if (referenced.compareTo(newSent) > 0) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "新交出量低于已被产出引用的份额，请先更正相关产出。",
                    Map.of("conflicts", List.of(Map.of("recordType", "ROD_HANDOVER",
                            "referencedTon", ProductionTypes.ton(referenced)))));
        }

        ReleaseDecision release = checkRelease(newSent, newReceived, body, str(body, "operatorName"));

        // 只改交出量时按新旧差量修正库存（一次净扣差额），引用原流水。
        if (newSent.compareTo(row.sentTon()) != 0) {
            BigDecimal delta = newSent.subtract(row.sentTon());
            stock.postMovement(queries.rodMaterialId(), "CORRECTION", row.orderId(), row.taskId(),
                    "ROD_HANDOVER_CORRECTION", String.valueOf(str(body, "requestId")), 1,
                    str(body, "requestId"),
                    row.actualDate() == null ? LocalDate.now(ProductionTypes.ZONE) : row.actualDate(),
                    delta.negate(), str(body, "operatorName"), str(body, "reason"), row.movementId());
        }

        jdbc.update("""
                UPDATE p2_rod_handover SET sent_quantity_ton = ?, received_quantity_ton = ?,
                    received_at = ?, release_reason = ?, released_by = ?, released_at = ?,
                    version = version + 1 WHERE handover_id = ?
                """, newSent, newReceived, newReceivedAt, release.reason(), release.releasedBy(),
                release.releasedAt(), handoverId);
        changeLogs.insert(new ChangeLogWrite("P2_ROD_HANDOVER", String.valueOf(handoverId), "UPDATE",
                snapshotOf(row), snapshotOf(repo.findHandover(handoverId)), str(body, "reason"),
                str(body, "operatorName"), (int) row.version(), (int) (row.version() + 1),
                str(body, "requestId")));
        // 交出/收到量变了，铜丝当日「投入 − 合格」的不合格量跟着变，已核对的部分要补差。
        boolean quantityChanged = newSent.compareTo(row.sentTon()) != 0
                || (newReceived == null
                        ? row.receivedTon() != null
                        : row.receivedTon() == null || newReceived.compareTo(row.receivedTon()) != 0);
        if (quantityChanged && row.actualDate() != null) {
            repostRejectedAfterInputChange(row.taskId(), row.groupId(), row.actualDate(),
                    str(body, "operatorName"), str(body, "requestId"), str(body, "reason"));
            // 投入基数变了，当天「已核对」随之失效，否则台账还显示已录全但数字已经变了。
            Long handoverWorkshop = handoverWorkshop(row);
            if (handoverWorkshop != null) {
                repo.bumpDayRevision(handoverWorkshop, row.actualDate());
            }
        }
        if (row.taskId() != null) {
            repo.bumpTaskVersion(row.taskId());
        }
        bumpGroupIfPresent(row.groupId());
        return handoverResult(handoverId, row.movementId(), newSent, BigDecimal.ZERO);
    }

    /** 交接事实属于哪个车间：计划内看任务，计划外看归集组。 */
    private Long handoverWorkshop(ProductionRepository.HandoverRow row) {
        if (row.taskId() != null) {
            ProductionRepository.TaskRow task = repo.findTask(row.taskId());
            return task == null ? null : task.workshopId();
        }
        if (row.groupId() != null) {
            ProductionRepository.GroupRow group = repo.findGroup(row.groupId());
            return group == null ? null : group.workshopId();
        }
        return null;
    }

    /** 数量类更正前的定稿检查：结束后定稿，投入基数不能再动。 */
    private void requireTaskNotCompleted(Long taskId, String what) {        if (taskId == null) {
            return;
        }
        String status = jdbc.query("SELECT status FROM p2_plan_task WHERE task_id = ?",
                rs -> rs.next() ? rs.getString(1) : null, taskId);
        if ("COMPLETED".equals(status)) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "该任务已登记结束，" + what + "不能再更正；如确需修正，请按数据修正流程处理。");
        }
    }

    /**
     * 投入量变更后重算不合格回库：不合格量＝投入合计 − 合格合计，投入改了这个数就得跟着改。
     * 只补差当天已核对确认的产出；待核对的记录在核对时会按当时的投入重算，不需要提前补。
     */
    private void repostRejectedAfterInputChange(Long taskId, Long groupId, LocalDate actualDate,
                                                String operatorName, String requestId, String reason) {
        Object ownerValue = taskId != null ? taskId : groupId;
        if (ownerValue == null) {
            return;
        }
        String owner = taskId != null ? "task_id" : "production_group_id";
        record ConfirmedRow(long outputId, long materialId, BigDecimal qualified,
                            BigDecimal rejected, Long rejectedMovementId) { }
        List<ConfirmedRow> rows = jdbc.query("""
                SELECT output_id, material_id, qualified_quantity_ton, rejected_quantity_ton,
                       rejected_movement_id
                FROM p2_output_record
                WHERE""" + " " + owner + " = ? AND actual_date = ? AND voided_at IS NULL"
                        + " AND record_type = 'QUALIFIED_OUTPUT' AND review_state = 'CONFIRMED'"
                        + " ORDER BY output_id",
                (rs, n) -> new ConfirmedRow(rs.getLong("output_id"), rs.getLong("material_id"),
                        zeroIfNull(rs.getBigDecimal("qualified_quantity_ton")),
                        zeroIfNull(rs.getBigDecimal("rejected_quantity_ton")),
                        rs.getObject("rejected_movement_id", Long.class)),
                ownerValue, Date.valueOf(actualDate));
        if (rows.isEmpty()) {
            return;
        }

        BigDecimal qualifiedTotal = rows.stream().map(ConfirmedRow::qualified)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal oldRejectedTotal = rows.stream().map(ConfirmedRow::rejected)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        boolean rodOutput = rows.get(0).materialId() == queries.rodMaterialId();
        // 铜杆的投入是铜板投料，铜丝的投入是铜杆交接收到量（与核对时同一口径）。
        String inputTable = rodOutput ? "p2_plate_input" : "p2_rod_handover";
        String inputColumn = rodOutput ? "input_quantity_ton"
                : "COALESCE(received_quantity_ton, sent_quantity_ton)";
        String dateColumn = rodOutput ? "actual_date" : "DATE(sent_at)";
        BigDecimal inputTotal = jdbc.queryForObject("SELECT COALESCE(SUM(" + inputColumn + "), 0) FROM "
                        + inputTable + " WHERE " + owner + " = ? AND " + dateColumn + " = ?",
                BigDecimal.class, ownerValue, Date.valueOf(actualDate));
        if (inputTotal == null) {
            inputTotal = BigDecimal.ZERO;
        }
        BigDecimal newRejectedTotal = inputTotal.subtract(qualifiedTotal).max(BigDecimal.ZERO)
                .setScale(3, RoundingMode.HALF_UP);
        if (newRejectedTotal.compareTo(oldRejectedTotal) == 0) {
            return;
        }
        long upstreamMaterialId = rodOutput ? queries.plateMaterialId() : queries.rodMaterialId();

        // 按合格量占比重新分摊，与核对确认时的分摊算法一致；差额逐条补流水，账上仍可追到每一条产出。
        BigDecimal allocated = BigDecimal.ZERO;
        for (int index = 0; index < rows.size(); index++) {
            ConfirmedRow row = rows.get(index);
            BigDecimal next;
            if (index == rows.size() - 1) {
                next = newRejectedTotal.subtract(allocated).max(BigDecimal.ZERO);
            } else if (qualifiedTotal.compareTo(BigDecimal.ZERO) > 0) {
                next = newRejectedTotal.multiply(row.qualified())
                        .divide(qualifiedTotal, 3, RoundingMode.DOWN);
                allocated = allocated.add(next);
            } else {
                next = BigDecimal.ZERO.setScale(3);
            }
            jdbc.update("""
                    UPDATE p2_output_record SET rejected_quantity_ton = ?, input_quantity_ton = ?
                    WHERE output_id = ?
                    """, next, inputTotal, row.outputId());
            BigDecimal delta = next.subtract(row.rejected());
            if (delta.compareTo(BigDecimal.ZERO) == 0) {
                continue;
            }
            if (row.rejectedMovementId() != null) {
                stock.postMovement(upstreamMaterialId, "CORRECTION", null, taskId, "REJECT_CORRECTION",
                        requestId, index + 1, requestId, actualDate, delta, operatorName, reason,
                        row.rejectedMovementId());
            } else if (delta.compareTo(BigDecimal.ZERO) > 0) {
                StockService.MovementResult movement = stock.postMovement(upstreamMaterialId,
                        "REJECT_RETURN", null, taskId, "REJECT_RETURN", requestId, index + 1,
                        requestId, actualDate, delta, operatorName, reason, null);
                jdbc.update("UPDATE p2_output_record SET rejected_movement_id = ? WHERE output_id = ?",
                        movement.movementId(), row.outputId());
            }
        }
    }

    private static BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO.setScale(3) : value;
    }

    // ---------------------------------------------------------------- R12 铜丝称重
    public Map<String, Object> recordWireOutput(Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_WIRE_OUTPUT", body,
                Map.class, () -> recordWireOutputTx(body));
    }

    private Map<String, Object> recordWireOutputTx(Map<String, Object> body) {
        List<Long> taskIds = requireIdList(body, "taskIds");
        if (taskIds.isEmpty()) {
            throw BusinessException.invalid("taskIds", "铜丝称重必须关联至少一个计划任务。");
        }
        long wireWorkshop = queries.workshopIdByCode("WS-WIRE");
        List<ProductionRepository.TaskRow> tasks = new ArrayList<>();
        for (long taskId : taskIds) {
            ProductionRepository.TaskRow task = repo.lockTask(taskId);
            if (task == null) {
                throw BusinessException.notFound("任务 " + taskId + " 不存在或已失效。");
            }
            if (task.workshopId() != wireWorkshop) {
                throw new BusinessException(ErrorCode.STATE_CONFLICT, "铜丝称重只属于车间二。");
            }
            if ("COMPLETED".equals(task.status())) {
                throw new BusinessException(ErrorCode.STATE_CONFLICT,
                        "任务 " + taskId + " 已登记结束，不能再登记称重。");
            }
            tasks.add(task);
        }
        validateExpectedVersions(body, tasks);

        long materialId = requireId(body, "materialId");
        ProductionRepository.MaterialRow material = repo.findMaterial(materialId);
        if (material == null || !"FINISHED_WIRE".equals(material.type())) {
            throw BusinessException.invalid("materialId", "铜丝称重的物料必须是成品铜丝规格。");
        }
        LocalDate actualDate = ProductionTypes.parseDate("actualDate", str(body, "actualDate"), true);
        requireNotFuture(actualDate);
        BigDecimal qualified = ProductionTypes.parseTon("qualifiedQuantityTon",
                str(body, "qualifiedQuantityTon"), true);
        if (qualified.compareTo(BigDecimal.ZERO) <= 0) {
            throw BusinessException.invalid("qualifiedQuantityTon", "新增称重必须大于零。");
        }
        BigDecimal rejected = BigDecimal.ZERO.setScale(3);

        // 任务份额：已知份额之和不得超过总量；全部任务份额明确时必须相等。
        Map<Long, BigDecimal> shares = parseShares(body.get("taskShares"));
        // 合并称重时每个任务都要单独校验：实际日不得早于其中任一任务的计划日。
        for (ProductionRepository.TaskRow task : tasks) {
            requireNotBeforePlanned(actualDate, task);
        }
        boolean singleTask = tasks.size() == 1;
        if (!shares.isEmpty()) {
            BigDecimal shareSum = shares.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
            if (shareSum.compareTo(qualified) > 0) {
                throw BusinessException.invalid("taskShares", "已知任务份额之和不得超过实测总量。");
            }
            if (shares.keySet().containsAll(taskIds) && shareSum.compareTo(qualified) != 0) {
                throw BusinessException.invalid("taskShares", "全部任务份额明确时合计必须等于实测总量。");
            }
        } else if (!singleTask) {
            throw BusinessException.invalid("taskShares", "多任务合并称重必须提供已知任务份额或留待补。");
        }

        // 执行依据：引用已有片段或随附停止时刻。
        String executionRefs = null;
        if (body.get("executionRecordId") != null) {
            long executionId = Long.parseLong(String.valueOf(body.get("executionRecordId")));
            ProductionRepository.OutputRow execution = repo.findOutput(executionId);
            if (execution == null || !ProductionTypes.ROW_EXECUTION.equals(execution.recordType())) {
                throw BusinessException.invalid("executionRecordId", "引用的执行片段不存在。");
            }
            Map<String, Object> ref = new LinkedHashMap<>();
            ref.put("executionRecordId", executionId);
            executionRefs = toJson(List.of(ref));
        }
        LocalDateTime stoppedAt = ProductionTypes.toDbTime(
                ProductionTypes.parseTime("stoppedAt", str(body, "stoppedAt"), false));

        // 领杆来源引用。
        List<Map<String, Object>> rodUseRefs = parseRodUseReferences(body.get("rodUseReferences"));
        Long singleHandoverId = autoDeriveRodUse(rodUseRefs, tasks);

        // 订单归属与版本。
        List<Map<String, Object>> allocationCommands = parseAllocations(body.get("allocations"));
        Map<Long, ProductionRepository.OrderRow> lockedOrders = lockAllocationOrders(body,
                allocationCommands);

        // 产量先登记为「待核对」：不入库存，核对确认时才写成品入库与不合格回库流水。
        Long primaryTaskId = singleTask && shares.isEmpty() ? tasks.get(0).taskId() : null;
        BigDecimal inputSnapshot = rodUseTonOfTasks(taskIds, actualDate);
        assertCombinedQualifiedWithinInput(taskIds, actualDate, qualified, inputSnapshot);
        jdbc.update("""
                INSERT INTO p2_output_record
                    (record_type, workshop_id, task_id, material_id, actual_date, stopped_at,
                     qualified_quantity_ton, rejected_quantity_ton, input_quantity_ton,
                     review_state, operator_name)
                VALUES ('QUALIFIED_OUTPUT', ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?)
                """, wireWorkshop, primaryTaskId,
                materialId, Date.valueOf(actualDate), stoppedAt, qualified, rejected, inputSnapshot,
                str(body, "operatorName"));
        long outputId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);

        // 任务份额落表；单任务无份额时直接落在主任务列。
        for (Map.Entry<Long, BigDecimal> share : shares.entrySet()) {
            jdbc.update("""
                    INSERT INTO p2_output_task_share (output_id, task_id, qualified_quantity_ton)
                    VALUES (?, ?, ?)
                    """, outputId, share.getKey(), share.getValue());
        }

        // 待核对只保存归属意图，绝不写预留/成品归属；核对确认时才真正占用订单余量。
        List<Map<String, Object>> allocationResults = new ArrayList<>();
        List<Map<String, Object>> normalizedAllocations = new ArrayList<>();
        BigDecimal allocatedTotal = BigDecimal.ZERO;
        for (Map<String, Object> command : allocationCommands) {
            long orderId = requireId(command, "orderId");
            ProductionRepository.OrderRow order = lockedOrders.get(orderId);
            if (order == null) {
                throw BusinessException.notFound("归属订单 " + orderId + " 不存在。");
            }
            if (order.wireMaterialId() != materialId) {
                throw BusinessException.invalid("allocations", "订单归属的规格必须与本次称重一致。");
            }
            BigDecimal requested = ProductionTypes.parseTon("quantityTon",
                    str(command, "quantityTon"), true);
            if (requested.compareTo(BigDecimal.ZERO) <= 0) {
                throw BusinessException.invalid("allocations", "归属数量必须大于零。");
            }
            long taskIdForAllocation = optionalId(command, "taskId") == null
                    ? tasks.get(0).taskId() : optionalId(command, "taskId");
            if (!taskIds.contains(taskIdForAllocation)) {
                throw BusinessException.invalid("allocations", "归属任务必须属于本次称重任务。");
            }
            allocatedTotal = allocatedTotal.add(requested);
            Map<String, Object> normalized = new LinkedHashMap<>();
            normalized.put("orderId", ProductionTypes.id(orderId));
            normalized.put("taskId", ProductionTypes.id(taskIdForAllocation));
            normalized.put("quantityTon", ProductionTypes.ton(requested));
            normalizedAllocations.add(normalized);
            Map<String, Object> result = new LinkedHashMap<>(normalized);
            result.put("state", "PENDING_REVIEW");
            allocationResults.add(result);
        }
        if (allocatedTotal.compareTo(qualified) > 0) {
            throw BusinessException.invalid("allocations", "归属总量超过实测总量。");
        }
        jdbc.update("UPDATE p2_output_record SET allocation_references = CAST(? AS JSON) "
                + "WHERE output_id = ?", toJson(normalizedAllocations), outputId);
        BigDecimal publicQuantity = qualified.subtract(allocatedTotal);

        if (!rodUseRefs.isEmpty() || singleHandoverId != null) {
            jdbc.update("UPDATE p2_output_record SET input_references = CAST(? AS JSON) "
                    + "WHERE output_id = ?", toJson(rodUseRefs), outputId);
        }
        jdbc.update("UPDATE p2_output_record SET execution_references = "
                + (executionRefs == null ? "NULL" : "CAST(? AS JSON)") + " WHERE output_id = ?",
                executionRefs == null
                        ? new Object[]{outputId}
                        : new Object[]{executionRefs, outputId});

        for (ProductionRepository.TaskRow task : tasks) {
            repo.bumpTaskVersion(task.taskId());
        }
        repo.bumpDayRevision(wireWorkshop, actualDate);
        Map<String, Object> result = wireOutputResult(outputId, materialId, qualified, rejected,
                publicQuantity, null, rodUseRefs, allocationResults, List.of());
        result.put("inputQuantityTon", ProductionTypes.ton(inputSnapshot));
        // 超计划只提醒不拦截：差额口径与任务页一致（实际累计 − 计划合格量）。
        for (ProductionRepository.TaskRow task : tasks) {
            BigDecimal cumulative = repo.taskQualifiedTon(task.taskId())
                    .add(repo.taskPendingTon(task.taskId()));
            BigDecimal variance = cumulative.subtract(task.plannedQualifiedTon());
            if (variance.compareTo(BigDecimal.ZERO) > 0) {
                result.put("overPlanWarning", "注意：任务 " + task.taskId() + " 实际合格量 "
                        + ProductionTypes.ton(cumulative) + " 吨已超出计划 "
                        + ProductionTypes.ton(task.plannedQualifiedTon())
                        + " 吨（超出 " + ProductionTypes.ton(variance) + " 吨）。");
            }
        }
        return result;
    }

    private void validateExpectedVersions(Map<String, Object> body,
                                          List<ProductionRepository.TaskRow> tasks) {
        if (!(body.get("expectedVersions") instanceof Map<?, ?> expected)) {
            return;
        }
        if (expected.get("tasks") instanceof List<?> taskVersions) {
            Map<Long, Long> versions = new LinkedHashMap<>();
            for (Object raw : taskVersions) {
                if (raw instanceof Map<?, ?> entry) {
                    versions.put(Long.parseLong(String.valueOf(entry.get("id"))),
                            Long.parseLong(String.valueOf(entry.get("version"))));
                }
            }
            for (ProductionRepository.TaskRow task : tasks) {
                Long expectedVersion = versions.get(task.taskId());
                if (expectedVersion != null) {
                    stock.checkVersion(expectedVersion, task.version(), "任务版本");
                }
            }
        }
    }

    private Map<Long, ProductionRepository.OrderRow> lockAllocationOrders(
            Map<String, Object> body, List<Map<String, Object>> allocationCommands) {
        Map<Long, Long> expectedOrderVersions = new LinkedHashMap<>();
        if (body.get("expectedVersions") instanceof Map<?, ?> expected
                && expected.get("orders") instanceof List<?> orderVersions) {
            for (Object raw : orderVersions) {
                if (raw instanceof Map<?, ?> entry) {
                    expectedOrderVersions.put(Long.parseLong(String.valueOf(entry.get("id"))),
                            Long.parseLong(String.valueOf(entry.get("version"))));
                }
            }
        }
        Map<Long, ProductionRepository.OrderRow> orders = new LinkedHashMap<>();
        for (Map<String, Object> command : allocationCommands) {
            long orderId = requireId(command, "orderId");
            if (orders.containsKey(orderId)) {
                continue;
            }
            ProductionRepository.OrderRow order = repo.lockOrder(orderId);
            if (order == null) {
                throw BusinessException.notFound("归属订单 " + orderId + " 不存在。");
            }
            Long expectedVersion = expectedOrderVersions.get(orderId);
            if (expectedVersion != null) {
                stock.checkVersion(expectedVersion, order.version(), "订单版本");
            }
            orders.put(orderId, order);
        }
        return orders;
    }

    @SuppressWarnings("unchecked")
    private Map<Long, BigDecimal> parseShares(Object raw) {
        Map<Long, BigDecimal> shares = new LinkedHashMap<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> entry) {
                    long taskId = Long.parseLong(String.valueOf(entry.get("taskId")));
                    BigDecimal ton = ProductionTypes.parseTon("taskShares.quantityTon",
                            String.valueOf(entry.get("quantityTon")), true);
                    shares.put(taskId, ton);
                }
            }
        }
        return shares;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseAllocations(Object raw) {
        List<Map<String, Object>> allocations = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> entry) {
                    allocations.add((Map<String, Object>) entry);
                }
            }
        }
        return allocations;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseRodUseReferences(Object raw) {
        List<Map<String, Object>> refs = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> entry) {
                    Map<String, Object> ref = new LinkedHashMap<>();
                    long handoverId = Long.parseLong(String.valueOf(entry.get("handoverId")));
                    BigDecimal ton = ProductionTypes.parseTon("rodUseReferences.sentQuantityTon",
                            String.valueOf(entry.get("sentQuantityTon")), true);
                    if (ton.compareTo(BigDecimal.ZERO) <= 0) {
                        throw BusinessException.invalid("rodUseReferences",
                                "用杆来源份额必须为正数。");
                    }
                    ref.put("handoverId", handoverId);
                    ref.put("sentQuantityTon", ProductionTypes.ton(ton));
                    refs.add(ref);
                }
            }
        }
        return refs;
    }

    /** 唯一明确来源推导：仅有一次未引用完的交接时自动补出依据。 */
    private Long autoDeriveRodUse(List<Map<String, Object>> refs, List<ProductionRepository.TaskRow> tasks) {
        if (!refs.isEmpty() || tasks.isEmpty()) {
            return null;
        }
        Long found = null;
        for (ProductionRepository.TaskRow task : tasks) {
            for (ProductionRepository.HandoverRow handover : repo.handoversByTask(task.taskId())) {
                BigDecimal referenced = repo.referencedRodUseTon(handover.handoverId());
                if (referenced.compareTo(handover.sentTon()) < 0) {
                    if (found != null) {
                        return null;
                    }
                    found = handover.handoverId();
                }
            }
        }
        if (found == null) {
            return null;
        }
        ProductionRepository.HandoverRow handover = repo.findHandover(found);
        BigDecimal available = handover.sentTon().subtract(repo.referencedRodUseTon(found));
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("handoverId", found);
        ref.put("sentQuantityTon", ProductionTypes.ton(available));
        refs.add(ref);
        return found;
    }

    private Map<String, Object> wireOutputResult(long outputId, long materialId, BigDecimal qualified,
                                                 BigDecimal rejected, BigDecimal publicQuantity,
                                                 Long movementId,
                                                 List<Map<String, Object>> rodUseRefs,
                                                 List<Map<String, Object>> allocations,
                                                 List<Map<String, Object>> adjustments) {
        Map<String, Object> data = new LinkedHashMap<>();
        ProductionRepository.OutputRow output = repo.findOutput(outputId);
        String source = sourceOfTask(output.taskId());
        if (output.taskId() == null && !repo.outputShares(outputId).isEmpty()) {
            source = repo.outputShares(outputId).stream()
                    .map(share -> sourceOfTask(share.taskId()))
                    .filter(ProductionTypes.SOURCE_UNPLANNED::equals).findFirst()
                    .orElse(ProductionTypes.SOURCE_PLANNED);
        }
        data.put("source", source);
        data.put("recordType", ProductionTypes.RT_WIRE_OUTPUT);
        data.put("outputId", ProductionTypes.id(outputId));
        data.put("recordId", ProductionTypes.id(outputId));
        data.put("version", repo.findOutput(outputId).version());
        data.put("materialId", ProductionTypes.id(materialId));
        data.put("qualifiedQuantityTon", ProductionTypes.ton(qualified));
        data.put("rejectedQuantityTon", ProductionTypes.ton(rejected));
        data.put("publicQuantityTon", ProductionTypes.ton(publicQuantity));
        data.put("reviewState", "PENDING");
        data.put("pendingReview", true);
        data.put("reviewTip", "产量已登记为待核对：核对确认后才入库，并更新任务完成进度。");
        if (movementId != null) {
            data.put("movementId", ProductionTypes.id(movementId));
        }
        data.put("rodUseReferences", rodUseRefs);
        data.put("allocations", allocations);
        data.put("adjustments", adjustments);
        data.put("accountingState", "PENDING_REVIEW");
        return data;
    }

    // ---------------------------------------------------------------- R13 产出更正

    public Map<String, Object> correctOutput(long outputId, Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_OUTPUT_CORRECTION",
                targetedBody(body, "outputId", outputId), Map.class, () -> correctOutputTx(outputId, body));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> correctOutputTx(long outputId, Map<String, Object> body) {
        ProductionRepository.OutputRow row = repo.lockOutput(outputId);
        if (row == null) {
            throw BusinessException.notFound("产出记录不存在。");
        }
        stock.checkVersion(requireVersion(body, "expectedVersion"), row.version(), "产出记录版本");
        requireReason(str(body, "reason"), "更正产出记录");

        Map<String, Object> changes = body.get("changes") instanceof Map<?, ?> raw
                ? (Map<String, Object>) raw : Map.of();

        // NO_OUTPUT 行作废。
        if (Boolean.TRUE.equals(changes.get("voided"))) {
            if (!ProductionTypes.ROW_NO_OUTPUT.equals(row.recordType())) {
                throw new BusinessException(ErrorCode.STATE_CONFLICT, "只有零产出确认可以作废。");
            }
            if (row.voidedAt() != null) {
                throw new BusinessException(ErrorCode.STATE_CONFLICT, "该零产出确认已作废。");
            }
            LocalDateTime voidedAt = StockService.now();
            jdbc.update("UPDATE p2_output_record SET voided_at = ?, review_state = 'VOID', "
                    + "version = version + 1 WHERE output_id = ?", voidedAt, outputId);
            changeLogs.insert(new ChangeLogWrite("P2_OUTPUT_RECORD", String.valueOf(outputId), "VOID",
                    snapshotOf(row), snapshotOf(repo.findOutput(outputId)), str(body, "reason"),
                    str(body, "operatorName"), (int) row.version(), (int) (row.version() + 1),
                    str(body, "requestId")));
            repo.bumpDayRevision(row.workshopId(), row.actualDate());
            if (row.taskId() != null) {
                repo.bumpTaskVersion(row.taskId());
            }
            bumpGroupIfPresent(row.groupId());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("recordId", ProductionTypes.id(outputId));
            data.put("version", row.version() + 1);
            data.put("voidedAt", ProductionTypes.time(voidedAt));
            data.put("changeLogId", null);
            return data;
        }

        if (ProductionTypes.ROW_NO_OUTPUT.equals(row.recordType())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "零产出确认不通过本命令修改数量。");
        }

        // 称重更正：数量差额过账，实际日影响原新两日。
        BigDecimal newTon = row.qualifiedTon();
        if (changes.containsKey("qualifiedQuantityTon")) {
            newTon = ProductionTypes.parseTon("changes.qualifiedQuantityTon",
                    String.valueOf(changes.get("qualifiedQuantityTon")), true);
            if (newTon.compareTo(BigDecimal.ZERO) <= 0) {
                throw BusinessException.invalid("changes.qualifiedQuantityTon", "更正后的称重必须大于零。");
            }
            // 已归属的成品份额不得超过新总量。
            BigDecimal allocated = repo.allocationsByOutput(outputId).stream()
                    .map(a -> new BigDecimal(String.valueOf(a.get("quantityTon"))))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            if (newTon.compareTo(allocated) < 0) {
                throw new BusinessException(ErrorCode.STATE_CONFLICT,
                        "更正后的重量低于已归属订单份额，存在下游交付冲突。",
                        Map.of("conflicts", List.of(Map.of("recordType", "WIRE_OUTPUT",
                                "allocatedTon", ProductionTypes.ton(allocated)))));
            }
        }
        // 不合格量由「同任务/合并任务当天投入 − 全部合格」统一重算，不能用单条快照减单条产量。
        // 待核对记录始终为 0，避免页面误显示“已回原料”。
        BigDecimal newRejected = BigDecimal.ZERO.setScale(3);
        if (changes.containsKey("rejectedQuantityTon")) {
            BigDecimal parsed = ProductionTypes.parseTon("changes.rejectedQuantityTon",
                    String.valueOf(changes.get("rejectedQuantityTon")), false);
            if (parsed != null && parsed.compareTo(BigDecimal.ZERO) < 0) {
                throw BusinessException.invalid("changes.rejectedQuantityTon", "更正后的不合格数量不能为负数。");
            }
        }
        LocalDate newDate = row.actualDate();
        if (changes.containsKey("actualDate")) {
            newDate = ProductionTypes.parseDate("changes.actualDate",
                    String.valueOf(changes.get("actualDate")), true);
            requireNotFuture(newDate);
            requireDateNotBeforeTaskPlan(newDate, row.taskId());
        }

        // 已核对入库（评审第 3 条）：确认后不再允许随意修改——数量改正当且只在待核对阶段；
        // 已入库的产出若要改，必须走"数据修正流程"（由管理员按更正留痕处理），接口层直接拒绝，
        // 避免库存与计划完成量被事后随意改写。
        boolean confirmed = "CONFIRMED".equals(row.reviewState());
        if (confirmed && changes.containsKey("qualifiedQuantityTon")
                && newTon.compareTo(row.qualifiedTon()) != 0) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "该产出已核对入库，不再允许直接修改合格产量；如确需修正请走数据修正流程。");
        }
        // 结束即定稿：任务已结束时不允许再改产出，否则完成率与库存会被事后改写，
        // 结束处「待核对不许结束」的锁等于开了后门。
        if (row.taskId() != null) {
            String taskStatus = jdbc.query("SELECT status FROM p2_plan_task WHERE task_id = ?",
                    rs -> rs.next() ? rs.getString(1) : null, row.taskId());
            if ("COMPLETED".equals(taskStatus)) {
                throw new BusinessException(ErrorCode.STATE_CONFLICT,
                        "该任务已登记结束，产出不能再更正；如确需修正，请按数据修正流程处理。");
            }
        }
        // 物料守恒：往上改合格量时，当日产出合计不得突破投入合计。
        assertQualifiedWithinInput(row.taskId(), row.groupId(), row.workshopId(), newDate, newTon,
                outputId, row.qualifiedTon());

        if (confirmed && !newDate.equals(row.actualDate())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "已核对产出不能直接改实际日期，请先按数据修正流程处理。");
        }
        jdbc.update("""
                UPDATE p2_output_record SET qualified_quantity_ton = ?, actual_date = ?,
                    version = version + 1 WHERE output_id = ?
                """, newTon, Date.valueOf(newDate), outputId);
        if (confirmed) {
            newRejected = dayStatus.rejectedTonForConfirmedOutput(row);
        }
        BigDecimal oldRejected = row.rejectedTon() == null ? BigDecimal.ZERO.setScale(3)
                : row.rejectedTon();
        boolean rejectedChanged = confirmed && newRejected.compareTo(oldRejected) != 0;
        if (rejectedChanged && row.rejectedMovementId() == null) {
            // CHECK 约束要求已核对记录的不合格量必须挂回库流水：原来没回过库时
            // 先补回库流水，再把量与流水号一并落库，顺序不能反。
            long returnMaterial = row.workshopId() == queries.workshopIdByCode("WS-ROD")
                    ? queries.plateMaterialId() : queries.rodMaterialId();
            StockService.MovementResult movement = stock.postMovement(returnMaterial, "REJECT_RETURN",
                    null, row.taskId(), "REJECT_RETURN", String.valueOf(str(body, "requestId")), 2,
                    str(body, "requestId"), newDate, newRejected, str(body, "operatorName"),
                    str(body, "reason"), null, row.workshopId());
            jdbc.update("UPDATE p2_output_record SET rejected_quantity_ton = ?, rejected_movement_id = ?"
                            + " WHERE output_id = ?",
                    newRejected, movement.movementId(), outputId);
        } else {
            jdbc.update("UPDATE p2_output_record SET rejected_quantity_ton = ? WHERE output_id = ?",
                    newRejected, outputId);
        }
        // 待核对的记录还没入库，改数只改登记值，绝不产生库存流水；
        // 已核对的记录改数才按差额冲销库存。
        if (confirmed && newTon.compareTo(row.qualifiedTon()) != 0 && row.movementId() != null) {
            BigDecimal delta = newTon.subtract(row.qualifiedTon());
            stock.postMovement(row.materialId(), "CORRECTION", null, row.taskId(),
                    "OUTPUT_CORRECTION", String.valueOf(str(body, "requestId")), 1,
                    str(body, "requestId"), newDate, delta, str(body, "operatorName"),
                    str(body, "reason"), row.movementId(), row.workshopId());
        }
        // 已有回库流水的，按差额冲销原流水（新增回库在上一分支已随流水一并落库）。
        if (rejectedChanged && row.rejectedMovementId() != null) {
            BigDecimal delta = newRejected.subtract(oldRejected);
            long returnMaterial = row.workshopId() == queries.workshopIdByCode("WS-ROD")
                    ? queries.plateMaterialId() : queries.rodMaterialId();
            stock.postMovement(returnMaterial, "CORRECTION", null, row.taskId(),
                    "REJECT_CORRECTION", String.valueOf(str(body, "requestId")), 1,
                    str(body, "requestId"), newDate, delta, str(body, "operatorName"),
                    str(body, "reason"), row.rejectedMovementId(), row.workshopId());
        }
        changeLogs.insert(new ChangeLogWrite("P2_OUTPUT_RECORD", String.valueOf(outputId), "UPDATE",
                snapshotOf(row), snapshotOf(repo.findOutput(outputId)), str(body, "reason"),
                str(body, "operatorName"), (int) row.version(), (int) (row.version() + 1),
                str(body, "requestId")));
        if (!newDate.equals(row.actualDate())) {
            repo.bumpDayRevision(row.workshopId(), row.actualDate());
        }
        repo.bumpDayRevision(row.workshopId(), newDate);
        if (row.taskId() != null) {
            repo.bumpTaskVersion(row.taskId());
        }
        bumpGroupIfPresent(row.groupId());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("recordId", ProductionTypes.id(outputId));
        data.put("version", row.version() + 1);
        data.put("actualDate", newDate.toString());
        data.put("reviewState", confirmed ? "CONFIRMED" : "PENDING");
        data.put("appliedToStock", confirmed);
        data.put("qualifiedQuantityTon", ProductionTypes.ton(newTon));
        data.put("rejectedQuantityTon", ProductionTypes.ton(newRejected));
        data.put("stockDeltaTon", !confirmed || newTon.compareTo(row.qualifiedTon()) == 0 ? "0.000"
                : ProductionTypes.ton(newTon.subtract(row.qualifiedTon())));
        data.put("rejectedDeltaTon", !confirmed || newRejected.compareTo(oldRejected) == 0 ? "0.000"
                : ProductionTypes.ton(newRejected.subtract(oldRejected)));
        if (!confirmed) {
            data.put("reviewTip", "该记录还没核对，改数只改登记值，库存与任务进度要等核对确认后才变。");
        }
        return data;
    }

    // ---------------------------------------------------------------- R14 零产出确认

    public Map<String, Object> confirmNoOutput(Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_NO_OUTPUT_CONFIRMATION", body,
                Map.class, () -> confirmNoOutputTx(body));
    }

    private Map<String, Object> confirmNoOutputTx(Map<String, Object> body) {
        String scope = str(body, "scope");
        if (!"TASK".equals(scope) && !"WORKSHOP_DAY".equals(scope)) {
            throw BusinessException.invalid("scope", "范围只允许 TASK 或 WORKSHOP_DAY。");
        }
        requireReason(str(body, "reason"), "确认无合格产出");
        LocalDate actualDate = ProductionTypes.parseDate("actualDate", str(body, "actualDate"), true);
        requireNotFuture(actualDate);
        long workshopId;
        Long taskId = null;
        if ("TASK".equals(scope)) {
            taskId = requireId(body, "taskId");
            ProductionRepository.TaskRow task = repo.lockTask(taskId);
            if (task == null) {
                throw BusinessException.notFound("任务不存在或已失效。");
            }
            stock.checkVersion(requireVersion(body, "expectedVersion"), task.version(), "任务版本");
            workshopId = task.workshopId();
            if (repo.workshopDayHasValidZero(workshopId, actualDate, taskId)) {
                throw new BusinessException(ErrorCode.STATE_CONFLICT, "该任务当日已存在有效的零产出确认。");
            }
            if (taskHasPositiveOutput(taskId, actualDate)) {
                throw new BusinessException(ErrorCode.STATE_CONFLICT,
                        "该任务当日已有合格称重，不能确认零产出。",
                        Map.of("conflicts", List.of(Map.of("recordType", "ROD_OUTPUT",
                                "scope", "TASK", "actualDate", actualDate.toString()))));
            }
        } else {
            workshopId = requireId(body, "workshopId");
            if (repo.workshopDayHasValidZero(workshopId, actualDate, null)) {
                throw new BusinessException(ErrorCode.STATE_CONFLICT, "该车间日已存在有效的整日零产出确认。");
            }
            if (repo.workshopDayHasPositiveOutput(workshopId, actualDate)) {
                throw new BusinessException(ErrorCode.STATE_CONFLICT,
                        "该车间当日已有合格称重，不能确认整日零产出。",
                        Map.of("conflicts", List.of(Map.of("recordType", "WIRE_OUTPUT",
                                "scope", "WORKSHOP_DAY", "actualDate", actualDate.toString()))));
            }
        }
        jdbc.update("""
                INSERT INTO p2_output_record
                    (record_type, workshop_id, task_id, actual_date, qualified_quantity_ton,
                     reason, operator_name)
                VALUES ('NO_OUTPUT', ?, ?, ?, 0, ?, ?)
                """, workshopId, taskId, Date.valueOf(actualDate), str(body, "reason"),
                str(body, "operatorName"));
        long recordId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        repo.bumpDayRevision(workshopId, actualDate);
        if (taskId != null) {
            repo.bumpTaskVersion(taskId);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("recordId", ProductionTypes.id(recordId));
        data.put("recordType", ProductionTypes.RT_NO_OUTPUT);
        data.put("version", repo.findOutput(recordId).version());
        data.put("scope", scope);
        data.put("workshopId", ProductionTypes.id(workshopId));
        data.put("actualDate", actualDate.toString());
        data.put("qualifiedQuantityTon", "0.000");
        data.put("missingItems", List.of());
        return data;
    }

    private boolean taskHasPositiveOutput(long taskId, LocalDate actualDate) {
        Long direct = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_output_record
                WHERE task_id = ? AND actual_date = ? AND record_type = 'QUALIFIED_OUTPUT'
                  AND voided_at IS NULL
                """, Long.class, taskId, Date.valueOf(actualDate));
        Long shared = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_output_task_share s
                JOIN p2_output_record o ON o.output_id = s.output_id
                WHERE s.task_id = ? AND o.actual_date = ? AND o.record_type = 'QUALIFIED_OUTPUT'
                  AND o.voided_at IS NULL
                """, Long.class, taskId, Date.valueOf(actualDate));
        return (direct != null && direct > 0) || (shared != null && shared > 0);
    }

    // ---------------------------------------------------------------- R15 任务结束

    public Map<String, Object> completeTask(long taskId, Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_TASK_COMPLETION",
                targetedBody(body, "taskId", taskId), Map.class, () -> completeTaskTx(taskId, body));
    }

    private Map<String, Object> completeTaskTx(long taskId, Map<String, Object> body) {
        ProductionRepository.TaskRow task = repo.lockTask(taskId);
        if (task == null) {
            throw BusinessException.notFound("任务不存在或已失效。");
        }
        stock.checkVersion(requireVersion(body, "expectedVersion"), task.version(), "任务版本");
        if ("COMPLETED".equals(task.status())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "任务已登记结束。");
        }
        LocalDate actualDate = ProductionTypes.parseDate("actualDate", str(body, "actualDate"), true);
        requireNotFuture(actualDate);
        requireNotBeforePlanned(actualDate, task);
        LocalDateTime stoppedAt = ProductionTypes.toDbTime(
                ProductionTypes.parseTime("stoppedAt", str(body, "stoppedAt"), true));
        boolean hasWeighing = repo.taskHasWeighing(taskId);
        if (!hasWeighing && !repo.taskHasNoOutput(taskId)) {
            requireReason(str(body, "reason"), "任务尚未称重即结束，登记待统计");
        }
        // 结束即定稿：还有待核对产量时不允许结束，否则任务标为已结束后再核对，
        // 已完成的产量与完成比例会被二次改写，事后无法解释差额从哪来。
        BigDecimal pendingTon = repo.taskPendingTon(taskId);
        if (pendingTon.compareTo(BigDecimal.ZERO) > 0) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "该任务还有 " + ProductionTypes.ton(pendingTon)
                            + " 吨产量未核对：请先到「实际记录 → 核对当日记录」完成核对再结束任务。");
        }

        // 停止事实入时间线：该任务有没填停工的片段就全部补全（不止最近一段），
        // 结束即定稿，遗留片段按结束时的停工时间收口，避免「已结束却仍显示进行中」。
        // 已有完整开工/停工片段时不再补一条只有停工时间的记录，否则会和已有片段重叠成
        // 「未登记 ~ 结束时间」的重复行；只有从未登记过任何开工/停工片段时才补记结束时间。
        if (closeAllOpenExecutions(taskId, stoppedAt) == 0 && !hasAnyExecution(taskId)) {
            // 结束表单填的是 reason（差额原因也写这里），原先只取 notes 导致填的原因丢掉，差额无从解释。
            String endReason = str(body, "reason");
            if (endReason == null || endReason.isBlank()) {
                endReason = str(body, "notes");
            }
            jdbc.update("""
                    INSERT INTO p2_output_record
                        (record_type, workshop_id, task_id, actual_date, stopped_at, reason, operator_name)
                    VALUES ('EXECUTION', ?, ?, ?, ?, ?, ?)
                    """, task.workshopId(), taskId, Date.valueOf(actualDate), stoppedAt,
                    endReason, str(body, "operatorName"));
        }
        repo.completeTask(taskId);
        // 结束本身也是当日的一条事实（停机时间/原因），写入后该日的「已录全」必须失效，
        // 否则时间线上多了一条结束记录，台账仍显示当天已核对完毕。
        repo.bumpDayRevision(task.workshopId(), actualDate);

        // 未用预留释放；成品交付预留（DIRECT_OUTPUT）由成品归属支撑，不随任务结束释放。
        BigDecimal released = BigDecimal.ZERO;
        if (body.get("releaseUnusedReservations") == null
                || Boolean.TRUE.equals(body.get("releaseUnusedReservations"))) {
            for (StockService.ReservationRow reservation : stock.lockReservationsByTask(taskId)) {
                if ("DIRECT_OUTPUT".equals(reservation.sourceType())) {
                    continue;
                }
                BigDecimal remaining = reservation.reservedTon().subtract(reservation.consumedTon())
                        .subtract(reservation.releasedTon());
                released = released.add(stock.releaseReservation(reservation, remaining));
            }
        }

        ProductionRepository.TaskRow after = repo.findTask(taskId);
        BigDecimal actual = hasWeighing ? repo.taskQualifiedTon(taskId) : null;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("taskId", ProductionTypes.id(taskId));
        data.put("taskVersion", after.version());
        data.put("actualDate", actualDate.toString());
        data.put("stoppedAt", ProductionTypes.time(stoppedAt));
        data.put("plannedQualifiedTon", ProductionTypes.ton(task.plannedQualifiedTon()));
        data.put("actualQualifiedTon", ProductionTypes.ton(actual));
        data.put("varianceTon", actual == null ? null
                : ProductionTypes.ton(actual.subtract(task.plannedQualifiedTon())));
        data.put("releasedReservationTon", ProductionTypes.ton(released));
        data.put("weighingState", hasWeighing ? ProductionTypes.WEIGH_RECORDED
                : (repo.taskHasNoOutput(taskId) ? ProductionTypes.WEIGH_CONFIRMED_ZERO
                : ProductionTypes.WEIGH_PENDING));
        List<String> pending = new ArrayList<>();
        if (!hasWeighing && !repo.taskHasNoOutput(taskId)) {
            pending.add("QUALIFIED_WEIGHING");
        }
        data.put("pendingItems", pending);
        return data;
    }

    // ---------------------------------------------------------------- R16 订单生产结束

    public Map<String, Object> completeOrder(long orderId, Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_ORDER_COMPLETION",
                targetedBody(body, "orderId", orderId), Map.class, () -> completeOrderTx(orderId, body));
    }

    private Map<String, Object> completeOrderTx(long orderId, Map<String, Object> body) {
        ProductionRepository.OrderRow order = repo.lockOrder(orderId);
        if (order == null) {
            throw BusinessException.notFound("订单不存在。");
        }
        stock.checkVersion(requireVersion(body, "expectedVersion"), order.version(), "订单版本");
        if (!"PENDING".equals(order.productionResult())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "订单生产已结束，不能重复操作。");
        }
        String endingType = str(body, "endingType");
        if (!"NORMAL".equals(endingType) && !"SHORTFALL".equals(endingType)) {
            throw BusinessException.invalid("endingType", "结束类型只允许 NORMAL 或 SHORTFALL。");
        }
        BigDecimal allocated = repo.orderAllocatedTon(orderId);
        if ("NORMAL".equals(endingType)) {
            if (allocated.compareTo(order.requiredTon()) < 0) {
                throw new BusinessException(ErrorCode.MISSING_REQUIRED_DATA,
                        "合格成品归属尚未达到订单要求量，不能按正常结束；确属不再追加时请选择不足量结束。",
                        Map.of("requiredQuantityTon", ProductionTypes.ton(order.requiredTon()),
                                "allocatedQuantityTon", ProductionTypes.ton(allocated)));
            }
        } else {
            requireReason(str(body, "reason"), "不足量结束");
        }
        String result = "NORMAL".equals(endingType) ? "NORMAL_COMPLETED" : "SHORTFALL_COMPLETED";
        LocalDateTime completedAt = StockService.now();
        repo.completeOrder(orderId, result, str(body, "reason"), completedAt);
        ProductionRepository.OrderRow after = repo.lockOrder(orderId);
        BigDecimal shortfall = order.requiredTon().subtract(allocated).max(BigDecimal.ZERO);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("orderId", ProductionTypes.id(orderId));
        data.put("productionResult", result);
        data.put("requiredQuantityTon", ProductionTypes.ton(order.requiredTon()));
        data.put("actualQualifiedQuantityTon", ProductionTypes.ton(allocated));
        data.put("shortfallTon", ProductionTypes.ton(shortfall));
        data.put("deliveryResult", after.deliveryResult());
        data.put("accountingState", after.accountingState());
        data.put("version", after.version());
        data.put("completedAt", ProductionTypes.time(completedAt));
        return data;
    }

    // ---------------------------------------------------------------- 计划外独立任务

    /**
     * 建一条计划外生产任务（会议第 3 条：计划外不是「补录记录」，而是独立任务）。
     *
     * <p>计划外任务同样占车间产能，因此建任务时就把当日已排产量算进来做硬校验——
     * 超产能直接拒绝，而不是登记完产量再提示。</p>
     */
    public Map<String, Object> createUnplannedTask(Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        requireReason(str(body, "reason"), "计划外生产任务");
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_UNPLANNED_TASK", body,
                Map.class, () -> createUnplannedTaskTx(body));
    }

    private Map<String, Object> createUnplannedTaskTx(Map<String, Object> body) {
        long workshopId = requireId(body, "workshopId");
        long materialId = requireId(body, "materialId");
        validateGroupProduct(workshopId, materialId);
        LocalDate productionDate = ProductionTypes.parseDate("productionDate",
                str(body, "productionDate"), true);
        // 计划外任务是「排产」不是「补旧账」：可以排在今天或之后（当天产能排满时顺延到后面补产）。
        // 已经发生但没建任务的历史生产走「历史补录」(recordUnplanned)，那边才是只认过去/今天。
        if (productionDate.isBefore(LocalDate.now(ProductionTypes.ZONE))) {
            throw BusinessException.invalid("productionDate",
                    "计划外任务的日期只能选今天或之后；补录已发生的生产请用「历史补录」。");
        }
        BigDecimal planned = ProductionTypes.parseTon("plannedQualifiedTon",
                str(body, "plannedQualifiedTon"), true);
        if (planned.compareTo(BigDecimal.ZERO) <= 0) {
            throw BusinessException.invalid("plannedQualifiedTon", "计划量必须大于零。");
        }
        // 补产来源：从欠产任务点「补产」建的任务，记下被补的原任务；
        // 后续它核对确认入库的合格量会作为共享产出挂回原任务，原任务欠产随之归零。
        Long sourceTaskId = null;
        if (body.get("sourceTaskId") != null && !String.valueOf(body.get("sourceTaskId")).isBlank()) {
            sourceTaskId = requireId(body, "sourceTaskId");
            ProductionRepository.TaskRow source = repo.lockTask(sourceTaskId);
            if (source == null) {
                throw BusinessException.notFound("被补产的任务不存在或已失效。");
            }
            if (source.workshopId() != workshopId) {
                throw BusinessException.invalid("sourceTaskId", "补产任务必须与欠产任务同车间。");
            }
        }

        // 先用产能行把同一车间的排产判定串行化，再读已排产量：并发建任务时后到的请求
        // 会等前一个提交，读到新值并按新值校验，避免两边都按旧值通过。
        BigDecimal capacity = repo.lockWorkshopCapacity(workshopId, productionDate);
        BigDecimal committed = repo.lockWorkshopDayPlannedTon(workshopId, productionDate);
        BigDecimal total = committed.add(planned);
        if (capacity != null && total.compareTo(capacity) > 0) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "超出车间当日产能：上限 " + ProductionTypes.ton(capacity) + " 吨，已排产 "
                            + ProductionTypes.ton(committed) + " 吨，本次 " + ProductionTypes.ton(planned)
                            + " 吨合计 " + ProductionTypes.ton(total) + " 吨，超出 "
                            + ProductionTypes.ton(total.subtract(capacity)) + " 吨。请减少数量或改期。");
        }

        long taskId = repo.insertUnplannedTask(workshopId, materialId, productionDate, planned,
                sourceTaskId);
        // 计划外必须有据可查：原因、数量、日期一并留存，否则事后无法解释为什么多出这一批。
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("origin", ProductionTypes.ORIGIN_UNPLANNED);
        audit.put("workshopId", ProductionTypes.id(workshopId));
        audit.put("productionDate", productionDate.toString());
        audit.put("plannedQualifiedTon", ProductionTypes.ton(planned));
        if (sourceTaskId != null) {
            audit.put("sourceTaskId", ProductionTypes.id(sourceTaskId));
        }
        changeLogs.insert(new ChangeLogWrite("P2_PLAN_TASK", String.valueOf(taskId), "CREATE",
                null, audit, str(body, "reason"), str(body, "operatorName"), null, 0,
                str(body, "requestId")));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("taskId", ProductionTypes.id(taskId));
        data.put("origin", ProductionTypes.ORIGIN_UNPLANNED);
        data.put("workshopId", ProductionTypes.id(workshopId));
        data.put("materialId", ProductionTypes.id(materialId));
        data.put("productionDate", productionDate.toString());
        data.put("plannedQualifiedTon", ProductionTypes.ton(planned));
        data.put("workshopDayPlannedTon", ProductionTypes.ton(total));
        data.put("dailyCapacityTon", capacity == null ? null : ProductionTypes.ton(capacity));
        if (sourceTaskId != null) {
            data.put("sourceTaskId", ProductionTypes.id(sourceTaskId));
        }
        data.put("version", 0);
        return data;
    }

    /**
     * 撤销计划外任务：只允许撤销「还没有任何生产事实」的空任务（建错了、还没开工）。
     *
     * <p>已经登记过投料/称重/开工/交接的任务有真实事实，不能撤销——那属于生产记录，只能走更正；
     * 撤销只把任务状态置 CANCELLED 并释放当日产能，不删任何记录，留变更日志可追溯。</p>
     */
    public Map<String, Object> cancelUnplannedTask(long taskId, Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        requireReason(str(body, "reason"), "撤销计划外任务");
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_UNPLANNED_TASK_CANCEL",
                targetedBody(body, "taskId", taskId), Map.class,
                () -> cancelUnplannedTaskTx(taskId, body));
    }

    private Map<String, Object> cancelUnplannedTaskTx(long taskId, Map<String, Object> body) {
        ProductionRepository.TaskRow task = repo.lockTask(taskId);
        if (task == null) {
            throw BusinessException.notFound("任务不存在或已失效。");
        }
        stock.checkVersion(requireVersion(body, "expectedVersion"), task.version(), "任务版本");
        if (!ProductionTypes.ORIGIN_UNPLANNED.equals(task.origin())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "只有计划外任务可以撤销；计划内任务请在「订单与计划」里取消计划。");
        }
        if ("COMPLETED".equals(task.status())) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "任务已登记结束，不能撤销。");
        }
        if (repo.taskHasAnyFacts(taskId)) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT,
                    "该任务已有生产记录（投料/称重/开工/交接），不能撤销；如数量有误请走更正。");
        }
        repo.cancelTask(taskId);
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("status", "CANCELLED");
        audit.put("taskId", ProductionTypes.id(taskId));
        changeLogs.insert(new ChangeLogWrite("P2_PLAN_TASK", String.valueOf(taskId), "CANCEL",
                Map.of("status", task.status()), audit, str(body, "reason"),
                str(body, "operatorName"), (int) task.version(), (int) (task.version() + 1),
                str(body, "requestId")));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("taskId", ProductionTypes.id(taskId));
        data.put("status", "CANCELLED");
        data.put("version", task.version() + 1);
        return data;
    }

    // ---------------------------------------------------------------- R17 计划外补录

    public Map<String, Object> recordUnplanned(Map<String, Object> body) {
        requireRequestId(str(body, "requestId"));
        requireOperator(str(body, "operatorName"));
        String recordType = str(body, "recordType");
        requireReason(str(body, "reason"), "计划外补录");
        return idempotency.execute(str(body, "requestId"), "PRODUCTION_UNPLANNED_RECORD", body,
                Map.class, () -> recordUnplannedTx(body, recordType));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> recordUnplannedTx(Map<String, Object> body, String recordType) {
        Map<String, Object> fact = body.get("fact") instanceof Map<?, ?> raw
                ? (Map<String, Object>) raw : null;
        if (fact == null) {
            throw BusinessException.invalid("fact", "必须提供首笔事实内容。");
        }
        Long groupId = optionalId(body, "productionGroupId");
        ProductionRepository.GroupRow group = null;
        long workshopId;
        long materialId;
        if (groupId != null) {
            // 追加沿用组车间与产品；请求里若显式给出则须一致。
            group = repo.lockGroup(groupId);
            if (group == null) {
                throw BusinessException.notFound("归集组不存在。");
            }
            stock.checkVersion(requireVersion(body, "expectedVersion"), group.version(), "归集组版本");
            workshopId = group.workshopId();
            materialId = group.materialId();
            if (body.get("workshopId") != null && optionalId(body, "workshopId") != workshopId) {
                throw BusinessException.invalid("workshopId", "追加事实必须沿用归集组的车间。");
            }
            if (body.get("materialId") != null && optionalId(body, "materialId") != materialId) {
                throw BusinessException.invalid("materialId", "追加事实必须沿用归集组的产品。");
            }
        } else {
            workshopId = requireId(body, "workshopId");
            materialId = requireId(body, "materialId");
            validateGroupProduct(workshopId, materialId);
        }
        LocalDate anchorDate = ProductionTypes.parseDate("anchorActualDate",
                str(body, "anchorActualDate"), true);
        LocalDate factDate = ProductionTypes.parseDate("fact.actualDate",
                str(fact, "actualDate"), true);
        requireNotFuture(factDate);
        if (!anchorDate.equals(factDate)) {
            throw BusinessException.invalid("anchorActualDate", "首笔事实的实际日必须与归集首日一致。");
        }

        return switch (recordType) {
            case ProductionTypes.RT_EXECUTION -> unplannedExecution(group, workshopId, materialId,
                    anchorDate, factDate, fact, body, groupId == null);
            case ProductionTypes.RT_PLATE_INPUT -> unplannedPlateInput(group, workshopId, materialId,
                    anchorDate, factDate, fact, body, groupId == null);
            case ProductionTypes.RT_ROD_HANDOVER -> unplannedHandover(group, workshopId, materialId,
                    anchorDate, factDate, fact, body, groupId == null);
            case ProductionTypes.RT_ROD_OUTPUT -> unplannedRodOutput(group, workshopId, materialId,
                    anchorDate, factDate, fact, body, groupId == null);
            case ProductionTypes.RT_WIRE_OUTPUT -> unplannedWireOutput(group, workshopId, materialId,
                    anchorDate, factDate, fact, body, groupId == null);
            default -> throw BusinessException.invalid("recordType", "计划外补录不支持该记录类型。");
        };
    }

    private void validateGroupProduct(long workshopId, long materialId) {
        long rodWorkshop = queries.workshopIdByCode("WS-ROD");
        if (workshopId == rodWorkshop) {
            if (materialId != queries.rodMaterialId()) {
                throw BusinessException.invalid("materialId", "车间一补录组的产出产品固定为直径 8mm 铜杆。");
            }
            return;
        }
        ProductionRepository.MaterialRow material = repo.findMaterial(materialId);
        if (material == null || !"FINISHED_WIRE".equals(material.type())) {
            throw BusinessException.invalid("materialId", "车间二补录组的产出产品必须为铜丝规格。");
        }
    }

    private long ensureGroup(ProductionRepository.GroupRow group, long workshopId, long materialId,
                             LocalDate anchorDate, Map<String, Object> body) {
        if (group != null) {
            return group.groupId();
        }
        return repo.insertGroup(ProductionTypes.GROUP_ORIGIN_UNPLANNED, workshopId, materialId,
                anchorDate, str(body, "operatorName"), str(body, "reason"));
    }

    private Map<String, Object> unplannedGroupEnvelope(long groupId, long groupVersion,
                                                       String recordType, long recordId,
                                                       Map<String, Object> extra) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("source", ProductionTypes.SOURCE_UNPLANNED);
        data.put("productionGroupId", ProductionTypes.id(groupId));
        data.put("groupVersion", groupVersion);
        data.put("recordType", recordType);
        data.put("recordId", ProductionTypes.id(recordId));
        data.putAll(extra);
        return data;
    }

    private Map<String, Object> unplannedExecution(ProductionRepository.GroupRow group,
                                                   long workshopId, long materialId,
                                                   LocalDate anchorDate, LocalDate factDate,
                                                   Map<String, Object> fact, Map<String, Object> body,
                                                   boolean createGroup) {
        long groupId = createGroup ? ensureGroup(null, workshopId, materialId, anchorDate, body)
                : group.groupId();
        LocalDateTime startedAt = ProductionTypes.toDbTime(
                ProductionTypes.parseTime("fact.startedAt", str(fact, "startedAt"), false));
        LocalDateTime stoppedAt = ProductionTypes.toDbTime(
                ProductionTypes.parseTime("fact.stoppedAt", str(fact, "stoppedAt"), false));
        if (startedAt == null && stoppedAt == null) {
            throw BusinessException.invalid("fact.startedAt", "执行事实至少要有起或止时间。");
        }
        jdbc.update("""
                INSERT INTO p2_output_record
                    (record_type, workshop_id, production_group_id, actual_date, started_at,
                     stopped_at, reason, operator_name)
                VALUES ('EXECUTION', ?, ?, ?, ?, ?, ?, ?)
                """, workshopId, groupId, Date.valueOf(factDate), startedAt, stoppedAt,
                str(body, "reason"), str(body, "operatorName"));
        long recordId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        long groupVersion = bumpGroup(groupId);
        repo.bumpDayRevision(workshopId, factDate);
        return unplannedGroupEnvelope(groupId, groupVersion, ProductionTypes.RT_EXECUTION, recordId,
                Map.of("actualDate", factDate.toString(), "version",
                        repo.findOutput(recordId).version()));
    }

    private Map<String, Object> unplannedPlateInput(ProductionRepository.GroupRow group,
                                                    long workshopId, long materialId,
                                                    LocalDate anchorDate, LocalDate factDate,
                                                    Map<String, Object> fact, Map<String, Object> body,
                                                    boolean createGroup) {
        if (workshopId != queries.workshopIdByCode("WS-ROD")) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "铜板投料只属于车间一。");
        }
        long groupId = ensureGroup(group, workshopId, materialId, anchorDate, body);
        BigDecimal inputTon = ProductionTypes.parseTon("fact.inputQuantityTon",
                str(fact, "inputQuantityTon"), true);
        if (inputTon.compareTo(BigDecimal.ZERO) <= 0) {
            throw BusinessException.invalid("fact.inputQuantityTon", "本次投入量必须大于零。");
        }
        BigDecimal amountYuan = ProductionTypes.parseYuan("fact.materialAmountYuan",
                str(fact, "materialAmountYuan"), false);
        long plateMaterial = queries.plateMaterialId();
        StockService.MovementResult movement = stock.postMovement(plateMaterial, "PRODUCTION_ISSUE",
                null, null, "PLATE_INPUT", String.valueOf(str(body, "requestId")), 1,
                str(body, "requestId"), factDate, inputTon.negate(), str(body, "operatorName"),
                null, null, workshopId);
        jdbc.update("""
                INSERT INTO p2_plate_input
                    (material_id, movement_id, production_group_id, actual_date, input_quantity_ton,
                     material_amount_yuan, operator_name)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, plateMaterial, movement.movementId(), groupId, Date.valueOf(factDate), inputTon,
                amountYuan, str(body, "operatorName"));
        long inputId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        long groupVersion = bumpGroup(groupId);
        repo.bumpDayRevision(workshopId, factDate);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("inputId", ProductionTypes.id(inputId));
        extra.put("version", repo.findPlateInput(inputId).version());
        extra.put("actualDate", factDate.toString());
        extra.put("movementId", ProductionTypes.id(movement.movementId()));
        extra.put("accountingState", amountYuan == null ? "PENDING" : "READY");
        extra.put("missingItems", amountYuan == null ? List.of("materialAmountYuan") : List.of());
        return unplannedGroupEnvelope(groupId, groupVersion, ProductionTypes.RT_PLATE_INPUT, inputId,
                extra);
    }

    private Map<String, Object> unplannedHandover(ProductionRepository.GroupRow group,
                                                  long workshopId, long materialId,
                                                  LocalDate anchorDate, LocalDate factDate,
                                                  Map<String, Object> fact, Map<String, Object> body,
                                                  boolean createGroup) {
        if (workshopId != queries.workshopIdByCode("WS-WIRE")) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "领杆交出只属于车间二。");
        }
        long groupId = ensureGroup(group, workshopId, materialId, anchorDate, body);
        BigDecimal sentTon = ProductionTypes.parseTon("fact.sentQuantityTon",
                str(fact, "sentQuantityTon"), true);
        if (sentTon.compareTo(BigDecimal.ZERO) <= 0) {
            throw BusinessException.invalid("fact.sentQuantityTon", "实际交出量必须大于零。");
        }
        LocalDateTime sentAt = ProductionTypes.toDbTime(
                ProductionTypes.parseTime("fact.sentAt", str(fact, "sentAt"), true));
        BigDecimal receivedTon = ProductionTypes.parseTon("fact.receivedQuantityTon",
                str(fact, "receivedQuantityTon"), false);
        LocalDateTime receivedAt = ProductionTypes.toDbTime(
                ProductionTypes.parseTime("fact.receivedAt", str(fact, "receivedAt"), false));
        validateReceivedPair(receivedTon, receivedAt, sentAt);
        ReleaseDecision release = checkRelease(sentTon, receivedTon, fact, str(body, "operatorName"));
        Long orderId = optionalId(fact, "orderId");

        StockService.MovementResult movement = stock.postMovement(queries.rodMaterialId(),
                "PRODUCTION_ISSUE", orderId, null, "ROD_HANDOVER",
                String.valueOf(str(body, "requestId")), 1, str(body, "requestId"), factDate,
                sentTon.negate(), str(body, "operatorName"), null, null, workshopId);
        jdbc.update("""
                INSERT INTO p2_rod_handover
                    (production_group_id, order_id, movement_id, sent_quantity_ton,
                     received_quantity_ton, sent_at, received_at, release_reason, released_by,
                     released_at, operator_name)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, groupId, orderId, movement.movementId(), sentTon, receivedTon, sentAt,
                receivedAt, release.reason(), release.releasedBy(), release.releasedAt(),
                str(body, "operatorName"));
        long handoverId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        long groupVersion = bumpGroup(groupId);
        repo.bumpDayRevision(workshopId, factDate);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("handoverId", ProductionTypes.id(handoverId));
        extra.put("version", repo.findHandover(handoverId).version());
        extra.put("actualDate", factDate.toString());
        extra.put("movementId", ProductionTypes.id(movement.movementId()));
        extra.put("handoverState", receivedTon == null ? ProductionTypes.HANDOVER_PENDING_RECEIPT
                : ProductionTypes.HANDOVER_CONFIRMED);
        return unplannedGroupEnvelope(groupId, groupVersion, ProductionTypes.RT_ROD_HANDOVER,
                handoverId, extra);
    }

    private Map<String, Object> unplannedRodOutput(ProductionRepository.GroupRow group,
                                                   long workshopId, long materialId,
                                                   LocalDate anchorDate, LocalDate factDate,
                                                   Map<String, Object> fact, Map<String, Object> body,
                                                   boolean createGroup) {
        if (workshopId != queries.workshopIdByCode("WS-ROD")) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "Φ8 铜杆称重只属于车间一。");
        }
        long groupId = ensureGroup(group, workshopId, materialId, anchorDate, body);
        BigDecimal qualified = ProductionTypes.parseTon("fact.qualifiedQuantityTon",
                str(fact, "qualifiedQuantityTon"), true);
        if (qualified.compareTo(BigDecimal.ZERO) <= 0) {
            throw BusinessException.invalid("fact.qualifiedQuantityTon", "新增称重必须大于零。");
        }
        // 不合格量由核对时按「投入 − 合格」自动计算，补录时不填。
        BigDecimal rejected = BigDecimal.ZERO.setScale(3);
        List<Map<String, Object>> inputRefs = new ArrayList<>();
        if (fact.get("inputIds") instanceof List<?> inputIds) {
            for (Object raw : inputIds) {
                long inputId = Long.parseLong(String.valueOf(raw));
                ProductionRepository.PlateInputRow input = repo.findPlateInput(inputId);
                if (input == null || !Long.valueOf(groupId).equals(input.groupId())) {
                    throw BusinessException.invalid("fact.inputIds", "投料依据必须属于同一归集组。");
                }
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("inputId", inputId);
                ref.put("inputQuantityTon", ProductionTypes.ton(input.inputTon()));
                inputRefs.add(ref);
            }
        }
        BigDecimal inputSnapshot = plateInputTonOfGroup(groupId, factDate);
        // 计划外补录同样不能凭空产出：没有投料就称重，核对确认后库存会多出一批无来源成品。
        assertQualifiedWithinInput(null, groupId, workshopId, factDate, qualified, null, null);
        jdbc.update("""
                INSERT INTO p2_output_record
                    (record_type, workshop_id, production_group_id, material_id, actual_date,
                     qualified_quantity_ton, rejected_quantity_ton, input_quantity_ton,
                     review_state, operator_name)
                VALUES ('QUALIFIED_OUTPUT', ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?)
                """, workshopId, groupId, queries.rodMaterialId(), Date.valueOf(factDate),
                qualified, rejected, inputSnapshot, str(body, "operatorName"));
        long outputId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.update("UPDATE p2_output_record SET input_references = CAST(? AS JSON) "
                + "WHERE output_id = ?", toJson(inputRefs), outputId);
        long groupVersion = bumpGroup(groupId);
        repo.bumpDayRevision(workshopId, factDate);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("outputId", ProductionTypes.id(outputId));
        extra.put("version", repo.findOutput(outputId).version());
        extra.put("actualDate", factDate.toString());
        extra.put("reviewState", "PENDING");
        extra.put("inputQuantityTon", ProductionTypes.ton(inputSnapshot));
        extra.put("qualifiedQuantityTon", ProductionTypes.ton(qualified));
        extra.put("rejectedQuantityTon", ProductionTypes.ton(rejected));
        extra.put("reviewTip", "计划外产量已登记为待核对：核对确认后才入库。");
        String capacity = capacityWarning(workshopId, factDate, qualified);
        if (capacity != null) {
            extra.put("capacityWarning", capacity);
        }
        return unplannedGroupEnvelope(groupId, groupVersion, ProductionTypes.RT_ROD_OUTPUT, outputId,
                extra);
    }

    private Map<String, Object> unplannedWireOutput(ProductionRepository.GroupRow group,
                                                    long workshopId, long materialId,
                                                    LocalDate anchorDate, LocalDate factDate,
                                                    Map<String, Object> fact, Map<String, Object> body,
                                                    boolean createGroup) {
        if (workshopId != queries.workshopIdByCode("WS-WIRE")) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "铜丝称重只属于车间二。");
        }
        long groupId = ensureGroup(group, workshopId, materialId, anchorDate, body);
        BigDecimal qualified = ProductionTypes.parseTon("fact.qualifiedQuantityTon",
                str(fact, "qualifiedQuantityTon"), true);
        if (qualified.compareTo(BigDecimal.ZERO) <= 0) {
            throw BusinessException.invalid("fact.qualifiedQuantityTon", "新增称重必须大于零。");
        }
        BigDecimal rejected = BigDecimal.ZERO.setScale(3);
        List<Map<String, Object>> rodUseRefs = parseRodUseReferences(fact.get("rodUseReferences"));
        List<Map<String, Object>> allocationCommands = parseAllocations(fact.get("allocations"));
        Map<Long, ProductionRepository.OrderRow> lockedOrders = lockAllocationOrders(fact,
                allocationCommands);

        // 产量先登记为待核对，核对确认时才入库并回炉不合格品。
        BigDecimal inputSnapshot = rodUseTonOfGroup(groupId, factDate);
        // 计划外铜丝称重同样要求先有领杆交接，否则核对确认时会凭空生成成品库存。
        assertQualifiedWithinInput(null, groupId, workshopId, factDate, qualified, null, null);
        jdbc.update("""
                INSERT INTO p2_output_record
                    (record_type, workshop_id, production_group_id, material_id, actual_date,
                     qualified_quantity_ton, rejected_quantity_ton, input_quantity_ton,
                     review_state, operator_name)
                VALUES ('QUALIFIED_OUTPUT', ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?)
                """, workshopId, groupId, materialId, Date.valueOf(factDate), qualified, rejected,
                inputSnapshot, str(body, "operatorName"));
        long outputId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);

        List<Map<String, Object>> adjustments = new ArrayList<>();
        List<Map<String, Object>> allocationResults = new ArrayList<>();
        BigDecimal allocatedTotal = BigDecimal.ZERO;
        for (Map<String, Object> command : allocationCommands) {
            long orderId = requireId(command, "orderId");
            ProductionRepository.OrderRow order = lockedOrders.get(orderId);
            if (order == null) {
                throw BusinessException.notFound("归属订单 " + orderId + " 不存在。");
            }
            if (order.wireMaterialId() != materialId) {
                throw BusinessException.invalid("fact.allocations", "订单归属的规格必须与本次称重一致。");
            }
            BigDecimal requested = ProductionTypes.parseTon("quantityTon",
                    str(command, "quantityTon"), true);
            BigDecimal remaining = repo.orderRemainingTon(order);
            BigDecimal applied = requested.min(remaining);
            if (applied.compareTo(BigDecimal.ZERO) > 0) {
                jdbc.update("""
                        INSERT INTO p2_stock_reservation
                            (material_id, order_id, source_type, source_id, source_line_no,
                             reserved_quantity_ton)
                        VALUES (?, ?, 'DIRECT_OUTPUT', ?, 1, ?)
                        """, materialId, orderId, "WIRE_OUTPUT:" + outputId, applied);
                long reservationId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
                jdbc.update("""
                        INSERT INTO p2_finished_allocation
                            (order_id, material_id, output_id, reservation_id, source_type,
                             original_quantity_ton, allocated_quantity_ton, operator_name)
                        VALUES (?, ?, ?, ?, 'DIRECT_OUTPUT', ?, ?, ?)
                        """, orderId, materialId, outputId, reservationId, applied, applied,
                        str(body, "operatorName"));
                allocatedTotal = allocatedTotal.add(applied);
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("orderId", ProductionTypes.id(orderId));
                result.put("allocationId", String.valueOf(jdbc.queryForObject(
                        "SELECT LAST_INSERT_ID()", Long.class)));
                result.put("reservationId", ProductionTypes.id(reservationId));
                result.put("quantityTon", ProductionTypes.ton(applied));
                allocationResults.add(result);
            }
            if (applied.compareTo(requested) < 0) {
                Map<String, Object> adjustment = new LinkedHashMap<>();
                adjustment.put("orderId", ProductionTypes.id(orderId));
                adjustment.put("code", "ORDER_REMAINING_LIMIT");
                adjustment.put("requestedQuantityTon", ProductionTypes.ton(requested));
                adjustment.put("allocatedQuantityTon", ProductionTypes.ton(applied));
                adjustments.add(adjustment);
            }
        }
        if (allocatedTotal.compareTo(qualified) > 0) {
            throw BusinessException.invalid("fact.allocations", "归属总量超过实测总量。");
        }
        jdbc.update("UPDATE p2_output_record SET input_references = CAST(? AS JSON) "
                + "WHERE output_id = ?", toJson(rodUseRefs), outputId);
        long groupVersion = bumpGroup(groupId);
        repo.bumpDayRevision(workshopId, factDate);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("outputId", ProductionTypes.id(outputId));
        extra.put("version", repo.findOutput(outputId).version());
        extra.put("actualDate", factDate.toString());
        extra.put("reviewState", "PENDING");
        extra.put("inputQuantityTon", ProductionTypes.ton(inputSnapshot));
        extra.put("qualifiedQuantityTon", ProductionTypes.ton(qualified));
        extra.put("rejectedQuantityTon", ProductionTypes.ton(rejected));
        extra.put("publicQuantityTon", ProductionTypes.ton(qualified.subtract(allocatedTotal)));
        extra.put("rodUseReferences", rodUseRefs);
        extra.put("allocations", allocationResults);
        extra.put("adjustments", adjustments);
        String capacity = capacityWarning(workshopId, factDate, qualified);
        if (capacity != null) {
            extra.put("capacityWarning", capacity);
        }
        return unplannedGroupEnvelope(groupId, groupVersion, ProductionTypes.RT_WIRE_OUTPUT, outputId,
                extra);
    }

    /**
     * 计划外补产的产能约束：当日该车间已有产量 + 本次产量是否超过产能上限。
     *
     * <p>上限取自 p2_capacity_override 的当日生效值；没有配置视为不限。
     * 超限只提示不硬拦——会议要求的「遵守产能约束」在页面提示后由排产人决定是否继续。</p>
     */
    private String capacityWarning(long workshopId, LocalDate actualDate, BigDecimal newTon) {
        BigDecimal cap = jdbc.query("""
                SELECT max_daily_output_ton FROM p2_capacity_override
                WHERE workshop_id = ? AND capacity_date = ? AND active = 1
                ORDER BY version DESC LIMIT 1
                """, rs -> rs.next() ? rs.getBigDecimal(1) : null, workshopId, Date.valueOf(actualDate));
        if (cap == null) {
            return null;
        }
        BigDecimal produced = jdbc.queryForObject("""
                SELECT COALESCE(SUM(qualified_quantity_ton), 0) FROM p2_output_record
                WHERE workshop_id = ? AND actual_date = ? AND record_type = 'QUALIFIED_OUTPUT'
                  AND voided_at IS NULL
                """, BigDecimal.class, workshopId, Date.valueOf(actualDate));
        BigDecimal total = (produced == null ? BigDecimal.ZERO : produced).add(newTon);
        if (total.compareTo(cap) <= 0) {
            return null;
        }
        return "产能提示：该车间当日产能上限 " + ProductionTypes.ton(cap) + " 吨，已登记 "
                + ProductionTypes.ton(produced == null ? BigDecimal.ZERO : produced)
                + " 吨，加上本次 " + ProductionTypes.ton(newTon) + " 吨将超出 "
                + ProductionTypes.ton(total.subtract(cap)) + " 吨，请评估对其他任务与交期的影响。";
    }

    private long bumpGroup(Long groupId) {
        if (groupId == null) {
            return 0;
        }
        repo.bumpGroupVersion(groupId);
        ProductionRepository.GroupRow after = repo.findGroup(groupId);
        return after == null ? 0 : after.version();
    }

    private void bumpGroupIfPresent(Long groupId) {
        if (groupId != null) {
            bumpGroup(groupId);
        }
    }

    // ---------------------------------------------------------------- 工具

    private static String str(Map<String, Object> body, String key) {
        Object value = body.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private long requireId(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            throw BusinessException.invalid(key, "该项为必填的数字编号。");
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException error) {
            throw BusinessException.invalid(key, "编号必须是十进制数字。");
        }
    }

    private Long optionalId(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException error) {
            throw BusinessException.invalid(key, "编号必须是十进制数字。");
        }
    }

    private List<Long> requireIdList(Map<String, Object> body, String key) {
        List<Long> ids = new ArrayList<>();
        if (body.get(key) instanceof List<?> list) {
            for (Object item : list) {
                try {
                    ids.add(Long.parseLong(String.valueOf(item)));
                } catch (NumberFormatException error) {
                    throw BusinessException.invalid(key, "编号列表必须是十进制数字。");
                }
            }
        }
        return ids;
    }

    private long requireVersion(Map<String, Object> body, String key) {
        Object value = body.get(key);
        if (value == null) {
            throw BusinessException.invalid(key, "写入必须携带当前版本号。");
        }
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException error) {
            throw BusinessException.invalid(key, "版本号必须是非负整数。");
        }
    }

    private Map<String, Object> snapshotOf(Object row) {
        return row == null ? null : Json.MAPPER.convertValue(row, Map.class);
    }
}
