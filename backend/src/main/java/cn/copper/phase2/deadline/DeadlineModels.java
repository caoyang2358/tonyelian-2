package cn.copper.phase2.deadline;

import java.time.LocalDate;
import java.util.List;

/**
 * 期限列表（S1-T01）。
 *
 * <p>一行代表"一台设备的一个期限来源"，不是一台设备一条：同一台设备可能同时有质保到期、
 * 预计寿命，还可能挂多份维保合同。因此同一个 {@code equipmentId} 会出现多次，
 * 靠 {@code reminderType} 与 {@code contractId} 区分。</p>
 *
 * <p>剩余天数与计算状态都不落库。日期或提前量一改，下次查询就是新结果，
 * 不存在"状态字段忘了刷新"的问题。</p>
 */
public final class DeadlineModels {
    private DeadlineModels() {
    }

    /** 质保到期，来源 {@code p2_equipment_profile.warranty_expires_on}。 */
    public static final String TYPE_WARRANTY = "WARRANTY";
    /** 维保到期，来源每份合同的 {@code end_date}；无合同的设备也占一行用于暴露缺资料。 */
    public static final String TYPE_MAINTENANCE = "MAINTENANCE";
    /** 预计寿命到期，由投用日加预计年限推算。 */
    public static final String TYPE_EXPECTED_LIFE = "EXPECTED_LIFE";

    public static final String STATE_MISSING_DATA = "MISSING_DATA";
    public static final String STATE_NORMAL = "NORMAL";
    public static final String STATE_DUE_SOON = "DUE_SOON";
    public static final String STATE_EXPIRED = "EXPIRED";

    public static final List<String> REMINDER_TYPES =
            List.of(TYPE_WARRANTY, TYPE_MAINTENANCE, TYPE_EXPECTED_LIFE);

    public static final List<String> EXPIRY_STATES =
            List.of(STATE_MISSING_DATA, STATE_NORMAL, STATE_DUE_SOON, STATE_EXPIRED);

    /**
     * 期限状态的分项计数，供概览画分段图：临期、超期、缺资料各多少条。
     *
     * <p>三者之和通常小于期限总条数——剩下的是状态正常的设备，图里不必画，
     * 否则正常项会把真正需要注意的两段压得看不见。</p>
     */
    public record DeadlineBreakdown(long dueSoon, long expired, long missing) {
        /** 需要处理的条数：临期 + 超期。缺资料单列，不算"已提醒"。 */
        public long attentionTotal() {
            return dueSoon + expired;
        }
    }

    /**
     * 设备预计寿命临期提醒的默认提前天数（90 天）。
     *
     * <p>寿命临期判断标准已提升为可配置项 {@code p2_reminder_setting.equipment_life_lead_days}，
     * 默认 90 天：避免把「剩余近一年」的设备一律判成临期，只有真正临近寿命终点才提醒；
     * 需要更早预警时可在设置里调大，最大 3650 天。这里的常量只在读取不到设置行时作兜底。</p>
     */
    public static final int LIFE_EVALUATION_DAYS = 90;
    /** 允许配置的设备寿命提前天数的下限 / 上限（0 表示到期当天才提醒，上限 10 年）。 */
    public static final int LIFE_LEAD_MIN_DAYS = 0;
    public static final int LIFE_LEAD_MAX_DAYS = 3650;

    /**
     * 期限行。日期字段凡是拿不到的都给 {@code null}，不造值；具体缺什么由
     * {@code missingFields} 说明，页面据此提示补齐而不是显示假日期。
     */
    public record DeadlineItem(
            String equipmentId, String equipmentCode, String equipmentName,
            String workshopId, String workshopName, String responsiblePerson,
            String reminderType, String contractId, String contractNumber,
            LocalDate purchasedOn, LocalDate commissionedOn, Integer expectedLifeYears,
            LocalDate dueDate, Integer remainingDays, String expiryState,
            List<String> missingFields) {
    }
}
