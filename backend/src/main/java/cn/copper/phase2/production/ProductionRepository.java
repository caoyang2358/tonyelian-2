package cn.copper.phase2.production;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 生产记录模块的数据访问。事实行沿用原始 ID + 版本更正，
 * 读取口径：有效任务 = 所属计划 ACTIVE 且未被新计划取代。
 */
@Repository
public class ProductionRepository {

    private final JdbcTemplate jdbc;

    public ProductionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---------------------------------------------------------------- 基础行

    public record TaskRow(long taskId, long planId, long workshopId, long materialId,
                          LocalDate productionDate, int sequenceNo, String origin,
                          BigDecimal plannedQualifiedTon, BigDecimal plannedPlateTon,
                          BigDecimal plannedRodUseTon, String status, long version) {
    }

    public record OrderRow(long orderId, String orderNo, String customerName, long wireMaterialId,
                           BigDecimal requiredTon, LocalDate dueDate, String productionResult,
                           String deliveryResult, String accountingState, long version) {
    }

    /** 计划外任务没有 plan_id，因此计划关联走左连接，是否有效由 plan 状态或 origin 决定。 */
    private static final String TASK_SELECT = """
            SELECT t.task_id, t.plan_id, t.workshop_id, t.material_id, t.production_date, t.sequence_no,
                   t.origin, t.planned_qualified_ton, t.planned_plate_ton, t.planned_rod_use_ton,
                   t.status, t.version
            FROM p2_plan_task t
            LEFT JOIN p2_plan p ON p.plan_id = t.plan_id
            WHERE (t.plan_id IS NULL OR p.status = 'ACTIVE') AND t.superseded_by_plan_id IS NULL
              AND t.status <> 'CANCELLED'
            """;

