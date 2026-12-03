package cn.copper.phase2.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;

/**
 * 「系统认为的现在」。
 *
 * <p>为什么不能直接用 {@code LocalDateTime.now()}：演示与会议需要页面能看到未来某几天的数据，
 * 而表计的累计读数<b>不可能有未来时间的抄表记录</b>。一旦有，页面上就会出现「今天整天已完成」
 * 这种一看就假的结论；反过来，如果严格只给到真实时钟，会议那天就没有数据可看。
 * 两个诉求只能靠一件事调和：<b>让「现在」跟着数据走，而不是让读数穿越到未来。</b></p>
 *
 * <p>取 {@code phase2.data-now} 与真实时钟的<b>较晚者</b>：</p>
 * <ul>
 *   <li>配置的更晚（预演阶段）→ 用配置值，读数全部落在「现在」之前，时间戳自洽；</li>
 *   <li>真实时间追上并超过它（会议当天及以后）→ 跟随真实时钟，继续往前长，不会卡在配置那一刻。</li>
 * </ul>
 *
 * <p>这个基准只回答「今天是哪天」这一个问题，不参与任何核算规则。真实采集接通后把配置清空即可，
 * 行为与直接用系统时钟完全一致。</p>
 */
@Component
public class DataClock {

    private static final Logger LOG = LoggerFactory.getLogger(DataClock.class);
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 配置的基准时刻；null 表示没有基准，纯用系统时钟。 */
    private final LocalDateTime pinned;

    public DataClock(@Value("${phase2.data-now:}") String dataNow) {
        this.pinned = parse(dataNow);
        if (pinned != null) {
            LOG.info("数据当前时刻基准：{}（真实时钟追上之后改为跟随系统时间）", pinned);
        }
    }

    /** 当前时刻：配置基准与真实时钟取较晚者。 */
    public LocalDateTime now() {
        LocalDateTime real = LocalDateTime.now(ZONE);
        return pinned != null && pinned.isAfter(real) ? pinned : real;
    }

    /** 当前时刻截到整点——抄表与统计的最小刻度。 */
    public LocalDateTime currentHour() {
        return now().truncatedTo(ChronoUnit.HOURS);
    }

    /** 今天。页面上所有「今日」「本月至今」都以它为准。 */
    public LocalDate today() {
        return now().toLocalDate();
    }

    /** 是否有配置基准（只用于让接口和日志说清楚现在是「演示时间」还是「真实时间」）。 */
    public boolean pinned() {
        return pinned != null && pinned.isAfter(LocalDateTime.now(ZONE));
    }

    private static LocalDateTime parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDateTime.parse(raw.trim());
        } catch (DateTimeParseException e) {
            // 配错了不该挡住启动：退回系统时钟仍然可用，只是演示数据到不了会议那天。
            LOG.warn("phase2.data-now 无法解析为日期时间（{}），已忽略，改用系统时钟", raw);
            return null;
        }
    }
}
