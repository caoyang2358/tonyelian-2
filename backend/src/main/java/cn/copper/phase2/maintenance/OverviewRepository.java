package cn.copper.phase2.maintenance;

import cn.copper.phase2.maintenance.OverviewModels.DurationBuckets;
import cn.copper.phase2.maintenance.OverviewModels.EquipmentReportCount;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 概览统计的 SQL 访问层。全部只读，不含任何写入。
 *
 * <p>四张事实表都按"时间窗 + 车间 + 设备"限定范围，因此把范围条件抽成一个方法，
 * 保证巡检、事件、工单三类计数用的是同一个窗口，不会各算各的。
 */
@Repository
public class OverviewRepository {
    /** 待审核（含退回补充）、待维修、待验收：页面上的三个未结束环节，都算待办。 */
    private static final List<String> PENDING_STATUSES = List.of(
            RepairOrderWorkflow.REVIEW_PENDING,
            RepairOrderWorkflow.RETURNED_FOR_INFO,
            RepairOrderWorkflow.IN_REPAIR,
            RepairOrderWorkflow.ACCEPTANCE_PENDING);

    private final JdbcTemplate jdbc;

    /** 在办工单的时效阈值：与概览时长分档的黄色/红色分界一致（2 小时）。 */
    static final int OVERDUE_AFTER_HOURS = 2;

    /** 健康区间的上限（30 分钟）：与前端配色分档同一口径，改一处即可。 */
    static final int EXPECTED_MINUTES = 30;

    public OverviewRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long countInspections(LocalDateTime from, LocalDateTime to, Long workshopId, Long equipmentId) {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT COUNT(*) FROM p2_inspection t"
                + " JOIN dim_equipment e ON e.equipment_id = t.equipment_id"
                + scope("t.inspected_at", from, to, workshopId, equipmentId, args);
        return count(sql, args);
    }

    /** 同一持续过程只有一条事件行，因此按行计数天然满足"同一持续异常计一次"。 */
    public long countAlertEvents(LocalDateTime from, LocalDateTime to, Long workshopId, Long equipmentId) {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT COUNT(*) FROM p2_alert_event t"
                + " JOIN dim_equipment e ON e.equipment_id = t.equipment_id"
                + scope("t.triggered_at", from, to, workshopId, equipmentId, args);
        return count(sql, args);
    }

