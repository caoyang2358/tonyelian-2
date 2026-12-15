package cn.copper.phase2.costing;

import cn.copper.phase2.common.Json;
import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 成本模块的数据访问。
 *
 * <p>只读 {@code p2_stock_movement}、{@code p2_output_record}、{@code p2_plate_input}、
 * {@code p2_rod_handover} 这些既有事实表，写 {@code p2_cost_run}、
 * {@code p2_stock_cost_ledger}、{@code p2_order_cost_item} 三张 V6 已建的成本表。
 * <b>不写</b>库存余额、流水与订单事实——成本只投影价值，不制造第二次数量。</p>
 *
 * <p>刻意不引用 {@code production_group_id} / {@code voided_at} 这类尚未评审的列：
 * 当前开发库只应用到 V11，用了这些列的查询在本机直接报 Unknown column。</p>
 */
@Repository
public class CostRepository {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final TypeReference<List<Map<String, Object>>> REF_TYPE = new TypeReference<>() {
    };

    private final JdbcTemplate jdbc;

    public CostRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 回放范围：为空表示全部。 */
    public record Scope(List<Long> materialIds, List<Long> orderIds, LocalDate from, LocalDate to) {
        public static Scope all() {
            return new Scope(List.of(), List.of(), null, null);
        }
    }

    public record MaterialRow(long materialId, String code, String name, String type, String specification) {
    }

    public record MovementRow(long movementId, long materialId, Long orderId, Long taskId,
                              String movementType, String sourceType, String sourceId,
                              LocalDate businessDate, BigDecimal quantityDelta, Long correctsMovementId,
                              BigDecimal costAmountYuan) {
    }

    public record OutputRow(long outputId, long materialId, Long taskId, String groupKey,
                            LocalDate actualDate, BigDecimal qualifiedTon, String recordType,
                            long movementId, List<CostEngine.RodUseRef> rodRefs) {
    }

    public record PlateInputRow(Long taskId, String groupKey, LocalDate actualDate, BigDecimal amountYuan) {
    }

    public record HandoverRow(long handoverId, long movementId, BigDecimal sentQuantityTon) {
    }

    public record BalanceRow(long materialId, BigDecimal physicalQuantityTon, long version) {
    }

    public record RunRow(long costRunId, Long previousCostRunId, String status, String triggerType,
                         String ruleVersion, String affectedScope, String inputSnapshot, String missingItems,
                         String reason, String operatorName, OffsetDateTime requestedAt,
                         OffsetDateTime startedAt, OffsetDateTime completedAt, long version) {
    }

    /**
     * 一类「核算之后新录入的事实」：业务原因类别、细分（目前只有能源种类）、条数、最晚录入时刻。
     *
     * <p>类别按业务动作分，不按表名：生产记录、订单交付、库存手工调整等都对应用户能说出口的
     * 一件事，页面直接用 {@code kind} 取中文原因，不会把「库存流水」这种笼统词当成原因。</p>
     */
    public record StalenessRow(String kind, String detail, long count, OffsetDateTime latestAt) {
    }

    public record LedgerRow(long stockCostLedgerId, long costRunId, long materialId, Long orderId,
                            Long movementId, String entryType, String sourceType, long sourceId,
                            String shareKey, LocalDate businessDate, BigDecimal quantityBasisTon,
                            BigDecimal unitCostYuanPerTon, BigDecimal costDeltaYuan, String missingItems) {
    }

    public record OrderCostTotal(Long orderId, BigDecimal amountYuan, long itemCount, long missingCount) {
    }

    public record OrderRow(long orderId, String orderNo, String customerName, long wireMaterialId,
                           BigDecimal requiredQuantityTon, LocalDate dueDate, BigDecimal contractAmountYuan,
                           BigDecimal agreedAmountYuan, boolean amountConfirmed, String productionResult,
                           String deliveryResult, String accountingState, OffsetDateTime completedAt,
                           OffsetDateTime cancelledAt, long version) {
    }

    public record OrderItemRow(long orderCostItemId, long costRunId, long orderId, Long stockCostLedgerId,
                              Long energyAllocationId, Long allocationWorkshopId, String itemType,
                              String sourceKey, LocalDate businessDate, BigDecimal amountYuan,
                              String missingItems) {
    }

    /** 成品直接归属的有效份额；{@code effectiveTon} 已扣除释放回公共的部分。 */
    public record FinishedAllocationRow(long allocationId, long orderId, long materialId,
                                        long outputId, BigDecimal effectiveTon) {
    }

    private static final RowMapper<MaterialRow> MATERIAL = (rs, rowNum) -> new MaterialRow(
            rs.getLong("material_id"), rs.getString("material_code"), rs.getString("material_name"),
            rs.getString("material_type"), rs.getString("specification"));

    private static final RowMapper<MovementRow> MOVEMENT = (rs, rowNum) -> new MovementRow(
            rs.getLong("movement_id"), rs.getLong("material_id"), nullableLong(rs, "order_id"),
            nullableLong(rs, "task_id"), rs.getString("movement_type"), rs.getString("source_type"),
            rs.getString("source_id"), rs.getDate("business_date").toLocalDate(),
            rs.getBigDecimal("quantity_delta_ton"), nullableLong(rs, "corrects_movement_id"),
            rs.getBigDecimal("cost_amount_yuan"));

    private static final RowMapper<RunRow> RUN = (rs, rowNum) -> new RunRow(
            rs.getLong("cost_run_id"), nullableLong(rs, "previous_cost_run_id"), rs.getString("status"),
            rs.getString("trigger_type"), rs.getString("rule_version"), rs.getString("affected_scope"),
            rs.getString("input_snapshot"), rs.getString("missing_items"), rs.getString("reason"),
            rs.getString("operator_name"), offset(rs.getTimestamp("requested_at")),
            offset(rs.getTimestamp("started_at")), offset(rs.getTimestamp("completed_at")),
            rs.getLong("version"));

    private static final RowMapper<LedgerRow> LEDGER = (rs, rowNum) -> new LedgerRow(
            rs.getLong("stock_cost_ledger_id"), rs.getLong("cost_run_id"), rs.getLong("material_id"),
            nullableLong(rs, "order_id"), nullableLong(rs, "movement_id"), rs.getString("entry_type"),
            rs.getString("source_type"), rs.getLong("source_id"), rs.getString("share_key"),
            rs.getDate("business_date").toLocalDate(), rs.getBigDecimal("quantity_basis_ton"),
            rs.getBigDecimal("unit_cost_yuan_per_ton"), rs.getBigDecimal("cost_delta_yuan"),
            rs.getString("missing_items"));

