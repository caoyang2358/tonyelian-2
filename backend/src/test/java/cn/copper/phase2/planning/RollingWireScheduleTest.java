package cn.copper.phase2.planning;

import cn.copper.phase2.planning.RollingWireSchedule.RodDay;
import cn.copper.phase2.planning.RollingWireSchedule.WireDay;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RollingWireScheduleTest {
    private static final LocalDate FIRST = LocalDate.of(2026,12,4);
    private static BigDecimal ton(String value){return new BigDecimal(value).setScale(3);}

    @Test void startsFromFirstAvailableBatchWhileRodProductionContinues() {
        var rods=List.of(new RodDay(FIRST,ton("10")),new RodDay(FIRST.plusDays(1),ton("10")),
                new RodDay(FIRST.plusDays(2),ton("10")));
        var tasks=RollingWireSchedule.arrange(FIRST,ton("30"),ton("30"),ton("0"),rods,d->ton("10"));
        assertThat(tasks).containsExactly(
                new WireDay(FIRST.plusDays(1),ton("10"),ton("10")),
                new WireDay(FIRST.plusDays(2),ton("10"),ton("10")),
                new WireDay(FIRST.plusDays(3),ton("10"),ton("10")));
    }

    @Test void startsWithStockAndUsesOnlyPreviouslyScheduledRodEvenWithRounding() {
        var rods=List.of(new RodDay(FIRST,ton("10")),new RodDay(FIRST.plusDays(2),ton("8")));
        var tasks=RollingWireSchedule.arrange(FIRST,ton("20"),ton("21"),ton("3"),rods,
                d->d.equals(FIRST.plusDays(2))?ton("0"):ton("10"));
        assertThat(tasks).containsExactly(
                new WireDay(FIRST,ton("2.857"),ton("3")),
                new WireDay(FIRST.plusDays(1),ton("9.523"),ton("9.999")),
                new WireDay(FIRST.plusDays(3),ton("7.620"),ton("8.001")));
        assertThat(tasks.stream().map(WireDay::rodUse).reduce(BigDecimal.ZERO,BigDecimal::add)).isEqualByComparingTo("21");
    }

    @Test void neverMovesWorkAheadOfTheRequestedWireStart() {
        var start=FIRST.plusDays(5);
        var tasks=RollingWireSchedule.arrange(start,ton("8"),ton("9"),ton("1"),
                List.of(new RodDay(FIRST,ton("8"))),d->ton("10"));
        assertThat(tasks).containsExactly(new WireDay(start,ton("8"),ton("9")));
    }
}
