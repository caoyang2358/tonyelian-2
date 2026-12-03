package cn.copper.phase2.common;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;

/**
 * 把「系统认为的现在」告诉前端。
 *
 * <p>前端不能用自己的时钟判断今天：演示环境把数据的现在设在会议那天，浏览器时钟可能还停在几天前。
 * 页面若按浏览器时钟算「今日」，等于拿一个数据里早已成为历史的日期去问当天数据，
 * 得到「今天整天已完成」；价格录入也会被卡在「生效日期不得晚于今天」上，录不进那几天。</p>
 */
@RestController
@RequestMapping("/api/v1/data-clock")
public class DataClockController {

    private final DataClock clock;

    public DataClockController(DataClock clock) {
        this.clock = clock;
    }

    @GetMapping
    public ApiResponse<View> get() {
        LocalDateTime now = clock.now();
        return ApiResponse.success(new View(now, clock.today().toString(), clock.pinned()));
    }

    /**
     * @param dataNow 数据当前时刻（精确到分）
     * @param today   今天，{@code yyyy-MM-dd}
     * @param pinned  是否是演示基准时间；true 表示真实时钟还没走到这里
     */
    public record View(LocalDateTime dataNow, String today, boolean pinned) {}
}