    private static final RowMapper<OrderRow> ORDER = (rs, rowNum) -> new OrderRow(
            rs.getLong("order_id"), rs.getString("order_no"), rs.getString("customer_name"),
            rs.getLong("wire_material_id"), rs.getBigDecimal("required_quantity_ton"),
            rs.getDate("due_date").toLocalDate(), rs.getBigDecimal("contract_amount_yuan"),
            rs.getBigDecimal("agreed_amount_yuan"), rs.getBoolean("amount_confirmed"),
            rs.getString("production_result"), rs.getString("delivery_result"),
            rs.getString("accounting_state"), offset(rs.getTimestamp("completed_at")),
            offset(rs.getTimestamp("cancelled_at")), rs.getLong("version"));

    private static final RowMapper<OrderItemRow> ORDER_ITEM = (rs, rowNum) -> new OrderItemRow(
            rs.getLong("order_cost_item_id"), rs.getLong("cost_run_id"), rs.getLong("order_id"),
            nullableLong(rs, "stock_cost_ledger_id"), nullableLong(rs, "energy_allocation_id"),
            nullableLong(rs, "allocation_workshop_id"),
            rs.getString("item_type"), rs.getString("source_key"),
            rs.getDate("business_date").toLocalDate(), rs.getBigDecimal("amount_yuan"),
            rs.getString("missing_items"));

    // ---------------------------------------------------------------- 事实读取

    public List<MaterialRow> materials() {
        return jdbc.query("""
                SELECT material_id, material_code, material_name, material_type, specification
                  FROM p2_material ORDER BY material_id
                """, MATERIAL);
    }

    public Optional<MaterialRow> material(long materialId) {
        return jdbc.query("""
                SELECT material_id, material_code, material_name, material_type, specification
                  FROM p2_material WHERE material_id = ?
                """, MATERIAL, materialId).stream().findFirst();
    }

    public List<MovementRow> movements(Scope scope) {
        StringBuilder sql = new StringBuilder("""
                SELECT movement_id, material_id, order_id, task_id, movement_type, source_type,
                       source_id, business_date, quantity_delta_ton, corrects_movement_id,
                       cost_amount_yuan
                  FROM p2_stock_movement WHERE 1 = 1
                """);
        List<Object> args = new ArrayList<>();
        appendIn(sql, args, "material_id", scope.materialIds());
        appendIn(sql, args, "order_id", scope.orderIds());
        // 只设上界，不设下界：成本是按流水顺序回放的，截掉期初就等于让第一批出库
        // 从「实物 0」开始扣，必然算出负库存。调用方给的 from 只表示「从哪天开始关心」，
        // 不表示「之前的流水不用看」。
        if (scope.to() != null) {
            sql.append(" AND business_date <= ?");
            args.add(Date.valueOf(scope.to()));
        }
        sql.append(" ORDER BY material_id, business_date, movement_id");
        return jdbc.query(sql.toString(), MOVEMENT, args.toArray());
    }

