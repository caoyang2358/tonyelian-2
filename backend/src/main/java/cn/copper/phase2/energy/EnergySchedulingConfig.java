package cn.copper.phase2.energy;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 打开定时任务。目前只有模拟抄表在用：每小时给各能源表计追加一笔累计读数。
 *
 * <p>放在独立的配置类里，而不是挂在 {@code @Component} 上：调度是这个模块的基础设施，
 * 与哪一项业务带出来的定时任务无关。将来再加「每天核对表码是否单调」之类的任务，
 * 不用回来改这段。</p>
 */
@Configuration
@EnableScheduling
public class EnergySchedulingConfig {
}
