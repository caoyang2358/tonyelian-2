package cn.copper.phase2.energy;

import cn.copper.phase2.common.BusinessException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;

/**
 * 统计时间窗，精确到整点，<b>左闭右开</b>：{@code [from, to)}。
 *
 * <p>结束时刻<b>不计入</b>统计：{@code 11-01 00:00 → 11-02 00:00} 正好是一整天 24 小时。
 * 这是报表区间的通行写法，也和明细行里「08:00–18:00 = 10 小时」的展示一致——
 * 同一个数在一处含尾、一处不含尾，看的人迟早要问「到底算没算」。</p>
 *
 * <p>所以现场那句「1 号 0 时到 20 号 23 时」在新区间下是 19 天 23 小时；要整 20 天，
 * 结束时间写 {@code 11-21 00:00}。</p>
 *
 * <p>只写日期不写时刻时按整天处理：起点补 {@code 00:00}，终点补<b>次日</b> {@code 00:00}。
 * 老调用方传 {@code from=2026-11-10&to=2026-11-10} 得到的仍是一整天。</p>
 *
 * <p>窗口只影响「取哪一段数据」，不改变完整性与质量判定：整天用日读数，半天用小时读数，
 * 两者不可混算。</p>
 */
record EnergyTimeWindow(LocalDateTime from, LocalDateTime to) {
    static final String FORMAT_HINT = "yyyy-MM-dd HH:mm（只写 yyyy-MM-dd 表示整天）";

    static EnergyTimeWindow parse(String fromText, String toText) {
        LocalDateTime from = parseMoment(fromText, "from", "开始时间", false);
        LocalDateTime to = parseMoment(toText, "to", "结束时间", true);
        if (!to.isAfter(from)) {
            // 相等等于零小时。空区间没有可用读数，接下去只会产出一行「无数据」，
            // 不如当场说清楚是区间写错了。
            throw BusinessException.invalid("to", "结束时间必须晚于开始时间；结束时刻不计入统计。");
        }
        long days = ChronoUnit.DAYS.between(from.toLocalDate(), endDateOf(to)) + 1;
        if (days > EnergyStatModels.MAX_RANGE_DAYS) {
            throw BusinessException.invalid("to",
                    "查询区间不得超过 " + EnergyStatModels.MAX_RANGE_DAYS + " 天，当前为 " + days + " 天。");
        }
        return new EnergyTimeWindow(from, to);
    }

    /** 窗口覆盖的小时数。右开区间，直接取两个时刻的差。 */
    int hours() {
        return (int) ChronoUnit.HOURS.between(from, to);
    }

    LocalDate startDate() {
        return from.toLocalDate();
    }

    /**
     * 最后一天。结束时刻落在 0 点时不覆盖那一天，回退一天——
     * 否则 {@code 11-01 00:00 → 11-02 00:00} 会多算一个 11-02 的空日槽。
     */
    LocalDate endDate() {
        return endDateOf(to);
    }

    private static LocalDate endDateOf(LocalDateTime end) {
        LocalDateTime startOfDay = end.toLocalDate().atStartOfDay();
        return end.equals(startOfDay) ? end.toLocalDate().minusDays(1) : end.toLocalDate();
    }

    /** 某一天被本窗口覆盖的部分。 */
    LocalDateTime windowStart(LocalDate date) {
        LocalDateTime dayStart = date.atStartOfDay();
        return from.isAfter(dayStart) ? from : dayStart;
    }

    LocalDateTime windowEnd(LocalDate date) {
        LocalDateTime dayEnd = date.plusDays(1).atStartOfDay();
        return to.isBefore(dayEnd) ? to : dayEnd;
    }

    /** 这一天是否被整日覆盖。整日才允许使用日读数。 */
    boolean fullDay(LocalDate date) {
        return windowStart(date).equals(date.atStartOfDay())
                && windowEnd(date).equals(date.plusDays(1).atStartOfDay());
    }

    /**
     * 解析一个时刻。整点是硬要求：{@code 08:30} 这种输入若被悄悄截成 08:00，
     * 统计范围就与用户选的不一致，而且界面上看不出来。
     *
     * @param exclusiveEnd 结束时刻：只写日期时补次日 0 点，使「只写日期」等于一整天
     */
    private static LocalDateTime parseMoment(String text, String field, String label, boolean exclusiveEnd) {
        if (text == null || text.isBlank()) {
            throw BusinessException.invalid(field, label + "不能为空。");
        }
        String trimmed = text.trim().replace(' ', 'T');
        try {
            if (trimmed.length() == 10) {
                LocalDate date = LocalDate.parse(trimmed);
                return exclusiveEnd ? date.plusDays(1).atStartOfDay() : date.atStartOfDay();
            }
            LocalDateTime moment = LocalDateTime.parse(trimmed);
            if (moment.getMinute() != 0 || moment.getSecond() != 0 || moment.getNano() != 0) {
                throw BusinessException.invalid(field, label + "需为整点，例如 2026-11-20 08:00。");
            }
            return moment;
        } catch (DateTimeParseException ex) {
            throw BusinessException.invalid(field,
                    label + "格式应为 " + FORMAT_HINT + "，例如 2026-11-20 08:00。");
        }
    }
}
