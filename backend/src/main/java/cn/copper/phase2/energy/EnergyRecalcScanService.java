package cn.copper.phase2.energy;

import cn.copper.phase2.common.DataClock;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 待补算扫描：拿「已核算时用的价」和「现在该用的价」逐日比，找出需要重算的区间。
 *
 * <p>为什么可以精确判断：{@code p2_energy_allocation} 的每一行都记着当时用的是哪条价、
 * 单价多少（{@code energy_price_id}、{@code effective_unit_price}）。所以「要不要重算」
 * 不是猜的——对已核算的每日耗用，只要单价与当日应适用的当前价不一致，这条链就旧了。</p>
 *
 * <p>这个判据是自愈的：补算一完成，两边立刻一致，待办自动消失。不需要「已处理」标记，
 * 也不会留下过期的待办。</p>
 *
 * <p>反过来，只有「有耗用」是不够的：某天有耗用但从没核算过，那是首次核算，不是重算；
 * 某天核算过但价没变（同日重录了同一个数），重算一次结果一个字都不会变。</p>
 *
 * <p><b>未来生效的价不算待办。</b>它还不影响任何已发生的耗用，等用到那天再说。</p>
 */
@Service
public class EnergyRecalcScanService {

    private final EnergyAllocationRepository allocations;
    private final EnergyRepository prices;
    private final DataClock clock;

    public EnergyRecalcScanService(EnergyAllocationRepository allocations, EnergyRepository prices,
                                   DataClock clock) {
        this.allocations = allocations;
        this.prices = prices;
        this.clock = clock;
    }

    /** 全库待补算清单，按能源类型汇总。没有当前运行或没有价差时返回空列表。 */
    public List<EnergyModels.PendingRecalc> scan() {
        Optional<Long> run = allocations.latestPublishedRun();
        if (run.isEmpty()) {
            return List.of();
        }
        List<EnergyModels.PendingRecalc> items = new ArrayList<>();
        for (String type : EnergyModels.ENERGY_TYPES) {
            pending(type, run.get(), null, null, null).ifPresent(items::add);
        }
        return items;
    }

    /** 待补算清单 + 当前账面运行号，供页面常驻展示。 */
    public EnergyModels.PendingRecalcPage page() {
        return new EnergyModels.PendingRecalcPage(scan(), currentRunId().orElse(null),
                clock.today().toString());
    }

    /** 当前账面运行的编号；没有核算过时为空。 */
    public Optional<String> currentRunId() {
        return allocations.latestPublishedRun().map(String::valueOf);
    }

    /**
     * 某次价格变更是否留下待补算。
     *
     * <p>区间终点为 null 表示「一直生效到下次调价」，裁到数据时钟的今天：未来那部分还没有
     * 耗用，不能拿它当待办。</p>
     */
    public Optional<EnergyModels.PendingRecalc> pendingOf(String energyType, Long workshopId,
                                                          LocalDate from, LocalDate to) {
        if (from == null) {
            return Optional.empty();
        }
        LocalDate today = clock.today();
        // 生效日还在未来：不影响任何已核算区间，现在重算没有意义。
        if (from.isAfter(today)) {
            return Optional.empty();
        }
        LocalDate end = to == null || to.isAfter(today) ? today : to;
        if (end.isBefore(from)) {
            return Optional.empty();
        }
        return allocations.latestPublishedRun()
                .flatMap(run -> pending(energyType, run, workshopId, from, end));
    }

    private Optional<EnergyModels.PendingRecalc> pending(String energyType, long runId, Long workshopId,
                                                         LocalDate from, LocalDate to) {
        List<EnergyAllocationRepository.AllocatedDay> days =
                allocations.allocatedDays(runId, energyType, workshopId, from, to);
        if (days.isEmpty()) {
            return Optional.empty();
        }

        int staleDays = 0;
        LocalDate firstStale = null;
        LocalDate lastStale = null;
        Set<String> workshopIds = new LinkedHashSet<>();
        BigDecimal delta = BigDecimal.ZERO;
        // 旧价有缺失（当时压根没价、费用算不出来）时不编一个差额：把「不知道」写成 0 会让人
        // 以为补算只改动了几块钱。
        boolean deltaKnown = true;
        String unitCode = null;
        String newestOldPrice = null;
        String newestNewPrice = null;
        LocalDate newestDate = null;

        for (EnergyAllocationRepository.AllocatedDay day : days) {
            Optional<EnergyModels.PriceMatch> match =
                    prices.matchPrice(energyType, day.workshopId(), day.actualDate());
            if (match.isEmpty()) {
                // 现在也查不到价：这不是「该重算」，是「没价可用」，等有价了再说。
                continue;
            }
            BigDecimal applicable = new BigDecimal(match.get().unitPriceYuanPerUnit());
            if (day.appliedPrice() != null && day.appliedPrice().compareTo(applicable) == 0) {
                continue;
            }

            staleDays++;
            if (firstStale == null || day.actualDate().isBefore(firstStale)) {
                firstStale = day.actualDate();
            }
            if (lastStale == null || day.actualDate().isAfter(lastStale)) {
                lastStale = day.actualDate();
            }
            workshopIds.add(String.valueOf(day.workshopId()));
            unitCode = day.unitCode() != null ? day.unitCode() : unitCode;

            if (day.appliedPrice() == null || day.dailyConsumption() == null) {
                deltaKnown = false;
            } else if (deltaKnown) {
                delta = delta.add(applicable.subtract(day.appliedPrice())
                        .multiply(day.dailyConsumption()));
            }

            if (newestDate == null || !day.actualDate().isBefore(newestDate)) {
                newestDate = day.actualDate();
                newestOldPrice = day.appliedPrice() == null ? null : plain(day.appliedPrice());
                newestNewPrice = plain(applicable);
            }
        }

        if (staleDays == 0) {
            return Optional.empty();
        }
        return Optional.of(new EnergyModels.PendingRecalc(
                energyType,
                EnergyModels.ENERGY_TYPE_NAMES.get(energyType),
                firstStale.toString(),
                lastStale.toString(),
                staleDays,
                unitCode,
                newestOldPrice,
                newestNewPrice,
                deltaKnown ? delta.setScale(2, RoundingMode.HALF_UP).toPlainString() : null,
                String.valueOf(runId),
                List.copyOf(workshopIds)));
    }

    /** 与价格接口同口径：去掉尾零，不用科学计数法。 */
    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