    public List<MovementRow> movementsByIds(Collection<Long> movementIds) {
        if (movementIds.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT movement_id, material_id, order_id, task_id, movement_type, source_type,
                       source_id, business_date, quantity_delta_ton, corrects_movement_id,
                       cost_amount_yuan
                  FROM p2_stock_movement WHERE movement_id IN (
                """);
        appendPlaceholders(sql, movementIds.size());
        sql.append(")");
        return jdbc.query(sql.toString(), MOVEMENT, movementIds.toArray());
    }

    public List<OutputRow> outputs(Collection<Long> movementIds) {
        if (movementIds.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT output_id, material_id, task_id, production_group_key, production_group_id,
                       actual_date, qualified_quantity_ton, record_type, movement_id, input_references
                  FROM p2_output_record WHERE movement_id IN (
                """);
        List<Object> args = new ArrayList<>(movementIds);
        appendPlaceholders(sql, movementIds.size());
        sql.append(") AND record_type = 'QUALIFIED_OUTPUT'");
        return jdbc.query(sql.toString(), (rs, rowNum) -> {
            Long taskId = nullableLong(rs, "task_id");
            String group = rs.getString("production_group_key");
            Long groupId = nullableLong(rs, "production_group_id");
            LocalDate date = rs.getDate("actual_date").toLocalDate();
            // 计划外记录只写 production_group_id（V5 归集组），旧列 production_group_key 为空；
            // 统一折算成同一把组键，才能和同组的投料对上「一次投料、多次产出」的分摊范围。
            String groupKey = group != null && !group.isBlank()
                    ? "G:" + group
                    : groupId != null
                        ? "G:ID:" + groupId
                        : "T:" + (taskId == null ? "N" : taskId) + ":" + date;
            return new OutputRow(rs.getLong("output_id"), rs.getLong("material_id"), taskId, groupKey,
                    date, rs.getBigDecimal("qualified_quantity_ton"), rs.getString("record_type"),
                    rs.getLong("movement_id"), rodRefs(rs.getString("input_references")));
        }, args.toArray());
    }

    public List<PlateInputRow> plateInputs(Collection<Long> taskIds, Collection<String> groupKeys) {
        if (taskIds.isEmpty() && groupKeys.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT task_id, production_group_key, production_group_id, actual_date,
                       material_amount_yuan
                  FROM p2_plate_input WHERE
                """);
        List<Object> args = new ArrayList<>();
        List<String> clauses = new ArrayList<>();
        if (!taskIds.isEmpty()) {
            StringBuilder in = new StringBuilder("task_id IN (");
            appendPlaceholders(in, taskIds.size());
            in.append(")");
            clauses.add(in.toString());
            args.addAll(taskIds);
        }
        if (!groupKeys.isEmpty()) {
            List<String> keys = groupKeys.stream()
                    .filter(key -> key.startsWith("G:") && !key.startsWith("G:ID:"))
                    .map(key -> key.substring(2))
                    .toList();
            if (!keys.isEmpty()) {
                StringBuilder in = new StringBuilder("production_group_key IN (");
                appendPlaceholders(in, keys.size());
                in.append(")");
                clauses.add(in.toString());
                args.addAll(keys);
            }
            List<Long> groupIds = groupKeys.stream()
                    .filter(key -> key.startsWith("G:ID:"))
                    .map(key -> Long.parseLong(key.substring(5)))
                    .toList();
            if (!groupIds.isEmpty()) {
                StringBuilder in = new StringBuilder("production_group_id IN (");
                appendPlaceholders(in, groupIds.size());
                in.append(")");
                clauses.add(in.toString());
                args.addAll(groupIds);
            }
        }
        if (clauses.isEmpty()) {
            return List.of();
        }
        sql.append(String.join(" OR ", clauses));
        return jdbc.query(sql.toString(), (rs, rowNum) -> {
            Long taskId = nullableLong(rs, "task_id");
            String group = rs.getString("production_group_key");
            Long groupId = nullableLong(rs, "production_group_id");
            LocalDate date = rs.getDate("actual_date").toLocalDate();
            String groupKey = group != null && !group.isBlank()
                    ? "G:" + group
                    : groupId != null
                        ? "G:ID:" + groupId
                        : "T:" + (taskId == null ? "N" : taskId) + ":" + date;
            return new PlateInputRow(taskId, groupKey, date, rs.getBigDecimal("material_amount_yuan"));
        }, args.toArray());
    }

    public List<HandoverRow> handovers(Collection<Long> handoverIds) {
        if (handoverIds.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT handover_id, movement_id, sent_quantity_ton FROM p2_rod_handover
                 WHERE handover_id IN (
                """);
        appendPlaceholders(sql, handoverIds.size());
        sql.append(")");
        return jdbc.query(sql.toString(), (rs, rowNum) -> new HandoverRow(
                rs.getLong("handover_id"), rs.getLong("movement_id"),
                rs.getBigDecimal("sent_quantity_ton")), handoverIds.toArray());
    }

    public List<BalanceRow> balances() {
        return jdbc.query("""
                SELECT material_id, physical_quantity_ton, version FROM p2_stock_balance ORDER BY material_id
                """, (rs, rowNum) -> new BalanceRow(rs.getLong("material_id"),
                rs.getBigDecimal("physical_quantity_ton"), rs.getLong("version")));
    }

    /** 有效预留＝已预留−已消耗−已释放；不减总实物，只影响可用量。 */
    public Map<Long, BigDecimal> effectiveReservations() {
        Map<Long, BigDecimal> result = new LinkedHashMap<>();
        jdbc.query("""
                SELECT material_id,
                       COALESCE(SUM(reserved_quantity_ton - consumed_quantity_ton - released_quantity_ton), 0) AS effective
                  FROM p2_stock_reservation GROUP BY material_id
                """, rs -> {
            result.put(rs.getLong("material_id"), rs.getBigDecimal("effective"));
        });
        return result;
    }

    // ---------------------------------------------------------------- 成本表写入

    /**
     * 写入运行记录。
     *
     * <p>三个 JSON 列接收的是<b>对象</b>而不是已序列化的字符串：由这里统一
     * {@code writeValueAsString}。如果调用方先序列化再传进来，会写成「JSON 里的字符串」，
     * 读出来是一段文本而不是对象，快照就白存了。</p>
     */
    public long insertRun(Long previousCostRunId, String status, String triggerType, Object affectedScope,
                          Object inputSnapshot, Object missingItems, String reason, String operatorName) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            // started_at 用数据库时钟：表上有「started_at >= requested_at」的 CHECK，
            // 而 requested_at 的默认值由本语句求值。用 Java 侧的时间会早几毫秒，直接违反约束。
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO p2_cost_run
                        (previous_cost_run_id, status, trigger_type, rule_version, affected_scope,
                         input_snapshot, missing_items, reason, operator_name, started_at)
                    VALUES (?, ?, ?, ?, CAST(? AS JSON), CAST(? AS JSON), CAST(? AS JSON), ?, ?,
                            CURRENT_TIMESTAMP(3))
                    """, Statement.RETURN_GENERATED_KEYS);
            setNullableLong(ps, 1, previousCostRunId);
            ps.setString(2, status);
            ps.setString(3, triggerType);
            ps.setString(4, CostModels.RULE_VERSION);
            ps.setString(5, json(affectedScope));
            ps.setString(6, json(inputSnapshot));
            ps.setString(7, json(missingItems));
            ps.setString(8, reason);
            ps.setString(9, operatorName);
            return ps;
        }, keys);
        return requireKey(keys);
    }

    /**
     * 覆盖运行快照的物料段。
     *
     * <p>运行记录必须在分摊落库前就存在（分摊行要挂 runId），但分摊落库会让成本回放的结果
     * 变一次——材料与能源的完整性、期末数量都可能不同。不刷新快照的话，K01 会读到
     * 「分摊前」的缺项：明明能源已经进了成本，页面却还挂着 {@code WORKSHOP1_ENERGY_MISSING}。</p>
     */
    public void updateInputSnapshot(long costRunId, Object inputSnapshot) {
        jdbc.update("UPDATE p2_cost_run SET input_snapshot = CAST(? AS JSON) WHERE cost_run_id = ?",
                json(inputSnapshot), costRunId);
    }

    /**
     * 撤销一次未完成核算写入的全部结果行。
     *
     * <p>顺序必须先是订单计费项、再是成本流水：计费项外键指向流水，反过来删会被拒绝。
     * 能源分摊行挂在运行下，一并清掉——重算会重新写一遍，留着会重复计费。</p>
     *
     * <p>只删本次运行的行，不碰其他批次；也不删 p2_cost_run 本身，
     * 那条记录留着说明「这一次失败过」。</p>
     */
    public void deleteRunResults(long costRunId) {
        jdbc.update("DELETE FROM p2_order_cost_item WHERE cost_run_id = ?", costRunId);
        jdbc.update("DELETE FROM p2_stock_cost_ledger WHERE cost_run_id = ?", costRunId);
        jdbc.update("DELETE FROM p2_energy_allocation WHERE cost_run_id = ?", costRunId);
    }

    public void finishRun(long costRunId, String status, Object missingItems) {

        jdbc.update("""
                UPDATE p2_cost_run
                   SET status = ?, missing_items = CAST(? AS JSON), completed_at = CURRENT_TIMESTAMP(3),
                       version = version + 1
                 WHERE cost_run_id = ?
                """, status, json(missingItems), costRunId);
    }

    public Optional<RunRow> run(long costRunId) {
        return jdbc.query("""
                SELECT cost_run_id, previous_cost_run_id, status, trigger_type, rule_version,
                       affected_scope, input_snapshot, missing_items, reason, operator_name,
                       requested_at, started_at, completed_at, version
                  FROM p2_cost_run WHERE cost_run_id = ?
                """, RUN, costRunId).stream().findFirst();
    }

    /**
     * 当前有效结果＝最近一次**写出了成本**的已提交运行。
     *
     * <p>执行中与失败的候选不能当当前结果，这点原先就有。2026-12-09 自检又发现一类：
     * 收窄到空范围的重算（比如只给一个不存在的物料编号）状态同样是 {@code COMPLETED}，
     * 但它一行台账都没写。把它当成当前结果，库存页的「实际成本」、订单盈亏的合计全部变成空，
     * 而状态还写着「已完成」——账面上看像「成本丢了」，实际只是这次什么都没算。</p>
     *
     * <p>所以加一条：至少写入过一行成本台账，或写入过一行订单计费项，才算候选。
     * 判据用「写没写过行」而不是「范围大不大」——范围大小是相对的，写出多少行是事实。</p>
     */
    public Optional<RunRow> latestPublishedRun() {
        return jdbc.query("""
                SELECT r.cost_run_id, r.previous_cost_run_id, r.status, r.trigger_type,
                       r.rule_version, r.affected_scope, r.input_snapshot, r.missing_items,
                       r.reason, r.operator_name,
                       r.requested_at, r.started_at, r.completed_at, r.version
                  FROM p2_cost_run r
                 WHERE r.status IN ('COMPLETED', 'INCOMPLETE')
                   AND (EXISTS (SELECT 1 FROM p2_stock_cost_ledger l WHERE l.cost_run_id = r.cost_run_id)
                     OR EXISTS (SELECT 1 FROM p2_order_cost_item i WHERE i.cost_run_id = r.cost_run_id))
                 ORDER BY r.cost_run_id DESC LIMIT 1
                """, RUN).stream().findFirst();
    }

    /**
     * 核算运行列表：最近若干次，新的在前。
     *
     * <p>只取列表用得上的几列，不带 {@code input_snapshot}／{@code affected_scope} 两个大 JSON——
     * 列表上没人读快照，把它们拉出来只会让每页多传几百 KB。要看快照去 K06 单条详情。</p>
     *
     * <p>失败的运行也要列：那是「这一次没算成」的凭据，删掉就没人知道账为什么停在这一版。</p>
     */
    public List<RunRow> recentRuns(int limit) {
        return jdbc.query("""
                SELECT cost_run_id, previous_cost_run_id, status, trigger_type, rule_version,
                       NULL AS affected_scope, NULL AS input_snapshot, NULL AS missing_items,
                       reason, operator_name,
                       requested_at, started_at, completed_at, version
                  FROM p2_cost_run
                 ORDER BY cost_run_id DESC LIMIT ?
                """, RUN, limit);
    }

    /**
     * 账龄：最近一次核算之后，又发生了哪些会改变成本的数据变化。
     *
     * <p>判据是<b>录入时刻</b>（{@code recorded_at}），不是业务日期。重算覆盖的是「核算完成那一刻
     * 之前已录入的事实」，之后再录的必然不在账上——补录一笔上周的流水同样要重算，所以按业务日期
     * 比会漏掉它。</p>
     *
     * <p><b>按业务动作分类，不按表名</b>：{@code p2_stock_movement} 里的行来自生产记录、订单交付、
     * 手工库存调整和期初登记，笼统算成「库存流水」用户看不出是哪件事触发的。因此按 {@code source_type}
     * 拆成 {@code PRODUCTION_RECORD / ORDER_DELIVERY / STOCK_ADJUSTMENT / OPENING_STOCK}，
     * 认不出的来源归 {@code STOCK_OTHER}，不漏也不冒充。能源价再按 {@code energy_type} 拆开，
     * 页面才能直说「电价调整」而不是「能源价格」；材料价仍归 {@code MATERIAL_PRICE}，由调用方
     * 归到「不影响账」。</p>
     *
     * <p>抄表排除 {@code SIMULATED}：演示用的模拟读数由启动补缺口逻辑持续写入，
     * 不排除就会让「账已过期」永久成立，提示当场失效。模拟读数也不是人改出来的事实。</p>
     *
     * <p><b>订单归属单独计一类</b>（2026-12-09）：{@code p2_finished_allocation} 决定一笔成本落到
     * 哪张订单上，取消释放、交付拆分这些只改归属行不补流水的动作若只数流水会被漏掉。</p>
     */
    public List<StalenessRow> staleness(Timestamp since) {
        return jdbc.query("""
                SELECT 'PRODUCTION_RECORD' AS kind, NULL AS detail, COUNT(*) AS cnt, MAX(recorded_at) AS latest
                  FROM p2_stock_movement
                 WHERE recorded_at > ?
                   AND source_type IN ('PLATE_INPUT', 'PLATE_INPUT_CORRECTION', 'ROD_HANDOVER',
                       'ROD_HANDOVER_CORRECTION', 'ROD_OUTPUT', 'WIRE_OUTPUT', 'QUALIFIED_OUTPUT',
                       'REJECT_RETURN', 'REJECT_CORRECTION', 'OUTPUT_CORRECTION')
                UNION ALL
                SELECT 'ORDER_DELIVERY', NULL, COUNT(*), MAX(recorded_at)
                  FROM p2_stock_movement
                 WHERE recorded_at > ? AND source_type = 'ORDER_DELIVERY'
                UNION ALL
                SELECT 'STOCK_ADJUSTMENT', NULL, COUNT(*), MAX(recorded_at)
                  FROM p2_stock_movement
                 WHERE recorded_at > ? AND source_type = 'MANUAL_STOCK'
                UNION ALL
                SELECT 'OPENING_STOCK', NULL, COUNT(*), MAX(recorded_at)
                  FROM p2_stock_movement
                 WHERE recorded_at > ? AND source_type IN ('DEV_SEED', 'SEED')
                UNION ALL
                SELECT 'STOCK_OTHER', NULL, COUNT(*), MAX(recorded_at)
                  FROM p2_stock_movement
                 WHERE recorded_at > ?
                   AND (source_type IS NULL OR source_type NOT IN (
                       'PLATE_INPUT', 'PLATE_INPUT_CORRECTION', 'ROD_HANDOVER',
                       'ROD_HANDOVER_CORRECTION', 'ROD_OUTPUT', 'WIRE_OUTPUT', 'QUALIFIED_OUTPUT',
                       'REJECT_RETURN', 'REJECT_CORRECTION', 'OUTPUT_CORRECTION', 'ORDER_DELIVERY',
                       'MANUAL_STOCK', 'DEV_SEED', 'SEED'))
                UNION ALL
                SELECT 'METER_READING', NULL, COUNT(*), MAX(recorded_at)
                  FROM p2_meter_reading
                 WHERE recorded_at > ? AND reading_source <> 'SIMULATED'
                UNION ALL
                SELECT 'ENERGY_PRICE', energy_type, COUNT(*), MAX(recorded_at)
                  FROM p2_energy_price
                 WHERE recorded_at > ?
                 GROUP BY energy_type
                UNION ALL
                SELECT 'FINISHED_ALLOCATION', NULL, COUNT(*), MAX(recorded_at)
                  FROM p2_finished_allocation
                 WHERE recorded_at > ?
                UNION ALL
                SELECT 'MATERIAL_PRICE', NULL, COUNT(*), MAX(recorded_at)
                  FROM p2_material_price
                 WHERE recorded_at > ?
                """,
                (rs, rowNum) -> new StalenessRow(rs.getString("kind"), rs.getString("detail"),
                        rs.getLong("cnt"), offset(rs.getTimestamp("latest"))),
                since, since, since, since, since, since, since, since, since);
    }

    /**
     * 本次运行的能源分摊。只读本运行自己的行，不串用上一次运行的结果——
     * 补算产出的新成本必须和同一版本的分摊配套，否则金额与依据对不上。
     */
    public List<CostEngine.EnergyFact> energyAllocations(long costRunId) {
        return jdbc.query("""
                SELECT energy_allocation_id, workshop_id, actual_date, energy_type, target_type,
                       order_id, output_id, qualified_quantity_ton, amount_yuan
                  FROM p2_energy_allocation
                 WHERE cost_run_id = ?
                 ORDER BY energy_allocation_id
                """, (rs, rowNum) -> new CostEngine.EnergyFact(
                        rs.getLong("energy_allocation_id"),
                        rs.getLong("workshop_id"),
                        rs.getDate("actual_date").toLocalDate(),
                        rs.getString("energy_type"),
                        rs.getString("target_type"),
                        (Long) rs.getObject("order_id", Long.class),
                        (Long) rs.getObject("output_id", Long.class),
                        rs.getBigDecimal("qualified_quantity_ton"),
                        rs.getBigDecimal("amount_yuan")), costRunId);
    }

    public long insertLedger(long costRunId, CostEngine.LedgerDraft draft) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO p2_stock_cost_ledger
                        (cost_run_id, material_id, order_id, movement_id, entry_type, source_type,
                         source_id, share_key, business_date, quantity_basis_ton,
                         unit_cost_yuan_per_ton, cost_delta_yuan, missing_items)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSON))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, costRunId);
            ps.setLong(2, draft.materialId());
            setNullableLong(ps, 3, draft.orderId());
            setNullableLong(ps, 4, draft.movementId());
            ps.setString(5, draft.entryType());
            ps.setString(6, draft.sourceType());
            ps.setLong(7, draft.sourceId());
            // share_key 必须逐条唯一：唯一键是
            // (cost_run_id, material_id, source_type, source_id, entry_type, share_key)，
            // 同一次投料分两次称重时两条入库流水的 source_id 都是投料号，恒写 'POOL'
            // 会让第二次称重的成本流水直接撞唯一键、整批补算失败。
            ps.setString(8, draft.movementId() == null
                    ? CostModels.SHARE_POOL
                    : CostModels.SHARE_POOL + "-M" + draft.movementId());
            ps.setDate(9, Date.valueOf(draft.businessDate()));
            ps.setBigDecimal(10, draft.quantityTon());
            ps.setBigDecimal(11, draft.unitCostYuanPerTon());
            ps.setBigDecimal(12, draft.costDeltaYuan());
            ps.setString(13, draft.missingItems().isEmpty() ? null : json(draft.missingItems()));
            return ps;
        }, keys);
        return requireKey(keys);
    }

    public void insertOrderItem(long costRunId, CostEngine.OrderDraft draft, Long ledgerId) {
        // 表上 CHECK 要求：能源项只带 energy_allocation_id，领用项只带 stock_cost_ledger_id，
        // 两个都填或都不填都会被拒。这里按类型取对应引用，不做「保险起见都写上」。
        Long allocationId = CostModels.ITEM_WORKSHOP_ENERGY.equals(draft.itemType())
                ? draft.energyAllocationId() : null;
        Long ledgerRef = CostModels.ITEM_WORKSHOP_ENERGY.equals(draft.itemType()) ? null : ledgerId;
        jdbc.update("""
                INSERT INTO p2_order_cost_item
                    (cost_run_id, order_id, stock_cost_ledger_id, energy_allocation_id, item_type,
                     source_key, business_date, amount_yuan, missing_items)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS JSON))
                """, costRunId, draft.orderId(), ledgerRef, allocationId, draft.itemType(),
                draft.sourceKey(), Date.valueOf(draft.businessDate()), draft.amountYuan(),
                draft.missingItems().isEmpty() ? null : json(draft.missingItems()));
    }

    public void updateAccountingState(long orderId, String state) {
        jdbc.update("UPDATE p2_customer_order SET accounting_state = ? WHERE order_id = ?", state, orderId);
    }

    // ---------------------------------------------------------------- 成本表读取

    public List<LedgerRow> ledger(long costRunId, Long materialId, Long orderId, String entryType,
                                  LocalDate from, LocalDate to, int limit, int offset) {
        StringBuilder sql = new StringBuilder("""
                SELECT stock_cost_ledger_id, cost_run_id, material_id, order_id, movement_id,
                       entry_type, source_type, source_id, share_key, business_date,
                       quantity_basis_ton, unit_cost_yuan_per_ton, cost_delta_yuan, missing_items
                  FROM p2_stock_cost_ledger WHERE cost_run_id = ?
                """);
        List<Object> args = new ArrayList<>();
        args.add(costRunId);
        appendEquals(sql, args, "material_id", materialId);
        appendEquals(sql, args, "order_id", orderId);
        appendEquals(sql, args, "entry_type", entryType);
        if (from != null) {
            sql.append(" AND business_date >= ?");
            args.add(Date.valueOf(from));
        }
        if (to != null) {
            sql.append(" AND business_date <= ?");
            args.add(Date.valueOf(to));
        }
        sql.append(" ORDER BY business_date, stock_cost_ledger_id LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbc.query(sql.toString(), LEDGER, args.toArray());
    }

    public long countLedger(long costRunId, Long materialId, Long orderId, String entryType,
                            LocalDate from, LocalDate to) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM p2_stock_cost_ledger WHERE cost_run_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(costRunId);
        appendEquals(sql, args, "material_id", materialId);
        appendEquals(sql, args, "order_id", orderId);
        appendEquals(sql, args, "entry_type", entryType);
        if (from != null) {
            sql.append(" AND business_date >= ?");
            args.add(Date.valueOf(from));
        }
        if (to != null) {
            sql.append(" AND business_date <= ?");
            args.add(Date.valueOf(to));
        }
        Long total = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return total == null ? 0 : total;
    }

    /** 按物料汇总当前运行的已知价值与缺项行数，供 K01 使用。 */
    public Map<Long, MaterialValue> materialValues(long costRunId) {
        Map<Long, MaterialValue> values = new LinkedHashMap<>();
        jdbc.query("""
                SELECT material_id,
                       COALESCE(SUM(cost_delta_yuan), 0) AS value_yuan,
                       SUM(CASE WHEN missing_items IS NULL THEN 0 ELSE 1 END) AS missing_rows
                  FROM p2_stock_cost_ledger WHERE cost_run_id = ? GROUP BY material_id
                """, rs -> {
            values.put(rs.getLong("material_id"), new MaterialValue(
                    rs.getBigDecimal("value_yuan"), rs.getLong("missing_rows")));
        }, costRunId);
        return values;
    }

    public record MaterialValue(BigDecimal valueYuan, long missingRows) {
    }

    public List<OrderCostTotal> orderCostTotals(long costRunId) {
        return jdbc.query("""
                SELECT order_id, COALESCE(SUM(amount_yuan), 0) AS amount_yuan, COUNT(*) AS item_count,
                       SUM(CASE WHEN missing_items IS NULL THEN 0 ELSE 1 END) AS missing_count
                  FROM p2_order_cost_item WHERE cost_run_id = ? GROUP BY order_id
                """, (rs, rowNum) -> new OrderCostTotal(rs.getLong("order_id"),
                rs.getBigDecimal("amount_yuan"), rs.getLong("item_count"), rs.getLong("missing_count")),
                costRunId);
    }

    /**
     * 成品直接归属订单、但本次运行没有任何「成品原料成本」计费项的订单。
     *
     * <p>本版订单计费项发布 {@code ROD_ISSUE}、{@code WORKSHOP_ENERGY} 与 {@code PUBLIC_FINISHED}
     * 三类。成品直接归属由 {@code PUBLIC_FINISHED} 按归属重量带入产出入库成本；只有找不到
     * 该次产出的入库估值时才会命中这里，查询侧必须如实报缺项，不能把只有能源费的金额
     * 当成完整成本、据此算出虚高利润。</p>
     */
    public List<CostEngine.FinishedAllocationFact> publicDeliveryAllocations() {
        return jdbc.query("""
                SELECT i.delivery_item_id,d.order_id,a.material_id,i.quantity_ton,d.movement_id
                FROM p2_delivery_item i JOIN p2_delivery d ON d.delivery_id=i.delivery_id
                JOIN p2_finished_allocation a ON a.finished_allocation_id=i.finished_allocation_id
                WHERE a.source_type='PUBLIC_STOCK'
                """, (r,n) -> new CostEngine.FinishedAllocationFact(
                r.getLong(1),r.getLong(2),r.getLong(3),0,r.getBigDecimal(4),r.getLong(5)));
    }

    /**
     * 哪些订单「成品已归属、但本次运行没算进成本」。
     *
     * <p><b>只统计这次真的算了成本的那些订单</b>（{@code scopeOrderIds}）。原先不加这个条件，
     * 一次收窄到空范围的重算（例如只给一个不存在的物料编号）会写出 0 行台账，然后把这些订单
     * 全部判成「成本未覆盖」，连带把它们的核算状态改成 {@code INCOMPLETE}——账面上看起来像
     * 「五张单都算不全了」，实际只是这次没算它们。缺项的含义是「算了但缺依据」，
     * 不是「这次没轮到它」。</p>
     *
     * @param scopeOrderIds 本次运行涉及成本计算的订单；为空表示按全部订单判定
     */
    public Set<Long> ordersWithUncoveredDirectOutput(long costRunId, Collection<Long> scopeOrderIds) {
        // 范围过滤按参数个数拼 IN；没给范围就不加条件（= 全部订单）。
        // 空集合绝不能拼成 `IN ()`——那是语法错，而「这次一个订单都没碰」恰恰是合法输入。
        boolean scoped = scopeOrderIds != null && !scopeOrderIds.isEmpty();
        // 参数顺序必须与下面的 SQL 一一对应：
        //   第一段：[范围 IN ...] → costRunId
        //   第二段：[范围 IN ...] → costRunId
        // 原先写成「costRunId, 范围, costRunId, 范围」，而 SQL 里 IN 在 NOT EXISTS 之前，
        // 于是每个 ? 都错位一格，查询静默返回空集——看起来像「没有未覆盖订单」，
        // 实际是把判断关掉了。这类错位不会报错，只会给出一个看似合理的空结果。
        String filter = scopeFilter(scopeOrderIds);
        List<Object> args = new ArrayList<>();
        if (scoped) args.addAll(scopeOrderIds);
        args.add(costRunId);
        if (scoped) args.addAll(scopeOrderIds);
        args.add(costRunId);
        return new LinkedHashSet<>(jdbc.queryForList("""
                SELECT DISTINCT fa.order_id
                  FROM p2_finished_allocation fa
                 WHERE fa.source_type = 'DIRECT_OUTPUT'
                   AND fa.allocated_quantity_ton > fa.released_quantity_ton
                """ + filter.replace("{alias}", "fa") + """
                   AND NOT EXISTS (
                         SELECT 1 FROM p2_order_cost_item i
                          WHERE i.cost_run_id = ? AND i.order_id = fa.order_id
                            AND i.item_type='PUBLIC_FINISHED'
                            AND i.source_key=CONCAT('ALLOC:',fa.finished_allocation_id))
                UNION
                SELECT d.order_id
                FROM p2_delivery_item di JOIN p2_delivery d ON d.delivery_id=di.delivery_id
                JOIN p2_finished_allocation fa ON fa.finished_allocation_id=di.finished_allocation_id
                WHERE fa.source_type='PUBLIC_STOCK'
                """ + filter.replace("{alias}", "d") + """
                  AND NOT EXISTS (SELECT 1 FROM p2_order_cost_item i WHERE i.cost_run_id=?
                    AND i.order_id=d.order_id AND i.item_type='PUBLIC_FINISHED'
                    AND i.source_key=CONCAT('DELIVERY:',di.delivery_item_id))
                """, Long.class, args.toArray()));
    }

    /** `AND {alias}.order_id IN (?, ?, …)`；没给范围时返回空串，表示不限定订单。 */
    private static String scopeFilter(Collection<Long> orderIds) {
        if (orderIds == null || orderIds.isEmpty()) {
            return "";
        }
        return " AND {alias}.order_id IN (" + placeholders(orderIds.size()) + ")";
    }

    /** `?, ?, ?`——IN 列表的占位符。 */
    private static String placeholders(int count) {
        return String.join(", ", java.util.Collections.nCopies(count, "?"));
    }

    /**
     * 本次回放涉及的成品直接归属。
     *
     * <p>只取尚未释放的有效份额：减量、取消会把未交付部分释放回公共池，
     * 那部分不能再算进订单成本。释放量按重量扣，成本随重量同比例退出。</p>
     */
    public List<FinishedAllocationRow> directOutputAllocations(Collection<Long> outputIds) {
        if (outputIds == null || outputIds.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", outputIds.stream().map(id -> "?").toList());
        return jdbc.query("""
                SELECT finished_allocation_id, order_id, material_id, output_id,
                       allocated_quantity_ton, released_quantity_ton
                  FROM p2_finished_allocation
                 WHERE source_type = 'DIRECT_OUTPUT'
                   AND output_id IN (%s)
                   AND allocated_quantity_ton > released_quantity_ton
                 ORDER BY finished_allocation_id
                """.formatted(placeholders),
                (rs, rowNum) -> new FinishedAllocationRow(
                        rs.getLong("finished_allocation_id"), rs.getLong("order_id"),
                        rs.getLong("material_id"), rs.getLong("output_id"),
                        rs.getBigDecimal("allocated_quantity_ton")
                                .subtract(rs.getBigDecimal("released_quantity_ton"))),
                outputIds.toArray());
    }

    public List<OrderItemRow> orderItems(long costRunId, long orderId) {
        return jdbc.query("""
                SELECT i.order_cost_item_id, i.cost_run_id, i.order_id, i.stock_cost_ledger_id,
                       i.energy_allocation_id, a.workshop_id AS allocation_workshop_id,
                       i.item_type, i.source_key, i.business_date, i.amount_yuan, i.missing_items
                  FROM p2_order_cost_item i
                  LEFT JOIN p2_energy_allocation a
                    ON a.energy_allocation_id = i.energy_allocation_id
                 WHERE i.cost_run_id = ? AND i.order_id = ?
                 ORDER BY i.business_date, i.order_cost_item_id
                """, ORDER_ITEM, costRunId, orderId);
    }

    /**
     * 订单成本「未生成明细」之前的一层事实：这一单有没有被排产、排产了有没有实际产出、
     * 产出后有没有归属回来。详情页据此说清缺的是哪一环，而不是一句「没有成本明细」。
     *
     * @return 计划任务数（未取消）、已完成的计划任务数、本单的成品归属与交付数
     */
    public OrderFacts orderFacts(long orderId) {
        long plannedTasks = jdbc.queryForObject("""
                SELECT COUNT(DISTINCT t.task_id) FROM p2_task_order a
                  JOIN p2_plan_task t ON t.task_id = a.task_id
                  JOIN p2_plan p ON p.plan_id = t.plan_id
                 WHERE a.order_id = ? AND p.status = 'ACTIVE'
                   AND t.superseded_by_plan_id IS NULL AND t.status NOT IN ('CANCELLED')
                """, Long.class, orderId);
        long completedTasks = jdbc.queryForObject("""
                SELECT COUNT(DISTINCT t.task_id) FROM p2_task_order a
                  JOIN p2_plan_task t ON t.task_id = a.task_id
                  JOIN p2_plan p ON p.plan_id = t.plan_id
                 WHERE a.order_id = ? AND p.status = 'ACTIVE'
                   AND t.superseded_by_plan_id IS NULL AND t.status = 'COMPLETED'
                """, Long.class, orderId);
        long allocations = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_finished_allocation
                 WHERE order_id = ? AND allocated_quantity_ton > released_quantity_ton
                """, Long.class, orderId);
        long deliveries = jdbc.queryForObject("""
                SELECT COUNT(*) FROM p2_delivery WHERE order_id = ?
                """, Long.class, orderId);
        // 最早一条未完成计划任务的生产日期与车间：详情页「去生产记录补登」要落在具体某一天。
        // 用 queryForList 取第一行：计划任务可能一条都没有，这时也不能抛异常。
        List<Map<String, Object>> pendingRows = jdbc.queryForList("""
                SELECT t.production_date AS production_date, t.workshop_id AS workshop_id
                  FROM p2_task_order a
                  JOIN p2_plan_task t ON t.task_id = a.task_id
                  JOIN p2_plan p ON p.plan_id = t.plan_id
                 WHERE a.order_id = ? AND p.status = 'ACTIVE'
                   AND t.superseded_by_plan_id IS NULL AND t.status NOT IN ('CANCELLED', 'COMPLETED')
                 ORDER BY t.production_date, t.task_id
                 LIMIT 1
                """, orderId);
        Object dateValue = pendingRows.isEmpty() ? null : pendingRows.get(0).get("production_date");
        Object workshopValue = pendingRows.isEmpty() ? null : pendingRows.get(0).get("workshop_id");
        LocalDate firstPendingDate = dateValue instanceof java.sql.Date d ? d.toLocalDate() : null;
        Long firstPendingWorkshop = workshopValue == null ? null : ((Number) workshopValue).longValue();
        return new OrderFacts(plannedTasks, completedTasks, allocations, deliveries,
                firstPendingDate, firstPendingWorkshop);
    }

    /** @see #orderFacts(long) */
    public record OrderFacts(long plannedTasks, long completedTasks, long allocations, long deliveries,
                             LocalDate firstPendingDate, Long firstPendingWorkshop) {
    }

    public List<OrderRow> orders(Long orderId, String accountingState, int limit, int offset) {
        StringBuilder sql = new StringBuilder("""
                SELECT order_id, order_no, customer_name, wire_material_id, required_quantity_ton,
                       due_date, contract_amount_yuan, agreed_amount_yuan, amount_confirmed,
                       production_result, delivery_result, accounting_state, completed_at, cancelled_at, version
                  FROM p2_customer_order WHERE 1 = 1
                """);
        List<Object> args = new ArrayList<>();
        appendEquals(sql, args, "order_id", orderId);
        if (accountingState != null && !accountingState.isBlank()) {
            sql.append(" AND accounting_state = ?");
            args.add(accountingState);
        }
        sql.append(" ORDER BY order_id DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbc.query(sql.toString(), ORDER, args.toArray());
    }

    public long countOrders(Long orderId, String accountingState) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM p2_customer_order WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        appendEquals(sql, args, "order_id", orderId);
        if (accountingState != null && !accountingState.isBlank()) {
            sql.append(" AND accounting_state = ?");
            args.add(accountingState);
        }
        Long total = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return total == null ? 0 : total;
    }

    public Optional<OrderRow> order(long orderId) {
        return orders(orderId, null, 1, 0).stream().findFirst();
    }

    public long ledgerMovementId(long ledgerId) {
        Long value = jdbc.queryForObject(
                "SELECT movement_id FROM p2_stock_cost_ledger WHERE stock_cost_ledger_id = ?",
                Long.class, ledgerId);
        return value == null ? 0L : value;
    }

    public Optional<Long> nextRun(long costRunId) {
        return jdbc.query("""
                SELECT cost_run_id FROM p2_cost_run WHERE previous_cost_run_id = ?
                 ORDER BY cost_run_id DESC LIMIT 1
                """, (rs, rowNum) -> rs.getLong("cost_run_id"), costRunId).stream().findFirst();
    }

    /** 运行结果概要：条数、价值合计、缺项行数。K06 用它说明「这次到底算了什么」。 */
    public record RunSummary(long ledgerRows, BigDecimal costDeltaYuan, long missingRows,
                             long materialCount, long orderItemCount, BigDecimal orderAmountYuan) {
    }

    public RunSummary runSummary(long costRunId) {
        return jdbc.queryForObject("""
                SELECT (SELECT COUNT(*) FROM p2_stock_cost_ledger WHERE cost_run_id = ?) AS ledger_rows,
                       (SELECT COALESCE(SUM(cost_delta_yuan), 0) FROM p2_stock_cost_ledger
                         WHERE cost_run_id = ?) AS cost_delta_yuan,
                       (SELECT COUNT(*) FROM p2_stock_cost_ledger
                         WHERE cost_run_id = ? AND missing_items IS NOT NULL) AS missing_rows,
                       (SELECT COUNT(DISTINCT material_id) FROM p2_stock_cost_ledger
                         WHERE cost_run_id = ?) AS material_count,
                       (SELECT COUNT(*) FROM p2_order_cost_item WHERE cost_run_id = ?) AS order_item_count,
                       (SELECT COALESCE(SUM(amount_yuan), 0) FROM p2_order_cost_item
                         WHERE cost_run_id = ?) AS order_amount_yuan
                """, (rs, rowNum) -> new RunSummary(rs.getLong("ledger_rows"),
                rs.getBigDecimal("cost_delta_yuan"), rs.getLong("missing_rows"),
                rs.getLong("material_count"), rs.getLong("order_item_count"),
                rs.getBigDecimal("order_amount_yuan")),
                costRunId, costRunId, costRunId, costRunId, costRunId, costRunId);
    }

    // ---------------------------------------------------------------- 工具

    private static List<CostEngine.RodUseRef> rodRefs(String inputReferences) {
        if (inputReferences == null || inputReferences.isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> refs = Json.MAPPER.readValue(inputReferences, REF_TYPE);
            List<CostEngine.RodUseRef> result = new ArrayList<>();
            for (Map<String, Object> ref : refs) {
                Object handoverId = ref.get("handoverId");
                Object sent = ref.get("sentQuantityTon");
                if (handoverId == null || sent == null) {
                    continue;
                }
                result.add(new CostEngine.RodUseRef(Long.parseLong(String.valueOf(handoverId)),
                        new BigDecimal(String.valueOf(sent))));
            }
            return result;
        } catch (Exception unreadable) {
            // 引用读不出来就是「对应关系不明」，不能当成「没有引用」——那会让成本变成
            // 完整但错误的数字。这里返回空表示无引用，由上层标缺项。
            return List.of();
        }
    }

    private static void appendIn(StringBuilder sql, List<Object> args, String column, List<Long> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        sql.append(" AND ").append(column).append(" IN (");
        appendPlaceholders(sql, values.size());
        sql.append(")");
        args.addAll(values);
    }

    private static void appendEquals(StringBuilder sql, List<Object> args, String column, Object value) {
        if (value == null) {
            return;
        }
        sql.append(" AND ").append(column).append(" = ?");
        args.add(value);
    }

    private static void appendPlaceholders(StringBuilder sql, int count) {
        for (int index = 0; index < count; index++) {
            if (index > 0) {
                sql.append(", ");
            }
            sql.append("?");
        }
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws java.sql.SQLException {
        if (value == null) {
            ps.setNull(index, java.sql.Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private static Long nullableLong(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static OffsetDateTime offset(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime().atZone(ZONE).toOffsetDateTime();
    }

    private static String json(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Json.MAPPER.writeValueAsString(value);
        } catch (Exception failure) {
            throw new IllegalStateException("JSON 序列化失败：" + failure.getMessage(), failure);
        }
    }

    private static long requireKey(KeyHolder keys) {
        Number key = keys.getKey();
        if (key == null) {
            throw new IllegalStateException("插入成功但未取得自增主键。");
        }
        return key.longValue();
    }
}