    /**
     * 待办：当前仍处于四个中间状态。统计的是「此刻还没结束的工单」这一当前状态，
     * 不以首次提交时间圈范围——否则早先提交、现在仍在修的工单在本期统计里会显示 0。
     */
    public long countPendingRepairs(LocalDateTime from, LocalDateTime to, Long workshopId, Long equipmentId) {
        List<Object> args = new ArrayList<>();
        String placeholders = String.join(",", PENDING_STATUSES.stream().map(s -> "?").toList());
        args.addAll(PENDING_STATUSES);
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM p2_repair_order t"
                + " JOIN dim_equipment e ON e.equipment_id = t.equipment_id"
                + " WHERE t.status IN (" + placeholders + ")");
        if (workshopId != null) {
            sql.append(" AND e.workshop_id = ?");
            args.add(workshopId);
        }
        if (equipmentId != null) {
            sql.append(" AND e.equipment_id = ?");
            args.add(equipmentId);
        }
        return count(sql.toString(), args);
    }

    /** 完成量：按验收通过时刻统计。 */
    public long countCompletedRepairs(LocalDateTime from, LocalDateTime to, Long workshopId, Long equipmentId) {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT COUNT(*) FROM p2_repair_order t"
                + " JOIN dim_equipment e ON e.equipment_id = t.equipment_id"
                + scope("t.completed_at", from, to, workshopId, equipmentId, args)
                + " AND t.completed_at IS NOT NULL";
        return count(sql, args);
    }

    /**
     * 处理时长：首次正式提交到验收通过的秒数均值。
     * 样本与完成量同一口径，没有样本时返回样本量 0、均值为 null（不返回 0 冒充分均值）。
     */
    public HandlingStats handlingStats(LocalDateTime from, LocalDateTime to, Long workshopId, Long equipmentId) {
        List<Object> args = new ArrayList<>();
        String sql = """
                SELECT AVG(TIMESTAMPDIFF(SECOND, t.first_submitted_at, t.completed_at)) AS average_seconds,
                       COUNT(*) AS sample_count
                FROM p2_repair_order t
                JOIN dim_equipment e ON e.equipment_id = t.equipment_id
                """ + scope("t.completed_at", from, to, workshopId, equipmentId, args)
                + " AND t.completed_at IS NOT NULL AND t.first_submitted_at IS NOT NULL";
        return jdbc.queryForObject(sql, (rs, row) -> new HandlingStats(
                rs.getBigDecimal("average_seconds"), rs.getLong("sample_count")), args.toArray());
    }

    /** 按设备分组的报修次数；完成数只统计完成时刻也落在范围内的工单。 */
    public List<EquipmentReportCount> reportCountsByEquipment(
            LocalDateTime from, LocalDateTime to, Long workshopId, Long equipmentId) {
        List<Object> args = new ArrayList<>();
        args.add(Timestamp.valueOf(from));
        args.add(Timestamp.valueOf(to));
        String scope = scope("t.first_submitted_at", from, to, workshopId, equipmentId, args);
        String sql = """
                SELECT t.equipment_id, e.equipment_name,
                       COUNT(*) AS report_count,
                       SUM(CASE WHEN t.completed_at IS NOT NULL
                                 AND t.completed_at >= ? AND t.completed_at < ? THEN 1 ELSE 0 END) AS completed_count
                FROM p2_repair_order t
                JOIN dim_equipment e ON e.equipment_id = t.equipment_id
                """ + scope + """
                 GROUP BY t.equipment_id, e.equipment_name
                 ORDER BY report_count DESC, t.equipment_id
                """;
        return jdbc.query(sql, (rs, row) -> new EquipmentReportCount(
                rs.getString("equipment_id"),
                rs.getString("equipment_name"),
                rs.getLong("report_count"),
                rs.getLong("completed_count")), args.toArray());
    }

    /** 均值与样本量。 */
    public record HandlingStats(BigDecimal averageSeconds, long sampleCount) {}

    /**
     * 已完成工单的时长分档：同一批样本（首次提交→验收通过）按 30 分钟、2 小时切开。
     *
     * <p>没有样本时三个都是 0，由前端判断"暂无可分段展示"，不画空条。</p>
     */
    public DurationBuckets durationBuckets(LocalDateTime from, LocalDateTime to,
                                           Long workshopId, Long equipmentId) {
        List<Object> args = new ArrayList<>();
        String sql = """
                SELECT
                  COALESCE(SUM(CASE WHEN TIMESTAMPDIFF(SECOND, t.first_submitted_at, t.completed_at) <= %d
                                    THEN 1 ELSE 0 END), 0) AS within30,
                  COALESCE(SUM(CASE WHEN TIMESTAMPDIFF(SECOND, t.first_submitted_at, t.completed_at) > %d
                                     AND TIMESTAMPDIFF(SECOND, t.first_submitted_at, t.completed_at) <= %d
                                    THEN 1 ELSE 0 END), 0) AS within2h,
                  COALESCE(SUM(CASE WHEN TIMESTAMPDIFF(SECOND, t.first_submitted_at, t.completed_at) > %d
                                    THEN 1 ELSE 0 END), 0) AS over2h
                FROM p2_repair_order t
                JOIN dim_equipment e ON e.equipment_id = t.equipment_id
                """.formatted(EXPECTED_MINUTES * 60, EXPECTED_MINUTES * 60,
                OVERDUE_AFTER_HOURS * 3600, OVERDUE_AFTER_HOURS * 3600)
                + scope("t.completed_at", from, to, workshopId, equipmentId, args)
                + " AND t.completed_at IS NOT NULL AND t.first_submitted_at IS NOT NULL";
        return jdbc.queryForObject(sql, (rs, row) -> new DurationBuckets(
                rs.getLong("within30"), rs.getLong("within2h"), rs.getLong("over2h")), args.toArray());
    }

    /**
     * 维修各处理环节平均耗时（秒）：只统计统计范围内验收通过的工单。
     *
     * <p>时间戳取自 {@code p2_repair_action} 中每张工单的第一条对应动作，与工单详情的流转记录一致；
     * 被退回补充后再次提交不改变首次提交/首次审核时间。</p>
     */
    public StageStats stageStats(LocalDateTime from, LocalDateTime to, Long workshopId, Long equipmentId) {
        List<Object> args = new ArrayList<>();
        String scope = scope("t.completed_at", from, to, workshopId, equipmentId, args);
        String sql = """
                SELECT AVG(CASE WHEN a.review_at IS NOT NULL THEN TIMESTAMPDIFF(SECOND, t.first_submitted_at, a.review_at) END) AS submit_to_review,
                       AVG(CASE WHEN a.review_at IS NOT NULL AND a.repair_at IS NOT NULL
                                THEN TIMESTAMPDIFF(SECOND, a.review_at, a.repair_at) END) AS review_to_repair,
                       AVG(CASE WHEN a.repair_at IS NOT NULL AND a.accept_at IS NOT NULL
                                THEN TIMESTAMPDIFF(SECOND, a.repair_at, a.accept_at) END) AS repair_to_accept,
                       AVG(CASE WHEN a.review_at IS NOT NULL
                                THEN TIMESTAMPDIFF(SECOND, a.review_at, t.completed_at) END) AS in_repair,
                       COUNT(*) AS sample_count
                FROM p2_repair_order t
                JOIN dim_equipment e ON e.equipment_id = t.equipment_id
                LEFT JOIN (
                    SELECT x.repair_order_id,
                           MIN(CASE WHEN x.action_type = 'REVIEW' AND x.next_status = 'IN_REPAIR' THEN x.occurred_at END) AS review_at,
                           MIN(CASE WHEN x.action_type = 'REPAIR_RESULT' THEN x.occurred_at END) AS repair_at,
                           MIN(CASE WHEN x.action_type = 'ACCEPTANCE' AND x.next_status = 'COMPLETED' THEN x.occurred_at END) AS accept_at
                      FROM p2_repair_action x
                     GROUP BY x.repair_order_id
                ) a ON a.repair_order_id = t.repair_order_id
                """ + scope + " AND t.completed_at IS NOT NULL AND t.first_submitted_at IS NOT NULL AND t.status = 'COMPLETED'";
        return jdbc.queryForObject(sql, (rs, row) -> new StageStats(
                rs.getBigDecimal("submit_to_review"),
                rs.getBigDecimal("review_to_repair"),
                rs.getBigDecimal("repair_to_accept"),
                rs.getBigDecimal("in_repair"),
                rs.getLong("sample_count")), args.toArray());
    }

    /** 各环节平均耗时（秒），无样本时为 null。 */
    public record StageStats(BigDecimal submitToReviewSeconds, BigDecimal reviewToRepairSeconds,
                             BigDecimal repairToAcceptSeconds, BigDecimal inRepairSeconds, long sampleCount) {}

    /**
     * 在办工单超时数：仍处于中间状态、且从首次提交到现在已超过 2 小时。
     *
     * <p>这是"工单时效"，与期限提醒（设备档案到期）是两回事，因此单独一条 SQL、
     * 单独一个数字，既不复用 from/to 时间窗，也不混进期限的临期/超期。
     * 用一个固定时点做基准，避免同一响应里两个数字来自不同时刻。</p>
     */
    public long countOverdueRepairs(LocalDateTime now, Long workshopId, Long equipmentId) {
        List<Object> args = new ArrayList<>();
        args.add(Timestamp.valueOf(now.minusHours(OVERDUE_AFTER_HOURS)));
        String placeholders = String.join(",", PENDING_STATUSES.stream().map(s -> "?").toList());
        args.addAll(PENDING_STATUSES);
        StringBuilder sql = new StringBuilder("""
                SELECT COUNT(*) FROM p2_repair_order t
                JOIN dim_equipment e ON e.equipment_id = t.equipment_id
                WHERE t.first_submitted_at IS NOT NULL AND t.first_submitted_at < ?
                """)
                .append(" AND t.status IN (").append(placeholders).append(")");
        if (workshopId != null) {
            sql.append(" AND e.workshop_id = ?");
            args.add(workshopId);
        }
        if (equipmentId != null) {
            sql.append(" AND e.equipment_id = ?");
            args.add(equipmentId);
        }
        return count(sql.toString(), args);
    }

    private long count(String sql, List<Object> args) {
        Long total = jdbc.queryForObject(sql, Long.class, args.toArray());
        return total == null ? 0L : total;
    }

    /**
     * 范围条件：[from, to) 闭开区间（按自然日选择时由调用方换算成次日本零时），
     * 车间与设备按共享主数据表过滤，保证三类事实用同一套归属口径。
     */
    private static String scope(String timeColumn, LocalDateTime from, LocalDateTime to,
                                Long workshopId, Long equipmentId, List<Object> args) {
        StringBuilder sql = new StringBuilder(" WHERE ")
                .append(timeColumn).append(" >= ? AND ").append(timeColumn).append(" < ?");
        args.add(Timestamp.valueOf(from));
        args.add(Timestamp.valueOf(to));
        if (workshopId != null) {
            sql.append(" AND e.workshop_id = ?");
            args.add(workshopId);
        }
        if (equipmentId != null) {
            sql.append(" AND e.equipment_id = ?");
            args.add(equipmentId);
        }
        return sql.toString();
    }
}
