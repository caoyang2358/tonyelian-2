package cn.copper.phase2.maintenance;

import cn.copper.phase2.deadline.DeadlineModels.DeadlineBreakdown;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * 概览页签对外数据契约（S1-M01）。
 *
 * <p>文档要求"服务端在响应中说明所用口径"，因此每个统计值都在 {@code caliber} 里附一句口径说明，
 * 避免前端把"异常事件数"当成"报修次数"或把"未实现"当成"没有"。
 */
public final class OverviewModels {
    private OverviewModels() {}

    /** 查询条件：from/to 必传，车间与设备可选。 */
    public record OverviewQuery(String workshopId, String equipmentId, String from, String to) {}

    /** 按设备分组的报修次数；补充资料后重提不重复计数（依赖 first_submitted_at 只写一次）。 */
    public record EquipmentReportCount(
            String equipmentId,
            String equipmentName,
            long reportCount,
            long completedCount) {}

    /**
     * 已完成工单的处理时长分布：与均值同一批样本，只是按 30 分钟 / 2 小时切开。
     *
     * <p>只看均值会掩盖长尾——均值 40 分钟也可能藏着一张 3 小时的单。分档后
     * "超过预期"的单有多少一目了然。</p>
     */
    public record DurationBuckets(long within30Minutes, long within2Hours, long over2Hours) {}

    /**
     * 临期与超期的期限条目按来源分：质保、维保、预计寿命。
     *
     * <p>待补资料不计入这里——那些条目没有到期日，分类型没有意义，单独作为
     * "档案不完整"的场景呈现。</p>
     */
    public record DeadlineTypeCounts(long warranty, long maintenance, long expectedLife) {}

    /**
     * 业务量上一周期（环比区间）的同一组计数，用于"与上一周期对比"。
     *
     * <p>上一周期 = 与本次区间等长的紧邻前一段：[from - (to - from), from)。例如本次选最近 7 天，
     * 上一周期就是再往前 7 天。对比的是同一口径的四种业务量。</p>
     */
    public record VolumePrevious(
            String from,
            String to,
            long inspectionCount,
            long alertEventCount,
            long pendingRepairCount,
            long completedRepairCount) {}

    /**
     * 维修处理时效：各处理环节的平均耗时（秒），体现「卡在哪个环节」而不只是整体耗时区间。
     *
     * <p>口径（与工单流转动作一一对应，样本为统计范围内验收通过的工单）：
     * 报修→审核（首次提交到首次审核通过）、审核→维修（审核通过到首次登记维修结果）、
     * 维修→验收（首次登记维修结果到验收通过）、维修中（审核通过到验收通过）与整体处理。
     * 同一张工单被退回补充后再次提交时，首次提交时间不重写，因此口径不受重提干扰。</p>
     */
    public record HandlingStageDurations(
            /** 报修→审核：首次提交到首次审核通过。 */
            String submitToReviewSeconds,
            /** 审核→维修：首次审核通过到首次登记维修结果。 */
            String reviewToRepairSeconds,
            /** 维修→验收：首次登记维修结果到验收通过。 */
            String repairToAcceptSeconds,
            /** 维修中：首次审核通过到验收通过。 */
            String inRepairSeconds,
            /** 参与各环节计算的完成工单样本数。 */
            long sampleCount) {}

    public record MaintenanceOverview(
            String from,
            String to,
            OffsetDateTime generatedAt,
            long inspectionCount,
            long alertEventCount,
            long pendingRepairCount,
            long completedRepairCount,
            String averageHandlingSeconds,
            long handlingSampleCount,
            /** 同一批完成样本的时长分档，用于分段展示"超过预期"的量，而不只是均值。 */
            DurationBuckets durationBuckets,
            List<EquipmentReportCount> equipmentReportCounts,
            long deadlineReminderCount,
            DeadlineBreakdown deadlineBreakdown,
            /** 临期与超期按来源拆分（质保/维保/寿命），回答"是哪一类期限到期"。 */
            DeadlineTypeCounts deadlineTypeCounts,
            /** 待补资料涉及的设备台数：条数是"设备 × 期限类型"，与台数不是一回事。 */
            long deadlineMissingEquipmentCount,
            /** 在办工单中从首次提交到现在超过 2 小时仍未结束的数量，与上面的时间范围无关。 */
            long overdueRepairCount,
            String deadlineReminderNote,
            Map<String, String> caliber,
            /** 上一周期（紧邻的等长区间）业务量，用于环比。 */
            VolumePrevious previousPeriod,
            /** 维修各处理环节平均耗时；样本为范围内的验收通过工单，无样本时为 null。 */
            HandlingStageDurations stageDurations) {}
}
