package cn.copper.phase2.energy;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.ErrorCode;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统计时间窗的边界。
 *
 * <p>这里守的是「用户说的区间和系统算的区间是同一段」：区间右开，结束时刻不计入，
 * 所以 1 号 0 点到 2 号 0 点正好是一整天；写成 23:30 必须报错，而不是悄悄截成 23:00——
 * 截断后界面上看不出差别，报表却少算半小时。</p>
 */
class EnergyTimeWindowTest {
    private static final LocalDate DAY = LocalDate.parse("2026-11-10");

    @Test
    void 只写日期时是一整天() {
        EnergyTimeWindow window = EnergyTimeWindow.parse("2026-11-10", "2026-11-10");

        assertEquals(LocalDateTime.parse("2026-11-10T00:00"), window.from());
        assertEquals(LocalDateTime.parse("2026-11-11T00:00"), window.to(), "终点补次日 0 点");
        assertEquals(24, window.hours(), "1 号 0 点到 2 号 0 点是一整天");
        assertEquals(DAY, window.endDate(), "终点落在次日 0 点，不把次日算成一天");
        assertTrue(window.fullDay(DAY));
    }

    @Test
    void 二十天整点区间正好四百八十小时() {
        EnergyTimeWindow window = EnergyTimeWindow.parse("2026-11-01 00:00", "2026-11-21 00:00");

        assertEquals(480, window.hours());
        assertEquals(20, window.endDate().getDayOfMonth());
        assertTrue(window.fullDay(LocalDate.parse("2026-11-20")));
        // 右端点在 21 号 0 点，21 号一小时都不属于本窗口。
        assertEquals(LocalDateTime.parse("2026-11-21T00:00"),
                window.windowEnd(LocalDate.parse("2026-11-21")));
        assertFalse(window.fullDay(LocalDate.parse("2026-11-21")));
    }

    @Test
    void 半天窗口的起止原样保留() {
        EnergyTimeWindow window = EnergyTimeWindow.parse("2026-11-10 08:00", "2026-11-10 18:00");

        assertEquals(LocalDateTime.parse("2026-11-10T08:00"), window.windowStart(DAY));
        assertEquals(LocalDateTime.parse("2026-11-10T18:00"), window.windowEnd(DAY));
        assertEquals(10, window.hours());
        assertFalse(window.fullDay(DAY));
    }

    @Test
    void 终点不是零点的日期照常算作一天() {
        EnergyTimeWindow window = EnergyTimeWindow.parse("2026-11-10 00:00", "2026-11-10 22:00");

        assertEquals(22, window.hours());
        assertEquals(DAY, window.endDate());
        assertFalse(window.fullDay(DAY), "22 点收尾，当天不算整日");
    }

    @Test
    void 非整点时刻直接报错而不是截断() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> EnergyTimeWindow.parse("2026-11-10 08:30", "2026-11-10 18:00"));
        assertEquals(ErrorCode.VALIDATION_ERROR, ex.errorCode());
    }

    @Test
    void 结束不晚于开始时返回参数错误() {
        BusinessException later = assertThrows(BusinessException.class,
                () -> EnergyTimeWindow.parse("2026-11-10 18:00", "2026-11-10 08:00"));
        assertEquals(ErrorCode.VALIDATION_ERROR, later.errorCode());

        // 右开区间下起止相同等于零小时，也不能放过。
        BusinessException same = assertThrows(BusinessException.class,
                () -> EnergyTimeWindow.parse("2026-11-10 08:00", "2026-11-10 08:00"));
        assertEquals(ErrorCode.VALIDATION_ERROR, same.errorCode());
    }

    @Test
    void 空值返回参数错误() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> EnergyTimeWindow.parse(null, "2026-11-10"));
        assertEquals(ErrorCode.VALIDATION_ERROR, ex.errorCode());
    }
}