    public TaskRow findTask(long taskId) {
        List<TaskRow> rows = jdbc.query(TASK_SELECT + " AND t.task_id = ?",
                (rs, n) -> mapTask(rs), taskId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 批量取任务状态：时间线要据此判断已结束任务的记录不能再改。 */
    public java.util.Map<Long, String> taskStatuses(java.util.Collection<Long> taskIds) {
        java.util.Map<Long, String> result = new java.util.HashMap<>();
        if (taskIds == null || taskIds.isEmpty()) {
            return result;
        }
        List<Object> args = new ArrayList<>(taskIds);
        String placeholders = String.join(",", java.util.Collections.nCopies(args.size(), "?"));
        jdbc.query("SELECT task_id, status FROM p2_plan_task WHERE task_id IN (" + placeholders + ")",
                rs -> {
                    result.put(rs.getLong("task_id"), rs.getString("status"));
                }, args.toArray());
        return result;
    }

    /** 锁定任务行（版本校验与状态更新前调用）。 */
    public TaskRow lockTask(long taskId) {
        List<TaskRow> rows = jdbc.query(TASK_SELECT.replace(
                        "SELECT t.task_id", "SELECT t.task_id").concat(" AND t.task_id = ? FOR UPDATE"),
                (rs, n) -> mapTask(rs), taskId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static TaskRow mapTask(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new TaskRow(rs.getLong("task_id"), rs.getLong("plan_id"), rs.getLong("workshop_id"),
                rs.getLong("material_id"), rs.getDate("production_date").toLocalDate(),
                rs.getInt("sequence_no"), rs.getString("origin"),
                rs.getBigDecimal("planned_qualified_ton"),
                rs.getBigDecimal("planned_plate_ton"), rs.getBigDecimal("planned_rod_use_ton"),
                rs.getString("status"), rs.getLong("version"));
    }

    public record TaskOrderRow(long taskOrderId, long taskId, long orderId, String demandKey,
                               String quantityKind, BigDecimal quantityTon, String orderNo) {
    }

    public List<TaskOrderRow> taskOrders(long taskId) {
        return jdbc.query("""
                SELECT to1.task_order_id, to1.task_id, to1.order_id, to1.demand_key,
                       to1.quantity_kind, to1.quantity_ton, o.order_no
                FROM p2_task_order to1
                JOIN p2_customer_order o ON o.order_id = to1.order_id
                WHERE to1.task_id = ? ORDER BY to1.task_order_id
                """, (rs, n) -> new TaskOrderRow(rs.getLong(1), rs.getLong(2), rs.getLong(3),
                rs.getString(4), rs.getString(5), rs.getBigDecimal(6), rs.getString(7)), taskId);
    }

    public OrderRow findOrder(long orderId) {
        List<OrderRow> rows = jdbc.query("""
                SELECT order_id, order_no, customer_name, wire_material_id, required_quantity_ton,
                       due_date, production_result, delivery_result, accounting_state, version
                FROM p2_customer_order WHERE order_id = ?
                """, (rs, n) -> new OrderRow(rs.getLong(1), rs.getString(2), rs.getString(3),
                rs.getLong(4), rs.getBigDecimal(5), rs.getDate(6).toLocalDate(), rs.getString(7),
                rs.getString(8), rs.getString(9), rs.getLong(10)), orderId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public OrderRow lockOrder(long orderId) {
        List<OrderRow> rows = jdbc.query("""
                SELECT order_id, order_no, customer_name, wire_material_id, required_quantity_ton,
                       due_date, production_result, delivery_result, accounting_state, version
                FROM p2_customer_order WHERE order_id = ? FOR UPDATE
                """, (rs, n) -> new OrderRow(rs.getLong(1), rs.getString(2), rs.getString(3),
                rs.getLong(4), rs.getBigDecimal(5), rs.getDate(6).toLocalDate(), rs.getString(7),
                rs.getString(8), rs.getString(9), rs.getLong(10)), orderId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public record MaterialRow(long materialId, String code, String name, String type,
                              String specification) {
    }

    public MaterialRow findMaterial(long materialId) {
        List<MaterialRow> rows = jdbc.query("""
                SELECT material_id, material_code, material_name, material_type, specification
                FROM p2_material WHERE material_id = ?
                """, (rs, n) -> new MaterialRow(rs.getLong(1), rs.getString(2), rs.getString(3),
                rs.getString(4), rs.getString(5)), materialId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ---------------------------------------------------------------- 任务列表

    public record TaskFilter(Long workshopId, Long orderId, LocalDate plannedFrom, LocalDate plannedTo,
                             LocalDate actualFrom, LocalDate actualTo, String executionState,
                             String taskState, int page, int pageSize) {
    }

    /** 列表行：任务本体 + 执行状态 + 产品名称规格（一次查出，避免逐任务回查）。 */
    public record TaskListRow(TaskRow task, String execState, String materialName,
                              String materialSpec) {
    }

    /**
     * 执行状态口径：已结束 &gt; 有开工未停工 &gt; 有停工片段 &gt; 有已核对产量（未登记开工也算进行中，
     * 否则会出现「有产量却显示未开始」）&gt; 未开始。列表与详情共用同一段 SQL，避免两处口径漂移。
     */
    private static final String EXEC_STATE_SQL = """
            CASE
              WHEN t.status = 'COMPLETED' THEN 'COMPLETED'
              WHEN EXISTS (SELECT 1 FROM p2_output_record o
                           WHERE o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                             AND o.review_state = 'CONFIRMED'
                             AND ((o.task_id = t.task_id AND NOT EXISTS (
                                     SELECT 1 FROM p2_output_task_share s
                                     WHERE s.output_id = o.output_id))
                                  OR EXISTS (SELECT 1 FROM p2_output_task_share s
                                     WHERE s.output_id = o.output_id AND s.task_id = t.task_id)))
                   THEN 'STOPPED'
              WHEN EXISTS (SELECT 1 FROM p2_output_record e
                           WHERE e.task_id = t.task_id AND e.record_type = 'EXECUTION'
                             AND e.voided_at IS NULL AND e.started_at IS NOT NULL
                             AND e.stopped_at IS NULL) THEN 'IN_PROGRESS'
              WHEN EXISTS (SELECT 1 FROM p2_output_record e
                           WHERE e.task_id = t.task_id AND e.record_type = 'EXECUTION'
                             AND e.voided_at IS NULL) THEN 'STOPPED'
              ELSE 'NOT_STARTED'
            END""";

    /**
     * 任务列表基础投影。执行状态在 SQL 里算好，筛选条件才能下推到分页之前——
     * 否则「先取一页再过滤」会漏数据、总数也会算错。
     */
    private static final String TASK_LIST_SELECT = """
            SELECT t.task_id, t.plan_id, t.workshop_id, t.material_id, t.production_date, t.sequence_no,
                   t.origin, t.planned_qualified_ton, t.planned_plate_ton, t.planned_rod_use_ton,
                   t.status, t.version,
                   m.material_name, m.specification,
            """ + EXEC_STATE_SQL + """
             AS exec_state
            FROM p2_plan_task t
            LEFT JOIN p2_plan p ON p.plan_id = t.plan_id
            JOIN p2_material m ON m.material_id = t.material_id
            WHERE (t.plan_id IS NULL OR p.status = 'ACTIVE') AND t.superseded_by_plan_id IS NULL
              AND t.status <> 'CANCELLED'
            """;

    /**
     * 任务已核对合格量（含多任务分摊），口径与 {@link #taskQualifiedTon(long)} 一致，
     * 但做成可 JOIN 的子查询，供整段聚合一次算完，避免逐任务回查。
     */
    private static final String TASK_CONFIRMED_JOIN = """
            LEFT JOIN (
                SELECT t.task_id,
                       (SELECT COALESCE(SUM(o.qualified_quantity_ton), 0)
                          FROM p2_output_record o
                         WHERE o.task_id = t.task_id AND o.record_type = 'QUALIFIED_OUTPUT'
                           AND o.voided_at IS NULL AND o.review_state = 'CONFIRMED'
                           AND NOT EXISTS (SELECT 1 FROM p2_output_task_share s
                                            WHERE s.output_id = o.output_id))
                     + (SELECT COALESCE(SUM(s.qualified_quantity_ton), 0)
                          FROM p2_output_task_share s
                          JOIN p2_output_record o ON o.output_id = s.output_id
                         WHERE s.task_id = t.task_id AND o.record_type = 'QUALIFIED_OUTPUT'
                           AND o.voided_at IS NULL AND o.review_state = 'CONFIRMED')
                       AS confirmed_ton,
                       (SELECT COUNT(*)
                          FROM p2_output_record o
                         WHERE (o.task_id = t.task_id OR EXISTS (
                                  SELECT 1 FROM p2_output_task_share s
                                   WHERE s.output_id = o.output_id AND s.task_id = t.task_id))
                           AND o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                           AND o.review_state = 'CONFIRMED')
                       AS confirmed_count,
                       (SELECT COUNT(*)
                          FROM p2_output_record o
                         WHERE (o.task_id = t.task_id OR EXISTS (
                                  SELECT 1 FROM p2_output_task_share s
                                   WHERE s.output_id = o.output_id AND s.task_id = t.task_id))
                           AND o.record_type = 'NO_OUTPUT' AND o.voided_at IS NULL)
                       AS zero_count
                  FROM p2_plan_task t
            ) q ON q.task_id = x.task_id
            """;

    /** 欠产汇总：区间内「已核对合格量 &lt; 计划合格量」的任务数与合计缺口。 */
    public record ShortfallSummary(long shortfallTaskCount, BigDecimal shortfallTon,
                                   long pendingTaskCount) {
    }

    /**
     * 欠产统计：与列表同一投影、同一筛选，只把分页换成整段聚合。
     *
     * <p>口径与完成率一致——只算已核对的合格量；一条称重都没确认的任务不算欠产，
     * 单独计为「待统计」，否则会把「还没称」误报成「欠产」。</p>
     */
    public ShortfallSummary shortfallSummary(TaskFilter filter) {
        StringBuilder sql = new StringBuilder("SELECT ")
                .append("COALESCE(SUM(CASE WHEN (q.confirmed_count > 0 OR q.zero_count > 0) ")
                .append("AND q.confirmed_ton < x.planned_qualified_ton THEN 1 ELSE 0 END), 0) ")
                .append("AS shortfall_tasks, ")
                .append("COALESCE(SUM(CASE WHEN (q.confirmed_count > 0 OR q.zero_count > 0) ")
                .append("AND q.confirmed_ton < x.planned_qualified_ton ")
                .append("THEN x.planned_qualified_ton - q.confirmed_ton ELSE 0 END), 0) ")
                .append("AS shortfall_ton, ")
                .append("COALESCE(SUM(CASE WHEN q.confirmed_count = 0 AND q.zero_count = 0 ")
                .append("THEN 1 ELSE 0 END), 0) ")
                .append("AS pending_tasks FROM (").append(TASK_LIST_SELECT).append(") x ")
                .append(TASK_CONFIRMED_JOIN).append(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        appendTaskConditions(sql, args, filter);
        return jdbc.queryForObject(sql.toString(), (rs, n) -> new ShortfallSummary(
                rs.getLong("shortfall_tasks"),
                rs.getBigDecimal("shortfall_ton"),
                rs.getLong("pending_tasks")), args.toArray());
    }

    /** 单任务的执行状态（详情页用，口径与列表一致）。 */
    public String taskExecState(long taskId) {
        return jdbc.queryForObject("SELECT " + EXEC_STATE_SQL
                + " FROM p2_plan_task t WHERE t.task_id = ?", String.class, taskId);
    }


    /** 列表与计数共用同一套筛选，保证 total 与返回条数永远一致。 */
    private void appendTaskConditions(StringBuilder sql, List<Object> args, TaskFilter filter) {
        if (filter.workshopId() != null) {
            sql.append(" AND x.workshop_id = ?");
            args.add(filter.workshopId());
        }
        if (filter.plannedFrom() != null) {
            sql.append(" AND x.production_date >= ?");
            args.add(Date.valueOf(filter.plannedFrom()));
        }
        if (filter.plannedTo() != null) {
            sql.append(" AND x.production_date <= ?");
            args.add(Date.valueOf(filter.plannedTo()));
        }
        if (filter.orderId() != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM p2_task_order tor WHERE tor.task_id = x.task_id "
                    + "AND tor.order_id = ?)");
            args.add(filter.orderId());
        }
        if (filter.actualFrom() != null || filter.actualTo() != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM p2_output_record o WHERE o.task_id = x.task_id "
                    + "AND o.voided_at IS NULL ");
            List<String> dateConds = new ArrayList<>();
            if (filter.actualFrom() != null) {
                dateConds.add("o.actual_date >= ?");
                args.add(Date.valueOf(filter.actualFrom()));
            }
            if (filter.actualTo() != null) {
                dateConds.add("o.actual_date <= ?");
                args.add(Date.valueOf(filter.actualTo()));
            }
            sql.append(" AND (").append(String.join(" AND ", dateConds)).append("))");
        }
        if (filter.executionState() != null && !filter.executionState().isBlank()) {
            sql.append(" AND x.exec_state = ?");
            args.add(filter.executionState());
        }
        if (filter.taskState() != null && !filter.taskState().isBlank()) {
            appendTaskStateCondition(sql, args, filter.taskState());
        }
    }

    /**
     * 产量状态筛选（与前端 TASK_STATE_OPTIONS 四档一一对应，互斥且合计=任务总数）：
     * <ul>
     *   <li>PENDING（待核对）：存在未核对（review_state='PENDING'）的合格产出；</li>
     *   <li>SHORTFALL（欠产）：已核对产出/零确认存在，且已核对合格量 &lt; 计划合格量；</li>
     *   <li>DONE（已达成）：已核对合格量 ≥ 计划合格量；</li>
     *   <li>UNRECORDED（未开工统计）：既无已核对产出也无零确认，且无待核对产量。</li>
     * </ul>
     * 补产任务并入原任务后，原任务已核对量增加，筛选结果随之实时变化。
     */
    private void appendTaskStateCondition(StringBuilder sql, List<Object> args, String taskState) {
        // 公共子查询片段（task_id = x.task_id）
        String hasPending = " EXISTS (SELECT 1 FROM p2_output_record o "
                + "WHERE o.task_id = x.task_id AND o.record_type = 'QUALIFIED_OUTPUT' "
                + "AND o.voided_at IS NULL AND o.review_state = 'PENDING')";
        String confirmedTon = " COALESCE((SELECT SUM(o.qualified_quantity_ton) FROM p2_output_record o "
                + "WHERE o.task_id = x.task_id AND o.record_type = 'QUALIFIED_OUTPUT' "
                + "AND o.voided_at IS NULL AND o.review_state = 'CONFIRMED' "
                + "AND NOT EXISTS (SELECT 1 FROM p2_output_task_share s WHERE s.output_id = o.output_id)), 0) "
                + " + COALESCE((SELECT SUM(s.qualified_quantity_ton) FROM p2_output_task_share s "
                + "JOIN p2_output_record o ON o.output_id = s.output_id "
                + "WHERE s.task_id = x.task_id AND o.record_type = 'QUALIFIED_OUTPUT' "
                + "AND o.voided_at IS NULL AND o.review_state = 'CONFIRMED'), 0) ";
        String confirmedOrZero = " (EXISTS (SELECT 1 FROM p2_output_record o "
                + "WHERE (o.task_id = x.task_id OR EXISTS (SELECT 1 FROM p2_output_task_share s "
                + "WHERE s.output_id = o.output_id AND s.task_id = x.task_id)) "
                + "AND o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL "
                + "AND o.review_state = 'CONFIRMED') "
                + "OR EXISTS (SELECT 1 FROM p2_output_record o "
                + "WHERE (o.task_id = x.task_id OR EXISTS (SELECT 1 FROM p2_output_task_share s "
                + "WHERE s.output_id = o.output_id AND s.task_id = x.task_id)) "
                + "AND o.record_type = 'NO_OUTPUT' AND o.voided_at IS NULL))";
        switch (taskState.trim().toUpperCase()) {
            case "PENDING" -> sql.append(" AND").append(hasPending);
            case "SHORTFALL" -> sql.append(" AND NOT").append(hasPending)
                    .append(" AND ").append(confirmedOrZero)
                    .append(" AND ").append(confirmedTon).append(" < x.planned_qualified_ton");
            case "DONE" -> sql.append(" AND NOT").append(hasPending)
                    .append(" AND ").append(confirmedTon).append(" >= x.planned_qualified_ton");
            case "UNRECORDED" -> sql.append(" AND NOT").append(hasPending)
                    .append(" AND NOT ").append(confirmedOrZero);
            default -> { /* 未知取值：不过滤 */ }
        }
    }

    public List<TaskListRow> listTasks(TaskFilter filter) {
        StringBuilder sql = new StringBuilder("SELECT * FROM (").append(TASK_LIST_SELECT)
                .append(") x WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        appendTaskConditions(sql, args, filter);
        sql.append(" ORDER BY x.production_date, x.workshop_id, x.sequence_no, x.task_id")
                .append(" LIMIT ? OFFSET ?");
        args.add(filter.pageSize());
        args.add((long) (filter.page() - 1) * filter.pageSize());
        return jdbc.query(sql.toString(), (rs, n) -> new TaskListRow(mapTask(rs),
                rs.getString("exec_state"), rs.getString("material_name"),
                rs.getString("specification")), args.toArray());
    }

    public long countTasks(TaskFilter filter) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM (")
                .append(TASK_LIST_SELECT).append(") x WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        appendTaskConditions(sql, args, filter);
        Long total = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return total == null ? 0 : total;
    }

    // ---------------------------------------------------------------- 计划外任务

    /**
     * 计划外任务不属计划序列，但仍占当天的序号位（表约束要求 sequence_no &gt; 0），
     * 因此取当天该车间最大序号 +1；展示上由 origin 区分，不显示成「第 N 号」。
     */
    public long insertUnplannedTask(long workshopId, long materialId, LocalDate productionDate,
                                    BigDecimal plannedQualifiedTon, Long sourceTaskId) {
        Integer next = jdbc.queryForObject("""
                SELECT COALESCE(MAX(sequence_no), 0) + 1 FROM p2_plan_task
                WHERE workshop_id = ? AND production_date = ?
                """, Integer.class, workshopId, Date.valueOf(productionDate));
        jdbc.update("""
                INSERT INTO p2_plan_task
                    (plan_id, workshop_id, material_id, production_date, sequence_no, origin,
                     source_task_id, planned_qualified_ton, status)
                VALUES (NULL, ?, ?, ?, ?, 'UNPLANNED', ?, ?, 'PLANNED')
                """, workshopId, materialId, Date.valueOf(productionDate),
                next == null ? 1 : next, sourceTaskId, plannedQualifiedTon);
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    /** 计划外补产任务记录的「被补原任务」；非补产任务为 null。 */
    public Long sourceTaskIdOf(long taskId) {
        List<Long> rows = jdbc.query("SELECT source_task_id FROM p2_plan_task WHERE task_id = ?",
                (rs, n) -> rs.getObject(1, Long.class), taskId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 当日该车间已排产总量（计划内 + 计划外），用于产能判定；已撤销的任务不再占产能。 */
    public BigDecimal workshopDayPlannedTon(long workshopId, LocalDate productionDate) {
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(t.planned_qualified_ton), 0)
                FROM p2_plan_task t
                LEFT JOIN p2_plan p ON p.plan_id = t.plan_id
                WHERE t.workshop_id = ? AND t.production_date = ?
                  AND t.superseded_by_plan_id IS NULL AND t.status <> 'CANCELLED'
                  AND (t.plan_id IS NULL OR p.status = 'ACTIVE')
                """, BigDecimal.class, workshopId, Date.valueOf(productionDate));
        return total == null ? BigDecimal.ZERO : total;
    }

    /**
     * 车间当日产能上限（只读版）。给前端建计划外任务前做占用预览，
     * 不加锁——真正提交时仍走 {@link #lockWorkshopCapacity(long, LocalDate)}。
     */
    public BigDecimal findWorkshopCapacity(long workshopId, LocalDate productionDate) {
        List<BigDecimal> base = jdbc.query("""
                SELECT max_daily_output_ton FROM p2_workshop_capacity
                WHERE workshop_id = ?
                """, (rs, n) -> rs.getBigDecimal(1), workshopId);
        BigDecimal override = jdbc.query("""
                SELECT max_daily_output_ton FROM p2_capacity_override
                WHERE workshop_id = ? AND capacity_date = ? AND active = 1
                ORDER BY version DESC LIMIT 1
                """, rs -> rs.next() ? rs.getBigDecimal(1) : null,
                workshopId, Date.valueOf(productionDate));
        if (override != null) {
            return override;
        }
        return base.isEmpty() ? null : base.get(0);
    }

    /**
     * 当日排产量（加锁版）。建计划外任务前先调这个：
     * 用 SELECT ... FOR UPDATE 锁住该车间当天的任务范围，既挡住并发插入（间隙锁），
     * 又保证读到的是别的请求刚提交的量——否则两个请求各读旧值、同时通过产能校验。
     */
    public BigDecimal lockWorkshopDayPlannedTon(long workshopId, LocalDate productionDate) {
        List<BigDecimal> rows = jdbc.query("""
                SELECT t.planned_qualified_ton FROM p2_plan_task t
                WHERE t.workshop_id = ? AND t.production_date = ?
                  AND t.superseded_by_plan_id IS NULL AND t.status <> 'CANCELLED'
                  AND (t.plan_id IS NULL
                       OR EXISTS (SELECT 1 FROM p2_plan p
                                  WHERE p.plan_id = t.plan_id AND p.status = 'ACTIVE'))
                FOR UPDATE
                """, (rs, n) -> rs.getBigDecimal(1), workshopId, Date.valueOf(productionDate));
        BigDecimal total = BigDecimal.ZERO;
        for (BigDecimal row : rows) {
            if (row != null) {
                total = total.add(row);
            }
        }
        return total;
    }

    /**
     * 锁定车间产能行并返回当日上限。
     *
     * <p>建计划外任务先锁这一行，把同一车间的排产判定串行化：后到的请求在前一个提交后才读到
     * 新的排产量，不会两个请求各按旧值同时通过校验；锁顺序统一（先产能行、再任务范围），
     * 也避免两边各持间隙锁互相等待。</p>
     */
    public BigDecimal lockWorkshopCapacity(long workshopId, LocalDate productionDate) {
        List<BigDecimal> base = jdbc.query("""
                SELECT max_daily_output_ton FROM p2_workshop_capacity
                WHERE workshop_id = ? FOR UPDATE
                """, (rs, n) -> rs.getBigDecimal(1), workshopId);
        BigDecimal override = jdbc.query("""
                SELECT max_daily_output_ton FROM p2_capacity_override
                WHERE workshop_id = ? AND capacity_date = ? AND active = 1
                ORDER BY version DESC LIMIT 1
                """, rs -> rs.next() ? rs.getBigDecimal(1) : null,
                workshopId, Date.valueOf(productionDate));
        if (override != null) {
            return override;
        }
        return base.isEmpty() ? null : base.get(0);
    }

    // ---------------------------------------------------------------- 任务实际量

    /**
     * 任务已核对合格量：独立称重直接计入，共用称重按份额计入。
     *
     * <p>只统计 review_state = 'CONFIRMED' 的记录——待核对数据不改计划完成量（会议口径）。</p>
     */
    public BigDecimal taskQualifiedTon(long taskId) {
        BigDecimal direct = jdbc.queryForObject("""
                SELECT COALESCE(SUM(o.qualified_quantity_ton), 0)
                FROM p2_output_record o
                WHERE o.task_id = ? AND o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                  AND o.review_state = 'CONFIRMED'
                  AND NOT EXISTS (SELECT 1 FROM p2_output_task_share s WHERE s.output_id = o.output_id)
                """, BigDecimal.class, taskId);
        BigDecimal shared = jdbc.queryForObject("""
                SELECT COALESCE(SUM(s.qualified_quantity_ton), 0)
                FROM p2_output_task_share s
                JOIN p2_output_record o ON o.output_id = s.output_id
                WHERE s.task_id = ? AND o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                  AND o.review_state = 'CONFIRMED'
                """, BigDecimal.class, taskId);
        return (direct == null ? BigDecimal.ZERO : direct)
                .add(shared == null ? BigDecimal.ZERO : shared);
    }

    /** 任务尚待核对的合格量：登记了但还没确认，不能计入完成进度。 */
    public BigDecimal taskPendingTon(long taskId) {
        BigDecimal direct = jdbc.queryForObject("""
                SELECT COALESCE(SUM(o.qualified_quantity_ton), 0)
                FROM p2_output_record o
                WHERE o.task_id = ? AND o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                  AND o.review_state = 'PENDING'
                  AND NOT EXISTS (SELECT 1 FROM p2_output_task_share s WHERE s.output_id = o.output_id)
                """, BigDecimal.class, taskId);
        BigDecimal shared = jdbc.queryForObject("""
                SELECT COALESCE(SUM(s.qualified_quantity_ton), 0)
                FROM p2_output_task_share s
                JOIN p2_output_record o ON o.output_id = s.output_id
                WHERE s.task_id = ? AND o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                  AND o.review_state = 'PENDING'
                """, BigDecimal.class, taskId);
        return (direct == null ? BigDecimal.ZERO : direct)
                .add(shared == null ? BigDecimal.ZERO : shared);
    }

    /** 该任务下尚未核对的产出落在哪些日期（同一任务允许跨天继续称重）。 */
    public List<LocalDate> taskPendingDates(long taskId) {
        return jdbc.queryForList("""
                SELECT DISTINCT o.actual_date FROM p2_output_record o
                WHERE (o.task_id = ? OR EXISTS (SELECT 1 FROM p2_output_task_share s
                        WHERE s.output_id = o.output_id AND s.task_id = ?))
                  AND o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                  AND o.review_state = 'PENDING'
                ORDER BY o.actual_date
                """, LocalDate.class, taskId, taskId);
    }

    public boolean taskHasWeighing(long taskId) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_output_record o
                WHERE (o.task_id = ? OR EXISTS (SELECT 1 FROM p2_output_task_share s
                        WHERE s.output_id = o.output_id AND s.task_id = ?))
                  AND o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                """, Long.class, taskId, taskId);
        return count != null && count > 0;
    }

    /** 是否有已核对的称重。只有它为真，任务的完成量才算数（待核对数据不改计划完成量）。 */
    public boolean taskHasConfirmedOutput(long taskId) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_output_record o
                WHERE (o.task_id = ? OR EXISTS (SELECT 1 FROM p2_output_task_share s
                        WHERE s.output_id = o.output_id AND s.task_id = ?))
                  AND o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                  AND o.review_state = 'CONFIRMED'
                """, Long.class, taskId, taskId);
        return count != null && count > 0;
    }

    public boolean taskHasNoOutput(long taskId) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_output_record
                WHERE task_id = ? AND record_type = 'NO_OUTPUT' AND voided_at IS NULL
                """, Long.class, taskId);
        return count != null && count > 0;
    }

    /** 任务执行片段（EXECUTION 行）。 */
    public record ExecutionRow(long outputId, long workshopId, Long taskId, Long groupId,
                               LocalDate actualDate, LocalDateTime startedAt, LocalDateTime stoppedAt,
                               String notes, String operatorName, LocalDateTime recordedAt, long version) {
    }

    public List<ExecutionRow> taskExecutions(long taskId) {
        return jdbc.query("""
                SELECT o.output_id, o.workshop_id, o.task_id, o.production_group_id, o.actual_date,
                       o.started_at, o.stopped_at, o.reason, o.operator_name, o.recorded_at, o.version
                FROM p2_output_record o WHERE o.task_id = ? AND o.record_type = 'EXECUTION'
                ORDER BY o.actual_date, o.started_at, o.output_id
                """, (rs, n) -> new ExecutionRow(rs.getLong(1), rs.getLong(2), rs.getObject(3, Long.class),
                rs.getObject(4, Long.class), rs.getDate(5).toLocalDate(), ts(rs.getTimestamp(6)),
                ts(rs.getTimestamp(7)), rs.getString(8), rs.getString(9), ts(rs.getTimestamp(10)),
                rs.getLong(11)), taskId);
    }

    // ---------------------------------------------------------------- 事实行

    public record OutputRow(long outputId, String recordType, long workshopId, Long taskId,
                            Long materialId, Long movementId, Long rejectedMovementId,
                            Long groupId, String groupKey,
                            LocalDate actualDate, LocalDateTime startedAt, LocalDateTime stoppedAt,
                            BigDecimal qualifiedTon, BigDecimal rejectedTon, BigDecimal inputTon,
                            String reviewState, String reviewedBy, LocalDateTime reviewedAt,
                            String reason, String operatorName,
                            LocalDateTime recordedAt, long version, LocalDateTime voidedAt,
                            String taskReferences, String inputReferences, String executionReferences,
                            String allocationReferences) {
    }

    public OutputRow findOutput(long outputId) {
        List<OutputRow> rows = jdbc.query("""
                SELECT output_id, record_type, workshop_id, task_id, material_id, movement_id,
                       rejected_movement_id, production_group_id, production_group_key, actual_date,
                       started_at, stopped_at, qualified_quantity_ton, rejected_quantity_ton,
                       input_quantity_ton, review_state, reviewed_by, reviewed_at,
                       reason, operator_name, recorded_at, version, voided_at,
                       task_references, input_references, execution_references, allocation_references
                FROM p2_output_record WHERE output_id = ?
                """, (rs, n) -> mapOutput(rs), outputId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public OutputRow lockOutput(long outputId) {
        List<OutputRow> rows = jdbc.query("""
                SELECT output_id, record_type, workshop_id, task_id, material_id, movement_id,
                       rejected_movement_id, production_group_id, production_group_key, actual_date,
                       started_at, stopped_at, qualified_quantity_ton, rejected_quantity_ton,
                       input_quantity_ton, review_state, reviewed_by, reviewed_at,
                       reason, operator_name, recorded_at, version, voided_at,
                       task_references, input_references, execution_references, allocation_references
                FROM p2_output_record WHERE output_id = ? FOR UPDATE
                """, (rs, n) -> mapOutput(rs), outputId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static OutputRow mapOutput(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new OutputRow(rs.getLong("output_id"), rs.getString("record_type"),
                rs.getLong("workshop_id"), rs.getObject("task_id", Long.class),
                rs.getObject("material_id", Long.class), rs.getObject("movement_id", Long.class),
                rs.getObject("rejected_movement_id", Long.class),
                rs.getObject("production_group_id", Long.class), rs.getString("production_group_key"),
                rs.getDate("actual_date").toLocalDate(), ts(rs.getTimestamp("started_at")),
                ts(rs.getTimestamp("stopped_at")), rs.getBigDecimal("qualified_quantity_ton"),
                rs.getBigDecimal("rejected_quantity_ton"), rs.getBigDecimal("input_quantity_ton"),
                rs.getString("review_state"), rs.getString("reviewed_by"),
                ts(rs.getTimestamp("reviewed_at")),
                rs.getString("reason"), rs.getString("operator_name"), ts(rs.getTimestamp("recorded_at")),
                rs.getLong("version"), ts(rs.getTimestamp("voided_at")),
                rs.getString("task_references"), rs.getString("input_references"),
                rs.getString("execution_references"), rs.getString("allocation_references"));
    }

    public record ShareRow(long shareId, long outputId, long taskId, BigDecimal quantityTon, long version) {
    }

    public List<ShareRow> outputShares(long outputId) {
        return jdbc.query("""
                SELECT output_task_share_id, output_id, task_id, qualified_quantity_ton, version
                FROM p2_output_task_share WHERE output_id = ? ORDER BY task_id
                """, (rs, n) -> new ShareRow(rs.getLong(1), rs.getLong(2), rs.getLong(3),
                rs.getBigDecimal(4), rs.getLong(5)), outputId);
    }

    public List<ShareRow> lockOutputShares(long outputId) {
        return jdbc.query("""
                SELECT output_task_share_id, output_id, task_id, qualified_quantity_ton, version
                FROM p2_output_task_share WHERE output_id = ? ORDER BY task_id FOR UPDATE
                """, (rs, n) -> new ShareRow(rs.getLong(1), rs.getLong(2), rs.getLong(3),
                rs.getBigDecimal(4), rs.getLong(5)), outputId);
    }

    public record PlateInputRow(long inputId, Long taskId, long materialId, long movementId,
                                Long groupId, String groupKey, LocalDate actualDate,
                                BigDecimal inputTon, java.math.BigDecimal materialAmountYuan,
                                String operatorName, LocalDateTime recordedAt, long version) {
    }

    public PlateInputRow findPlateInput(long inputId) {
        List<PlateInputRow> rows = jdbc.query("""
                SELECT input_id, task_id, material_id, movement_id, production_group_id,
                       production_group_key, actual_date, input_quantity_ton, material_amount_yuan,
                       operator_name, recorded_at, version
                FROM p2_plate_input WHERE input_id = ?
                """, (rs, n) -> new PlateInputRow(rs.getLong(1), rs.getObject(2, Long.class),
                rs.getLong(3), rs.getLong(4), rs.getObject(5, Long.class), rs.getString(6),
                rs.getDate(7).toLocalDate(), rs.getBigDecimal(8), rs.getBigDecimal(9),
                rs.getString(10), ts(rs.getTimestamp(11)), rs.getLong(12)), inputId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public PlateInputRow lockPlateInput(long inputId) {
        List<PlateInputRow> rows = jdbc.query("""
                SELECT input_id, task_id, material_id, movement_id, production_group_id,
                       production_group_key, actual_date, input_quantity_ton, material_amount_yuan,
                       operator_name, recorded_at, version
                FROM p2_plate_input WHERE input_id = ? FOR UPDATE
                """, (rs, n) -> new PlateInputRow(rs.getLong(1), rs.getObject(2, Long.class),
                rs.getLong(3), rs.getLong(4), rs.getObject(5, Long.class), rs.getString(6),
                rs.getDate(7).toLocalDate(), rs.getBigDecimal(8), rs.getBigDecimal(9),
                rs.getString(10), ts(rs.getTimestamp(11)), rs.getLong(12)), inputId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public record HandoverRow(long handoverId, Long taskId, Long orderId, long movementId,
                              Long groupId, LocalDate actualDate, BigDecimal sentTon,
                              BigDecimal receivedTon, LocalDateTime sentAt, LocalDateTime receivedAt,
                              String releaseReason, String releasedBy, LocalDateTime releasedAt,
                              String operatorName, LocalDateTime recordedAt, long version,
                              String receivingReferences) {
    }

    private static final String HANDOVER_SELECT = """
            SELECT h.handover_id, h.task_id, h.order_id, h.movement_id, h.production_group_id,
                   DATE(h.sent_at) AS actual_date,
                   h.sent_quantity_ton, h.received_quantity_ton, h.sent_at, h.received_at,
                   h.release_reason, h.released_by, h.released_at, h.operator_name, h.recorded_at,
                   h.version, h.receiving_references
            FROM p2_rod_handover h
            """;

    public HandoverRow findHandover(long handoverId) {
        List<HandoverRow> rows = jdbc.query(HANDOVER_SELECT + " WHERE h.handover_id = ?",
                (rs, n) -> mapHandover(rs), handoverId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public HandoverRow lockHandover(long handoverId) {
        List<HandoverRow> rows = jdbc.query(HANDOVER_SELECT + " WHERE h.handover_id = ? FOR UPDATE",
                (rs, n) -> mapHandover(rs), handoverId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static HandoverRow mapHandover(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new HandoverRow(rs.getLong("handover_id"), rs.getObject("task_id", Long.class),
                rs.getObject("order_id", Long.class), rs.getLong("movement_id"),
                rs.getObject("production_group_id", Long.class),
                rs.getDate("actual_date") == null ? null : rs.getDate("actual_date").toLocalDate(),
                rs.getBigDecimal("sent_quantity_ton"), rs.getBigDecimal("received_quantity_ton"),
                ts(rs.getTimestamp("sent_at")), ts(rs.getTimestamp("received_at")),
                rs.getString("release_reason"), rs.getString("released_by"),
                ts(rs.getTimestamp("released_at")), rs.getString("operator_name"),
                ts(rs.getTimestamp("recorded_at")), rs.getLong("version"),
                rs.getString("receiving_references"));
    }

    // ---------------------------------------------------------------- 归集组

    public record GroupRow(long groupId, String origin, long workshopId, long materialId,
                           LocalDate anchorActualDate, String operatorName, String reason,
                           LocalDateTime recordedAt, long version) {
    }

    public GroupRow findGroup(long groupId) {
        List<GroupRow> rows = jdbc.query("""
                SELECT production_group_id, origin, workshop_id, material_id, anchor_actual_date,
                       operator_name, reason, recorded_at, version
                FROM p2_production_group WHERE production_group_id = ?
                """, (rs, n) -> new GroupRow(rs.getLong(1), rs.getString(2), rs.getLong(3),
                rs.getLong(4), rs.getDate(5).toLocalDate(), rs.getString(6), rs.getString(7),
                ts(rs.getTimestamp(8)), rs.getLong(9)), groupId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public GroupRow lockGroup(long groupId) {
        List<GroupRow> rows = jdbc.query("""
                SELECT production_group_id, origin, workshop_id, material_id, anchor_actual_date,
                       operator_name, reason, recorded_at, version
                FROM p2_production_group WHERE production_group_id = ? FOR UPDATE
                """, (rs, n) -> new GroupRow(rs.getLong(1), rs.getString(2), rs.getLong(3),
                rs.getLong(4), rs.getDate(5).toLocalDate(), rs.getString(6), rs.getString(7),
                ts(rs.getTimestamp(8)), rs.getLong(9)), groupId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public long insertGroup(String origin, long workshopId, long materialId, LocalDate anchorDate,
                            String operatorName, String reason) {
        jdbc.update("""
                INSERT INTO p2_production_group
                    (origin, workshop_id, material_id, anchor_actual_date, operator_name, reason)
                VALUES (?, ?, ?, ?, ?, ?)
                """, origin, workshopId, materialId, Date.valueOf(anchorDate), operatorName, reason);
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    }

    public void bumpGroupVersion(long groupId) {
        jdbc.update("UPDATE p2_production_group SET version = version + 1 WHERE production_group_id = ?",
                groupId);
    }

    // ---------------------------------------------------------------- 日状态

    public record DayStatusRow(long workshopId, LocalDate actualDate, long sourceRevision,
                               Long confirmedSourceRevision, boolean recordsComplete,
                               String confirmedBy, LocalDateTime confirmedAt, long version) {
    }

    public DayStatusRow findDayStatus(long workshopId, LocalDate actualDate) {
        List<DayStatusRow> rows = jdbc.query("""
                SELECT workshop_id, actual_date, source_revision, confirmed_source_revision,
                       records_complete, confirmed_by, confirmed_at, version
                FROM p2_production_day_status WHERE workshop_id = ? AND actual_date = ?
                """, (rs, n) -> new DayStatusRow(rs.getLong(1), rs.getDate(2).toLocalDate(),
                rs.getLong(3), rs.getObject(4, Long.class), rs.getBoolean(5), rs.getString(6),
                ts(rs.getTimestamp(7)), rs.getLong(8)), workshopId, Date.valueOf(actualDate));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 写入事实时推进来源修订并使已确认录全失效。 */
    public void bumpDayRevision(long workshopId, LocalDate actualDate) {
        jdbc.update("""
                INSERT INTO p2_production_day_status (workshop_id, actual_date, source_revision, version)
                VALUES (?, ?, 1, 1)
                ON DUPLICATE KEY UPDATE source_revision = source_revision + 1, version = version + 1,
                    confirmed_source_revision = NULL, confirmed_by = NULL, confirmed_at = NULL,
                    records_complete = FALSE
                """, workshopId, Date.valueOf(actualDate));
    }

    public DayStatusRow lockDayStatus(long workshopId, LocalDate actualDate) {
        List<DayStatusRow> rows = jdbc.query("""
                SELECT workshop_id, actual_date, source_revision, confirmed_source_revision,
                       records_complete, confirmed_by, confirmed_at, version
                FROM p2_production_day_status WHERE workshop_id = ? AND actual_date = ? FOR UPDATE
                """, (rs, n) -> new DayStatusRow(rs.getLong(1), rs.getDate(2).toLocalDate(),
                rs.getLong(3), rs.getObject(4, Long.class), rs.getBoolean(5), rs.getString(6),
                ts(rs.getTimestamp(7)), rs.getLong(8)), workshopId, Date.valueOf(actualDate));
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void insertDayStatus(long workshopId, LocalDate actualDate) {
        jdbc.update("""
                INSERT IGNORE INTO p2_production_day_status (workshop_id, actual_date)
                VALUES (?, ?)
                """, workshopId, Date.valueOf(actualDate));
    }

    public void confirmDay(long workshopId, LocalDate actualDate, long sourceRevision, String confirmedBy,
                           LocalDateTime confirmedAt, long previousVersion) {
        jdbc.update("""
                UPDATE p2_production_day_status
                SET confirmed_source_revision = ?, records_complete = TRUE, confirmed_by = ?,
                    confirmed_at = ?, version = version + 1
                WHERE workshop_id = ? AND actual_date = ? AND version = ?
                """, sourceRevision, confirmedBy, confirmedAt, workshopId,
                Date.valueOf(actualDate), previousVersion);
    }

    // ---------------------------------------------------------------- 核对历史

    public record ReviewLogRow(long reviewLogId, long workshopId, LocalDate actualDate,
                               int sequenceNo, long sourceRevision, int reviewedOutputs,
                               BigDecimal qualifiedTon, BigDecimal pendingTon, BigDecimal rejectedTon,
                               BigDecimal changedTon, String reviewedBy, LocalDateTime reviewedAt) {
    }

    /**
     * 追加一条核对历史。序号在车间日锁内递增，同一天反复核对时按顺序留痕。
     * 只追加不更新：核对历史本身就是「以最后一次为准」的追溯依据。
     */
    public ReviewLogRow insertReviewLog(long workshopId, LocalDate actualDate, long sourceRevision,
                                        int reviewedOutputs, BigDecimal qualifiedTon,
                                        BigDecimal pendingTon, BigDecimal rejectedTon,
                                        BigDecimal changedTon, String reviewedBy,
                                        LocalDateTime reviewedAt, String requestId) {
        Long seq = jdbc.queryForObject("""
                SELECT COALESCE(MAX(sequence_no), 0) + 1 FROM p2_production_review_log
                WHERE workshop_id = ? AND actual_date = ?
                """, Long.class, workshopId, Date.valueOf(actualDate));
        int sequenceNo = seq == null ? 1 : seq.intValue();
        jdbc.update("""
                INSERT INTO p2_production_review_log
                    (workshop_id, actual_date, sequence_no, source_revision, reviewed_outputs,
                     qualified_ton, pending_ton, rejected_ton, changed_ton, reviewed_by,
                     reviewed_at, request_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, workshopId, Date.valueOf(actualDate), sequenceNo, sourceRevision,
                reviewedOutputs, qualifiedTon, pendingTon, rejectedTon, changedTon,
                reviewedBy, reviewedAt, requestId);
        return reviewLogs(workshopId, actualDate, 1).get(0);
    }

    /** 当日核对历史，最新的在最前。 */
    public List<ReviewLogRow> reviewLogs(long workshopId, LocalDate actualDate, int limit) {
        return jdbc.query("""
                SELECT review_log_id, workshop_id, actual_date, sequence_no, source_revision,
                       reviewed_outputs, qualified_ton, pending_ton, rejected_ton, changed_ton,
                       reviewed_by, reviewed_at
                FROM p2_production_review_log
                WHERE workshop_id = ? AND actual_date = ?
                ORDER BY sequence_no DESC LIMIT ?
                """, (rs, n) -> new ReviewLogRow(rs.getLong(1), rs.getLong(2),
                rs.getDate(3).toLocalDate(), rs.getInt(4), rs.getLong(5), rs.getInt(6),
                rs.getBigDecimal(7), rs.getBigDecimal(8), rs.getBigDecimal(9), rs.getBigDecimal(10),
                rs.getString(11), ts(rs.getTimestamp(12))), workshopId, Date.valueOf(actualDate), limit);
    }

    /** 上一次的核定合格量，用来算这次核对推动了多少。 */
    public BigDecimal lastReviewedTon(long workshopId, LocalDate actualDate) {
        List<BigDecimal> rows = jdbc.query("""
                SELECT qualified_ton FROM p2_production_review_log
                WHERE workshop_id = ? AND actual_date = ?
                ORDER BY sequence_no DESC LIMIT 1
                """, (rs, n) -> rs.getBigDecimal(1), workshopId, Date.valueOf(actualDate));
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ---------------------------------------------------------------- 计划外/实际时间线

    public record RecordFilter(String recordType, Long taskId, Long groupId, Long workshopId,
                               Long orderId, LocalDate actualFrom, LocalDate actualTo, String source,
                               int page, int pageSize) {
    }

    /**
     * 实际时间线：六类事实的统一投影。每条主记录一个 output/input/handover ID。
     * 以实际日、录入时间、ID 稳定降序排列。
     */
    public static final String TIMELINE_SQL = """
            SELECT timeline.*,
                   COALESCE(
                     (SELECT t.origin FROM p2_plan_task t WHERE t.task_id = timeline.task_id),
                     (SELECT IF(SUM(t.origin = 'UNPLANNED') > 0, 'UNPLANNED', 'PLANNED')
                        FROM p2_output_task_share s
                        JOIN p2_plan_task t ON t.task_id = s.task_id
                       WHERE s.output_id = timeline.record_id
                         AND timeline.record_type = 'QUALIFIED_OUTPUT')
                   ) AS task_origin
            FROM (
                SELECT o.output_id AS record_id, o.record_type, o.workshop_id, o.task_id,
                       o.production_group_id AS group_id, o.production_group_key AS group_key,
                       o.material_id, o.actual_date,
                       o.recorded_at, o.operator_name, o.qualified_quantity_ton AS quantity_ton,
                       o.rejected_quantity_ton AS rejected_ton,
                       o.reason, o.voided_at,
                       o.started_at, o.stopped_at,
                       NULL AS sent_ton, NULL AS received_ton,
                       o.task_id AS handover_order_id, NULL AS handover_task_id,
                       o.review_state, o.input_quantity_ton
                FROM p2_output_record o
                UNION ALL
                SELECT i.input_id, 'PLATE_INPUT', COALESCE(t.workshop_id, g.workshop_id), i.task_id,
                       i.production_group_id, i.production_group_key, i.material_id, i.actual_date, i.recorded_at,
                       i.operator_name, i.input_quantity_ton, NULL, NULL, NULL,
                       NULL, NULL, NULL, NULL, NULL, NULL,
                       NULL, NULL
                FROM p2_plate_input i
                LEFT JOIN p2_plan_task t ON t.task_id = i.task_id
                LEFT JOIN p2_production_group g ON g.production_group_id = i.production_group_id
                UNION ALL
                SELECT h.handover_id, 'ROD_HANDOVER', COALESCE(t.workshop_id, g.workshop_id), h.task_id,
                       h.production_group_id, NULL, NULL, DATE(h.sent_at), h.recorded_at, h.operator_name,
                       h.sent_quantity_ton, NULL, NULL, NULL,
                       NULL, NULL,
                       h.sent_quantity_ton, h.received_quantity_ton, h.order_id, h.task_id,
                       NULL, NULL
                FROM p2_rod_handover h
                LEFT JOIN p2_plan_task t ON t.task_id = h.task_id
                LEFT JOIN p2_production_group g ON g.production_group_id = h.production_group_id
            ) timeline
            WHERE 1 = 1
            """;

    public record TimelineRow(long recordId, String recordType, Long workshopId, Long taskId,
                              Long groupId, String groupKey, Long materialId, LocalDate actualDate,
                              LocalDateTime recordedAt, String operatorName, BigDecimal quantityTon,
                              BigDecimal rejectedTon, String reason, LocalDateTime voidedAt,
                              LocalDateTime startedAt, LocalDateTime stoppedAt,
                              BigDecimal sentTon, BigDecimal receivedTon, Long orderId,
                              Long handoverTaskId, String reviewState, BigDecimal inputTon,
                              String taskOrigin) {

        /**
         * 来源以任务来源为准：计划外任务（origin=UNPLANNED）上的登记同样是计划外。
         * 只有「没有任务、挂在补录组上」的老式补录才按 task_id 为空来判断。
         */
        public boolean unplanned() {
            return ProductionTypes.ORIGIN_UNPLANNED.equals(taskOrigin)
                    || (taskId == null && taskOrigin == null)
                    || groupId != null || groupKey != null;
        }
    }

    public List<TimelineRow> timeline(RecordFilter filter, int limit, int offset) {
        StringBuilder sql = new StringBuilder(TIMELINE_SQL);
        List<Object> args = new ArrayList<>();
        appendTimelineFilters(sql, filter, args);
        sql.append(" ORDER BY actual_date DESC, recorded_at DESC, record_id DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbc.query(sql.toString(), (rs, n) -> new TimelineRow(rs.getLong("record_id"),
                rs.getString("record_type"), rs.getObject("workshop_id", Long.class),
                rs.getObject("task_id", Long.class), rs.getObject("group_id", Long.class),
                rs.getString("group_key"), rs.getObject("material_id", Long.class),
                rs.getDate("actual_date").toLocalDate(),
                ts(rs.getTimestamp("recorded_at")), rs.getString("operator_name"),
                rs.getBigDecimal("quantity_ton"), rs.getBigDecimal("rejected_ton"),
                rs.getString("reason"), ts(rs.getTimestamp("voided_at")),
                ts(rs.getTimestamp("started_at")), ts(rs.getTimestamp("stopped_at")),
                rs.getBigDecimal("sent_ton"), rs.getBigDecimal("received_ton"),
                rs.getObject("handover_order_id", Long.class),
                rs.getObject("handover_task_id", Long.class),
                rs.getString("review_state"), rs.getBigDecimal("input_quantity_ton"),
                rs.getString("task_origin")), args.toArray());
    }

    public long countTimeline(RecordFilter filter) {
        StringBuilder sql = new StringBuilder(TIMELINE_SQL);
        List<Object> args = new ArrayList<>();
        appendTimelineFilters(sql, filter, args);
        String wrapped = "SELECT COUNT(*) FROM (" + sql + ") tl";
        Long total = jdbc.queryForObject(wrapped, Long.class, args.toArray());
        return total == null ? 0 : total;
    }

    private static void appendTimelineFilters(StringBuilder sql, RecordFilter filter, List<Object> args) {
        if (filter.recordType() != null) {
            sql.append(" AND (CASE WHEN record_type = 'QUALIFIED_OUTPUT' THEN CASE WHEN material_id = ")
                    .append("(SELECT material_id FROM p2_material WHERE material_code = 'COPPER-ROD-PHI8') ")
                    .append("THEN 'ROD_OUTPUT' ELSE 'WIRE_OUTPUT' END ELSE record_type END) = ?");
            args.add(filter.recordType());
        }
        if (filter.taskId() != null) {
            sql.append(" AND (task_id = ? OR handover_task_id = ?)");
            args.add(filter.taskId());
            args.add(filter.taskId());
        }
        if (filter.groupId() != null) {
            sql.append(" AND group_id = ?");
            args.add(filter.groupId());
        }
        if (filter.workshopId() != null) {
            sql.append(" AND workshop_id = ?");
            args.add(filter.workshopId());
        }
        if (filter.actualFrom() != null) {
            sql.append(" AND actual_date >= ?");
            args.add(Date.valueOf(filter.actualFrom()));
        }
        if (filter.actualTo() != null) {
            sql.append(" AND actual_date <= ?");
            args.add(Date.valueOf(filter.actualTo()));
        }
        if (filter.source() != null) {
            // 计划外 = 挂在计划外任务上的登记，或未挂任务的老式补录组；
            // 只看 task_id 是否为空会把计划外任务的记录误判成计划内。
            // 这里用关联子查询而不是 SELECT 里的 task_origin 别名：MySQL 的 WHERE 不认识别名。
            String unplanned = " (group_id IS NOT NULL OR group_key IS NOT NULL"
                    + " OR (task_id IS NULL AND NOT EXISTS (SELECT 1 FROM p2_output_task_share s"
                    + "     WHERE s.output_id = timeline.record_id"
                    + "       AND timeline.record_type = 'QUALIFIED_OUTPUT'))"
                    + " OR EXISTS (SELECT 1 FROM p2_plan_task pt WHERE pt.task_id = timeline.task_id"
                    + "     AND pt.origin = 'UNPLANNED')"
                    + " OR EXISTS (SELECT 1 FROM p2_output_task_share s"
                    + "     JOIN p2_plan_task pt ON pt.task_id = s.task_id"
                    + "     WHERE s.output_id = timeline.record_id"
                    + "       AND timeline.record_type = 'QUALIFIED_OUTPUT' AND pt.origin = 'UNPLANNED'))";
            sql.append(ProductionTypes.SOURCE_PLANNED.equals(filter.source())
                    ? " AND NOT" + unplanned : " AND" + unplanned);
        }
        if (filter.orderId() != null) {
            // 与 source 分支一样用普通字符串拼：每段自带前导空格。
            // 原来这里是从文本块开头直接接 "AND"，紧跟 workshop_id 之后会拼成 `?AND`，
            // MySQL 把它当成函数名（FUNCTION ... 1AND does not exist），被映射成 503。
            sql.append(" AND ("
                    + " (record_type IN ('QUALIFIED_OUTPUT', 'NO_OUTPUT', 'EXECUTION')"
                    + "  AND EXISTS (SELECT 1 FROM p2_finished_allocation fa"
                    + "              WHERE fa.output_id = timeline.record_id AND fa.order_id = ?))"
                    + " OR (record_type = 'ROD_HANDOVER' AND handover_order_id = ?)"
                    + " OR (record_type = 'PLATE_INPUT' AND EXISTS ("
                    + "       SELECT 1 FROM p2_task_order tor"
                    + "        WHERE tor.task_id = timeline.task_id AND tor.order_id = ?)))");
            args.add(filter.orderId());
            args.add(filter.orderId());
            args.add(filter.orderId());
        }
    }

    // ---------------------------------------------------------------- 车间日事实（日录全/零产出校验）

    /** 车间当日已核对入库的合格量（只有核对确认过的才算）。 */
    public BigDecimal workshopDayQualifiedTon(long workshopId, LocalDate actualDate) {
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(qualified_quantity_ton), 0) FROM p2_output_record
                WHERE workshop_id = ? AND actual_date = ? AND record_type = 'QUALIFIED_OUTPUT'
                  AND voided_at IS NULL AND review_state = 'CONFIRMED'
                """, BigDecimal.class, workshopId, Date.valueOf(actualDate));
        return total == null ? BigDecimal.ZERO : total;
    }

    /** 车间当日待核对的合格量（已登记但未确认，未入库存、不计入完成进度）。 */
    public BigDecimal workshopDayPendingTon(long workshopId, LocalDate actualDate) {
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(qualified_quantity_ton), 0) FROM p2_output_record
                WHERE workshop_id = ? AND actual_date = ? AND record_type = 'QUALIFIED_OUTPUT'
                  AND voided_at IS NULL AND review_state = 'PENDING'
                """, BigDecimal.class, workshopId, Date.valueOf(actualDate));
        return total == null ? BigDecimal.ZERO : total;
    }

    /** 车间当日待核对的产出记录（只读，用于核对面板展示）。 */
    public List<OutputRow> pendingOutputs(long workshopId, LocalDate actualDate) {
        return queryPendingOutputs(workshopId, actualDate, false);
    }

    /** 车间当日待核对的产出记录（加锁，核对确认时逐条入库）。 */
    public List<OutputRow> lockPendingOutputs(long workshopId, LocalDate actualDate) {
        return queryPendingOutputs(workshopId, actualDate, true);
    }

    private List<OutputRow> queryPendingOutputs(long workshopId, LocalDate actualDate, boolean lock) {
        return jdbc.query("""
                SELECT output_id, record_type, workshop_id, task_id, material_id, movement_id,
                       rejected_movement_id, production_group_id, production_group_key, actual_date,
                       started_at, stopped_at, qualified_quantity_ton, rejected_quantity_ton,
                       input_quantity_ton, review_state, reviewed_by, reviewed_at,
                       reason, operator_name, recorded_at, version, voided_at,
                       task_references, input_references, execution_references, allocation_references
                FROM p2_output_record
                WHERE workshop_id = ? AND actual_date = ? AND voided_at IS NULL
                  AND record_type = 'QUALIFIED_OUTPUT' AND review_state = 'PENDING'
                ORDER BY output_id""" + (lock ? " FOR UPDATE" : ""),
                (rs, n) -> mapOutput(rs), workshopId, Date.valueOf(actualDate));
    }

    public boolean workshopDayHasPositiveOutput(long workshopId, LocalDate actualDate) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_output_record
                WHERE workshop_id = ? AND actual_date = ? AND record_type = 'QUALIFIED_OUTPUT'
                  AND voided_at IS NULL
                """, Long.class, workshopId, Date.valueOf(actualDate));
        return count != null && count > 0;
    }

    public boolean workshopDayHasValidZero(long workshopId, LocalDate actualDate, Long taskId) {
        Long count;
        if (taskId == null) {
            count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM p2_output_record
                    WHERE workshop_id = ? AND actual_date = ? AND record_type = 'NO_OUTPUT'
                      AND voided_at IS NULL AND task_id IS NULL
                    """, Long.class, workshopId, Date.valueOf(actualDate));
        } else {
            count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM p2_output_record
                    WHERE workshop_id = ? AND actual_date = ? AND record_type = 'NO_OUTPUT'
                      AND voided_at IS NULL AND task_id = ?
                    """, Long.class, workshopId, Date.valueOf(actualDate), taskId);
        }
        return count != null && count > 0;
    }

    /** 车间日内已发生执行事实但未称重的任务（录全阻塞项）。 */
    public record PendingWeighingTask(long taskId, LocalDate actualDate) {
    }

    public List<PendingWeighingTask> dayPendingWeighings(long workshopId, LocalDate actualDate) {
        return jdbc.query("""
                SELECT DISTINCT o.task_id, o.actual_date
                FROM p2_output_record o
                WHERE o.workshop_id = ? AND o.actual_date = ? AND o.task_id IS NOT NULL
                  AND o.voided_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM p2_output_record w
                        WHERE (w.task_id = o.task_id OR EXISTS (
                                SELECT 1 FROM p2_output_task_share s
                                WHERE s.output_id = w.output_id AND s.task_id = o.task_id))
                          AND w.actual_date = o.actual_date
                          AND w.record_type = 'QUALIFIED_OUTPUT' AND w.voided_at IS NULL)
                  AND NOT EXISTS (SELECT 1 FROM p2_output_record z
                        WHERE z.task_id = o.task_id AND z.actual_date = o.actual_date
                          AND z.record_type = 'NO_OUTPUT' AND z.voided_at IS NULL)
                ORDER BY o.task_id
                """, (rs, n) -> new PendingWeighingTask(rs.getLong(1), rs.getDate(2).toLocalDate()),
                workshopId, Date.valueOf(actualDate));
    }

    /** 已被产出引用的交接吨数（用杆来源核对）。 */
    public BigDecimal referencedRodUseTon(long handoverId) {
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(ref.qty), 0)
                FROM p2_output_record o,
                     JSON_TABLE(o.input_references, '$[*]' COLUMNS (
                         handoverId BIGINT PATH '$.handoverId',
                         qty DECIMAL(18,3) PATH '$.sentQuantityTon')) ref
                WHERE o.record_type = 'QUALIFIED_OUTPUT' AND o.voided_at IS NULL
                  AND ref.handoverId = ?
                """, BigDecimal.class, handoverId);
        return total == null ? BigDecimal.ZERO : total;
    }

    /** 任务当日计划内零产出/称重冲突所需的版本与原因查询由服务层组合。 */

    // ---------------------------------------------------------------- 任务状态更新

    public void completeTask(long taskId) {
        jdbc.update("UPDATE p2_plan_task SET status = 'COMPLETED', version = version + 1 "
                + "WHERE task_id = ?", taskId);
    }

    /** 撤销计划外任务：只有尚未产生任何生产事实的空任务才允许撤销，状态置 CANCELLED 保留历史。 */
    public void cancelTask(long taskId) {
        jdbc.update("UPDATE p2_plan_task SET status = 'CANCELLED', version = version + 1 "
                + "WHERE task_id = ?", taskId);
    }

    /** 任务是否已有任何生产事实（产出、投料、交接、库存流水、订单归属、共享份额）。 */
    public boolean taskHasAnyFacts(long taskId) {
        for (String sql : List.of(
                "SELECT COUNT(*) FROM p2_output_record WHERE task_id = ?",
                "SELECT COUNT(*) FROM p2_plate_input WHERE task_id = ?",
                "SELECT COUNT(*) FROM p2_rod_handover WHERE task_id = ?",
                "SELECT COUNT(*) FROM p2_stock_movement WHERE task_id = ?",
                "SELECT COUNT(*) FROM p2_output_task_share WHERE task_id = ?",
                "SELECT COUNT(*) FROM p2_stock_reservation WHERE task_id = ?")) {
            Long count = jdbc.queryForObject(sql, Long.class, taskId);
            if (count != null && count > 0) {
                return true;
            }
        }
        return false;
    }

    public void bumpTaskVersion(long taskId) {
        jdbc.update("UPDATE p2_plan_task SET version = version + 1 WHERE task_id = ?", taskId);
    }

    public void completeOrder(long orderId, String productionResult, String reason,
                              LocalDateTime completedAt) {
        jdbc.update("""
                UPDATE p2_customer_order SET production_result = ?, completion_reason = ?,
                    completed_at = ?, version = version + 1 WHERE order_id = ?
                """, productionResult, reason, completedAt, orderId);
    }

    public BigDecimal orderAllocatedTon(long orderId) {
        BigDecimal total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(fa.allocated_quantity_ton - fa.released_quantity_ton), 0)
                FROM p2_finished_allocation fa WHERE fa.order_id = ?
                """, BigDecimal.class, orderId);
        return total == null ? BigDecimal.ZERO : total;
    }

    /** 订单尚需量 = 要求量 - 有效成品归属。 */
    public BigDecimal orderRemainingTon(OrderRow order) {
        BigDecimal allocated = orderAllocatedTon(order.orderId());
        return order.requiredTon().subtract(allocated).max(BigDecimal.ZERO);
    }

    /** 物料按编码查询 ID。 */
    public Long materialIdByCode(String code) {
        return scalar("SELECT material_id FROM p2_material WHERE material_code = ?", Long.class, code);
    }

    /** 车间按编码查询 ID。 */
    public Long workshopIdByCode(String code) {
        return scalar("SELECT workshop_id FROM dim_workshop WHERE workshop_code = ?", Long.class, code);
    }

    // ---------------------------------------------------------------- 补充查询

    /** 通用单值查询（字典 ID 等）。 */
    public <T> T scalar(String sql, Class<T> type, Object... args) {
        List<T> rows = jdbc.queryForList(sql, type, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 任务的全部投料事实（时间序）。 */
    public List<PlateInputRow> plateInputsByTask(long taskId) {
        return jdbc.query("""
                SELECT input_id, task_id, material_id, movement_id, production_group_id,
                       production_group_key, actual_date, input_quantity_ton, material_amount_yuan,
                       operator_name, recorded_at, version
                FROM p2_plate_input WHERE task_id = ? ORDER BY actual_date, input_id
                """, (rs, n) -> mapPlateInput(rs), taskId);
    }

    /** 任务的全部交接事实（按交出时间序）。 */
    public List<HandoverRow> handoversByTask(long taskId) {
        return jdbc.query(HANDOVER_SELECT + " WHERE h.task_id = ? ORDER BY h.sent_at, h.handover_id",
                (rs, n) -> mapHandover(rs), taskId);
    }

    private static PlateInputRow mapPlateInput(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new PlateInputRow(rs.getLong("input_id"), rs.getObject("task_id", Long.class),
                rs.getLong("material_id"), rs.getLong("movement_id"),
                rs.getObject("production_group_id", Long.class), rs.getString("production_group_key"),
                rs.getDate("actual_date").toLocalDate(), rs.getBigDecimal("input_quantity_ton"),
                rs.getBigDecimal("material_amount_yuan"), rs.getString("operator_name"),
                ts(rs.getTimestamp("recorded_at")), rs.getLong("version"));
    }

    /** 产出对应的成品归属（含订单与预留 ID）。 */
    public List<java.util.Map<String, Object>> allocationsByOutput(long outputId) {
        return jdbc.query("""
                SELECT fa.finished_allocation_id, fa.order_id, fa.material_id, fa.output_id,
                       fa.reservation_id, fa.source_type, fa.original_quantity_ton,
                       fa.allocated_quantity_ton, fa.released_quantity_ton, fa.version,
                       o.order_no
                FROM p2_finished_allocation fa
                JOIN p2_customer_order o ON o.order_id = fa.order_id
                WHERE fa.output_id = ? ORDER BY fa.finished_allocation_id
                """, (rs, n) -> {
            java.util.Map<String, Object> entry = new java.util.LinkedHashMap<>();
            entry.put("allocationId", String.valueOf(rs.getLong("finished_allocation_id")));
            entry.put("orderId", String.valueOf(rs.getLong("order_id")));
            entry.put("orderNo", rs.getString("order_no"));
            entry.put("materialId", String.valueOf(rs.getLong("material_id")));
            entry.put("reservationId", String.valueOf(rs.getLong("reservation_id")));
            entry.put("sourceType", rs.getString("source_type"));
            entry.put("quantityTon", rs.getBigDecimal("allocated_quantity_ton")
                    .setScale(3, java.math.RoundingMode.HALF_UP).toPlainString());
            entry.put("releasedTon", rs.getBigDecimal("released_quantity_ton")
                    .setScale(3, java.math.RoundingMode.HALF_UP).toPlainString());
            return entry;
        }, outputId);
    }

    /** 库存流水快照（记录详情的库存依据）。 */
    public java.util.Map<String, Object> movementSnapshot(long movementId) {
        List<java.util.Map<String, Object>> rows = jdbc.query("""
                SELECT movement_id, material_id, order_id, task_id, movement_type, source_type,
                       source_id, business_date, quantity_delta_ton, physical_after_ton,
                       operator_name, reason, recorded_at
                FROM p2_stock_movement WHERE movement_id = ?
                """, (rs, n) -> {
            java.util.Map<String, Object> entry = new java.util.LinkedHashMap<>();
            entry.put("movementId", String.valueOf(rs.getLong("movement_id")));
            entry.put("materialId", String.valueOf(rs.getLong("material_id")));
            entry.put("orderId", String.valueOf(rs.getLong("order_id")));
            entry.put("taskId", String.valueOf(rs.getLong("task_id")));
            entry.put("movementType", rs.getString("movement_type"));
            entry.put("sourceType", rs.getString("source_type"));
            entry.put("sourceId", rs.getString("source_id"));
            entry.put("businessDate", rs.getDate("business_date").toString());
            entry.put("quantityDeltaTon", rs.getBigDecimal("quantity_delta_ton")
                    .setScale(3, java.math.RoundingMode.HALF_UP).toPlainString());
            entry.put("physicalAfterTon", rs.getBigDecimal("physical_after_ton")
                    .setScale(3, java.math.RoundingMode.HALF_UP).toPlainString());
            entry.put("operatorName", rs.getString("operator_name"));
            return entry;
        }, movementId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ---------------------------------------------------------------- 工具

    private static LocalDateTime ts(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime();
    }
}
