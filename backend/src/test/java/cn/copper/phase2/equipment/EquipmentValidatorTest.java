package cn.copper.phase2.equipment;

import cn.copper.phase2.common.BusinessException;
import cn.copper.phase2.common.DataClock;
import cn.copper.phase2.equipment.EquipmentModels.EquipmentProfile;
import cn.copper.phase2.equipment.EquipmentWriteModels.EquipmentWriteRequest;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 投用日期不能写在未来。
 *
 * <p>写在未来等于宣告设备「尚未投用」：预计寿命按投用日加年限推算，期限与质保天数随之失真，
 * 而页面上看不出这是录入笔误。校验以 {@link DataClock} 的今天为准，与期限看板同一天。</p>
 */
class EquipmentValidatorTest {

    /** 基准定在 2099 年，测试里「未来日期」不依赖跑测试那天的真实时钟。 */
    private static final DataClock CLOCK = new DataClock("2099-01-01T00:00");

    private static EquipmentWriteRequest request(LocalDate commissionedOn) {
        EquipmentProfile profile = new EquipmentProfile("DRAWING_MACHINE", null, null, null, null, null,
                LocalDate.of(2024, 3, 1), commissionedOn, 15, null, "IN_USE", List.of());
        return new EquipmentWriteRequest("a1b2c3d4-0000-4000-8000-000000000001", "设备管理员",
                null, null, "EQUIP-2099", "示例设备", "1", null, true, profile);
    }

    @Test
    void rejectsCommissionedDateAfterToday() {
        BusinessException error = assertThrows(BusinessException.class,
                () -> new EquipmentValidator(CLOCK).validate(request(LocalDate.of(2099, 1, 2)), false));

        Object raw = error.details().get("fields");
        assertTrue(raw instanceof Map<?, ?>, "字段级错误要能落到投用日期输入框下方");
        String message = String.valueOf(((Map<?, ?>) raw).get("profile.commissionedOn"));
        assertTrue(message.contains("不能晚于今天"), message);
        assertTrue(message.contains("2099-01-01"), "提示要给出服务端认定的今天：" + message);
    }

    @Test
    void acceptsTodayPastAndBlank() {
        EquipmentValidator validator = new EquipmentValidator(CLOCK);
        assertDoesNotThrow(() -> validator.validate(request(LocalDate.of(2099, 1, 1)), false), "投用今天允许");
        assertDoesNotThrow(() -> validator.validate(request(LocalDate.of(2024, 6, 1)), false), "历史投用日允许");
        assertDoesNotThrow(() -> validator.validate(request(null), false), "未填投用日仍可保存");
    }
}
