package cn.copper.phase2.planning;

import cn.copper.phase2.common.BusinessException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

final class RollingWireSchedule {
    record RodDay(LocalDate date, BigDecimal quantity) {}
    record WireDay(LocalDate date, BigDecimal output, BigDecimal rodUse) {}

    private RollingWireSchedule() {}

    static List<WireDay> arrange(LocalDate start, BigDecimal wireTotal, BigDecimal rodTotal,
                                 BigDecimal stockRod, List<RodDay> rodDays,
                                 Function<LocalDate, BigDecimal> remainingCapacity) {
        List<RodDay> supplies = rodDays.stream().sorted(Comparator.comparing(RodDay::date)).toList();
        List<WireDay> result = new ArrayList<>();
        BigDecimal availableByDay = stockRod, produced = BigDecimal.ZERO, used = BigDecimal.ZERO;
        int nextSupply = 0;
        LocalDate day = start;
        LocalDate deadline = (supplies.isEmpty() || !supplies.get(supplies.size()-1).date().isAfter(start)
                ? start : supplies.get(supplies.size()-1).date()).plusDays(366);
        while (produced.compareTo(wireTotal) < 0 && !day.isAfter(deadline)) {
            while (nextSupply < supplies.size() && supplies.get(nextSupply).date().isBefore(day)) {
                availableByDay = availableByDay.add(supplies.get(nextSupply++).quantity());
            }
            // Cap cumulative output using only stock and rods scheduled before this day.
            BigDecimal allowed = availableByDay.multiply(wireTotal).divide(rodTotal,3,RoundingMode.DOWN)
                    .min(wireTotal).subtract(produced);
            if (allowed.signum() > 0) {
                BigDecimal output = remainingCapacity.apply(day).min(allowed).setScale(3,RoundingMode.DOWN);
                if (output.signum() > 0) {
                    produced = produced.add(output);
                    // Round the cumulative rod need once, then take the daily difference so all days total exactly rodTotal.
                    BigDecimal required = produced.multiply(rodTotal).divide(wireTotal,3,RoundingMode.CEILING);
                    result.add(new WireDay(day,output,required.subtract(used)));
                    used = required;
                }
            } else if (nextSupply < supplies.size()) {
                day = supplies.get(nextSupply).date().plusDays(1);
                continue;
            }
            day = day.plusDays(1);
        }
        if (produced.compareTo(wireTotal) < 0)
            throw BusinessException.invalid("wireStartDate","可用铜杆及车间二的剩余产能不足，无法排完本次计划。");
        return result;
    }
}
