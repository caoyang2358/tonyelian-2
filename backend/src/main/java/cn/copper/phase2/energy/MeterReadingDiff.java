package cn.copper.phase2.energy;

import cn.copper.phase2.energy.MeterReadingRepository.Reading;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.NavigableMap;
import java.util.Optional;

/**
 * 由累计读数求用量：一段时段的用量 = 时段两端表码之差，再乘以表计倍率。
 *
 * <p>这是表计本来的工作方式。电表上显示的不是「今天用了多少」，而是一个只增不减的总数；
 * 用量必须靠两次读数相减才得到。所以这里的算法是减法，不是把小时用量加起来——
 * 加总只适用于「每小时都恰好有两端读数」的情形，一旦中间漏抄一次就永远缺一格。</p>
 *
 * <p>减法对漏抄更宽容，这是它的实际价值：08:00 与 18:00 两端读数都在、中间 12:00 漏抄，
 * 端点差仍然给出这 10 小时的真实用量（累计表码本身就是积分）。漏抄只影响能不能拆细，
 * 不影响这一段的总量。</p>
 *
 * <p>三种情况拒绝给出数字，而不是给一个看着合理的估计：</p>
 * <ol>
 *   <li>端点没有读数——这段的边界不存在，无从相减；</li>
 *   <li>表码回落但没有换表标记——要么是读数错了，要么是换表没登记，两种都不该算出负数；</li>
 *   <li>终点不落在读数上——只能算到一半，半截数字进成本比没有数字更糟。</li>
 * </ol>
 *
 * <p>换表时按换表点切成若干段，每段单独相减后求和：新表从零起跳，跨表相减会得到一个
 * 巨大的负数。倍率跟着读数走，一段用该段末笔读数的倍率。</p>
 *
 * <p>这个类不查库，输入是已取好的读数，因此可以用构造好的边界用例直接验证。</p>
 */
final class MeterReadingDiff {

    private MeterReadingDiff() {}

    /**
     * 一段时段由读数算出的用量。
     *
     * @param value    用量（已乘倍率）
     * @param start    起点读数
     * @param end      终点读数
     * @param segments 跨了几块表；1 表示没换过表
     */
    record Usage(BigDecimal value, Reading start, Reading end, int segments) {}

    /**
     * 在 {@code [from, to)} 上求用量。
     *
     * @param readings 单块表计的读数，按时间升序（同一时刻只有一笔）
     * @return 端点齐备且表码单调时给出用量，否则 empty——调用方据此报缺读，不做折算
     */
    static Optional<Usage> between(NavigableMap<LocalDateTime, Reading> readings,
                                   LocalDateTime from, LocalDateTime to) {
        if (!from.isBefore(to)) return Optional.empty();
        Reading start = readings.get(from);
        // 起点必须恰好落在一条读数上。往前找最近一笔会把上一段用量算进来。
        if (start == null) return Optional.empty();

        BigDecimal total = BigDecimal.ZERO;
        Reading previous = start;
        int segments = 1;

        for (Reading current : readings.tailMap(from, false).values()) {
            if (current.readingAt().isAfter(to)) break;
            if (current.replaced()) {
                // 换表：新表从零起跳，与前一块表不可相减，只把起点挪到新表第一条。
                previous = current;
                segments++;
                continue;
            }
            BigDecimal step = current.cumulative().subtract(previous.cumulative());
            if (step.signum() < 0) return Optional.empty();
            total = total.add(step.multiply(current.multiplier()));
            previous = current;
        }

        // 终点必须是一条读数。只算到一半就收工，等于用一个偏小的数悄悄替换真实用量。
        if (!previous.readingAt().equals(to)) return Optional.empty();
        return Optional.of(new Usage(total, start, previous, segments));
    }
}
